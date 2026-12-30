package com.dingaimin.dedaocompanion

import android.content.ComponentName
import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import com.dingaimin.dedaocompanion.ListeningPolicy.Signal
import com.dingaimin.dedaocompanion.ListeningPolicy.Result
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import java.util.ArrayList
import java.util.HashMap
import java.util.HashSet

class DedaoSessionListener : NotificationListenerService() {

    private val handler: Handler = Handler(Looper.getMainLooper())
    private val observed: MutableMap<MediaSession.Token, SessionObserver> =
        HashMap<MediaSession.Token, SessionObserver>()
    private var manager: MediaSessionManager? = null
    private var listenerComponent: ComponentName? = null

    private val sessionsChanged: MediaSessionManager.OnActiveSessionsChangedListener =
        MediaSessionManager.OnActiveSessionsChangedListener({ this.syncSessions(it) })

    public override fun onListenerConnected() {
        isConnected = true
        connected = java.lang.ref.WeakReference(this)
        manager = getSystemService<MediaSessionManager>(MediaSessionManager::class.java)
        listenerComponent = ComponentName(this, DedaoSessionListener::class.java)
        try {
            manager!!.addOnActiveSessionsChangedListener(sessionsChanged, listenerComponent, handler)
            syncSessions(manager!!.getActiveSessions(listenerComponent))
        } catch (_: SecurityException) {
            isConnected = false
            connected.clear()
            return
        }
        getSharedPreferences("page_probe", Context.MODE_PRIVATE)
            .edit()
            .putBoolean("playback_monitor_connected", true)
            .putLong("playback_monitor_connected_at", System.currentTimeMillis())
            .putString("playback_monitor_status", "连续播放监控已连接")
            .apply()
        if (
            getSharedPreferences("page_probe", Context.MODE_PRIVATE)
                .getBoolean("companion_queue_active", false)
        ) {
            PlaybackGuardService.start(this)
        }
    }

    private fun syncSessions(sessions: List<MediaController>?) {
        if (sessions == null) return
        val activeTokens: MutableSet<MediaSession.Token> = HashSet<MediaSession.Token>()
        for (controller: MediaController in sessions!!) {
            if (DEDAO_PACKAGE != controller.getPackageName()) continue
            val token: MediaSession.Token = controller.getSessionToken()
            activeTokens.add(token)
            if (observed.containsKey(token)) break
            val observer: SessionObserver = SessionObserver(controller)
            observed.put(token, observer)
            controller.registerCallback(observer, handler)
            break
        }
        val stale: ArrayList<MediaSession.Token> = ArrayList<MediaSession.Token>()
        for (token: MediaSession.Token in observed.keys) {
            if (!activeTokens.contains(token)) stale.add(token)
        }
        for (token: MediaSession.Token in stale) {
            val observer: SessionObserver? = observed.remove(token)
            if (observer != null) observer!!.dispose()
        }
    }

    public override fun onNotificationPosted(notification: StatusBarNotification) {
        handlePlayerNotification(notification, "notification_posted")
    }

    public override fun onNotificationRemoved(notification: StatusBarNotification) {
        handlePlayerNotification(notification, "notification_removed")
    }

    /**
     * Xiaomi may suspend ordinary Handler work shortly after the display turns off even while a
     * foreground service is present. The official player still updates its media notification at
     * completion, and NotificationListenerService is a system-bound wake-up path. Use that signal
     * to inspect MediaSession synchronously instead of waiting for a delayed poll to run.
     */
    private fun handlePlayerNotification(notification: StatusBarNotification?, source: String) {
        if (notification == null || DEDAO_PACKAGE != notification!!.getPackageName()) return
        getSharedPreferences("page_probe", Context.MODE_PRIVATE)
            .edit()
            .putLong("playback_monitor_last_notification_at", System.currentTimeMillis())
            .putString("playback_monitor_last_notification_source", source)
            .apply()
        if (manager == null || listenerComponent == null) return
        try {
            syncSessions(manager!!.getActiveSessions(listenerComponent))
        } catch (ignored: Exception) {}

        if (
            !getSharedPreferences("page_probe", Context.MODE_PRIVATE)
                .getBoolean("companion_queue_active", false)
        )
            return
        PlaybackGuardService.pulse(this)
        for (observer: SessionObserver in ArrayList<SessionObserver>(observed.values)) {
            observer.observeExternalSignal(source)
        }
    }

