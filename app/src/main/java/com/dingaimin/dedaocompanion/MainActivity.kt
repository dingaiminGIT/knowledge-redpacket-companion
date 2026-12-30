package com.dingaimin.dedaocompanion

import android.app.Activity
import android.app.ActivityManager
import android.app.Dialog
import android.app.usage.UsageStatsManager
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import android.view.Window
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.lang.ref.WeakReference
import java.net.URLEncoder
import java.util.ArrayList
import java.util.LinkedHashSet
import java.util.Locale
import java.util.UUID
import java.time.LocalDate
import java.time.Instant
import java.time.ZoneId
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : Activity() {

    private val allItems: ArrayList<RedPacketItem> = ArrayList<RedPacketItem>()
    private val displayedItems: ArrayList<RedPacketItem> = ArrayList<RedPacketItem>()
    private val request by lazy { PlaybackRequest(this) }
    private var playOrder = emptyList<RedPacketItem>()
    private var resumeAfterBinding = false
    private var confirmedDate: LocalDate? = null
    private var renderedDay = LocalDate.now()
    private var partialKeys = emptySet<String>()
    private var lastRenderedKey = ""
    private var lastNotifiedScanAt = 0L
    private var syncNotice = ""
    private var currentSortOrder: Int = SortAndFilterPolicy.SORT_URGENT
    private var selectedCourse: String = SortAndFilterPolicy.ALL_COURSES
    private var currentTab: SortAndFilterPolicy.ListTab = SortAndFilterPolicy.ListTab.PENDING
    private var latestTabCounts: SortAndFilterPolicy.TabCounts =
        SortAndFilterPolicy.TabCounts(0, 0, 0, 0)
    private var pinnedCourses: List<String> = emptyList()
    private var latestCourseSnapshot: SortAndFilterPolicy.CourseFilterSnapshot =
        SortAndFilterPolicy.CourseFilterSnapshot(0, 0, emptyList())
    private val handler: Handler = Handler(Looper.getMainLooper())
    private var revealedItem: SwipeRevealLayout? = null
    private var dismissRevealTap = false
    private var revealDownX = 0f
    private var revealDownY = 0f
    private var ignoreFeedback: LinearLayout? = null
    private var dismissUndoSnapshot: DismissUndoSnapshot? = null
    private val hideIgnoreFeedback = Runnable {
        ignoreFeedback?.visibility = View.GONE
        dismissUndoSnapshot = null
    }

    private data class DismissUndoSnapshot(
        val item: RedPacketItem,
        val previousQueue: List<RedPacketItem>,
        val previousIndex: Int,
        val wasPlaying: Boolean,
        val wasActiveQueue: Boolean,
        val previousEvictedTitle: String,
        val touchedPlayer: Boolean,
    )

    private var permissionCard: LinearLayout? = null
    private var nowPlayingCard: LinearLayout? = null
    private var list: LinearLayout? = null
    private var sortCapsule: LinearLayout? = null
    private var sortCapsuleText: TextView? = null
    private var courseCapsule: LinearLayout? = null
    private var courseCapsuleText: TextView? = null
    private var courseCapsuleCount: TextView? = null
    private var courseCapsuleArrow: TextView? = null
    private var tabViews: Map<SortAndFilterPolicy.ListTab, TextView> = emptyMap()
    private var syncNoticeBanner: TextView? = null
    private var primaryAction: Button? = null
    private var refreshAction: Button? = null
    private var skipDismissAction: ImageButton? = null
    private var playPauseAction: ImageButton? = null
    private var previousAction: ImageButton? = null
    private var nextAction: ImageButton? = null
    private var nowPlayingTitle: TextView? = null
    private var nowPlayingProgress: TextView? = null
    private var nowPlayingState: TextView? = null
    private var nowPlayingCourse: TextView? = null
    private var playbackBar: ProgressBar? = null
    private var autoSyncStarted: Boolean = false
    private var externalAction: Boolean = false
    private var resumed: Boolean = false
    private var actualMediaTitle: String = ""
    private var switchingToTitle: String = ""
    private var switchStartedAt: Long = 0
    private var lastToggleAt: Long = 0
    private var optimisticPlaying: Boolean = false
    private var pendingContinuousStart: Boolean = false
    private var toggleGeneration: Int = 0
    private var directSkipGeneration: Int = 0
    private var directOpenForegroundGeneration: Int = 0
    private var monitorWaitGeneration: Int = 0
    private var scanLoadGeneration: Int = 0
    private var evictedPreviewTitle: String = ""
    private var cachedCustomOrderRaw: String? = null
    private var cachedCustomOrder: List<String> = emptyList()

    private val scanPoll: Runnable =
        object : Runnable {
            public override fun run() {
                val probe: android.content.SharedPreferences =
                    getSharedPreferences("page_probe", Context.MODE_PRIVATE)
                if (probe.getBoolean("scan_requested", false)) {
                    if (recoverStalledScanIfNeeded(false)) {
                        refreshCachedResults()
                        return
                    }
                    retryColdStartBridgeIfNeeded(probe)
                    handler.postDelayed(this, 600)
                } else {
                    refreshCachedResults()
                }
            }
        }

    private val mediaPoll: Runnable =
        object : Runnable {
            public override fun run() {
                if (!resumed) return
                updateNowPlaying()
                val error = getSharedPreferences("page_probe", MODE_PRIVATE).getString("guard_error", "").orEmpty()
                if (error.isNotEmpty() || request.retry.isNotEmpty()) {
                    nowPlayingState?.text = error.ifEmpty { request.retry }
                }
                handler.postDelayed(this, 1000)
            }
        }

    private val isAccessibilityEnabled: Boolean
        get() {
            val enabled: String? =
                Settings.Secure.getString(
                    getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                )
            val component: String =
                ComponentName(this, DedaoAccessibilityService::class.java).flattenToString()
            return enabled != null && enabled!!.contains(component)
        }

    private val isNotificationListenerEnabled: Boolean
        get() {
            val enabled: String? =
                Settings.Secure.getString(getContentResolver(), "enabled_notification_listeners")
            val component: String =
                ComponentName(this, DedaoSessionListener::class.java).flattenToString()
            return enabled != null && enabled!!.contains(component)
        }

    private val isBackgroundRestricted: Boolean
        get() {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return false
            val activityManager: ActivityManager? =
                getSystemService<ActivityManager>(ActivityManager::class.java)
            if (activityManager != null && activityManager!!.isBackgroundRestricted()) return true
            val usage: UsageStatsManager? =
                getSystemService<UsageStatsManager>(UsageStatsManager::class.java)
            return (usage != null &&
                usage!!.getAppStandbyBucket() >= UsageStatsManager.STANDBY_BUCKET_RESTRICTED)
        }

    protected override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        visibleActivity = WeakReference<MainActivity>(this)
        setContentView(buildUi())
        refreshCachedResults(syncLoad = getIntent()?.getStringExtra("action") == "play")
        handleIntent(getIntent())
    }

    private fun handleIntent(intent: Intent?) {
        val action: String? = if (intent == null) null else intent!!.getStringExtra("action")
        val data: Uri? = if (intent == null) null else intent!!.getData()
        val bridgeReturn: Boolean =
            (data != null && "dedaocompanion" == data!!.getScheme() && "bridge" == data!!.getHost())
        externalAction = action != null || bridgeReturn
        var externalActionName: String? = action
        if (bridgeReturn) externalActionName = "bridge:" + data!!.getLastPathSegment()
        getSharedPreferences("page_probe", Context.MODE_PRIVATE)
            .edit()
            .putString(
                "last_external_action",
                if (externalActionName == null) "" else externalActionName,
            )
            .putLong("last_external_action_at", System.currentTimeMillis())
            .apply()
        if (bridgeReturn) {
            val result: String? = data!!.getLastPathSegment()
            val probe: android.content.SharedPreferences =
                getSharedPreferences("page_probe", Context.MODE_PRIVATE)
            if (probe.getBoolean("scan_requested", false)) {
                if (ListeningPolicy.shouldResetPendingScanOnBridgeReturn(true, result)) {
                    failPendingScan("确认页已返回，同步未完成，请点击刷新重试")
                } else {
                    // A delayed return from an older page cannot invalidate a newer bridge request.
                    refreshCachedResults()
                    return
                }
            }
            BridgeKeepAliveService.stop(this)
            overridePendingTransition(0, 0)
            if (resumed) BridgeReturn.onResumed(this)
            refreshCachedResults()
            if ("failed" == result && isAccessibilityEnabled && allItems.isEmpty() &&
                !probe.getBoolean("rights_verified", false)) {
                handler.postDelayed(Runnable({ this.requestLegacyPageScan() }), 280L)
            }
        } else if ("scan" == action) requestPageScan()
        else if ("play" == action) playTitle(intent!!.getStringExtra("title"))
        else if ("continuous" == action) {
            handler.postDelayed(Runnable({ this.startContinuousPlayback() }), 180)
        } else if ("scan_complete" == action || "now_playing" == action) {
            refreshCachedResults()
            markCompanionVisible()
            DedaoAccessibilityService.dismissAutomationCoverAfter(180)
        }
    }

    private fun markCompanionVisible() {
        val probe: android.content.SharedPreferences =
            getSharedPreferences("page_probe", Context.MODE_PRIVATE)
        val startedAt: Long = probe.getLong("play_timing_started_elapsed", 0L)
        if (startedAt <= 0L) return
        probe
            .edit()
            .putLong("play_timing_companion_visible", SystemClock.elapsedRealtime() - startedAt)
            .putString("play_timing_last_stage", "companion_visible")
            .apply()
    }

    private fun buildUi(): View {
        val root: LinearLayout = LinearLayout(this)
        root.setOrientation(LinearLayout.VERTICAL)
        root.setBackgroundColor(PAGE)
        root.setFitsSystemWindows(true)
        root.setPadding(0, 0, 0, 0)

        val header: LinearLayout = LinearLayout(this)
        header.setGravity(Gravity.CENTER_VERTICAL)
        header.setPadding(dp(14), dp(3), dp(8), dp(3))
        header.setBackgroundColor(Color.WHITE)
        val logo: ImageView = ImageView(this)
        logo.setImageResource(com.dingaimin.dedaocompanion.R.drawable.ic_launcher)
        header.addView(logo, LinearLayout.LayoutParams(dp(30), dp(30)))
        val title: TextView = text("知识红包伴侣", 19, INK, Typeface.BOLD)
        title.setPadding(dp(8), 0, 0, 0)
        header.addView(title, LinearLayout.LayoutParams(0, dp(44), 1f))
        refreshAction = compactButton("刷新", { v -> requestPageScan() }, false)
        refreshAction!!.setTextColor(MUTED)
        refreshAction!!.setBackgroundTintList(ColorStateList.valueOf(Color.TRANSPARENT))
        header.addView(refreshAction, LinearLayout.LayoutParams(dp(58), dp(40)))
        val playbackSettings: Button = compactButton("设置", { v -> showPlaybackSettings() }, false)
        playbackSettings.setTextColor(MUTED)
        playbackSettings.setBackgroundTintList(ColorStateList.valueOf(Color.TRANSPARENT))
        header.addView(playbackSettings, LinearLayout.LayoutParams(dp(48), dp(40)))
        root.addView(header, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52)))

        nowPlayingCard = buildCompactPlayer()
        val playerParams: LinearLayout.LayoutParams =
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        playerParams.setMargins(dp(14), dp(6), dp(14), dp(6))
        root.addView(nowPlayingCard, playerParams)

        permissionCard = card()
        permissionCard!!.setOrientation(LinearLayout.VERTICAL)
        val permissionParams: LinearLayout.LayoutParams = cardParams()
        permissionParams.setMargins(dp(18), 0, dp(18), dp(8))
        root.addView(permissionCard, permissionParams)

        val uiPrefs = getSharedPreferences("ui_preferences", Context.MODE_PRIVATE)
        currentSortOrder = loadAndMigrateSortOrder()
        selectedCourse =
            uiPrefs.getString("course_filter", SortAndFilterPolicy.ALL_COURSES)
                ?.takeUnless { it.isBlank() }
                ?: SortAndFilterPolicy.ALL_COURSES
        currentTab = SortAndFilterPolicy.ListTab.PENDING
        pinnedCourses = loadPinnedCourses()

        val pickers: LinearLayout = LinearLayout(this)
        pickers.setOrientation(LinearLayout.HORIZONTAL)
        pickers.setGravity(Gravity.CENTER_VERTICAL)
        pickers.setPadding(dp(14), dp(2), dp(14), dp(6))

        sortCapsule = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), 0, dp(10), 0)
            background = capsuleRipple(Color.WHITE, LINE, 11)
            isClickable = true
            isFocusable = true
            setOnClickListener { showSortPickerDialog() }
        }
        sortCapsuleText = text(SortAndFilterPolicy.sortOption(currentSortOrder).title, 13, INK, Typeface.NORMAL).apply {
            typeface = MEDIUM_TYPEFACE
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
        }
        val sortArrow = text("▾", 12, MUTED, Typeface.NORMAL).apply {
            includeFontPadding = false
            setPadding(dp(4), 0, 0, 0)
        }
        sortCapsule!!.addView(
            sortCapsuleText,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        sortCapsule!!.addView(
            sortArrow,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        pickers.addView(sortCapsule, LinearLayout.LayoutParams(0, dp(38), 0.40f))

        courseCapsule = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), 0, dp(10), 0)
            background = capsuleRipple(Color.WHITE, LINE, 11)
            isClickable = true
            isFocusable = true
            setOnClickListener { showCoursePickerDialog() }
        }
        courseCapsuleText = text(selectedCourse, 13, INK, Typeface.NORMAL).apply {
            typeface = MEDIUM_TYPEFACE
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
        }
        courseCapsuleCount = text("0 讲", 11, MUTED, Typeface.BOLD).apply {
            setSingleLine(true)
            setPadding(dp(6), dp(2), dp(6), dp(2))
            background = roundRect(BADGE_GRAY_BG, 8)
        }
        courseCapsuleArrow = text("▾", 12, MUTED, Typeface.NORMAL).apply {
            includeFontPadding = false
        }
        courseCapsule!!.addView(
            courseCapsuleText,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        val countBadgeParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { marginStart = dp(6) }
        courseCapsule!!.addView(courseCapsuleCount, countBadgeParams)
        val courseArrowParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { marginStart = dp(5) }
        courseCapsule!!.addView(courseCapsuleArrow, courseArrowParams)

        val secondPicker: LinearLayout.LayoutParams = LinearLayout.LayoutParams(0, dp(38), 0.60f)
        secondPicker.setMargins(dp(8), 0, 0, 0)
        pickers.addView(courseCapsule, secondPicker)
        root.addView(
            pickers,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )

        val tabRow: LinearLayout = LinearLayout(this)
        tabRow.setOrientation(LinearLayout.HORIZONTAL)
        tabRow.setGravity(Gravity.CENTER_VERTICAL)
        tabRow.setPadding(dp(14), 0, dp(14), dp(6))

        val builtTabs = linkedMapOf<SortAndFilterPolicy.ListTab, TextView>()
        SortAndFilterPolicy.ListTab.values().forEachIndexed { index, tab ->
            val tabView = TextView(this).apply {
                textSize = 12f
                gravity = Gravity.CENTER
                setSingleLine(true)
                ellipsize = TextUtils.TruncateAt.END
                includeFontPadding = false
                setPadding(dp(4), 0, dp(4), 0)
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    if (currentTab != tab) {
                        currentTab = tab
                        applyFilters()
                    }
                }
            }
            val tabParams = LinearLayout.LayoutParams(0, dp(32), 1f).apply {
                if (index > 0) marginStart = dp(6)
            }
            tabRow.addView(tabView, tabParams)
            builtTabs[tab] = tabView
        }
        tabViews = builtTabs

        root.addView(
            tabRow,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )

        syncNoticeBanner = text("", 11, MUTED, Typeface.NORMAL).apply {
            textSize = 11.5f
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(14), 0, dp(14), dp(4))
            visibility = View.GONE
        }
        root.addView(
            syncNoticeBanner,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        updateFilterControls()

        val listHost: FrameLayout = FrameLayout(this)
        val scroll: ScrollView = ScrollView(this)
        scroll.setBackgroundColor(PAGE)
        scroll.setClipToPadding(false)
        list = LinearLayout(this)
        list!!.setOrientation(LinearLayout.VERTICAL)
        list!!.setPadding(0, dp(2), 0, dp(14))
        scroll.addView(
            list,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        listHost.addView(
            scroll,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )

        ignoreFeedback = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(6), dp(6), dp(6))
            background = roundRect(UNDO_BAR_DARK_BG, 12)
            elevation = dp(6).toFloat()
            visibility = View.GONE
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        val feedbackParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
        ).apply {
            setMargins(dp(14), 0, dp(14), dp(8))
        }
        listHost.addView(ignoreFeedback, feedbackParams)
        root.addView(listHost, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        primaryAction = compactButton("从头连续播放", { startContinuousPlayback(false) }, true)
        primaryAction!!.textSize = 14f
        primaryAction!!.background = roundRect(ORANGE, 13)
        val primaryParams =
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48))
        primaryParams.setMargins(dp(14), dp(6), dp(14), dp(8))
        root.addView(primaryAction, primaryParams)
        return root
    }

    private fun buildCompactPlayer(): LinearLayout {
        val player: LinearLayout = LinearLayout(this)
        player.setOrientation(LinearLayout.VERTICAL)
        player.setPadding(dp(14), dp(10), dp(14), dp(8))
        player.setBackground(roundRect(Color.WHITE, 14))

        val heading: LinearLayout = LinearLayout(this)
        heading.setGravity(Gravity.CENTER_VERTICAL)
        nowPlayingCourse = text("知识红包队列", 12, MUTED, Typeface.NORMAL)
        nowPlayingState = text("等待播放", 12, ORANGE, Typeface.BOLD)
        nowPlayingState!!.setGravity(Gravity.END or Gravity.CENTER_VERTICAL)
        heading.addView(nowPlayingCourse, LinearLayout.LayoutParams(0, dp(24), 1f))
        heading.addView(
            nowPlayingState,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(24)),
        )
        player.addView(heading, matchWrap())

        nowPlayingTitle = text("选择一条有效内容开始播放", 17, INK, Typeface.BOLD)
        nowPlayingTitle!!.setMaxLines(2)
        nowPlayingTitle!!.setEllipsize(TextUtils.TruncateAt.END)
        nowPlayingTitle!!.setLineSpacing(0f, 1.04f)
        player.addView(
            nowPlayingTitle,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52)),
        )

        val info: LinearLayout = LinearLayout(this)
        info.setGravity(Gravity.CENTER_VERTICAL)
        val progressLabel: TextView = text("播放进度", 11, MUTED, Typeface.NORMAL)
        nowPlayingProgress = text("00:00 / 00:00", 12, MUTED, Typeface.NORMAL)
        info.addView(progressLabel, LinearLayout.LayoutParams(0, dp(22), 1f))
        info.addView(
            nowPlayingProgress,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(22)),
        )
        player.addView(info, matchWrap())

        playbackBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal)
        playbackBar!!.setMax(1000)
        playbackBar!!.setProgressTintList(ColorStateList.valueOf(ORANGE))
        playbackBar!!.setProgressBackgroundTintList(
            ColorStateList.valueOf(Color.rgb(229, 229, 229))
        )
        player.addView(
            playbackBar,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3)),
        )

        val transport: FrameLayout = FrameLayout(this)
        skipDismissAction =
            mediaButton("不听这讲并切下一条", MediaIcon.Kind.SKIP_IGNORE, { dismissCurrentFromPlayer() }, false)
                .apply {
                    setImageDrawable(MediaIcon(MediaIcon.Kind.SKIP_IGNORE, MUTED, dp(22)))
                }
        transport.addView(
            skipDismissAction,
            FrameLayout.LayoutParams(dp(48), dp(48), Gravity.START or Gravity.CENTER_VERTICAL),
        )
        val controls: LinearLayout = LinearLayout(this)
        controls.setGravity(Gravity.CENTER)
        previousAction = mediaButton("上一条", MediaIcon.Kind.PREVIOUS, { v -> playPrevious() }, false)
        controls.addView(previousAction, LinearLayout.LayoutParams(dp(48), dp(48)))
        playPauseAction = mediaButton("播放", MediaIcon.Kind.PLAY, { v -> togglePlayback() }, true)
        val playParams: LinearLayout.LayoutParams = LinearLayout.LayoutParams(dp(60), dp(60))
        playParams.setMargins(dp(12), 0, dp(12), 0)
        controls.addView(playPauseAction, playParams)
        nextAction = mediaButton("下一条", MediaIcon.Kind.NEXT, { v -> playNext() }, false)
        controls.addView(nextAction, LinearLayout.LayoutParams(dp(48), dp(48)))
        transport.addView(
            controls,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(72), Gravity.CENTER),
        )
        val queueAction: ImageButton =
            mediaButton("播放列表", MediaIcon.Kind.QUEUE, { v -> showPlaybackQueue() }, false)
        queueAction.setImageDrawable(MediaIcon(MediaIcon.Kind.QUEUE, MUTED, dp(24)))
        transport.addView(
            queueAction,
            FrameLayout.LayoutParams(dp(48), dp(48), Gravity.END or Gravity.CENTER_VERTICAL),
        )
        player.addView(
            transport,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(80)),
        )
        return player
    }

    private fun requestPageScan() {
        autoSyncStarted = true
        val now: Long = System.currentTimeMillis()
        val attemptId: String = UUID.randomUUID().toString().substring(0, 8)
        BridgeReturn.reset(this)
        getSharedPreferences("page_probe", Context.MODE_PRIVATE)
            .edit()
            .putBoolean("scan_requested", true)
            .putBoolean("scan_return_to_app", true)
            .putLong("scan_started_at", now)
            .putString("scan_attempt_id", attemptId)
            .remove("official_queue_failed_fingerprint")
            .putString("scan_source", "bridge_pending")
            .putString("scan_status", "正在请得到确认红包权益…")
            .apply()
        DiagnosticReport.mark(this, "scan_requested", "attempt=" + attemptId)
        refreshAction!!.setEnabled(false)
        handler.removeCallbacks(scanPoll)
        handler.post(scanPoll)
        try {
            val bridgeUrl: String = DedaoBridgeServer.start(this)
            val route: String =
                ("igetapp://activity/detail?url=" + URLEncoder.encode(bridgeUrl, "UTF-8"))
            val intent: Intent = Intent(Intent.ACTION_VIEW, Uri.parse(route))
            intent.setPackage("com.luojilab.player")
            intent.addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION)
            startActivity(intent)
            overridePendingTransition(0, 0)
        } catch (error: Exception) {
            DiagnosticReport.mark(this, "open_dedao_failed", error.javaClass.getSimpleName())
            if (isAccessibilityEnabled && allItems.isEmpty()) requestLegacyPageScan()
            else {
                getSharedPreferences("page_probe", Context.MODE_PRIVATE)
                    .edit()
                    .putBoolean("scan_requested", false)
                    .putString("scan_source", "bridge_failed")
                    .putLong("scan_finished_at", System.currentTimeMillis())
                    .putString("scan_status", "无法打开得到，请确认已安装最新版得到")
                    .apply()
                refreshCachedResults()
            }
        }
    }

    private fun requestLegacyPageScan() {
        if (!isAccessibilityEnabled) {
            Toast.makeText(this, "当前得到版本需要开启兼容模式", Toast.LENGTH_LONG).show()
            renderPermissions()
            return
        }
        val now: Long = System.currentTimeMillis()
        getSharedPreferences("page_probe", Context.MODE_PRIVATE)
            .edit()
            .putBoolean("scan_requested", true)
            .putBoolean("scan_return_to_app", true)
            .putLong("scan_started_at", now)
            .putString("scan_attempt_id", "legacy-" + java.lang.Long.toHexString(now))
            .putString("scan_source", "accessibility_fallback")
            .putString("scan_status", "兼容模式正在识别有效红包…")
            .apply()
        DiagnosticReport.mark(this, "accessibility_fallback", "正在打开得到红包列表")
        DedaoAccessibilityService.requestScanNow()
        try {
            val intent: Intent = Intent(Intent.ACTION_VIEW, Uri.parse("igetapp://redPacket/list"))
            intent.setPackage("com.luojilab.player")
            startActivity(intent)
        } catch (error: Exception) {
            Toast.makeText(this, "没有找到得到 App", Toast.LENGTH_SHORT).show()
        }
    }

    private fun openArticleText(item: RedPacketItem) {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(item.deepLink))
            .setPackage("com.luojilab.player")
        try {
            startActivity(intent)
        } catch (error: ActivityNotFoundException) {
            Toast.makeText(this, "无法打开原文，请确认已安装得到", Toast.LENGTH_SHORT).show()
        } catch (error: SecurityException) {
            Toast.makeText(this, "系统限制了跳转，请在得到中查看原文", Toast.LENGTH_SHORT).show()
        }
    }

    private fun queue(): List<RedPacketItem> =
        ListeningPolicy.snapshot(QueueStore.snapshot(this), playOrder, request.pinned)

    private fun playTitle(title: String?) {
        playOrder.getOrNull(ListeningPolicy.titleIndex(playOrder, title))?.let { selectItem(it, playOrder) }
    }

    private fun selectItem(item: RedPacketItem, source: List<RedPacketItem>, direction: Int = 0,
                           continuous: Boolean = false) {
        val index = ListeningPolicy.index(source, QueuePolicy.stableKey(item))
        val selected = source.getOrNull(index) ?: return
        if (!QueueStore.eligible(this, selected)) {
            Toast.makeText(this, "该条目已失效，请重新选择", Toast.LENGTH_SHORT).show()
            return
        }
        if (selected.audioId.isBlank() && (ListeningPolicy.titleIndex(source, selected.title) != index ||
                ListeningPolicy.titleIndex(allItems, selected.title) < 0)) {
            Toast.makeText(this, "同名内容无法定位，请刷新", Toast.LENGTH_SHORT).show()
            return
        }
        ++toggleGeneration
        ++monitorWaitGeneration
        pendingContinuousStart = false
        evictedPreviewTitle = ""
        QueueStore.save(this, source, index)
        if (selected.audioId.isNotBlank()) playDirect(selected, direction, continuous)
        else playTitleLegacy(selected.title, direction)
    }

    private fun resumeAvailable(): Boolean {
        if (request.key.isEmpty() || !request.pinned) return false
        val items = QueueStore.load(this)
        val item = items.getOrNull(request.confirmedIndex(items)) ?: return false
        return QueueStore.eligible(this, item)
    }

    private fun updatePrimary() {
        val state = ListeningPolicy.primaryButtonState(
            busy = request.pending && !request.expired,
            displayedCount = displayedItems.size,
            totalCount = latestTabCounts.totalValid,
            tab = currentTab,
        )
        primaryAction?.text = state.text
        primaryAction?.isEnabled = state.enabled
        primaryAction?.alpha = if (state.enabled) 1f else 0.5f
    }

    private fun resumeItem() {
        val items = QueueStore.snapshot(this)
        val item = items.getOrNull(request.confirmedIndex(items))
        if (item == null || !QueueStore.eligible(this, item)) {
            if (!request.active) PlaybackGuardService.stop(this)
            return
        }
        val controller = dedaoController()
        if (request.sameBoot && request.retry.isEmpty() && item.title == liveOfficialTitle() &&
            ListeningPolicy.titleIndex(items, item.title) >= 0 && controller != null) {
            val prefs = getSharedPreferences("page_probe", MODE_PRIVATE)
            prefs.edit().putBoolean("companion_queue_active", true)
                .putBoolean("companion_queue_suspended", false).remove("companion_resume_title")
                .putLong("session_seen", SystemClock.elapsedRealtime()).apply()
            if (controller.playbackState?.state != PlaybackState.STATE_PLAYING) applyPlaybackState(true)
            DedaoSessionListener.checkSessions()
        } else selectItem(item, items, 1, true)
    }

    private fun playDirect(item: RedPacketItem?, sequenceDirection: Int, continuousStart: Boolean) {
        if (item == null || item.audioId.isBlank()) return
        request.begin(item, liveOfficialTitle())
        switchingToTitle = item!!.title
        switchStartedAt = SystemClock.elapsedRealtime()
        nowPlayingState!!.setText(if (continuousStart) "正在开始连续播放…" else "正在切换…")
        setTransportEnabled(false)
        val probe: android.content.SharedPreferences =
            getSharedPreferences("page_probe", Context.MODE_PRIVATE)
        val keepContinuous: Boolean =
            (continuousStart ||
                probe.getBoolean("companion_queue_active", false) ||
                probe.getBoolean("companion_queue_suspended", false))
        probe
            .edit()
            .remove("pending_play_title")
            .remove("pending_play_direction")
            .remove("expected_detail_title")
            .remove("expected_detail_started_at")
            .putBoolean("companion_queue_active", keepContinuous)
            .putBoolean("companion_queue_suspended", false)
            .apply()
        if (!OfficialPlayerControl.open(this, item!!.audioId)) {
            probe.edit().remove("direct_open_target_title").apply()
            if (isAccessibilityEnabled) playTitleLegacy(item.title, sequenceDirection)
            else request.suspendForRetry("无法打开本节，请重试")
            return
        }
        val generation: Int = ++directSkipGeneration
        if (keepContinuous && !PlaybackGuardService.start(this)) return
        probe
            .edit()
            .putBoolean("companion_queue_active", keepContinuous)
            .putString("direct_open_status", "已提交：" + item!!.title)
            .putLong("direct_open_at", System.currentTimeMillis())
            .apply()
        handler.postDelayed(Runnable({ this.updateNowPlaying() }), 160L)
        handler.postDelayed(
            { verifyDirectOpen(item, generation, 0) },
            100L,
        )
    }

    private fun verifyDirectOpen(
        item: RedPacketItem,
        generation: Int,
        attempt: Int,
    ) {
        if (generation != directSkipGeneration || request.key != QueuePolicy.stableKey(item)) return
        if (PlaybackOwnership.releaseIfExternal(this, liveOfficialTitle())) return
        if (!request.pending) {
            switchingToTitle = ""
            setTransportEnabled(true)
            returnToCompanionAfterOfficialFallback(generation)
            updateNowPlaying()
            return
        }
        if (request.expired) {
            returnToCompanionAfterOfficialFallback(generation)
            request.suspendForRetry("切换超时，请重试")
            return
        }
        val actual = liveOfficialTitle()
        val state = dedaoController()?.playbackState
        if (item.title == actual) {
            val code = state?.state
            val fresh = request.fresh(state?.lastPositionUpdateTime ?: 0L)
            when {
                code == PlaybackState.STATE_PLAYING && fresh -> {
                    request.playing(state.position)
                    switchingToTitle = ""
                    setTransportEnabled(true)
                    returnToCompanionAfterOfficialFallback(generation)
                    updateNowPlaying()
                    return
                }
                code == PlaybackState.STATE_ERROR && fresh -> {
                    request.suspendForRetry("播放出错，请重试本节")
                    return
                }
                ListeningPolicy.needsPlayWake(code) -> {
                    if (request.allowPlay()) resumeOfficialPlayback()
                }
            }
        } else if (attempt == 12 && resumed) openOfficialContextFor(item, generation)
        if (attempt == 24 && (item.title != actual || state?.state != PlaybackState.STATE_PLAYING)) {
            OfficialPlayerControl.open(this, item.audioId)
        }
        handler.postDelayed({
            verifyDirectOpen(item, generation, attempt + 1)
        }, 250L)
    }

    private fun openOfficialContextFor(item: RedPacketItem?, generation: Int) {
        if (item == null || item.deepLink.isBlank()) return
        val power: PowerManager? = getSystemService<PowerManager>(PowerManager::class.java)
        if (power != null && !power!!.isInteractive()) return
        try {
            val intent: Intent = Intent(Intent.ACTION_VIEW, Uri.parse(item!!.deepLink))
            intent.setPackage("com.luojilab.player")
            intent.addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION)
            directOpenForegroundGeneration = generation
            startActivity(intent)
            overridePendingTransition(0, 0)
            handler.postDelayed(
                {
                    if (generation == directSkipGeneration && request.pending && !request.expired &&
                        request.key == QueuePolicy.stableKey(item) && liveOfficialTitle() != item.title) {
                        if (PlaybackOwnership.releaseIfExternal(this, liveOfficialTitle()))
                            return@postDelayed
                        OfficialPlayerControl.open(this, item!!.audioId)
                    }
                },
                350L,
            )
        } catch (ignored: Exception) {
            directOpenForegroundGeneration = 0
        }
    }

    private fun returnToCompanionAfterOfficialFallback(generation: Int) {
        if (directOpenForegroundGeneration != generation) return
        directOpenForegroundGeneration = 0
        try {
            val intent: Intent = Intent(this, MainActivity::class.java)
            intent.addFlags(
                (Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_NO_ANIMATION)
            )
            startActivity(intent)
            overridePendingTransition(0, 0)
        } catch (ignored: Exception) {}
    }

    private fun playTitleLegacy(title: String, sequenceDirection: Int) {
        val saved = QueueStore.load(this)
        val target = saved.getOrNull(ListeningPolicy.titleIndex(saved, title))
        if (target == null || ListeningPolicy.titleIndex(allItems, title) < 0) {
            request.suspendForRetry("无法唯一定位，请刷新")
            return
        }
        request.begin(target, liveOfficialTitle())
        if (title != actualMediaTitle) {
            switchingToTitle = title
            switchStartedAt = SystemClock.elapsedRealtime()
            nowPlayingState!!.setText("正在切换…")
            setTransportEnabled(false)
        }
        val targetIndex: Int = displayedIndexForTitle(title)
        val probe: android.content.SharedPreferences =
            getSharedPreferences("page_probe", Context.MODE_PRIVATE)
        val officialFingerprint: String = probe.getString("official_queue_fingerprint", "") ?: ""
        if (
            (targetIndex >= 0 &&
                displayedFingerprint() == officialFingerprint &&
                !probe.getBoolean("direct_skip_unreliable", false) &&
                OfficialPlayerControl.skip(this, targetIndex))
        ) {
            val generation: Int = ++directSkipGeneration
            probe
                .edit()
                .putBoolean("companion_queue_active", true)
                .putString("direct_skip_status", "已提交：" + targetIndex + " · " + title)
                .putLong("direct_skip_at", System.currentTimeMillis())
                .apply()
            handler.postDelayed(Runnable({ this.updateNowPlaying() }), 180L)
            handler.postDelayed(Runnable({ this.updateNowPlaying() }), 650L)
            handler.postDelayed(
                { verifyDirectSkip(title, sequenceDirection, generation, 0) },
                2_000L,
            )
            return
        }
        ++directSkipGeneration
        DedaoAccessibilityService.returnToListAndPlay(this, title, sequenceDirection)
    }

    private fun verifyDirectSkip(
        title: String,
        sequenceDirection: Int,
        generation: Int,
        attempt: Int,
    ) {
        if (generation != directSkipGeneration) return
        val officialTitle: String = currentOfficialTitle()
        if (title == officialTitle) {
            switchingToTitle = ""
            setTransportEnabled(true)
            getSharedPreferences("page_probe", Context.MODE_PRIVATE)
                .edit()
                .putString("direct_skip_status", "已确认：" + title)
                .putLong("direct_skip_confirmed_at", System.currentTimeMillis())
                .putBoolean("direct_skip_unreliable", false)
                .apply()
            updateNowPlaying()
            return
        }
        if (attempt < 2) {
            handler.postDelayed(
                { verifyDirectSkip(title, sequenceDirection, generation, attempt + 1) },
                1_000L,
            )
            return
        }
        getSharedPreferences("page_probe", Context.MODE_PRIVATE)
            .edit()
            .putBoolean("direct_skip_unreliable", true)
            .putString("direct_skip_status", "后台接口未确认，正在安全切换：" + title)
            .apply()
        DedaoAccessibilityService.returnToListAndPlay(this, title, sequenceDirection)
    }

    private fun startContinuousPlayback(resume: Boolean = false) {
        if (request.pending && !request.expired) return
        if (!resume && latestTabCounts.totalValid <= 0) {
            requestPageScan()
            return
        }
        if (!resume && currentTab == SortAndFilterPolicy.ListTab.DISMISSED) return
        val startOrder = displayedItems.toList()
        if (!resume && startOrder.isEmpty()) {
            if (allItems.isEmpty()) requestPageScan()
            return
        }
        if (!isNotificationListenerEnabled) {
            Toast.makeText(this, "请开启“知识红包伴侣连续播放”，用于播完切下一条", Toast.LENGTH_LONG).show()
            startActivity(Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS"))
            return
        }
        if (!PlaybackGuardService.start(this)) {
            Toast.makeText(this, "后台守护启动失败，请检查后台权限", Toast.LENGTH_LONG).show()
            return
        }
        if (!DedaoSessionListener.ensureConnected(this)) {
            resumeAfterBinding = resume
            pendingContinuousStart = true
            nowPlayingState!!.setText("正在启动连续播放监控…")
            val generation: Int = ++monitorWaitGeneration
            handler.postDelayed({ waitForPlaybackMonitor(generation, 0) }, 500L)
            return
        }
        pendingContinuousStart = false
        if (resume) {
            resumeItem()
            return
        }
        val probe: android.content.SharedPreferences =
            getSharedPreferences("page_probe", Context.MODE_PRIVATE)
        probe.edit().remove("official_queue_failed_fingerprint").apply()
        val first = startOrder.first()
        if (!QueueStore.eligible(this, first)) {
            refreshCachedResults()
            PlaybackGuardService.stop(this)
            return
        }
        if (first.audioId.isNotBlank()) {
            selectItem(first, startOrder, 1, true)
            return
        }
        if (!isAccessibilityEnabled) {
            Toast.makeText(this, "旧缓存需要刷新；若仍失败请开启兼容模式", Toast.LENGTH_LONG).show()
            requestPageScan()
            return
        }
        if (startOrder.any { ListeningPolicy.titleIndex(allItems, it.title) < 0 }) {
            Toast.makeText(this, "旧缓存含同名内容，请先刷新", Toast.LENGTH_SHORT).show()
            PlaybackGuardService.stop(this)
            return
        }
        QueueStore.save(this, startOrder, 0)
        request.begin(first, liveOfficialTitle())
        if (
            (displayedFingerprint() == probe.getString("official_queue_fingerprint", "") &&
                !probe.getBoolean("direct_skip_unreliable", false) &&
                !liveOfficialTitle().isBlank())
        ) {
            if (OfficialPlayerControl.skip(this, 0)) {
                val generation: Int = ++directSkipGeneration
                switchingToTitle = first.title
                switchStartedAt = SystemClock.elapsedRealtime()
                probe
                    .edit()
                    .putBoolean("companion_queue_active", false)
                    .putString("direct_skip_status", "连续播放已提交：" + first.title)
                    .apply()
                handler.postDelayed(Runnable({ this.updateNowPlaying() }), 250L)
                handler.postDelayed(Runnable({ this.updateNowPlaying() }), 900L)
                handler.postDelayed({ verifyContinuousStart(first.title, generation, 0) }, 1_200L)
                return
            }
        }
        ++directSkipGeneration
        if (
            !DedaoAccessibilityService.syncOfficialQueue(
                this,
                ArrayList(queue()),
                true,
            )
        ) {
            Toast.makeText(this, "播放顺序同步服务暂未就绪", Toast.LENGTH_SHORT).show()
        }
    }

    private fun waitForPlaybackMonitor(generation: Int, attempt: Int) {
        if (generation != monitorWaitGeneration || !pendingContinuousStart) return
        if (DedaoSessionListener.isConnected) {
            pendingContinuousStart = false
            startContinuousPlayback(resumeAfterBinding)
            return
        }
        if (attempt == 5) DedaoSessionListener.repairBinding(this)
        else DedaoSessionListener.ensureConnected(this)
        if (attempt < 24) {
            handler.postDelayed({ waitForPlaybackMonitor(generation, attempt + 1) }, 500L)
            return
        }
        pendingContinuousStart = false
        nowPlayingState!!.setText("连续播放监控未连接")
        PlaybackGuardService.stop(this)
        Toast.makeText(this, "授权仍然有效，系统监控正在恢复，请稍后再点一次连续播放", Toast.LENGTH_LONG).show()
        renderPermissions()
    }

    private fun verifyContinuousStart(title: String, generation: Int, attempt: Int) {
        if (generation != directSkipGeneration) return
        val liveTitle: String = liveOfficialTitle()
        if (title == liveTitle) {
            OfficialPlayerControl.send(this, OfficialPlayerControl.PLAY)
            switchingToTitle = ""
            getSharedPreferences("page_probe", Context.MODE_PRIVATE)
                .edit()
                .putBoolean("companion_queue_active", true)
                .putBoolean("direct_skip_unreliable", false)
                .putString("direct_skip_status", "连续播放已确认：" + title)
                .apply()
            updateNowPlaying()
            return
        }
        if (attempt < 2) {
            handler.postDelayed({ verifyContinuousStart(title, generation, attempt + 1) }, 900L)
            return
        }
        val probe: android.content.SharedPreferences =
            getSharedPreferences("page_probe", Context.MODE_PRIVATE)
        probe
            .edit()
            .putBoolean("companion_queue_active", false)
            .putBoolean("direct_skip_unreliable", true)
            .remove("official_queue_fingerprint")
            .putString("direct_skip_status", "得到播放器队列已失效，正在重新同步")
            .apply()
        if (
            !DedaoAccessibilityService.syncOfficialQueue(
                this,
                ArrayList(queue()),
                true,
            )
        ) {
            Toast.makeText(this, "得到播放器队列已失效，请重试", Toast.LENGTH_SHORT).show()
        }
    }

    private fun dedaoController(): MediaController? {
        try {
            val manager: MediaSessionManager =
                getSystemService<MediaSessionManager>(MediaSessionManager::class.java)
            val listener: ComponentName = ComponentName(this, DedaoSessionListener::class.java)
            for (controller: MediaController in manager.getActiveSessions(listener)) {
                if ("com.luojilab.player" == controller.getPackageName()) return controller
            }
        } catch (ignored: Exception) {}

        return null
    }

    private fun updateNowPlaying() {
        if (request.pending && request.expired) request.suspendForRetry("切换超时，请重试")
        if (renderedDay != LocalDate.now()) applyFilters()
        updatePrimary()
        val controller: MediaController? = dedaoController()
        val current = QueueStore.current(this)
        if (controller == null || current == null || controller!!.getMetadata() == null) {
            actualMediaTitle = ""
            nowPlayingTitle!!.setText(if (current == null) "选择一条有效内容开始播放" else current!!.title)
            nowPlayingCourse!!.setText(if (current == null) "知识红包队列" else current!!.course)
            nowPlayingState!!.setText("等待播放")
            nowPlayingProgress!!.setText("00:00 / 00:00")
            playbackBar!!.setProgress(0)
            updatePlayPauseVisual(false)
            setTransportEnabled(false)
            updateSkipDismissState()
            return
        }
        val metadata: MediaMetadata = controller!!.getMetadata() ?: return
        var title: String? = metadata.getString(MediaMetadata.METADATA_KEY_TITLE)
        if (title == null) title = ""
        val state: PlaybackState? = controller!!.getPlaybackState()
        var position: Long = if (state == null) 0L else Math.max(0L, state!!.getPosition())
        if (state != null && state!!.getState() == PlaybackState.STATE_PLAYING) {
            val elapsed: Long =
                Math.max(0L, SystemClock.elapsedRealtime() - state!!.getLastPositionUpdateTime())
            position += (elapsed * state!!.getPlaybackSpeed()).toLong()
        }
        val duration: Long = Math.max(0L, metadata.getLong(MediaMetadata.METADATA_KEY_DURATION))
        val sessionPlaying: Boolean =
            state != null && state!!.getState() == PlaybackState.STATE_PLAYING
        if (sessionPlaying) evictedPreviewTitle = ""
        if (!sessionPlaying && evictedPreviewTitle.isNotEmpty() && title == evictedPreviewTitle) {
            actualMediaTitle = ""
            nowPlayingTitle!!.setText(current.title)
            nowPlayingCourse!!.setText(current.course)
            nowPlayingState!!.setText("等待播放")
            nowPlayingProgress!!.setText("00:00 / 00:00")
            playbackBar!!.setProgress(0)
            updatePlayPauseVisual(false)
            setTransportEnabled(false)
            updateSkipDismissState()
            return
        }

        val probe: android.content.SharedPreferences =
            getSharedPreferences("page_probe", Context.MODE_PRIVATE)
        var pending: String? = probe.getString("pending_play_title", "")
        val pendingStarted: Long = probe.getLong("play_timing_started_elapsed", 0L)
        if (
            (pending != null &&
                !pending!!.isBlank() &&
                ((pendingStarted <= 0L ||
                    SystemClock.elapsedRealtime() - pendingStarted > 60_000L)))
        ) {
            probe
                .edit()
                .remove("pending_play_title")
                .remove("pending_play_direction")
                .remove("expected_detail_title")
                .remove("expected_detail_started_at")
                .apply()
            pending = ""
        }
        if (pending == null || pending!!.isBlank()) {
            pending = probe.getString("expected_detail_title", "")
            val expectedStarted: Long = probe.getLong("expected_detail_started_at", 0L)
            if (
                (pending != null &&
                    !pending!!.isBlank() &&
                    ((expectedStarted <= 0L ||
                        System.currentTimeMillis() - expectedStarted > 60_000L)))
            ) {
                probe
                    .edit()
                    .remove("expected_detail_title")
                    .remove("expected_detail_started_at")
                    .apply()
                pending = ""
            }
        }
        if (pending != null && !pending!!.isBlank() && pending != title) {
            val playingItem: RedPacketItem? = findActiveItem(title)
            val previousActual: String = actualMediaTitle
            actualMediaTitle = title
            if ((actualMediaTitle != previousActual || lastRenderedKey != request.key) && list != null) renderItems()
            nowPlayingTitle!!.setText(title)
            val artist: String? = metadata.getString(MediaMetadata.METADATA_KEY_ARTIST)
            nowPlayingCourse!!.setText(
                if (playingItem != null) playingItem!!.course
                else (if (artist == null || artist!!.isBlank()) "得到正在播放的内容" else artist)
            )
            nowPlayingState!!.setText("正在切换…")
            nowPlayingProgress!!.setText(
                formatPlaybackTime(position) + " / " + formatPlaybackTime(duration)
            )
            playbackBar!!.setProgress(
                if (duration <= 0L) 0 else Math.min(1000L, position * 1000L / duration).toInt()
            )
            updatePlayPauseVisual(sessionPlaying)
            setTransportEnabled(false)
            return
        }

        val actualItem = current?.takeIf { it.title == title && QueuePolicy.stableKey(it) == request.key }
            ?: QueueStore.findTitle(this, title)
        val previousActual: String = actualMediaTitle
        actualMediaTitle = title
        if ((actualMediaTitle != previousActual || lastRenderedKey != request.key) && list != null) renderItems()

        nowPlayingTitle!!.setText(title)
        val artist: String? = metadata.getString(MediaMetadata.METADATA_KEY_ARTIST)
        nowPlayingCourse!!.setText(
            if (actualItem != null) actualItem!!.course
            else (if (artist == null || artist!!.isBlank()) "得到正在播放的内容" else artist)
        )
        nowPlayingProgress!!.setText(
            formatPlaybackTime(position) + " / " + formatPlaybackTime(duration)
        )
        val playing: Boolean =
            if (SystemClock.elapsedRealtime() - lastToggleAt < 800L) optimisticPlaying
            else sessionPlaying
        updatePlayPauseVisual(playing)
        nowPlayingState!!.setText(
            if (actualItem == null) (if (playing) "得到正在播放其他内容" else "得到其他内容已暂停")
            else (if (playing) "正在播放" else "已暂停")
        )
        playbackBar!!.setProgress(
            if (duration <= 0L) 0 else Math.min(1000L, position * 1000L / duration).toInt()
        )
        if (!switchingToTitle.isBlank() && switchingToTitle == title) {
            switchingToTitle = ""
            switchStartedAt = 0L
        } else if (
            (!switchingToTitle.isBlank() &&
                SystemClock.elapsedRealtime() - switchStartedAt > 35_000L)
        ) {
            switchingToTitle = ""
            switchStartedAt = 0L
        }
        setTransportEnabled(switchingToTitle.isBlank())
    }

    private fun findActiveItem(title: String?): RedPacketItem? {
        if (title == null || title!!.isBlank()) return null
        return allItems.getOrNull(ListeningPolicy.titleIndex(allItems, title))
    }

    private fun updatePlayPauseVisual(playing: Boolean) {
        optimisticPlaying = playing
        playPauseAction!!.setContentDescription(if (playing) "暂停" else "播放")
        playPauseAction!!.setImageDrawable(
            MediaIcon(
                if (playing) MediaIcon.Kind.PAUSE else MediaIcon.Kind.PLAY,
                Color.WHITE,
                dp(28),
            )
        )
    }

    private fun setTransportEnabled(enabled: Boolean) {
        // Pause must remain available while a previous/next request is being confirmed.
        playPauseAction!!.setEnabled(dedaoController() != null || QueueStore.current(this) != null)
        if (previousAction != null) previousAction!!.setEnabled(enabled)
        if (nextAction != null) nextAction!!.setEnabled(enabled)
        if (previousAction != null) previousAction!!.setAlpha(if (enabled) 1f else 0.35f)
        if (nextAction != null) nextAction!!.setAlpha(if (enabled) 1f else 0.35f)
        updateSkipDismissState()
    }

    private fun currentPlayerItem(): RedPacketItem? {
        if ((request.pending && !request.expired) || switchingToTitle.isNotBlank()) return null
        val controller = dedaoController()
        val current = QueueStore.current(this)
        if (controller == null || current == null || controller.metadata == null) {
            return current
        }
        val title = controller.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty()
        val state = controller.playbackState
        val sessionPlaying = state != null && state.state == PlaybackState.STATE_PLAYING
        if (!sessionPlaying && evictedPreviewTitle.isNotEmpty() && title == evictedPreviewTitle) {
            return current
        }
        return current.takeIf { it.title == title && QueuePolicy.stableKey(it) == request.key }
            ?: QueueStore.findTitle(this, title)
            ?: findActiveItem(title)
    }

    private fun updateSkipDismissState() {
        val enabled = currentPlayerItem() != null
        skipDismissAction?.isEnabled = enabled
        skipDismissAction?.alpha = if (enabled) 1f else 0.32f
    }

    private fun formatPlaybackTime(millis: Long): String {
        val seconds: Long = Math.max(0L, millis / 1_000L)
        return String.format(Locale.CHINA, "%02d:%02d", seconds / 60L, seconds % 60L)
    }

    private fun togglePlayback() {
        if (request.pending) {
            ++toggleGeneration
            cancelPendingPlaybackSwitch()
            suspendContinuousQueue()
            applyPlaybackState(false)
            return
        }
        val controller: MediaController? = dedaoController()
        val current = QueueStore.current(this)
        if (controller == null) {
            if (current != null && QueueStore.eligible(this, current)) {
                selectItem(current, queue(), 1, true)
            }
            return
        }
        val state: PlaybackState? = controller!!.getPlaybackState()
        val sessionPlaying: Boolean =
            state != null && state!!.getState() == PlaybackState.STATE_PLAYING
        if (!sessionPlaying && evictedPreviewTitle.isNotEmpty() &&
            liveOfficialTitle() == evictedPreviewTitle &&
            current != null && QueueStore.eligible(this, current)) {
            evictedPreviewTitle = ""
            selectItem(current, queue(), 1, true)
            return
        }
        val now: Long = SystemClock.elapsedRealtime()
        val baseline: Boolean = if (now - lastToggleAt < 800L) optimisticPlaying else sessionPlaying
        val desiredPlaying: Boolean = !baseline
        if (desiredPlaying && (request.retry.isNotEmpty() || !request.sameBoot && resumeAvailable())) {
            startContinuousPlayback(true)
            return
        }
        lastToggleAt = now
        optimisticPlaying = desiredPlaying
        val generation: Int = ++toggleGeneration
        if (!desiredPlaying) {
            cancelPendingPlaybackSwitch()
            suspendContinuousQueue()
        } else {
            resumeContinuousQueueIfSuspended()
        }
        updatePlayPauseVisual(desiredPlaying)
        nowPlayingState!!.setText(if (desiredPlaying) "正在开始播放…" else "正在暂停…")
        applyPlaybackState(desiredPlaying)
        handler.postDelayed({ verifyPlaybackState(desiredPlaying, generation, 0) }, 250L)
    }

    private fun applyPlaybackState(playing: Boolean) {
        val controller: MediaController? = dedaoController()
        if (controller != null) {
            if (playing) controller!!.getTransportControls().play()
            else controller!!.getTransportControls().pause()
        }
        OfficialPlayerControl.send(
            this,
            if (playing) OfficialPlayerControl.PLAY else OfficialPlayerControl.PAUSE,
        )
    }

    private fun verifyPlaybackState(desiredPlaying: Boolean, generation: Int, attempt: Int) {
        if (generation != toggleGeneration) return
        val controller: MediaController? = dedaoController()
        val state: PlaybackState? =
            if (controller == null) null else controller!!.getPlaybackState()
        val actualPlaying: Boolean =
            (state != null && state!!.getState() == PlaybackState.STATE_PLAYING)
        if (actualPlaying == desiredPlaying) {
            updateNowPlaying()
            return
        }
        if (attempt < 3) {
            if (!desiredPlaying) applyPlaybackState(false)
            handler.postDelayed(
                { verifyPlaybackState(desiredPlaying, generation, attempt + 1) },
                if (attempt == 0) 450L else 800L,
            )
            return
        }
        updateNowPlaying()
        Toast.makeText(this, if (desiredPlaying) "得到暂未开始播放" else "得到暂未暂停", Toast.LENGTH_SHORT)
            .show()
    }

    private fun cancelPendingPlaybackSwitch() {
        ++directSkipGeneration
        getSharedPreferences("page_probe", Context.MODE_PRIVATE)
            .edit()
            .remove("direct_open_target_title")
            .apply()
        directOpenForegroundGeneration = 0
        switchingToTitle = ""
        switchStartedAt = 0L
        DedaoAccessibilityService.cancelPendingPlayback(this)
        setTransportEnabled(true)
    }

    private fun suspendContinuousQueue() {
        val probe: android.content.SharedPreferences =
            getSharedPreferences("page_probe", Context.MODE_PRIVATE)
        val wasActive: Boolean = probe.getBoolean("companion_queue_active", false)
        probe
            .edit()
            .remove("companion_resume_title").remove("evidence_seq")
            .putBoolean("companion_queue_active", false)
            .putBoolean(
                "companion_queue_suspended",
                (wasActive || probe.getBoolean("companion_queue_suspended", false)),
            )
            .putString("playback_monitor_status", if (wasActive) "连续播放已暂停" else "播放已暂停")
            .apply()
        PlaybackGuardService.stop(this)
    }

    private fun resumeContinuousQueueIfSuspended() {
        val probe: android.content.SharedPreferences =
            getSharedPreferences("page_probe", Context.MODE_PRIVATE)
        if (!probe.getBoolean("companion_queue_suspended", false)) return
        probe
            .edit()
            .remove("companion_resume_title")
            .putBoolean("companion_queue_suspended", false)
            .putBoolean("companion_queue_active", true)
            .putLong("session_seen", SystemClock.elapsedRealtime())
            .putLong("playback_monitor_last_playing_at", System.currentTimeMillis())
            .putString("playback_monitor_status", "连续播放已恢复")
            .apply()
        PlaybackGuardService.start(this)
    }

    private fun resumeOfficialPlayback() {
        val controller: MediaController? = dedaoController()
        if (controller == null) return
        val state: PlaybackState? = controller!!.getPlaybackState()
        if (state != null && state!!.getState() == PlaybackState.STATE_PLAYING) return
        controller!!.getTransportControls().play()
        OfficialPlayerControl.send(this, OfficialPlayerControl.PLAY)
    }

    private fun playNext() {
        playAdjacent(true)
    }

    private fun playPrevious() {
        playAdjacent(false)
    }

    private fun playAdjacent(forward: Boolean) {
        val items = queue()
        val index = if (request.pinned) ListeningPolicy.index(items, request.key)
            else ListeningPolicy.titleIndex(items, currentOfficialTitle())
        val next = index + if (forward) 1 else -1
        if (index < 0 || next !in items.indices) {
            Toast.makeText(this, "请在播放队列中选择", Toast.LENGTH_SHORT).show()
            return
        }
        selectItem(items[next], items, if (forward) 1 else -1)
    }

    private fun currentOfficialTitle(): String {
        val liveTitle: String = liveOfficialTitle()
        return if (liveTitle.isBlank()) actualMediaTitle else liveTitle
    }

    private fun liveOfficialTitle(): String {
        return dedaoController()?.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty()
    }

    private fun displayedIndexForTitle(title: String?) = ListeningPolicy.titleIndex(queue(), title)

    private fun refreshCachedResults(syncLoad: Boolean = false) {
        val probe: android.content.SharedPreferences =
            getSharedPreferences("page_probe", Context.MODE_PRIVATE)
        val scanning: Boolean = probe.getBoolean("scan_requested", false)
        val outcome = probe.getString("scan_source", "")
        val failed = outcome == "bridge_failed" || outcome == "bridge_partial"
        if (!probe.contains("scan_success_at") && outcome == "authenticated_bridge") {
            // Migrate only a known successful pre-upgrade snapshot, never a failed attempt.
            probe.edit().putLong("scan_success_at", probe.getLong("scan_finished_at", 0L))
                .putBoolean("rights_verified", true).apply()
        }
        val stamp = probe.getLong("scan_success_at", 0L)
        confirmedDate = if (stamp > 0) Instant.ofEpochMilli(stamp).atZone(ZoneId.systemDefault()).toLocalDate() else null
        partialKeys = probe.getStringSet("scan_stale_dates", emptySet()).orEmpty()
        syncNotice = when {
            scanning -> ""
            outcome == "bridge_failed" -> "刷新未完成"
            outcome == "bridge_partial" -> "部分待确认"
            else -> ""
        }
        val finishedAt = probe.getLong("scan_finished_at", 0L)
        if (!scanning && failed && finishedAt > 0L && finishedAt != lastNotifiedScanAt) {
            lastNotifiedScanAt = finishedAt
            if (resumed) {
                Toast.makeText(
                    this,
                    if (outcome == "bridge_failed") "刷新未完成，当前显示上次记录" else "部分红包信息待确认，可稍后重新刷新",
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
        refreshAction!!.setEnabled(!scanning)
        val rawJson = probe.getString("scan_items", "[]").orEmpty()
        val loadGen = ++scanLoadGeneration
        val cached = if (syncLoad) QueueStore.readScannedItems(rawJson) else QueueStore.peekScannedItems(rawJson)
        if (cached != null) {
            applyLoadedScannedItems(cached, scanning, failed, outcome)
        } else {
            QueueStore.loadScannedItemsAsync(rawJson) { parsed ->
                runOnUiThread {
                    if (loadGen == scanLoadGeneration && !isFinishing && !isDestroyed) {
                        applyLoadedScannedItems(parsed, scanning, failed, outcome)
                    }
                }
            }
        }
        renderPermissions()
    }

    private fun applyLoadedScannedItems(
        loaded: List<RedPacketItem>,
        scanning: Boolean,
        failed: Boolean,
        outcome: String?,
    ) {
        allItems.clear()
        allItems.addAll(loaded)
        if (allItems.isNotEmpty()) {
            applyFilters()
        } else {
            displayedItems.clear()
            playOrder = emptyList()
            latestTabCounts = SortAndFilterPolicy.TabCounts(0, 0, 0, 0)
            latestCourseSnapshot = SortAndFilterPolicy.CourseFilterSnapshot(0, 0, emptyList())
            updateFilterControls()
            updatePrimary()
            renderEmpty(when {
                scanning -> "正在同步，请稍候…"
                failed -> "同步未完成，请点击刷新重试"
                outcome == "bridge_empty" -> "暂无有效红包"
                else -> "点击刷新，由得到确认当前有效红包"
            })
        }
        syncPreviewQueueAfterRefresh(scanning, outcome)
    }

    private fun syncPreviewQueueAfterRefresh(scanning: Boolean, outcome: String?) {
        if (scanning || outcome == "bridge_failed") return
        val controller = dedaoController()
        val state = controller?.playbackState?.state
        val isPlaying = state == PlaybackState.STATE_PLAYING ||
            state == PlaybackState.STATE_BUFFERING ||
            state == PlaybackState.STATE_CONNECTING
        val isSwitching = (request.pending && !request.expired) || switchingToTitle.isNotBlank()
        val current = QueueStore.current(this)
        val previewCandidates =
            if (currentTab == SortAndFilterPolicy.ListTab.DISMISSED) {
                val pendingPool =
                    SortAndFilterPolicy.filterByTab(
                        source = allItems,
                        tab = SortAndFilterPolicy.ListTab.PENDING,
                        ignoredKeys = ignoredItemKeys(),
                        removedKeys = removedQueueKeys(),
                        remainingDays = ::remaining,
                    )
                SortAndFilterPolicy.sort(
                    items = pendingPool,
                    sortOrder = currentSortOrder,
                    customOrderKeys = loadCustomQueueOrder(),
                    pinnedCourses = pinnedCourses.toSet(),
                    remainingDays = ::remaining,
                )
            } else {
                displayedItems.toList()
            }
        val action = ListeningPolicy.decidePreviewQueueAfterRefresh(
            isPlaying = isPlaying,
            isSwitching = isSwitching,
            currentItem = current,
            validItems = allItems,
            displayedItems = previewCandidates,
            remainingDays = ::remaining,
        )
        if (action == ListeningPolicy.PreviewQueueAction.KEEP) return
        if (current != null) evictedPreviewTitle = current.title
        val updatedQueue =
            if (action == ListeningPolicy.PreviewQueueAction.REPLACE_WITH_DISPLAYED) {
                previewCandidates
            } else {
                emptyList()
            }
        QueueStore.save(this, updatedQueue, 0)
        getSharedPreferences("page_probe", Context.MODE_PRIVATE).edit()
            .putBoolean("companion_queue_active", false)
            .putBoolean("companion_queue_suspended", false)
            .remove("request_key")
            .remove("confirmed_key")
            .remove("request_retry")
            .remove("companion_owned_title")
            .remove("companion_resume_title")
            .remove("evidence_seq")
            .apply()
        updateNowPlaying()
    }

    private fun retryColdStartBridgeIfNeeded(probe: android.content.SharedPreferences) {
        val attemptId = probe.getString("scan_attempt_id", null)
        val shouldRetry = ListeningPolicy.shouldRetryColdStartBridge(
            scanRequested = probe.getBoolean("scan_requested", false),
            scanSource = probe.getString("scan_source", ""),
            attemptId = attemptId,
            retriedAttemptId = probe.getString("scan_cold_retry_attempt", null),
            bridgeStage = probe.getString("bridge_stage", ""),
            scanStartedAt = probe.getLong("scan_started_at", 0L),
            stageAt = probe.getLong("bridge_stage_at", 0L),
            now = System.currentTimeMillis(),
        )
        if (!shouldRetry || attemptId.isNullOrBlank()) return
        probe.edit()
            .putString("scan_cold_retry_attempt", attemptId)
            .putString("scan_status", "得到冷启动中，正在自动重试确认…")
            .apply()
        DiagnosticReport.mark(this, "cold_start_retry", "attempt=$attemptId")
        try {
            val bridgeUrl: String = DedaoBridgeServer.start(this)
            val route: String =
                ("igetapp://activity/detail?url=" + URLEncoder.encode(bridgeUrl, "UTF-8"))
            val intent: Intent = Intent(Intent.ACTION_VIEW, Uri.parse(route))
            intent.setPackage("com.luojilab.player")
            intent.addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION)
            startActivity(intent)
            overridePendingTransition(0, 0)
        } catch (error: Exception) {
            DiagnosticReport.mark(this, "cold_start_retry_failed", error.javaClass.getSimpleName())
        }
    }

    private fun loadAndMigrateSortOrder(): Int {
        val prefs = getSharedPreferences("ui_preferences", Context.MODE_PRIVATE)
        val alreadyMigrated = prefs.getBoolean("sort_order_v2_migrated", false)
        val saved = if (prefs.contains("sort_order")) prefs.getInt("sort_order", 0) else null
        val migrated = SortAndFilterPolicy.migrateSortOrder(saved, alreadyMigrated)
        if (!alreadyMigrated || saved != migrated || prefs.contains("play_sort")) {
            prefs.edit()
                .putInt("sort_order", migrated)
                .putBoolean("sort_order_v2_migrated", true)
                .remove("play_sort")
                .apply()
        }
        return migrated
    }

    private fun applyFilters() {
        if (list == null) return
        renderedDay = LocalDate.now()
        val ignored = ignoredItemKeys()
        val removed = removedQueueKeys()
        latestTabCounts = SortAndFilterPolicy.countTabs(
            source = allItems,
            ignoredKeys = ignored,
            removedKeys = removed,
            remainingDays = ::remaining,
        )
        val tabPool = SortAndFilterPolicy.filterByTab(
            source = allItems,
            tab = currentTab,
            ignoredKeys = ignored,
            removedKeys = removed,
            remainingDays = ::remaining,
        )
        latestCourseSnapshot = SortAndFilterPolicy.summarizeCourses(tabPool, pinnedCourses, ::remaining)
        if (allItems.isNotEmpty()) {
            val resolved = SortAndFilterPolicy.resolveCourseFilter(selectedCourse, latestCourseSnapshot)
            if (resolved != selectedCourse) {
                selectedCourse = resolved
                if (currentTab == SortAndFilterPolicy.ListTab.PENDING) {
                    getSharedPreferences("ui_preferences", Context.MODE_PRIVATE)
                        .edit()
                        .putString("course_filter", selectedCourse)
                        .apply()
                }
            }
        }
        val ordered =
            SortAndFilterPolicy.filterAndSort(
                eligiblePool = tabPool,
                selectedCourse = selectedCourse,
                sortOrder = currentSortOrder,
                customOrderKeys = loadCustomQueueOrder(),
                pinnedCourses = pinnedCourses.toSet(),
                remainingDays = ::remaining,
            )
        playOrder = ordered
        displayedItems.clear()
        displayedItems.addAll(ordered)
        updateFilterControls()
        renderItems()
    }

    private fun updateFilterControls() {
        val option = SortAndFilterPolicy.sortOption(currentSortOrder)
        sortCapsuleText?.text = option.title
        sortCapsule?.contentDescription = "排序方式：${option.title}"

        val displayCourse =
            if (allItems.isEmpty()) SortAndFilterPolicy.ALL_COURSES else selectedCourse
        val isCourseFiltered = displayCourse != SortAndFilterPolicy.ALL_COURSES
        val courseCount = SortAndFilterPolicy.selectedCourseCount(displayCourse, latestCourseSnapshot)

        courseCapsuleText?.apply {
            text = displayCourse
            setTextColor(if (isCourseFiltered) ORANGE else INK)
            typeface = if (isCourseFiltered) Typeface.DEFAULT_BOLD else MEDIUM_TYPEFACE
        }
        courseCapsuleCount?.apply {
            text = "$courseCount 讲"
            setTextColor(if (isCourseFiltered) ORANGE else MUTED)
            background = roundRect(if (isCourseFiltered) BADGE_ORANGE_BG else BADGE_GRAY_BG, 8)
        }
        courseCapsuleArrow?.setTextColor(if (isCourseFiltered) ORANGE else MUTED)
        courseCapsule?.apply {
            background = capsuleRipple(
                if (isCourseFiltered) ACTIVE_ORANGE_BG else Color.WHITE,
                if (isCourseFiltered) ACTIVE_ORANGE_BORDER else LINE,
                11,
            )
            contentDescription = "按课程筛选：$displayCourse，共 $courseCount 讲"
        }

        tabViews.forEach { (tab, view) ->
            styleListTab(view, tab, latestTabCounts.countFor(tab), tab == currentTab)
        }
        syncNoticeBanner?.apply {
            if (syncNotice.isNotBlank()) {
                text = syncNotice
                visibility = View.VISIBLE
            } else {
                visibility = View.GONE
            }
        }
    }

    private fun styleListTab(
        tabView: TextView,
        tab: SortAndFilterPolicy.ListTab,
        count: Int,
        selected: Boolean,
    ) {
        tabView.text = "${tab.label} $count"
        when {
            selected -> {
                tabView.setTextColor(Color.WHITE)
                tabView.typeface = Typeface.DEFAULT_BOLD
                tabView.background = capsuleRipple(ORANGE, ORANGE, 10)
            }
            tab == SortAndFilterPolicy.ListTab.URGENT && count > 0 -> {
                tabView.setTextColor(ORANGE)
                tabView.typeface = MEDIUM_TYPEFACE
                tabView.background = capsuleRipple(TAB_URGENT_BG, TAB_URGENT_BORDER, 10)
            }
            else -> {
                tabView.setTextColor(if (count > 0) SUMMARY_INK else TAB_ZERO_INK)
                tabView.typeface = if (count > 0) MEDIUM_TYPEFACE else Typeface.DEFAULT
                tabView.background = capsuleRipple(Color.WHITE, TAB_NEUTRAL_BORDER, 10)
            }
        }
        tabView.contentDescription =
            "${tab.label}，${count} 讲，${if (selected) "已选中" else "点击查看"}"
    }

    private fun showSortPickerDialog() {
        val dialog = Dialog(this, R.style.BottomSheetDialogTheme)
        val sheet = buildBottomPickerSheet(dialog, "排序方式")
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFFFFFFFF.toInt())
            setPadding(dp(14), dp(12), dp(14), dp(20))
        }
        SortAndFilterPolicy.SORT_OPTIONS.forEachIndexed { index, option ->
            val selected = option.id == currentSortOrder
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(12), dp(14), dp(12))
                background = capsuleRipple(
                    if (selected) SHEET_SELECTED_BG else SHEET_OPTION_BG,
                    if (selected) ACTIVE_ORANGE_BORDER else LINE,
                    12,
                )
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    currentSortOrder = option.id
                    getSharedPreferences("ui_preferences", Context.MODE_PRIVATE)
                        .edit()
                        .putInt("sort_order", currentSortOrder)
                        .putBoolean("sort_order_v2_migrated", true)
                        .apply()
                    applyFilters()
                    dialog.dismiss()
                }
            }
            val copy = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
            }
            copy.addView(
                text(option.title, 15, if (selected) ORANGE else INK, Typeface.BOLD),
                matchWrap(),
            )
            val subtitle = text(
                option.subtitle,
                12,
                if (selected) ACTIVE_SUBTITLE else MUTED,
                Typeface.NORMAL,
            ).apply {
                setPadding(0, dp(3), 0, 0)
            }
            copy.addView(subtitle, matchWrap())
            row.addView(copy, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            if (selected) {
                val check = text("✓", 17, ORANGE, Typeface.BOLD).apply {
                    setPadding(dp(10), 0, 0, 0)
                }
                row.addView(
                    check,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ),
                )
            }
            val rowParams = matchWrap().apply {
                if (index < SortAndFilterPolicy.SORT_OPTIONS.lastIndex) bottomMargin = dp(8)
            }
            content.addView(row, rowParams)
        }
        sheet.addView(content, matchWrap())
        showBottomSheetDialog(dialog, sheet)
    }

    private fun showCoursePickerDialog() {
        renderedDay = LocalDate.now()
        fun computeSnapshot(): SortAndFilterPolicy.CourseFilterSnapshot {
            val pool =
                SortAndFilterPolicy.filterByTab(
                    source = allItems,
                    tab = currentTab,
                    ignoredKeys = ignoredItemKeys(),
                    removedKeys = removedQueueKeys(),
                    remainingDays = ::remaining,
                )
            return SortAndFilterPolicy.summarizeCourses(pool, pinnedCourses, ::remaining)
        }

        val initialSnapshot = computeSnapshot()
        latestCourseSnapshot = initialSnapshot

        val dialog = Dialog(this, R.style.BottomSheetDialogTheme)
        val selectCourse: (String) -> Unit = { target ->
            selectedCourse = target
            getSharedPreferences("ui_preferences", Context.MODE_PRIVATE)
                .edit()
                .putString("course_filter", selectedCourse)
                .apply()
            applyFilters()
            dialog.dismiss()
        }
        val canReset = selectedCourse != SortAndFilterPolicy.ALL_COURSES
        val sheet = buildBottomPickerSheet(
            dialog = dialog,
            title = "按课程筛选",
            actionLabel = if (canReset) "查看全部" else null,
            onAction = if (canReset) ({ selectCourse(SortAndFilterPolicy.ALL_COURSES) }) else null,
            subtitle = "点右侧置顶，常听课程自动排前",
        )

        val pinnedWrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFFFFFFFF.toInt())
            setPadding(dp(14), dp(10), dp(14), dp(8))
        }
        pinnedWrap.addView(
            buildCourseOptionRow(
                title = SortAndFilterPolicy.ALL_COURSES,
                count = initialSnapshot.totalCount,
                urgentBadge = if (initialSnapshot.totalUrgentCount > 0) "今明到期 ${initialSnapshot.totalUrgentCount} 讲" else null,
                selected = selectedCourse == SortAndFilterPolicy.ALL_COURSES,
                showPinButton = false,
                pinned = false,
                onTogglePin = null,
                onClick = { selectCourse(SortAndFilterPolicy.ALL_COURSES) },
            ),
            matchWrap(),
        )
        sheet.addView(pinnedWrap, matchWrap())

        val sectionDivider = View(this).apply { setBackgroundColor(LINE) }
        sheet.addView(sectionDivider, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)))

        val maxListHeight = Math.min(
            (resources.displayMetrics.heightPixels * 0.54f).toInt(),
            dp(420),
        )
        val scroll = MaxHeightScrollView(this, maxListHeight).apply {
            setBackgroundColor(0xFFFFFFFF.toInt())
            isVerticalScrollBarEnabled = true
            setClipToPadding(false)
        }
        val listContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFFFFFFFF.toInt())
            setPadding(dp(14), dp(10), dp(14), dp(20))
        }

        fun renderCourseRows() {
            val snapshot = computeSnapshot()
            latestCourseSnapshot = snapshot
            listContainer.removeAllViews()
            if (snapshot.courses.isEmpty()) {
                val emptyHint = text(
                    if (allItems.isEmpty()) "暂无同步课程，请先点击刷新" else "当前筛选下没有可选课程",
                    13,
                    MUTED,
                    Typeface.NORMAL,
                ).apply {
                    gravity = Gravity.CENTER
                    setPadding(0, dp(22), 0, dp(22))
                }
                listContainer.addView(emptyHint, matchWrap())
                return
            }
            snapshot.courses.forEachIndexed { index, entry ->
                val row = buildCourseOptionRow(
                    title = entry.course,
                    count = entry.count,
                    urgentBadge = if (entry.urgentCount > 0) "含临期" else null,
                    selected = selectedCourse == entry.course,
                    showPinButton = true,
                    pinned = entry.pinned,
                    onTogglePin = {
                        togglePinnedCourse(entry.course)
                        renderCourseRows()
                    },
                    onClick = { selectCourse(entry.course) },
                )
                val rowParams = matchWrap().apply {
                    if (index < snapshot.courses.lastIndex) bottomMargin = dp(8)
                }
                listContainer.addView(row, rowParams)
            }
        }
        renderCourseRows()

        scroll.addView(
            listContainer,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        sheet.addView(scroll, matchWrap())
        showBottomSheetDialog(dialog, sheet)
    }

    private fun buildCourseOptionRow(
        title: String,
        count: Int,
        urgentBadge: String?,
        selected: Boolean,
        showPinButton: Boolean,
        pinned: Boolean,
        onTogglePin: (() -> Unit)?,
        onClick: () -> Unit,
    ): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(10), dp(10))
            background = capsuleRipple(
                if (selected) SHEET_SELECTED_BG else SHEET_OPTION_BG,
                if (selected) ACTIVE_ORANGE_BORDER else LINE,
                12,
            )
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
        val left = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val titleView = text(title, 14, if (selected) ORANGE else INK, Typeface.NORMAL).apply {
            typeface = if (selected) Typeface.DEFAULT_BOLD else MEDIUM_TYPEFACE
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setLineSpacing(0f, 1.08f)
        }
        left.addView(titleView, matchWrap())
        if (!urgentBadge.isNullOrBlank()) {
            val tag = text(urgentBadge, 10, ORANGE, Typeface.BOLD).apply {
                textSize = 10.5f
                setPadding(dp(6), dp(2), dp(6), dp(2))
                background = roundRect(BADGE_ORANGE_BG, 6)
            }
            val tagParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(4) }
            left.addView(tag, tagParams)
        }
        row.addView(left, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val badge = text("$count 讲", 11, if (selected) ORANGE else MUTED, Typeface.BOLD).apply {
            textSize = 11.5f
            setSingleLine(true)
            includeFontPadding = false
            setPadding(dp(8), dp(4), dp(8), dp(4))
            background = roundRect(if (selected) BADGE_ORANGE_BG else BADGE_GRAY_BG, 10)
        }
        val badgeParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { marginStart = dp(8) }
        row.addView(badge, badgeParams)

        if (showPinButton && onTogglePin != null) {
            val pinTouchBox = FrameLayout(this).apply {
                setPadding(dp(5), dp(4), dp(2), dp(4))
                isClickable = true
                isFocusable = true
                contentDescription = if (pinned) "取消置顶 $title" else "置顶 $title"
                setOnClickListener { onTogglePin() }
            }
            val pinPill = TextView(this).apply {
                text = if (pinned) "已置顶" else "置顶"
                textSize = 11.5f
                gravity = Gravity.CENTER
                setSingleLine(true)
                includeFontPadding = false
                setPadding(dp(9), dp(5), dp(9), dp(5))
                if (pinned) {
                    setTextColor(Color.WHITE)
                    typeface = Typeface.DEFAULT_BOLD
                    background = capsuleRipple(ORANGE, ORANGE, 12)
                } else {
                    setTextColor(MUTED)
                    typeface = MEDIUM_TYPEFACE
                    background = capsuleRipple(Color.WHITE, CHIP_GRAY_BORDER, 12)
                }
            }
            pinTouchBox.addView(
                pinPill,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER,
                ),
            )
            val pinParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = dp(2) }
            row.addView(pinTouchBox, pinParams)
        }

        if (selected) {
            val check = text("✓", 15, ORANGE, Typeface.BOLD).apply {
                setPadding(dp(6), 0, dp(2), 0)
            }
            row.addView(
                check,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        return row
    }

    private fun buildBottomPickerSheet(
        dialog: Dialog,
        title: String,
        actionLabel: String? = null,
        onAction: (() -> Unit)? = null,
        subtitle: String? = null,
    ): LinearLayout {
        val sheet = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundTopRect(0xFFFFFFFF.toInt(), 20)
            alpha = 1f
            isClickable = true
        }
        val handle = View(this).apply {
            background = roundRect(HANDLE_GRAY, 2)
        }
        val handleParams = LinearLayout.LayoutParams(dp(36), dp(4)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            topMargin = dp(10)
            bottomMargin = dp(4)
        }
        sheet.addView(handle, handleParams)

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), dp(4), dp(12), if (subtitle.isNullOrBlank()) dp(10) else dp(4))
        }
        header.addView(
            text(title, 16, INK, Typeface.BOLD),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        if (!actionLabel.isNullOrBlank() && onAction != null) {
            val action = text(actionLabel, 13, ORANGE, Typeface.BOLD).apply {
                setPadding(dp(10), dp(6), dp(10), dp(6))
                background = RippleDrawable(
                    ColorStateList.valueOf(0x1aff6a2a),
                    null,
                    roundRect(Color.WHITE, 8),
                )
                isClickable = true
                isFocusable = true
                setOnClickListener { onAction() }
            }
            header.addView(
                action,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        val close = text("✕", 16, MUTED, Typeface.NORMAL).apply {
            gravity = Gravity.CENTER
            contentDescription = "关闭"
            background = RippleDrawable(
                ColorStateList.valueOf(0x14000000),
                null,
                roundRect(Color.WHITE, 18),
            )
            isClickable = true
            isFocusable = true
            setOnClickListener { dialog.dismiss() }
        }
        header.addView(close, LinearLayout.LayoutParams(dp(36), dp(36)))
        sheet.addView(header, matchWrap())

        if (!subtitle.isNullOrBlank()) {
            val subView = text(subtitle, 12, MUTED, Typeface.NORMAL).apply {
                setBackgroundColor(0xFFFFFFFF.toInt())
                setPadding(dp(18), 0, dp(18), dp(10))
            }
            sheet.addView(subView, matchWrap())
        }

        val divider = View(this).apply { setBackgroundColor(LINE) }
        sheet.addView(divider, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)))
        return sheet
    }

    private fun showBottomSheetDialog(dialog: Dialog, content: View) {
        content.alpha = 1f
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            content.isForceDarkAllowed = false
        }
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setContentView(content)
        dialog.setCanceledOnTouchOutside(true)
        val window: Window? = dialog.window
        if (window != null) {
            window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            window.setWindowAnimations(0)
            window.decorView.setPadding(0, 0, 0, 0)
            window.setGravity(Gravity.BOTTOM)
            window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                window.clearFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
                window.setBackgroundBlurRadius(0)
            }
            val attributes: WindowManager.LayoutParams = window.attributes
            attributes.dimAmount = 0.45f
            attributes.alpha = 1.0f
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                attributes.blurBehindRadius = 0
            }
            window.attributes = attributes
        }
        dialog.show()
        dialog.window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
    }

    private fun remaining(item: RedPacketItem) =
        ExpiryPolicy.remaining(item.expiresOn, confirmedDate, renderedDay)

    private fun expiry(item: RedPacketItem): String {
        val label = ExpiryPolicy.label(item.expiresOn, remaining(item))
        return if (QueuePolicy.stableKey(item) in partialKeys && item.expiresOn.isNotBlank())
            "$label · 上次记录" else label
    }

    private fun displayedFingerprint() = JSONArray(queue().map { it.title }).toString()

    private fun renderItems() {
        revealedItem?.close()
        revealedItem = null
        list!!.removeAllViews()
        lastRenderedKey = request.key
        updatePrimary()
        if (displayedItems.isEmpty()) {
            val emptyMessage = when {
                latestTabCounts.totalValid <= 0 -> "还没有同步到有效内容"
                currentTab == SortAndFilterPolicy.ListTab.PENDING -> "有效红包都听完啦，可切到「已学」重听"
                currentTab == SortAndFilterPolicy.ListTab.URGENT -> "今明两天没有即将到期的待听内容"
                currentTab == SortAndFilterPolicy.ListTab.COMPLETED -> "有效期内暂无已学完的内容"
                else -> "暂无标记不听的内容"
            }
            renderEmpty(emptyMessage)
            return
        }
        if (currentTab != SortAndFilterPolicy.ListTab.DISMISSED &&
            !getSharedPreferences("ui_preferences", Context.MODE_PRIVATE)
                .getBoolean("item_actions_discovered", false)) {
            val itemActionsHint = text("左滑或长按内容可标记不听", 12, MUTED, Typeface.NORMAL).apply {
                setPadding(dp(16), dp(2), dp(16), dp(6))
            }
            list!!.addView(itemActionsHint, matchWrap())
        }
        val ignoredKeys: Set<String> = ignoredItemKeys()
        val pinnedSet: Set<String> = pinnedCourses.toSet()
        var groupCourse: String? = null
        var group: LinearLayout? = null
        for (i: Int in displayedItems.indices) {
            val item: RedPacketItem = displayedItems.get(i)
            val selected: Boolean =
                request.key == QueuePolicy.stableKey(item)

            val courseName: String = if (item.course.isBlank()) "未识别课程" else item.course
            if (courseName != groupCourse) {
                groupCourse = courseName
                group = LinearLayout(this)
                group!!.setOrientation(LinearLayout.VERTICAL)
                group!!.setBackground(roundRect(Color.WHITE, 14))

                val courseHeader: LinearLayout = LinearLayout(this)
                courseHeader.setGravity(Gravity.CENTER_VERTICAL)
                courseHeader.setPadding(dp(14), dp(8), dp(14), dp(8))
                val courseIcon: ImageView = ImageView(this)
                courseIcon.setImageResource(com.dingaimin.dedaocompanion.R.drawable.ic_launcher)
                courseHeader.addView(courseIcon, LinearLayout.LayoutParams(dp(30), dp(30)))
                val courseTitle: TextView = text(courseName, 14, INK, Typeface.BOLD).apply {
                    setSingleLine(true)
                    ellipsize = TextUtils.TruncateAt.END
                    gravity = Gravity.CENTER_VERTICAL
                }
                courseTitle.setPadding(dp(9), 0, 0, 0)
                courseHeader.addView(courseTitle, LinearLayout.LayoutParams(0, dp(34), 1f))
                if (courseName in pinnedSet) {
                    val pinnedBadge = text("置顶", 10, ORANGE, Typeface.BOLD).apply {
                        textSize = 10.5f
                        setSingleLine(true)
                        includeFontPadding = false
                        setPadding(dp(7), dp(3), dp(7), dp(3))
                        background = roundRect(BADGE_ORANGE_BG, 8)
                    }
                    val badgeParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { marginStart = dp(8) }
                    courseHeader.addView(pinnedBadge, badgeParams)
                }
                group!!.addView(
                    courseHeader,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46)),
                )

                val groupParams: LinearLayout.LayoutParams =
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    )
                groupParams.setMargins(dp(14), 0, dp(14), dp(6))
                list!!.addView(group, groupParams)
            }

            val row: LinearLayout = LinearLayout(this)
            row.setGravity(Gravity.CENTER_VERTICAL)
            row.setPadding(dp(12), dp(7), dp(10), dp(7))
            row.setBackgroundColor(Color.WHITE)

            val copy: LinearLayout = LinearLayout(this)
            copy.setOrientation(LinearLayout.VERTICAL)
            copy.setPadding(0, 0, dp(10), 0)
            val itemTitle: TextView =
                text(item.title, 15, if (selected) ORANGE else INK, Typeface.BOLD)
            itemTitle.setPadding(0, 0, 0, dp(3))
            itemTitle.setLineSpacing(0f, 1.08f)
            itemTitle.setMaxLines(2)
            itemTitle.setEllipsize(TextUtils.TruncateAt.END)
            val ignored: Boolean = QueuePolicy.stableKey(item) in ignoredKeys
            val isDismissedTab = currentTab == SortAndFilterPolicy.ListTab.DISMISSED
            val canRead = item.hasArticleTextLink
            val metaRow = LinearLayout(this)
            metaRow.gravity = Gravity.CENTER_VERTICAL
            val validity = text(expiry(item), 12,
                if (remaining(item) in listOf(0L, 1L)) ORANGE else INK, Typeface.BOLD)
            val secondary = if (isDismissedTab) {
                listOfNotNull("点此试听", if (item.completed) "已学完" else null)
                    .joinToString(" · ")
            } else {
                listOfNotNull(if (canRead) "看原文" else null,
                    if (item.completed) "已学完" else null, if (ignored) "不听" else null)
                    .joinToString(" · ")
            }
            val actionHint = text(secondary, 11, if (!isDismissedTab && canRead) ORANGE else MUTED, Typeface.NORMAL)
            actionHint.setSingleLine(true)
            actionHint.ellipsize = TextUtils.TruncateAt.END
            actionHint.setPadding(dp(8), 0, 0, 0)
            metaRow.addView(validity)
            metaRow.addView(actionHint, LinearLayout.LayoutParams(0, -2, 1f))
            copy.addView(itemTitle, matchWrap())
            copy.addView(metaRow, matchWrap())
            row.addView(copy, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

            lateinit var swipeRow: SwipeRevealLayout
            val playItem = View.OnClickListener {
                if (!swipeRow.closeIfRevealed()) {
                    if (isDismissedTab) {
                        selectItem(item, listOf(item))
                    } else {
                        val saved = queue()
                        selectItem(item, if (ListeningPolicy.index(saved, QueuePolicy.stableKey(item)) >= 0)
                            saved else displayedItems.toList())
                    }
                    renderItems()
                }
            }
            val manageItem = View.OnLongClickListener {
                swipeRow.close()
                showItemActions(row, item)
                true
            }
            if (isDismissedTab) {
                val restorePill = TextView(this).apply {
                    text = "恢复"
                    textSize = 12f
                    typeface = MEDIUM_TYPEFACE
                    setTextColor(ORANGE)
                    gravity = Gravity.CENTER
                    setSingleLine(true)
                    includeFontPadding = false
                    setPadding(dp(14), 0, dp(14), 0)
                    background = capsuleRipple(TAB_URGENT_BG, ACTIVE_ORANGE_BORDER, 15)
                    contentDescription = "恢复 ${item.title}"
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        if (!swipeRow.closeIfRevealed()) {
                            setItemIgnored(item, false, allowUndo = true)
                        }
                    }
                    setOnLongClickListener(manageItem)
                }
                row.addView(
                    restorePill,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(32)),
                )
                row.setOnClickListener(playItem)
            } else {
                val play = mediaButton("播放 " + item.title, MediaIcon.Kind.PLAY, playItem, false)
                play.setImageDrawable(MediaIcon(MediaIcon.Kind.PLAY, if (selected) ORANGE else MUTED, dp(24)))
                play.setOnLongClickListener(manageItem)
                row.addView(play, LinearLayout.LayoutParams(dp(48), dp(48)))
                if (canRead) {
                    row.setOnClickListener {
                        if (!swipeRow.closeIfRevealed()) openArticleText(item)
                    }
                } else {
                    row.setOnClickListener(playItem)
                }
            }
            row.setOnLongClickListener(manageItem)
            val ignore: Button = compactButton(
                if (ignored) "恢复收听" else "不听这讲",
                { setItemIgnored(item, !ignored) },
                false,
            )
            ignore.setTextSize(13f)
            ignore.setPadding(0, 0, 0, 0)
            ignore.setTextColor(ORANGE)
            ignore.setBackgroundTintList(ColorStateList.valueOf(SOFT_ORANGE))
            ignore.setContentDescription((if (ignored) "恢复收听 " else "不听这讲 ") + item.title)
            swipeRow = SwipeRevealLayout(
                this,
                row,
                ignore,
                { opened ->
                    if (revealedItem !== opened) revealedItem?.close()
                    revealedItem = opened
                    markItemActionsDiscovered()
                },
                { closed -> if (revealedItem === closed) revealedItem = null },
            )
            row.setAccessibilityDelegate(object : View.AccessibilityDelegate() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.addAction(AccessibilityNodeInfo.AccessibilityAction(
                        R.id.item_ignore_action, if (ignored) "恢复收听" else "不听这讲",
                    ))
                }

                override fun performAccessibilityAction(host: View, action: Int, args: Bundle?): Boolean {
                    if (action == R.id.item_ignore_action) {
                        setItemIgnored(item, !ignored)
                        return true
                    }
                    return super.performAccessibilityAction(host, action, args)
                }
            })

            if (group != null)
                group!!.addView(
                    swipeRow,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
                )
            val nextSameCourse: Boolean =
                (i < displayedItems.size - 1 &&
                    courseName ==
                        (if (displayedItems.get(i + 1).course.isBlank()) "未识别课程"
                        else displayedItems.get(i + 1).course))
            if (nextSameCourse && group != null) {
                val divider: View = View(this)
                divider.setBackgroundColor(LINE)
                val dividerParams: LinearLayout.LayoutParams =
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
                dividerParams.setMargins(dp(14), 0, dp(14), 0)
                group!!.addView(divider, dividerParams)
            }
        }
        updatePrimary()
    }

    private fun showPlaybackQueue(initiallyManaging: Boolean = false) {
        if (queue().isEmpty() && removedQueueKeys().isEmpty()) {
            Toast.makeText(this, "播放队列还是空的，请先刷新", Toast.LENGTH_SHORT).show()
            return
        }
        val dialog: Dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val workingQueue: ArrayList<RedPacketItem> = ArrayList(queue())
        dialog.setContentView(buildPlaybackQueueSheet(dialog, workingQueue, initiallyManaging))
        dialog.setCanceledOnTouchOutside(true)
        dialog.show()

        val window: Window? = dialog.getWindow()
        if (window == null) return
        window!!.setBackgroundDrawableResource(android.R.color.transparent)
        window!!.getDecorView().setPadding(0, 0, 0, 0)
        window!!.setGravity(Gravity.BOTTOM)
        window!!.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        val attributes: WindowManager.LayoutParams = window!!.getAttributes()
        attributes.dimAmount = 0.48f
        window!!.setAttributes(attributes)
        val screenHeight: Int = getResources().getDisplayMetrics().heightPixels
        window!!.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT,
            Math.min(screenHeight - dp(72), dp(620)),
        )
    }

    private fun buildPlaybackQueueSheet(
        dialog: Dialog,
        workingQueue: ArrayList<RedPacketItem>,
        managing: Boolean,
    ): View {
        val adapterHolder: Array<QueueAdapter?> = arrayOfNulls<QueueAdapter>(1)
        val sheet: LinearLayout = LinearLayout(this)
        sheet.setOrientation(LinearLayout.VERTICAL)
        sheet.setPadding(0, dp(8), 0, 0)
        sheet.setBackground(roundTopRect(Color.WHITE, 22))

        val header: LinearLayout = LinearLayout(this)
        header.setGravity(Gravity.CENTER_VERTICAL)
        header.setPadding(dp(20), 0, dp(14), 0)
        if (managing) {
            val leadingSpace: View = View(this)
            header.addView(leadingSpace, LinearLayout.LayoutParams(dp(64), dp(56)))
            val titleBlock: LinearLayout = LinearLayout(this)
            titleBlock.setOrientation(LinearLayout.VERTICAL)
            titleBlock.setGravity(Gravity.CENTER)
            titleBlock.addView(
                text("管理播放队列", 17, INK, Typeface.BOLD),
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
            titleBlock.addView(
                text("移除条目 · 拖动排序", 11, MUTED, Typeface.NORMAL),
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
            header.addView(titleBlock, LinearLayout.LayoutParams(0, dp(64), 1f))
            val done: Button =
                compactButton(
                    "完成",
                    { v ->
                        adapterHolder[0]?.persistIfChanged()
                        val updated: ArrayList<RedPacketItem> =
                            ArrayList(queue())
                        dialog.setContentView(buildPlaybackQueueSheet(dialog, updated, false))
                    },
                    false,
                )
            done.setTextColor(ORANGE)
            done.setBackgroundTintList(ColorStateList.valueOf(Color.TRANSPARENT))
            header.addView(done, LinearLayout.LayoutParams(dp(64), dp(48)))
        } else {
            val modeChip: LinearLayout = LinearLayout(this)
            modeChip.setGravity(Gravity.CENTER_VERTICAL)
            modeChip.setPadding(dp(10), 0, dp(12), 0)
            modeChip.setBackground(roundRect(Color.rgb(247, 247, 248), 22))
            val orderIcon: ImageView = ImageView(this)
            orderIcon.setImageDrawable(MediaIcon(MediaIcon.Kind.QUEUE, INK, dp(24)))
            orderIcon.setColorFilter(INK)
            orderIcon.setContentDescription("顺序播放")
            modeChip.addView(orderIcon, LinearLayout.LayoutParams(dp(24), dp(24)))
            val title: TextView =
                text("顺序播放  ·  " + workingQueue.size + " 条", 17, INK, Typeface.BOLD)
            title.setPadding(dp(8), 0, 0, 0)
            modeChip.addView(
                title,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(44)),
            )
            header.addView(
                modeChip,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(44)),
            )
            val spacer: View = View(this)
            header.addView(spacer, LinearLayout.LayoutParams(0, dp(44), 1f))
            val manage: Button =
                compactButton(
                    "管理",
                    { v ->
                        dialog.setContentView(buildPlaybackQueueSheet(dialog, workingQueue, true))
                    },
                    false,
                )
            manage.setTextColor(INK)
            manage.setBackgroundTintList(ColorStateList.valueOf(Color.TRANSPARENT))
            header.addView(manage, LinearLayout.LayoutParams(dp(68), dp(48)))
        }
        sheet.addView(
            header,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(68)),
        )

        val headerDivider: View = View(this)
        headerDivider.setBackgroundColor(LINE)
        sheet.addView(
            headerDivider,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)),
        )

        val queueList: RecyclerView = RecyclerView(this)
        queueList.setLayoutManager(LinearLayoutManager(this))
        queueList.setClipToPadding(false)
        queueList.setPadding(dp(14), dp(4), dp(14), dp(12))
        queueList.setHasFixedSize(true)
        val adapter: QueueAdapter = QueueAdapter(dialog, workingQueue, managing)
        adapterHolder[0] = adapter
        queueList.setAdapter(adapter)
        if (managing) {
            val helper: ItemTouchHelper =
                ItemTouchHelper(
                    object :
                        ItemTouchHelper.SimpleCallback(
                            ItemTouchHelper.UP or ItemTouchHelper.DOWN,
                            0,
                        ) {

                        override fun isLongPressDragEnabled(): Boolean = false

                        override fun onMove(
                            recyclerView: RecyclerView,
                            source: RecyclerView.ViewHolder,
                            target: RecyclerView.ViewHolder,
                        ): Boolean {
                            return adapter.move(
                                source.getBindingAdapterPosition(),
                                target.getBindingAdapterPosition(),
                            )
                        }

                        override fun onSwiped(
                            viewHolder: RecyclerView.ViewHolder,
                            direction: Int,
                        ) {}

                        override fun getMoveThreshold(viewHolder: RecyclerView.ViewHolder): Float {
                            return 0.55f
                        }

                        override fun onSelectedChanged(
                            viewHolder: RecyclerView.ViewHolder?,
                            actionState: Int,
                        ) {
                            super.onSelectedChanged(viewHolder, actionState)
                            if (
                                viewHolder != null &&
                                    actionState == ItemTouchHelper.ACTION_STATE_DRAG
                            ) {
                                viewHolder!!.itemView.setElevation(dp(10).toFloat())
                                viewHolder!!.itemView.setScaleX(1.015f)
                                viewHolder!!.itemView.setScaleY(1.015f)
                            }
                        }

                        override fun clearView(
                            recyclerView: RecyclerView,
                            viewHolder: RecyclerView.ViewHolder,
                        ) {
                            super.clearView(recyclerView, viewHolder)
                            viewHolder.itemView
                                .animate()
                                .scaleX(1f)
                                .scaleY(1f)
                                .setDuration(120)
                                .start()
                            viewHolder.itemView.setElevation(0f)
                            adapter.persistIfChanged()
                        }
                    }
                )
            helper.attachToRecyclerView(queueList)
            adapter.setDragHelper(helper)
        }
        sheet.addView(
            queueList,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f),
        )
        val currentIndex: Int = adapter.currentIndex()
        if (currentIndex > 0) queueList.post({ queueList.scrollToPosition(currentIndex) })

        if (managing) {
            val footerDivider: View = View(this)
            footerDivider.setBackgroundColor(LINE)
            sheet.addView(
                footerDivider,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)),
            )
            val footer: TextView = text("修改自动保存 · 仅影响本地播放列表", 12, MUTED, Typeface.NORMAL)
            footer.setGravity(Gravity.CENTER)
            footer.setBackgroundColor(Color.rgb(248, 248, 250))
            sheet.addView(
                footer,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52)),
            )
        }
        if (workingQueue.isEmpty()) {
            val empty: TextView = text("播放列表已清空", 15, MUTED, Typeface.NORMAL)
            empty.setGravity(Gravity.CENTER)
            sheet.addView(empty, LinearLayout.LayoutParams(-1, dp(48)))
        }
        val removedCount: Int = removedQueueKeys().size
        if (removedCount > 0) {
            val restore: Button =
                compactButton(
                    "恢复已移除的内容（" + removedCount + "）",
                    { v ->
                        if (request.pinned) {
                            val restored = ListeningPolicy.restore(queue(), allItems, removedQueueKeys())
                            val current = ListeningPolicy.index(restored, request.key)
                            if (current >= 0) QueueStore.save(this, restored, current)
                        }
                        getSharedPreferences("ui_preferences", Context.MODE_PRIVATE)
                            .edit()
                            .remove("removed_queue_keys")
                            .apply()
                        applyFilters()
                        dialog.setContentView(
                            buildPlaybackQueueSheet(
                                dialog,
                                ArrayList(queue()),
                                managing,
                            )
                        )
                    },
                    false,
                )
            val restoreParams: LinearLayout.LayoutParams = LinearLayout.LayoutParams(-1, dp(48))
            restoreParams.setMargins(dp(20), dp(6), dp(20), dp(16))
            sheet.addView(restore, restoreParams)
        }
        return sheet
    }

    private inner class QueueAdapter(
        private val dialog: Dialog,
        private val items: ArrayList<RedPacketItem>,
        private val managing: Boolean,
    ) : RecyclerView.Adapter<QueueAdapter.QueueHolder>() {
        private var dragHelper: ItemTouchHelper? = null
        private var changed: Boolean = false

        override fun getItemCount(): Int = items.size

        fun setDragHelper(helper: ItemTouchHelper) {
            dragHelper = helper
        }

        fun currentIndex(): Int {
            for (i: Int in items.indices) if (isCurrent(items.get(i))) return i
            return -1
        }

        fun move(from: Int, to: Int): Boolean {
            if (from == RecyclerView.NO_POSITION || to == RecyclerView.NO_POSITION || from == to) {
                return false
            }
            val moved: RedPacketItem = items.removeAt(from)
            items.add(to, moved)
            changed = true
            notifyItemMoved(from, to)
            return true
        }

        fun persistIfChanged() {
            if (!changed) return
            changed = false
            persistEditedQueueOrder(items)
        }

        private fun isCurrent(item: RedPacketItem): Boolean {
            return request.key == QueuePolicy.stableKey(item)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): QueueHolder {
            val container: LinearLayout = LinearLayout(this@MainActivity)
            container.setOrientation(LinearLayout.VERTICAL)

            val row: LinearLayout = LinearLayout(this@MainActivity)
            row.setGravity(Gravity.CENTER_VERTICAL)
            row.setPadding(dp(8), dp(7), dp(4), dp(6))

            val state: ImageView = ImageView(this@MainActivity)
            row.addView(state, LinearLayout.LayoutParams(dp(28), dp(28)))

            val copy: LinearLayout = LinearLayout(this@MainActivity)
            copy.setOrientation(LinearLayout.VERTICAL)
            copy.setPadding(dp(10), 0, dp(8), 0)
            val title: TextView = text("", 15, INK, Typeface.NORMAL)
            title.setSingleLine(true)
            title.setEllipsize(TextUtils.TruncateAt.END)
            val meta: TextView = text("", 11, MUTED, Typeface.NORMAL)
            meta.setSingleLine(true)
            meta.setEllipsize(TextUtils.TruncateAt.END)
            copy.addView(
                title,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(28)),
            )
            copy.addView(
                meta,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(23)),
            )
            row.addView(copy, LinearLayout.LayoutParams(0, dp(54), 1f))

            val handle: ImageView = ImageView(this@MainActivity)
            handle.setImageDrawable(MediaIcon(MediaIcon.Kind.DRAG, MUTED, dp(24)))
            handle.setColorFilter(Color.rgb(150, 153, 160))
            handle.setPadding(dp(10), dp(10), dp(8), dp(10))
            val remove: ImageButton = mediaButton("移出播放列表", MediaIcon.Kind.REMOVE, { v -> }, false)
            remove.setImageDrawable(
                MediaIcon(MediaIcon.Kind.REMOVE, Color.rgb(196, 71, 64), dp(24))
            )
            row.addView(remove, LinearLayout.LayoutParams(dp(48), dp(48)))
            row.addView(handle, LinearLayout.LayoutParams(dp(48), dp(48)))

            container.addView(
                row,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(if (managing) 77 else 73),
                ),
            )
            val divider: View = View(this@MainActivity)
            divider.setBackgroundColor(LINE)
            val dividerParams: LinearLayout.LayoutParams =
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
            dividerParams.setMargins(dp(46), 0, 0, 0)
            container.addView(divider, dividerParams)
            container.setLayoutParams(
                RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(if (managing) 78 else 74),
                )
            )
            return QueueHolder(container, row, state, title, meta, handle, remove)
        }

        override fun onBindViewHolder(holder: QueueHolder, position: Int) {
            val item: RedPacketItem = items.get(position)
            val selected: Boolean = isCurrent(item)
            holder.row.setBackgroundColor(if (selected) SOFT_ORANGE else Color.WHITE)
            holder.state.setImageDrawable(
                MediaIcon(
                    if (selected) MediaIcon.Kind.PLAY else MediaIcon.Kind.NEXT,
                    if (selected) ORANGE else MUTED,
                    dp(24),
                )
            )
            holder.state.setColorFilter(if (selected) ORANGE else Color.rgb(185, 188, 194))
            holder.state.setAlpha(if (selected) 1f else 0.32f)
            holder.state.setContentDescription(if (selected) "当前播放" else "队列内容")
            holder.title.setText(item.title)
            holder.title.setTextColor(if (selected) ORANGE else INK)
            holder.title.setTypeface(
                Typeface.DEFAULT,
                if (selected) Typeface.BOLD else Typeface.NORMAL,
            )
            holder.meta.setText(
                (expiry(item) + "  ·  " + (if (item.course.isBlank()) "未识别课程" else item.course) +
                    (if (QueuePolicy.stableKey(item) in ignoredItemKeys()) "  ·  不听" else "") +
                    (if (selected) "  ·  当前条目" else ""))
            )
            holder.meta.setTextColor(if (selected) ORANGE else MUTED)
            holder.handle.setVisibility(if (managing) View.VISIBLE else View.GONE)
            holder.remove.setVisibility(if (managing) View.VISIBLE else View.GONE)
            holder.remove.setContentDescription("移除 " + item.title)
            holder.remove.setOnClickListener({ v ->
                val index: Int = holder.getBindingAdapterPosition()
                if (index == RecyclerView.NO_POSITION) return@setOnClickListener
                persistIfChanged()
                removeQueueItem(items.get(index))
                dialog.setContentView(
                    buildPlaybackQueueSheet(dialog, ArrayList(queue()), true)
                )
            })
            holder.handle.setContentDescription("按住拖动 " + item.title)
            holder.handle.setOnTouchListener(
                if (managing)
                    { view, event ->
                        if (
                            event.getActionMasked() == MotionEvent.ACTION_DOWN && dragHelper != null
                        ) {
                            dragHelper!!.startDrag(holder)
                        }
                        false
                    }
                else null
            )
            holder.row.setOnClickListener(
                if (managing) null
                else
                    { v ->
                        val index: Int = holder.getBindingAdapterPosition()
                        if (index == RecyclerView.NO_POSITION) return@setOnClickListener
                        val item = items[index]
                        dialog.dismiss()
                        selectItem(item, queue())
                    }
            )
        }

        inner class QueueHolder(
            itemView: View,
            val row: LinearLayout,
            val state: ImageView,
            val title: TextView,
            val meta: TextView,
            val handle: ImageView,
            val remove: ImageButton,
        ) : RecyclerView.ViewHolder(itemView)
    }

    private fun removedQueueKeys(): MutableSet<String> {
        return LinkedHashSet<String>(
            getSharedPreferences("ui_preferences", Context.MODE_PRIVATE)
                .getStringSet("removed_queue_keys", emptySet()) ?: emptySet()
        )
    }

    private fun ignoredItemKeys(): MutableSet<String> =
        LinkedHashSet(
            getSharedPreferences("ui_preferences", Context.MODE_PRIVATE)
                .getStringSet("ignored_item_keys", emptySet()) ?: emptySet()
        )

    private fun markItemActionsDiscovered() {
        getSharedPreferences("ui_preferences", Context.MODE_PRIVATE).edit()
            .putBoolean("item_actions_discovered", true).apply()
    }

    private fun loadPinnedCourses(): List<String> {
        val raw =
            getSharedPreferences("ui_preferences", Context.MODE_PRIVATE)
                .getString("pinned_courses", "[]")
        return SortAndFilterPolicy.decodePinnedCourses(raw)
    }

    private fun togglePinnedCourse(course: String) {
        val updated = SortAndFilterPolicy.togglePinnedCourse(pinnedCourses, course)
        if (updated == pinnedCourses) return
        pinnedCourses = updated
        getSharedPreferences("ui_preferences", Context.MODE_PRIVATE)
            .edit()
            .putString("pinned_courses", SortAndFilterPolicy.encodePinnedCourses(updated))
            .apply()
        applyFilters()
    }

    private fun showItemActions(anchor: View, item: RedPacketItem) {
        markItemActionsDiscovered()
        val ignored = QueuePolicy.stableKey(item) in ignoredItemKeys()
        PopupMenu(this, anchor).apply {
            menu.add(if (ignored) "恢复收听" else "不听这讲").setOnMenuItemClickListener {
                setItemIgnored(item, !ignored)
                true
            }
            show()
        }
    }

    private fun showIgnoreFeedback(
        item: RedPacketItem,
        ignored: Boolean,
        undoSnapshot: DismissUndoSnapshot? = null,
    ) {
        val bar = ignoreFeedback ?: return
        handler.removeCallbacks(hideIgnoreFeedback)
        dismissUndoSnapshot = undoSnapshot
        bar.removeAllViews()
        val feedbackText = when {
            ignored -> "已标记不听"
            item.completed -> "已恢复至已学"
            else -> "已恢复至待听"
        }
        val message = text(feedbackText, 13, Color.WHITE, Typeface.NORMAL).apply {
            textSize = 13.5f
            typeface = MEDIUM_TYPEFACE
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
        }
        bar.addView(
            message,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        val undo = TextView(this).apply {
            text = "撤销"
            textSize = 13.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(UNDO_ACCENT_ORANGE)
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = RippleDrawable(
                ColorStateList.valueOf(0x33ffffff),
                null,
                roundRect(Color.WHITE, 8),
            )
            isClickable = true
            isFocusable = true
            setOnClickListener {
                handler.removeCallbacks(hideIgnoreFeedback)
                bar.visibility = View.GONE
                val snapshot = dismissUndoSnapshot
                dismissUndoSnapshot = null
                if (ignored && snapshot != null && snapshot.touchedPlayer) {
                    undoDismissWithPlayerRestore(snapshot)
                } else {
                    setItemIgnored(item, !ignored, allowUndo = false)
                }
            }
        }
        bar.addView(
            undo,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        bar.visibility = View.VISIBLE
        handler.postDelayed(hideIgnoreFeedback, UNDO_TOAST_DURATION_MS)
    }

    private fun dismissCurrentFromPlayer() {
        val target = currentPlayerItem() ?: return
        dismissItemAndAdvance(target)
    }

    private fun dismissItemAndAdvance(target: RedPacketItem, allowUndo: Boolean = true) {
        val targetKey = QueuePolicy.stableKey(target)
        val baseQueue = queue().ifEmpty { displayedItems.toList() }
        val activeQueue =
            if (ListeningPolicy.index(baseQueue, targetKey) >= 0) baseQueue
            else if (ListeningPolicy.index(displayedItems, targetKey) >= 0) displayedItems.toList()
            else baseQueue
        val previousIndex = ListeningPolicy.index(activeQueue, targetKey).coerceAtLeast(0)
        val controller = dedaoController()
        val liveTitle = liveOfficialTitle()
        val pbState = controller?.playbackState?.state
        val sessionPlaying = pbState == PlaybackState.STATE_PLAYING
        val isPlayingNow =
            liveTitle == target.title &&
                (if (SystemClock.elapsedRealtime() - lastToggleAt < 800L) optimisticPlaying else sessionPlaying)
        val wasActiveQueue = request.active
        val previousEvicted = evictedPreviewTitle

        val keys = ignoredItemKeys()
        keys.add(targetKey)
        getSharedPreferences("ui_preferences", Context.MODE_PRIVATE)
            .edit()
            .putStringSet("ignored_item_keys", keys)
            .apply()

        val plan = ListeningPolicy.planDismissCurrent(
            queue = activeQueue,
            currentKey = targetKey,
            ignoredKeys = keys,
            isPlaying = isPlayingNow,
        )
        val snapshot = DismissUndoSnapshot(
            item = target,
            previousQueue = activeQueue,
            previousIndex = previousIndex,
            wasPlaying = isPlayingNow,
            wasActiveQueue = wasActiveQueue,
            previousEvictedTitle = previousEvicted,
            touchedPlayer = true,
        )
        cancelPendingPlaybackSwitch()
        when (plan.action) {
            ListeningPolicy.DismissAction.PLAY_NEXT -> {
                val next = plan.nextItem
                if (next != null) {
                    selectItem(next, plan.updatedQueue, 1, wasActiveQueue)
                }
            }
            ListeningPolicy.DismissAction.PREVIEW_NEXT -> {
                evictedPreviewTitle =
                    evictedPreviewTitle.ifBlank { liveTitle.ifBlank { target.title } }
                QueueStore.save(this, plan.updatedQueue, plan.nextIndex.coerceAtLeast(0))
                clearCompanionQueuePlaybackState()
                PlaybackGuardService.stop(this)
            }
            ListeningPolicy.DismissAction.STOP_AND_CLEAR -> {
                if (isPlayingNow) applyPlaybackState(false)
                evictedPreviewTitle =
                    evictedPreviewTitle.ifBlank { liveTitle.ifBlank { target.title } }
                QueueStore.save(this, emptyList(), 0)
                clearCompanionQueuePlaybackState()
                PlaybackGuardService.stop(this)
            }
        }
        applyFilters()
        updateNowPlaying()
        if (allowUndo) showIgnoreFeedback(target, ignored = true, undoSnapshot = snapshot)
    }

    private fun clearCompanionQueuePlaybackState() {
        getSharedPreferences("page_probe", MODE_PRIVATE).edit()
            .putBoolean("companion_queue_active", false)
            .putBoolean("companion_queue_suspended", false)
            .remove("request_key")
            .remove("confirmed_key")
            .remove("request_retry")
            .remove("companion_owned_title")
            .remove("companion_resume_title")
            .remove("evidence_seq")
            .apply()
    }

    private fun undoDismissWithPlayerRestore(snapshot: DismissUndoSnapshot) {
        val keys = ignoredItemKeys()
        keys.remove(QueuePolicy.stableKey(snapshot.item))
        getSharedPreferences("ui_preferences", Context.MODE_PRIVATE)
            .edit()
            .putStringSet("ignored_item_keys", keys)
            .apply()
        applyFilters()
        val restoreQueue =
            if (snapshot.previousQueue.isNotEmpty() &&
                ListeningPolicy.index(snapshot.previousQueue, QueuePolicy.stableKey(snapshot.item)) >= 0
            ) {
                snapshot.previousQueue
            } else {
                displayedItems.toList()
            }
        val restoreIndex = ListeningPolicy.index(restoreQueue, QueuePolicy.stableKey(snapshot.item))
        if (restoreIndex >= 0) {
            if (snapshot.wasPlaying) {
                evictedPreviewTitle = ""
                selectItem(snapshot.item, restoreQueue, 0, snapshot.wasActiveQueue)
            } else {
                evictedPreviewTitle = snapshot.previousEvictedTitle
                QueueStore.save(this, restoreQueue, restoreIndex)
            }
        }
        updateNowPlaying()
    }

    private fun setItemIgnored(item: RedPacketItem, ignored: Boolean, allowUndo: Boolean = true) {
        val itemKey = QueuePolicy.stableKey(item)
        if ((itemKey in ignoredItemKeys()) == ignored) return
        val currentItem = currentPlayerItem()
        if (ignored && currentItem != null && QueuePolicy.stableKey(currentItem) == itemKey) {
            dismissItemAndAdvance(item, allowUndo = allowUndo)
            return
        }
        if (ignored && ListeningPolicy.index(queue(), itemKey) >= 0) {
            removeQueueItem(item, ignore = true)
            if (allowUndo) showIgnoreFeedback(item, ignored)
            return
        }
        if (!ignored && request.pinned) {
            val restored = ListeningPolicy.restore(queue(), listOf(item), setOf(itemKey))
            val current = ListeningPolicy.index(restored, request.key)
            if (current >= 0) QueueStore.save(this, restored, current)
        }
        val keys = ignoredItemKeys()
        if (ignored) keys.add(itemKey)
        else keys.remove(itemKey)
        getSharedPreferences("ui_preferences", Context.MODE_PRIVATE)
            .edit()
            .putStringSet("ignored_item_keys", keys)
            .apply()
        applyFilters()
        updateNowPlaying()
        if (allowUndo) showIgnoreFeedback(item, ignored)
    }

    private fun removeQueueItem(removed: RedPacketItem, ignore: Boolean = false) {
        val items = queue()
        val removedIndex = ListeningPolicy.index(items, QueuePolicy.stableKey(removed))
        if (removedIndex < 0) return
        val currentIndex = ListeningPolicy.index(items, request.key)
        val nextIndex = QueuePolicy.indexAfterRemoval(currentIndex.coerceAtLeast(0), removedIndex, items.size)
        val remaining = items.filterIndexed { index, _ -> index != removedIndex }
        val removingCurrent = currentIndex == removedIndex
        val playing = liveOfficialTitle() == removed.title &&
            dedaoController()?.playbackState?.state == PlaybackState.STATE_PLAYING
        val active = request.active
        val removedKeys: MutableSet<String> = if (ignore) ignoredItemKeys() else removedQueueKeys()
        removedKeys.add(QueuePolicy.stableKey(removed))
        getSharedPreferences("ui_preferences", Context.MODE_PRIVATE)
            .edit()
            .putStringSet(if (ignore) "ignored_item_keys" else "removed_queue_keys", removedKeys)
            .apply()
        if (request.pinned) QueueStore.save(this, remaining, nextIndex.coerceAtLeast(0))
        if (removingCurrent) {
            cancelPendingPlaybackSwitch()
            if (playing && removedIndex in remaining.indices) {
                selectItem(remaining[removedIndex], remaining, 1, active)
            } else {
                if (playing) applyPlaybackState(false)
                getSharedPreferences("page_probe", MODE_PRIVATE).edit()
                    .putBoolean("companion_queue_active", false).putBoolean("companion_queue_suspended", false)
                    .remove("request_key").remove("confirmed_key").remove("request_retry")
                    .remove("companion_owned_title").remove("companion_resume_title").remove("evidence_seq").apply()
                PlaybackGuardService.stop(this)
            }
        }
        applyFilters()
        updateNowPlaying()
        if (!ignore) Toast.makeText(
            this, "已移出播放列表，可在列表底部恢复", Toast.LENGTH_SHORT,
        ).show()
    }

    private fun persistEditedQueueOrder(reorderedVisibleItems: List<RedPacketItem>?) {
        if (reorderedVisibleItems == null || reorderedVisibleItems!!.isEmpty()) return
        val baseOrder: List<RedPacketItem> =
            SortAndFilterPolicy.sort(
                items = allItems,
                sortOrder = currentSortOrder,
                customOrderKeys = loadCustomQueueOrder(),
                pinnedCourses = pinnedCourses.toSet(),
                remainingDays = ::remaining,
            )
        val globalOrder: ArrayList<String> = ArrayList<String>()
        if (currentSortOrder == SortAndFilterPolicy.SORT_CUSTOM) {
            globalOrder.addAll(loadCustomQueueOrder())
        }
        val available: LinkedHashSet<String> = LinkedHashSet<String>()
        for (item: RedPacketItem in baseOrder) available.add(QueuePolicy.stableKey(item))
        globalOrder.removeIf({ key -> !available.contains(key) })
        for (key: String in available) if (!globalOrder.contains(key)) globalOrder.add(key)

        val reorderedKeys: ArrayList<String> = ArrayList<String>()
        for (item: RedPacketItem in reorderedVisibleItems!!) {
            reorderedKeys.add(QueuePolicy.stableKey(item))
        }
        if (request.pinned) {
            val currentIndex = ListeningPolicy.index(reorderedVisibleItems, request.key)
            if (currentIndex < 0) return
            QueueStore.save(this, reorderedVisibleItems, currentIndex)
        }
        saveCustomQueueOrder(QueuePolicy.mergeVisibleOrder(globalOrder, reorderedKeys))
        currentSortOrder = SortAndFilterPolicy.SORT_CUSTOM
        getSharedPreferences("ui_preferences", Context.MODE_PRIVATE)
            .edit()
            .putInt("sort_order", SortAndFilterPolicy.SORT_CUSTOM)
            .putBoolean("sort_order_v2_migrated", true)
            .apply()
        applyFilters()
    }

    private fun loadCustomQueueOrder(): List<String> {
        val raw: String =
            getSharedPreferences("ui_preferences", Context.MODE_PRIVATE)
                .getString("custom_queue_order", "[]")
                .orEmpty()
        if (cachedCustomOrderRaw === raw || cachedCustomOrderRaw == raw) {
            return cachedCustomOrder
        }
        val result: ArrayList<String> = ArrayList<String>()
        try {
            val values: JSONArray = JSONArray(raw.ifEmpty { "[]" })
            for (i: Int in 0 until values.length()) {
                val key: String = values.optString(i, "")
                if (!key.isBlank() && !result.contains(key)) result.add(key)
            }
        } catch (ignored: Exception) {}
        cachedCustomOrderRaw = raw
        cachedCustomOrder = result
        return result
    }

    private fun saveCustomQueueOrder(order: List<String>) {
        val values: JSONArray = JSONArray()
        for (key: String in order) values.put(key)
        val encoded = values.toString()
        cachedCustomOrderRaw = encoded
        cachedCustomOrder = order.toList()
        getSharedPreferences("ui_preferences", Context.MODE_PRIVATE)
            .edit()
            .putString("custom_queue_order", encoded)
            .apply()
    }

    private fun renderEmpty(message: String) {
        list!!.removeAllViews()
        val empty: TextView = text(message, 15, MUTED, Typeface.NORMAL)
        empty.setGravity(Gravity.CENTER)
        empty.setPadding(dp(16), dp(54), dp(16), dp(54))
        list!!.addView(empty, matchWrap())
    }

    private fun renderPermissions() {
        permissionCard!!.removeAllViews()
        val accessibility: Boolean = isAccessibilityEnabled
        val listener: Boolean = isNotificationListenerEnabled
        val source: String =
            getSharedPreferences("page_probe", Context.MODE_PRIVATE).getString("scan_source", "")
                ?: ""
        val needsFallback: Boolean =
            ("bridge_failed" == source || "accessibility_fallback" == source)
        val monitorConnected: Boolean = listener && DedaoSessionListener.isConnected
        val backgroundRestricted: Boolean = isBackgroundRestricted
        if (listener && !monitorConnected && !backgroundRestricted) {
            // The authorization is still valid. Rebinding is an internal recovery detail and
            // should stay silent instead of looking like another permission request.
            permissionCard!!.setVisibility(View.GONE)
            return
        }
        if (
            monitorConnected &&
                (!needsFallback || accessibility) &&
                !backgroundRestricted
        ) {
            permissionCard!!.setVisibility(View.GONE)
            return
        }
        permissionCard!!.setVisibility(View.VISIBLE)
        val permissionTitle: String =
            if (backgroundRestricted) "允许后台连续播放"
            else
                (if (!listener) "开启连续播放权限"
                else (if (!monitorConnected) "正在恢复连续播放监控" else "可选：开启兼容模式"))
        permissionCard!!.addView(text(permissionTitle, 14, INK, Typeface.BOLD), matchWrap())
        if (!listener) {
            val copy: TextView = text("开启播放监控后，播完会自动衔接下一条；通常只需授权一次。", 12, MUTED, Typeface.NORMAL)
            copy.setPadding(0, dp(4), 0, dp(8))
            permissionCard!!.addView(copy, matchWrap())
            permissionCard!!.addView(
                compactButton(
                    "开启连续播放",
                    { v ->
                        startActivity(
                            Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS")
                        )
                    },
                    false,
                ),
                matchWrap(),
            )
        } else if (backgroundRestricted) {
            val copy: TextView =
                text(
                    "系统把伴侣设成了“受限”，锁屏清理会停止连续播放。请在应用信息的省电策略中选择“不限制”，并在最近任务里锁定伴侣；只需设置一次。",
                    12,
                    MUTED,
                    Typeface.NORMAL,
                )
            copy.setPadding(0, dp(4), 0, dp(8))
            permissionCard!!.addView(copy, matchWrap())
            permissionCard!!.addView(
                compactButton("允许后台运行", { v -> requestBackgroundPlaybackAccess() }, false),
                matchWrap(),
            )
        } else if (needsFallback && !accessibility) {
            val message: String =
                if (DiagnosticReport.isHuaweiFamily)
                    "这是刷新列表的可选兼容模式，不是连续播放授权。鸿蒙/华为若无法开启，可在应用信息中允许受限设置。"
                else "这是刷新列表和切换失败时的可选备用模式，不是连续播放授权；不开启也不会撤销已有的连续播放权限。"
            val copy: TextView = text(message, 12, MUTED, Typeface.NORMAL)
            copy.setPadding(0, dp(4), 0, dp(8))
            permissionCard!!.addView(copy, matchWrap())
            permissionCard!!.addView(
                compactButton("打开应用信息", { v -> openApplicationDetails() }, false),
                matchWrap(),
            )
            permissionCard!!.addView(
                compactButton(
                    "开启兼容模式",
                    { v -> startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) },
                    false,
                ),
                matchWrap(),
            )
        }
    }

    private fun openApplicationDetails() {
        val intent: Intent =
            Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", getPackageName(), null),
            )
        startActivity(intent)
    }

    private fun showPlaybackSettings() {
        val manufacturer: String = (Build.MANUFACTURER + " " + Build.BRAND).lowercase(Locale.US)
        val xiaomi: Boolean =
            manufacturer.contains("xiaomi") ||
                manufacturer.contains("redmi") ||
                manufacturer.contains("poco")
        val guidance: String =
            if (xiaomi)
                "小米 / HyperOS 需要分别检查：\n\n1. 应用信息 → 自启动：开启\n2. 耗电管理 → 省电策略：无限制\n3. 允许显示连续播放通知\n\n仅设置“无限制”仍可能被系统冻结。建议在最近任务中锁定伴侣，避免一键清理。允许后台运行可能增加耗电。"
            else "请允许伴侣后台运行，并显示连续播放通知。若息屏后停止，请在应用信息中检查省电策略和系统的后台启动设置。允许后台运行可能增加耗电。"
        android.app.AlertDialog.Builder(this)
            .setTitle("连续播放设置")
            .setMessage(
                guidance +
                    "\n\n刷新通过得到确认页自动返回。若当前得到版本不支持回跳，可点击“红包已刷新”通知或手动打开伴侣，结果已保存，不必反复刷新。\n\n播放监控权限与显示通知权限相互独立；设置后仍建议息屏试听一次。"
            )
            .setPositiveButton("应用设置", { dialog, which -> openApplicationDetails() })
            .setNeutralButton("复制诊断", { dialog, which -> copyDiagnostics() })
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun requestPlaybackNotifications() {
        val preferences: android.content.SharedPreferences =
            getSharedPreferences("ui_preferences", Context.MODE_PRIVATE)
        if (
            (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
                    android.content.pm.PackageManager.PERMISSION_GRANTED &&
                ((!preferences.getBoolean("notification_permission_requested", false) ||
                    shouldShowRequestPermissionRationale(
                        android.Manifest.permission.POST_NOTIFICATIONS
                    ))))
        ) {
            preferences.edit().putBoolean("notification_permission_requested", true).apply()
            requestPermissions(arrayOf<String>(android.Manifest.permission.POST_NOTIFICATIONS), 33)
        } else {
            startActivity(
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName())
            )
        }
    }

    public override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 33) renderPermissions()
    }

    private fun requestBackgroundPlaybackAccess() {
        val power: PowerManager? = getSystemService<PowerManager>(PowerManager::class.java)
        if (power != null && !power!!.isIgnoringBatteryOptimizations(getPackageName())) {
            try {
                val intent: Intent =
                    Intent(
                        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:" + getPackageName()),
                    )
                startActivity(intent)
                return
            } catch (ignored: Exception) {}
        }
        openApplicationDetails()
    }

    private fun copyDiagnostics() {
        val clipboard: ClipboardManager? =
            getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        if (clipboard == null) {
            Toast.makeText(this, "无法访问剪贴板", Toast.LENGTH_SHORT).show()
            return
        }
        clipboard!!.setPrimaryClip(
            ClipData.newPlainText("知识红包伴侣诊断报告", DiagnosticReport.build(this))
        )
        Toast.makeText(this, "诊断信息已复制，可直接粘贴到群里", Toast.LENGTH_LONG).show()
    }

    private fun recoverStalledScanIfNeeded(force: Boolean): Boolean {
        val probe: android.content.SharedPreferences =
            getSharedPreferences("page_probe", Context.MODE_PRIVATE)
        if (!probe.getBoolean("scan_requested", false)) return false
        val startedAt: Long = probe.getLong("scan_started_at", 0L)
        val elapsed: Long =
            if (startedAt <= 0L) java.lang.Long.MAX_VALUE
            else System.currentTimeMillis() - startedAt
        if (!force && elapsed < BRIDGE_SCAN_TIMEOUT_MS) return false
        val stage: String? = probe.getString("bridge_stage", "unknown")
        failPendingScan("同步已中断，最后阶段：" + (if (stage == null) "unknown" else stage))
        return true
    }

    private fun failPendingScan(status: String) {
        val probe: android.content.SharedPreferences =
            getSharedPreferences("page_probe", Context.MODE_PRIVATE)
        val stage: String = probe.getString("bridge_stage", "unknown") ?: "unknown"
        probe
            .edit()
            .putBoolean("scan_requested", false)
            .remove("scan_return_to_app")
            .putString("scan_source", "bridge_failed")
            .putString("scan_status", status)
            .putLong("scan_finished_at", System.currentTimeMillis())
            .apply()
        BridgeKeepAliveService.stop(this)
        DiagnosticReport.mark(this, "scan_recovered", "last=" + stage)
    }

    private fun card(): LinearLayout {
        val card: LinearLayout = LinearLayout(this)
        card.setOrientation(LinearLayout.HORIZONTAL)
        card.setGravity(Gravity.CENTER_VERTICAL)
        card.setPadding(dp(15), dp(13), dp(15), dp(13))
        card.setBackground(roundRect(Color.WHITE, 16))
        card.setElevation(dp(1).toFloat())
        return card
    }

    private fun compactButton(
        label: String,
        click: View.OnClickListener,
        primary: Boolean,
    ): Button {
        val button: Button = Button(this)
        button.setText(label)
        button.setAllCaps(false)
        button.setTextSize(14f)
        button.setTypeface(Typeface.DEFAULT, Typeface.BOLD)
        button.setTextColor(if (primary) Color.WHITE else ORANGE)
        button.setBackgroundTintList(
            ColorStateList.valueOf(if (primary) ORANGE else Color.rgb(255, 238, 230))
        )
        button.setMinWidth(0)
        button.setMinHeight(0)
        button.setPadding(dp(8), 0, dp(8), 0)
        button.setElevation(0f)
        button.setStateListAnimator(null)
        button.setOnClickListener(click)
        return button
    }

    private fun mediaButton(
        label: String,
        icon: MediaIcon.Kind,
        click: View.OnClickListener,
        primary: Boolean,
    ): ImageButton {
        val button: ImageButton = ImageButton(this)
        button.setContentDescription(label)
        button.setTooltipText(label)
        button.setImageDrawable(
            MediaIcon(icon, if (primary) Color.WHITE else INK, dp(if (primary) 28 else 24))
        )
        button.setScaleType(ImageView.ScaleType.CENTER)
        button.setPadding(0, 0, 0, 0)
        button.setBackground(
            RippleDrawable(
                ColorStateList.valueOf(if (primary) 0x33ffffff else 0x11000000),
                roundRect(if (primary) ORANGE else Color.TRANSPARENT, 40),
                roundRect(Color.WHITE, 40),
            )
        )
        button.setElevation(0f)
        button.setStateListAnimator(null)
        button.setOnClickListener(click)
        return button
    }

    private fun text(value: String, size: Int, color: Int, style: Int): TextView {
        val view: TextView = TextView(this)
        view.setText(value)
        view.setTextSize(size.toFloat())
        view.setTextColor(color)
        view.setTypeface(Typeface.DEFAULT, style)
        return view
    }

    private fun capsuleRipple(fill: Int, stroke: Int, radiusDp: Int): RippleDrawable =
        RippleDrawable(
            ColorStateList.valueOf(0x14000000),
            roundRect(fill, radiusDp, stroke),
            roundRect(Color.WHITE, radiusDp),
        )

    private class MaxHeightScrollView(
        context: Context,
        private val maxHeightPx: Int,
    ) : ScrollView(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val mode = MeasureSpec.getMode(heightMeasureSpec)
            val size = MeasureSpec.getSize(heightMeasureSpec)
            val targetHeight =
                if (mode == MeasureSpec.UNSPECIFIED) maxHeightPx else Math.min(size, maxHeightPx)
            super.onMeasure(
                widthMeasureSpec,
                MeasureSpec.makeMeasureSpec(targetHeight, MeasureSpec.AT_MOST),
            )
        }
    }

    private fun roundRect(fill: Int, radiusDp: Int): GradientDrawable {
        val drawable: GradientDrawable = GradientDrawable()
        drawable.setColor(fill)
        drawable.setCornerRadius(dp(radiusDp).toFloat())
        return drawable
    }

    private fun roundTopRect(fill: Int, radiusDp: Int): GradientDrawable {
        val drawable: GradientDrawable = GradientDrawable()
        drawable.setColor(fill)
        val radius: Float = dp(radiusDp).toFloat()
        drawable.setCornerRadii(floatArrayOf(radius, radius, radius, radius, 0f, 0f, 0f, 0f))
        return drawable
    }

    private fun roundRect(fill: Int, radiusDp: Int, stroke: Int): GradientDrawable {
        val drawable: GradientDrawable = roundRect(fill, radiusDp)
        drawable.setStroke(dp(1), stroke)
        return drawable
    }

    private fun matchWrap(): LinearLayout.LayoutParams {
        return LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
    }

    private fun cardParams(): LinearLayout.LayoutParams {
        val params: LinearLayout.LayoutParams = matchWrap()
        params.setMargins(0, 0, 0, dp(10))
        return params
    }

    private fun dp(value: Int): Int {
        return Math.round(value * getResources().getDisplayMetrics().density)
    }

    protected override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            dismissRevealTap = false
            revealDownX = event.rawX
            revealDownY = event.rawY
            revealedItem?.let { opened ->
                val bounds = Rect()
                opened.getGlobalVisibleRect(bounds)
                if (!bounds.contains(event.rawX.toInt(), event.rawY.toInt())) {
                    opened.close()
                    dismissRevealTap = true
                }
            }
        } else if (event.actionMasked == MotionEvent.ACTION_MOVE) {
            val slop = ViewConfiguration.get(this).scaledTouchSlop
            if (kotlin.math.abs(event.rawX - revealDownX) > slop ||
                kotlin.math.abs(event.rawY - revealDownY) > slop) dismissRevealTap = false
        } else if (event.actionMasked == MotionEvent.ACTION_UP && dismissRevealTap) {
            // The first outside tap closes the actions without playing a different row.
            val cancel = MotionEvent.obtain(event)
            cancel.action = MotionEvent.ACTION_CANCEL
            super.dispatchTouchEvent(cancel)
            cancel.recycle()
            dismissRevealTap = false
            return true
        }
        return super.dispatchTouchEvent(event)
    }

    protected override fun onResume() {
        super.onResume()
        resumed = true
        BridgeReturn.onResumed(this)
        if (isNotificationListenerEnabled) {
            DedaoSessionListener.ensureConnected(this)
            handler.postDelayed(
                {
                    if (
                        (resumed &&
                            isNotificationListenerEnabled &&
                            !DedaoSessionListener.isConnected)
                    ) {
                        DedaoSessionListener.repairBinding(this)
                    }
                },
                1_500L,
            )
            handler.postDelayed(Runnable({ this.renderPermissions() }), 800L)
        }
        handler.removeCallbacks(mediaPoll)
        handler.post(mediaPoll)
        refreshCachedResults()
        if (
            getSharedPreferences("page_probe", Context.MODE_PRIVATE)
                .getBoolean("scan_requested", false)
        ) {
            if (recoverStalledScanIfNeeded(false)) {
                refreshCachedResults()
                return
            }
            handler.removeCallbacks(scanPoll)
            handler.post(scanPoll)
            return
        }
        if (!externalAction && !autoSyncStarted) {
            val finishedAt: Long =
                getSharedPreferences("page_probe", Context.MODE_PRIVATE)
                    .getLong("scan_success_at", 0L)
            if (
                finishedAt == 0L || System.currentTimeMillis() - finishedAt > AUTO_REFRESH_AFTER_MS
            ) {
                handler.postDelayed(Runnable({ this.requestPageScan() }), 350)
            }
            autoSyncStarted = true
        }
    }

    protected override fun onPause() {
        revealedItem?.close()
        resumed = false
        handler.removeCallbacks(mediaPoll)
        super.onPause()
    }

    protected override fun onDestroy() {
        if (visibleActivity.get() == this) visibleActivity.clear()
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    companion object {
        fun onRequestStopped() {
            val activity = visibleActivity.get() ?: return
            ++activity.directSkipGeneration
            ++activity.toggleGeneration
            ++activity.monitorWaitGeneration
            activity.pendingContinuousStart = false
            activity.switchingToTitle = ""
            activity.setTransportEnabled(true)
        }

        fun onExternalPlaybackSelected() {
            val activity = visibleActivity.get() ?: return
            ++activity.toggleGeneration
            ++activity.monitorWaitGeneration
            activity.pendingContinuousStart = false
            activity.cancelPendingPlaybackSwitch()
        }

        private var visibleActivity: WeakReference<MainActivity> = WeakReference<MainActivity>(null)
        private val ORANGE: Int = Color.rgb(255, 106, 42)
        private val INK: Int = Color.rgb(29, 31, 36)
        private val SUMMARY_INK: Int = Color.rgb(75, 79, 88)
        private val MUTED: Int = Color.rgb(112, 116, 126)
        private val PAGE: Int = Color.rgb(250, 250, 250)
        private val SOFT_ORANGE: Int = Color.rgb(255, 247, 242)
        private val ACTIVE_ORANGE_BG: Int = Color.rgb(255, 243, 236)
        private val SHEET_SELECTED_BG: Int = 0xFFFFF4ED.toInt()
        private val SHEET_OPTION_BG: Int = 0xFFF8F9FA.toInt()
        private val ACTIVE_ORANGE_BORDER: Int = Color.rgb(255, 184, 153)
        private val ACTIVE_SUBTITLE: Int = Color.rgb(168, 92, 58)
        private val TAB_URGENT_BG: Int = 0xFFFFF4EC.toInt()
        private val TAB_URGENT_BORDER: Int = 0xFFFFD5BE.toInt()
        private val TAB_NEUTRAL_BORDER: Int = 0xFFE5E7EB.toInt()
        private val TAB_ZERO_INK: Int = 0xFF9CA3AF.toInt()
        private val CHIP_GRAY_BORDER: Int = Color.rgb(226, 228, 232)
        private val BADGE_ORANGE_BG: Int = Color.rgb(255, 228, 212)
        private val BADGE_GRAY_BG: Int = Color.rgb(242, 243, 245)
        private val UNDO_BAR_DARK_BG: Int = Color.argb(238, 34, 37, 44)
        private val UNDO_ACCENT_ORANGE: Int = Color.rgb(255, 148, 88)
        private val HANDLE_GRAY: Int = Color.rgb(220, 223, 228)
        private val LINE: Int = Color.rgb(232, 233, 236)
        private val MEDIUM_TYPEFACE: Typeface =
            Typeface.create("sans-serif-medium", Typeface.NORMAL)
        private val UNDO_TOAST_DURATION_MS: Long = 3_000L
        private val AUTO_REFRESH_AFTER_MS: Long = 10 * 60 * 1_000L
        private val BRIDGE_SCAN_TIMEOUT_MS: Long = 55_000L

        fun captureCurrentScreen(): Bitmap? {
            val activity: MainActivity? = visibleActivity.get()
            if (activity == null || activity!!.isFinishing() || activity!!.isDestroyed())
                return null
            val decor: View = activity!!.getWindow().getDecorView()
            if (decor.getWidth() <= 0 || decor.getHeight() <= 0) return null
            try {
                val full: Bitmap =
                    Bitmap.createBitmap(
                        decor.getWidth(),
                        decor.getHeight(),
                        Bitmap.Config.ARGB_8888,
                    )
                decor.draw(Canvas(full))
                val statusBarId: Int =
                    activity!!.getResources().getIdentifier("status_bar_height", "dimen", "android")
                val navigationBarId: Int =
                    activity!!
                        .getResources()
                        .getIdentifier("navigation_bar_height", "dimen", "android")
                val top: Int =
                    if (statusBarId == 0) 0
                    else activity!!.getResources().getDimensionPixelSize(statusBarId)
                val bottom: Int =
                    if (navigationBarId == 0) 0
                    else activity!!.getResources().getDimensionPixelSize(navigationBarId)
                val contentHeight: Int = full.getHeight() - top - bottom
                if (top > 0 && contentHeight > 0) {
                    val content: Bitmap =
                        Bitmap.createBitmap(full, 0, top, full.getWidth(), contentHeight)
                    full.recycle()
                    return content
                }
                return full
            } catch (ignored: Exception) {
                return null
            }
        }
    }
}
