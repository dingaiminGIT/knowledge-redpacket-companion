package com.dingaimin.dedaocompanion

import android.content.Context
import android.os.SystemClock
import android.provider.Settings

/** Single writer on the main looper. Observer replacement never creates a new request. */
class PlaybackRequest(private val context: Context) {
    private val prefs = context.getSharedPreferences("page_probe", Context.MODE_PRIVATE)
    private val now get() = SystemClock.elapsedRealtime()
    companion object {
        // Unknown boot counter: allow same-process evidence only.
        private val process = java.util.UUID.randomUUID().toString()
    }
    private val boot = runCatching {
        Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
    }.getOrDefault(-1)
    val id get() = prefs.getLong("request_seq", 0)
    val key get() = prefs.getString("request_key", "").orEmpty()
    val active get() = prefs.getBoolean("companion_queue_active", false)
    val pending get() = !prefs.getString("direct_open_target_title", "").isNullOrBlank()
    val retry get() = prefs.getString("request_retry", "").orEmpty()
    val consumed get() = prefs.getLong("request_consumed", 0)
    val pinned get() = active || pending || prefs.getBoolean("companion_queue_suspended", false) ||
        key.isNotEmpty() && key == confirmed
    private val confirmed get() = prefs.getString("confirmed_key", "").orEmpty()
    val sameBoot get() = prefs.getInt("request_boot", -2) == boot &&
        (boot >= 0 || prefs.getString("request_process", null) == process)
    fun fresh(reportedAt: Long): Boolean = !pending || ListeningPolicy.acceptsSnapshot(
        prefs.getString("direct_open_previous_title", "") == prefs.getString("direct_open_target_title", ""),
        prefs.getLong("request_started", Long.MAX_VALUE), reportedAt)
    val expired get() = !sameBoot || ListeningPolicy.expired(now,
        prefs.getLong("request_deadline", 0), ListeningPolicy.OPEN_MS)

    fun begin(item: RedPacketItem, previous: String) {
        prefs.edit().remove("companion_resume_title")
            .putString("companion_owned_title", item.title)
            .putString("direct_open_target_title", item.title)
            .putBoolean("direct_open_target_seen", false)
            .putString("direct_open_previous_title", previous)
            .putLong("request_seq", id + 1).putInt("request_boot", boot)
            .putString("request_process", process).putLong("request_started", now)
            .putString("request_key", QueuePolicy.stableKey(item))
            .putLong("request_deadline", now + ListeningPolicy.OPEN_MS)
            .putLong("session_seen", now).remove("request_retry").remove("confirmed_key")
            .remove("evidence_seq").remove("request_play_sent")
            .remove("request_play_seq").remove("request_play_count").remove("request_play_at").apply()
    }

    fun confirmedIndex(items: List<RedPacketItem>): Int =
        if (pending || consumed == id) -1 else ListeningPolicy.resumeIndex(items, key, confirmed, retry.isNotEmpty())

    fun playing(position: Long) {
        prefs.edit().putString("confirmed_key", key).remove("direct_open_target_title")
            .putBoolean("direct_open_target_seen", true)
            .putLong("session_seen", now).putLong("evidence_seq", id).putString("evidence_key", key)
            .putLong("evidence_at", now).putLong("evidence_raw", position).apply()
    }

    fun evidence(): ListeningPolicy.Evidence? =
        if (!sameBoot || !prefs.contains("evidence_seq")) null else
            ListeningPolicy.Evidence(prefs.getLong("evidence_seq", -1),
                prefs.getString("evidence_key", "").orEmpty(), prefs.getLong("evidence_at", 0),
                prefs.getLong("evidence_raw", 0))

    fun consume() {
        prefs.edit().putLong("request_consumed", id).remove("confirmed_key").remove("evidence_seq").apply()
    }

    fun guardLoss() = if (!sameBoot) "会话已过期，请重试" else ListeningPolicy.guardLoss(
        now, prefs.getLong("request_deadline", 0), pending, prefs.getLong("session_seen", 0))

    fun allowPlay(): Boolean {
        val sameReq = prefs.getLong("request_play_seq", -1L) == id
        val attempts = if (sameReq) prefs.getInt("request_play_count", 0) else 0
        val lastAt = if (sameReq) prefs.getLong("request_play_at", 0L) else 0L
        val current = now
        if (!ListeningPolicy.canSendPlay(pending, expired, attempts, lastAt, current)) return false
        prefs.edit()
            .putLong("request_play_seq", id)
            .putInt("request_play_count", attempts + 1)
            .putLong("request_play_at", current)
            .apply()
        return true
    }

    fun suspendForRetry(message: String) {
        prefs.edit().putBoolean("companion_queue_active", false)
            .putBoolean("companion_queue_suspended", true).remove("direct_open_target_title")
            .remove("companion_resume_title").remove("evidence_seq")
            .putString("request_retry", message).putString("playback_monitor_status", message).apply()
        DedaoAccessibilityService.cancelPendingPlayback(context)
        MainActivity.onRequestStopped()
        PlaybackGuardService.stop(context)
    }
}