    private inner class SessionObserver(val controller: MediaController) :
        MediaController.Callback() {
        private val probe = getSharedPreferences("page_probe", Context.MODE_PRIVATE)
        private val request = PlaybackRequest(this@DedaoSessionListener)
        private val completionProbe = Runnable { observeExternalSignal("poll") }
        private var pausedSince: Long? = null
        private var observedRequest = -1L
        private var disposed = false
        private var transitionStartedAt = 0L

        init { observeExternalSignal("initial") }

        override fun onMetadataChanged(metadata: MediaMetadata?) = observeExternalSignal("metadata")
        override fun onPlaybackStateChanged(state: PlaybackState?) = observeExternalSignal("callback")
        override fun onSessionDestroyed() {
            observed.remove(controller.sessionToken)
            dispose()
        }

        fun observeExternalSignal(source: String) {
            if (disposed) return
            handler.removeCallbacks(completionProbe)
            val context = this@DedaoSessionListener
            val metadata = controller.metadata
            val actual = title(metadata)
            if (PlaybackOwnership.releaseIfExternal(context, actual)) return
            val state = controller.playbackState
            val now = SystemClock.elapsedRealtime()
            val seq = request.id
            if (seq != observedRequest) {
                observedRequest = seq
                pausedSince = null
            }
            val raw = state?.position ?: -1L
            val duration = metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L
            val estimate = state?.let(::estimatedPosition) ?: 0L
            val signal = when (state?.state) {
                PlaybackState.STATE_PLAYING -> Signal.PLAYING
                PlaybackState.STATE_PAUSED -> Signal.PAUSED
                PlaybackState.STATE_STOPPED -> Signal.STOPPED
                PlaybackState.STATE_ERROR -> Signal.ERROR
                else -> Signal.OTHER
            }
            if (signal != Signal.PAUSED) pausedSince = null
            val owned = probe.getString("companion_owned_title", "").orEmpty()
            if (request.sameBoot && signal == Signal.PLAYING && PlaybackOwnershipPolicy.shouldResumeQueue(
                    owned, probe.getString("companion_resume_title", "").orEmpty(), actual,
                    probe.getBoolean("companion_queue_suspended", false), request.active,
                    probe.getString("direct_open_target_title", "").orEmpty())) {
                probe.edit().remove("companion_resume_title")
                    .putBoolean("companion_queue_active", true)
                    .putBoolean("companion_queue_suspended", false)
                    .putLong("playback_monitor_resumed_at", System.currentTimeMillis())
                    .putString("playback_monitor_status", "同一条内容恢复播放，连续播放已恢复").apply()
                if (!PlaybackGuardService.start(context)) return
            }
            if (!request.active && !request.pending) return
            if (!request.sameBoot) {
                request.suspendForRetry("会话已过期，请重试")
                return
            }
            if (signal == Signal.ERROR && actual.isBlank()) {
                request.suspendForRetry("得到播放出错，请重试本节")
                return
            }
            if (request.pending && request.expired) {
                request.suspendForRetry("切换超时，请重试")
                return
            }
            // A previous title can linger after open. Never use it as evidence for the target.
            if (actual.isBlank() || actual != owned || request.key.isBlank() || seq == request.consumed) {
                handler.postDelayed(completionProbe, 500L)
                return
            }
            probe.edit().putInt("playback_monitor_last_state", state?.state ?: -1)
                .putLong("playback_monitor_last_position", estimate)
                .putLong("playback_monitor_reported_position", raw)
                .putLong("playback_monitor_last_duration", duration)
                .putLong("playback_monitor_last_callback_at", System.currentTimeMillis())
                .putString("playback_monitor_last_source", source).apply()
            val fresh = request.fresh(state?.lastPositionUpdateTime ?: 0L)
            if (request.pending) {
                if (signal == Signal.PLAYING && fresh) {
                    recordTransition("playing")
                    transitionStartedAt = 0
                    probe.edit().putString("playback_monitor_status", "正在播放：" + actual).apply()
                    request.playing(raw)
                    probe.edit().putLong("playback_monitor_last_playing_at", System.currentTimeMillis()).apply()
                } else if (signal == Signal.ERROR && fresh) {
                    request.suspendForRetry("得到播放出错，请重试本节")
                    return
                } else {
                    if (ListeningPolicy.needsPlayWake(state?.state) && request.allowPlay()) {
                        controller.transportControls.play()
                        OfficialPlayerControl.send(context, OfficialPlayerControl.PLAY)
                    }
                    handler.postDelayed(completionProbe, 250L)
                    return
                }
            } else if (signal == Signal.PLAYING) {
                request.playing(raw)
                probe.edit().putLong("playback_monitor_last_playing_at", System.currentTimeMillis()).apply()
            }
            if (!request.active) return
            when (ListeningPolicy.decide(signal, seq, request.key, now, raw, duration,
                    request.evidence(), request.active, request.consumed)) {
                Result.ADVANCE -> {
                    advanceFrom(actual, seq)
                    return
                }
                Result.RETRY -> {
                    request.suspendForRetry("播放出错，请重试本节")
                    return
                }
                Result.WAIT -> Unit
            }
            if (signal == Signal.PAUSED) {
                val since = pausedSince ?: now.also { pausedSince = it }
                if (now - since >= 600L) {
                    probe.edit().putBoolean("companion_queue_active", false)
                        .putBoolean("companion_queue_suspended", true)
                        .putString("companion_resume_title", actual)
                        .remove("evidence_seq")
                        .putLong("playback_monitor_paused_at", System.currentTimeMillis())
                        .putLong("playback_monitor_pause_position", raw)
                        .putLong("playback_monitor_pause_duration", duration)
                        .putString("playback_monitor_pause_source", source)
                        .putString("playback_monitor_status", "连续播放已暂停").apply()
                    PlaybackGuardService.stop(context)
                    return
                }
                handler.postDelayed(completionProbe, 600L - (now - since))
                return
            }
            // The extrapolated clock only affects polling cadence, never the end decision.
            handler.postDelayed(completionProbe, PlaybackCompletionPolicy.probeDelay(estimate, duration))
        }

        private fun advanceFrom(title: String, seq: Long) {
            val context = this@DedaoSessionListener
            if (!request.active || request.id != seq || request.consumed == seq || request.pending) return
            val items = QueueStore.snapshot(context)
            val current = ListeningPolicy.index(items, QueuePolicy.stableKey(QueueStore.current(context)))
            val nextIndex = ListeningPolicy.successor(items, current, request.key, title)
            if (nextIndex == null) {
                request.suspendForRetry("无法唯一定位本节，请在队列中选择")
                return
            }
            request.consume()
            val next = items.getOrNull(nextIndex)
            if (next == null) {
                probe.edit().putBoolean("companion_queue_active", false)
                    .putBoolean("companion_queue_suspended", false).remove("companion_owned_title")
                    .remove("request_key")
                    .putString("playback_monitor_status", "当前队列已全部播完").apply()
                PlaybackGuardService.stop(context)
                return
            }
            transitionStartedAt = SystemClock.elapsedRealtime()
            recordTransition("completed")
            QueueStore.save(context, items, nextIndex)
            request.begin(next, title)
            if (next.audioId.isBlank() || !OfficialPlayerControl.open(context, next.audioId)) {
                request.suspendForRetry("下一节打开失败，请重试")
                return
            }
            probe.edit().putString("playback_monitor_status", "正在衔接下一节：" + next.title).apply()
            handler.postDelayed(completionProbe, 100L)
        }

        private fun estimatedPosition(state: PlaybackState): Long {
            val position: Long = Math.max(0L, state.getPosition())
            if (state.getState() != PlaybackState.STATE_PLAYING) return position
            val updatedAt: Long = state.getLastPositionUpdateTime()
            if (updatedAt <= 0L) return position
            val elapsed: Long = Math.max(0L, SystemClock.elapsedRealtime() - updatedAt)
            return Math.max(0L, position + (elapsed * state.getPlaybackSpeed()).toLong())
        }

        private fun recordTransition(stage: String) {
            if (transitionStartedAt <= 0L) return
            val elapsed: Long = SystemClock.elapsedRealtime() - transitionStartedAt
            getSharedPreferences("page_probe", Context.MODE_PRIVATE)
                .edit()
                .putString("playback_transition_stage", stage)
                .putLong("playback_transition_ms", elapsed)
                .putLong("playback_transition_at", System.currentTimeMillis())
                .apply()
            android.util.Log.i(
                "CompanionPlayback",
                "transition=" + stage + " elapsed_ms=" + elapsed,
            )
        }

        fun dispose() {
            disposed = true
            handler.removeCallbacks(completionProbe)
            controller.unregisterCallback(this)
        }

        private fun title(value: MediaMetadata?): String {
            if (value == null) return ""
            val title: String? = value!!.getString(MediaMetadata.METADATA_KEY_TITLE)
            return if (title == null) "" else title
        }
    }

    public override fun onListenerDisconnected() {
        isConnected = false
        connected.clear()
        getSharedPreferences("page_probe", Context.MODE_PRIVATE)
            .edit()
            .putBoolean("playback_monitor_connected", false)
            .putLong("playback_monitor_disconnected_at", System.currentTimeMillis())
            .putString("playback_monitor_status", "连续播放监控已断开，正在重连")
            .apply()
        if (manager != null) manager!!.removeOnActiveSessionsChangedListener(sessionsChanged)
        for (observer: SessionObserver in observed.values) {
            observer.dispose()
        }
        observed.clear()
        manager = null
        handler.postDelayed({ requestReconnect(this@DedaoSessionListener) }, 1_000L)
    }

    companion object {
        private var connected = java.lang.ref.WeakReference<DedaoSessionListener>(null)

        // Also covers a missing initial callback after resuming a paused controller.
        fun checkSessions() {
            val service = connected.get() ?: return
            val active = try {
                service.manager?.getActiveSessions(service.listenerComponent) ?: return
            } catch (_: SecurityException) { return }
            service.syncSessions(active)
            service.observed.values.toList().forEach { it.observeExternalSignal("watchdog") }
        }

        private val DEDAO_PACKAGE: String = "com.luojilab.player"
        @Volatile
        var isConnected: Boolean = false
            private set

        fun ensureConnected(context: android.content.Context): Boolean {
            if (isConnected) return true
            requestReconnect(context)
            return false
        }

        fun repairBinding(context: Context?) {
            if (context == null || isConnected) return
            val component: ComponentName = ComponentName(context, DedaoSessionListener::class.java)
            context!!
                .getSharedPreferences("page_probe", Context.MODE_PRIVATE)
                .edit()
                .putLong("playback_monitor_repair_at", System.currentTimeMillis())
                .putString("playback_monitor_status", "正在自动修复连续播放监控")
                .apply()
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    NotificationListenerService.requestUnbind(component)
                }
            } catch (ignored: Exception) {}

            Handler(Looper.getMainLooper()).postDelayed({ requestReconnect(context) }, 500L)
        }

        private fun requestReconnect(context: android.content.Context?) {
            if (context == null) return
            val component: ComponentName = ComponentName(context, DedaoSessionListener::class.java)
            try {
                NotificationListenerService.requestRebind(component)
                context!!
                    .getSharedPreferences("page_probe", Context.MODE_PRIVATE)
                    .edit()
                    .putLong("playback_monitor_rebind_requested_at", System.currentTimeMillis())
                    .putString("playback_monitor_status", "正在连接连续播放监控")
                    .apply()
            } catch (error: Exception) {
                context!!
                    .getSharedPreferences("page_probe", Context.MODE_PRIVATE)
                    .edit()
                    .putString(
                        "playback_monitor_status",
                        "连续播放监控重连失败：" + error.javaClass.getSimpleName(),
                    )
                    .apply()
            }
        }
    }
}
