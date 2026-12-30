package com.dingaimin.dedaocompanion

import java.time.LocalDate
import java.time.MonthDay
import java.time.temporal.ChronoUnit

object ListeningPolicy {
    fun index(items: List<RedPacketItem>, key: String): Int =
        items.indices.singleOrNull { QueuePolicy.stableKey(items[it]) == key } ?: -1

    fun titleIndex(items: List<RedPacketItem>, title: String?): Int =
        if (title.isNullOrBlank()) -1 else items.indices.singleOrNull { items[it].title == title } ?: -1

    // null = no reliable match, size = normal queue end. Never advance a stale cursor.
    fun successor(items: List<RedPacketItem>, current: Int, key: String, title: String): Int? {
        if (current !in items.indices || index(items, key) != current ||
            titleIndex(items, title) != current) return null
        return current + 1
    }

    fun snapshot(saved: List<RedPacketItem>, browsing: List<RedPacketItem>, pinned: Boolean) =
        if (pinned) saved else browsing

    fun reconcile(saved: List<RedPacketItem>, rights: List<RedPacketItem>, playing: String): List<RedPacketItem> {
        val live = rights.associateBy(QueuePolicy::stableKey)
        return saved.mapNotNull {
            val key = QueuePolicy.stableKey(it)
            live[key] ?: it.takeIf { key == playing }
        }
    }

    fun restore(saved: List<RedPacketItem>, available: List<RedPacketItem>, removed: Set<String>) =
        saved + available.filter { QueuePolicy.stableKey(it) in removed && index(saved, QueuePolicy.stableKey(it)) < 0 }

    fun acceptsSnapshot(sameTitleAsBefore: Boolean, startedAt: Long, reportedAt: Long) =
        !sameTitleAsBefore || reportedAt > 0 && reportedAt >= startedAt

    fun needsPlayWake(state: Int?): Boolean =
        state == null || state == STATE_NONE || state == STATE_STOPPED || state == STATE_PAUSED

    fun canSendPlay(
        pending: Boolean,
        expired: Boolean,
        attempts: Int,
        lastAttemptAt: Long,
        now: Long,
    ): Boolean {
        if (!pending || expired || attempts >= MAX_PLAY_ATTEMPTS) return false
        return attempts <= 0 || lastAttemptAt <= 0L || now - lastAttemptAt >= PLAY_THROTTLE_MS
    }

    fun shouldResetPendingScanOnBridgeReturn(scanRequested: Boolean, result: String?): Boolean =
        scanRequested && result == "failed"

    private val INITIAL_BRIDGE_STAGES = setOf(
        "",
        "scan_requested",
        "server_listening",
        "page_loaded",
        "page_script_started",
        "js_bridge_ready",
    )

    /**
     * Detect when a cold-started Dedao splash screen swallowed the initial bridge deep link
     * (no list fetch progress after COLD_START_RETRY_MS) and allow strictly one silent retry
     * per scan_attempt_id.
     */
    fun shouldRetryColdStartBridge(
        scanRequested: Boolean,
        scanSource: String?,
        attemptId: String?,
        retriedAttemptId: String?,
        bridgeStage: String?,
        scanStartedAt: Long,
        stageAt: Long,
        now: Long,
    ): Boolean {
        if (!scanRequested || scanSource != "bridge_pending") return false
        if (attemptId.isNullOrBlank() || attemptId == retriedAttemptId) return false
        if (scanStartedAt <= 0L || now - scanStartedAt < COLD_START_RETRY_MS) return false
        val stage = bridgeStage.orEmpty().trim()
        if (stage !in INITIAL_BRIDGE_STAGES) return false
        val anchor = if (stageAt > scanStartedAt) stageAt else scanStartedAt
        return now - anchor >= COLD_START_RETRY_MS
    }

    enum class PreviewQueueAction { KEEP, REPLACE_WITH_DISPLAYED, CLEAR }

    /**
     * Decide whether the idle top player preview queue should be refreshed to the first valid
     * displayed item after a refresh confirms the current queued item is gone or expired.
     * Never disturbs active playback, in-flight switches, or still-valid items.
     */
    fun decidePreviewQueueAfterRefresh(
        isPlaying: Boolean,
        isSwitching: Boolean,
        currentItem: RedPacketItem?,
        validItems: List<RedPacketItem>,
        displayedItems: List<RedPacketItem>,
        remainingDays: (RedPacketItem) -> Long?,
    ): PreviewQueueAction {
        if (isPlaying || isSwitching) return PreviewQueueAction.KEEP
        val currentStillValid = currentItem != null &&
            validItems.firstOrNull { QueuePolicy.stableKey(it) == QueuePolicy.stableKey(currentItem) }
                ?.let { match ->
                    val days = remainingDays(match)
                    days == null || days >= 0L
                } == true
        if (currentStillValid) return PreviewQueueAction.KEEP
        return when {
            displayedItems.isNotEmpty() -> PreviewQueueAction.REPLACE_WITH_DISPLAYED
            currentItem != null -> PreviewQueueAction.CLEAR
            else -> PreviewQueueAction.KEEP
        }
    }

    enum class DismissAction { PLAY_NEXT, PREVIEW_NEXT, STOP_AND_CLEAR }

    data class DismissPlan(
        val action: DismissAction,
        val nextItem: RedPacketItem?,
        val updatedQueue: List<RedPacketItem>,
        val nextIndex: Int,
    )

    /**
     * Plan the transition when marking the current item as "不听" (not-listen):
     * - If a valid non-ignored item follows the current position:
     *   - Playing -> PLAY_NEXT (immediately switch & keep playing)
     *   - Paused/idle -> PREVIEW_NEXT (silently advance top preview without starting audio)
     * - If no valid successor remains -> STOP_AND_CLEAR.
     */
    fun planDismissCurrent(
        queue: List<RedPacketItem>,
        currentKey: String,
        ignoredKeys: Set<String>,
        isPlaying: Boolean,
    ): DismissPlan {
        val effectiveIgnored = if (currentKey.isBlank()) ignoredKeys else ignoredKeys + currentKey
        val currentIndex = if (currentKey.isBlank()) -1 else index(queue, currentKey)
        val nextItem =
            if (currentIndex >= 0) {
                (currentIndex + 1 until queue.size)
                    .asSequence()
                    .map { queue[it] }
                    .firstOrNull { QueuePolicy.stableKey(it) !in effectiveIgnored }
            } else {
                queue.firstOrNull { QueuePolicy.stableKey(it) !in effectiveIgnored }
            }
        if (nextItem == null) {
            return DismissPlan(
                action = DismissAction.STOP_AND_CLEAR,
                nextItem = null,
                updatedQueue = emptyList(),
                nextIndex = -1,
            )
        }
        val updatedQueue = queue.filterNot { QueuePolicy.stableKey(it) in effectiveIgnored }
        val nextIndex = index(updatedQueue, QueuePolicy.stableKey(nextItem))
        if (nextIndex < 0) {
            return DismissPlan(
                action = DismissAction.STOP_AND_CLEAR,
                nextItem = null,
                updatedQueue = emptyList(),
                nextIndex = -1,
            )
        }
        return DismissPlan(
            action = if (isPlaying) DismissAction.PLAY_NEXT else DismissAction.PREVIEW_NEXT,
            nextItem = nextItem,
            updatedQueue = updatedQueue,
            nextIndex = nextIndex,
        )
    }

    fun resumeIndex(items: List<RedPacketItem>, key: String, confirmed: String, retry: Boolean): Int =
        if (key.isBlank() || (!retry && key != confirmed)) -1 else index(items, key)

    data class PrimaryButtonState(val text: String, val enabled: Boolean)

    fun primaryButtonState(
        busy: Boolean,
        displayedCount: Int,
        totalCount: Int,
        tab: SortAndFilterPolicy.ListTab = SortAndFilterPolicy.ListTab.PENDING,
    ): PrimaryButtonState =
        when {
            busy -> PrimaryButtonState("正在切换…", false)
            totalCount <= 0 -> PrimaryButtonState("刷新有效红包", true)
            tab == SortAndFilterPolicy.ListTab.DISMISSED ->
                if (displayedCount > 0) PrimaryButtonState("点上方「恢复」可回到待听", false)
                else PrimaryButtonState("暂无不听内容", false)
            tab == SortAndFilterPolicy.ListTab.COMPLETED ->
                if (displayedCount > 0) PrimaryButtonState("从头重听 · $displayedCount 条", true)
                else PrimaryButtonState("暂无有效期内已学内容", false)
            tab == SortAndFilterPolicy.ListTab.URGENT ->
                if (displayedCount > 0) PrimaryButtonState("从头连续播放 · $displayedCount 条", true)
                else PrimaryButtonState("今明暂无到期内容", false)
            else ->
                if (displayedCount > 0) PrimaryButtonState("从头连续播放 · $displayedCount 条", true)
                else PrimaryButtonState("暂无待听内容", false)
        }

    enum class Signal { PLAYING, PAUSED, STOPPED, ERROR, OTHER }
    enum class Result { WAIT, ADVANCE, RETRY }
    data class Evidence(val request: Long, val key: String, val at: Long, val position: Long)

    fun decide(signal: Signal, request: Long, key: String, now: Long, raw: Long,
               duration: Long, evidence: Evidence?, active: Boolean, consumed: Long): Result {
        if (!active || request <= 0 || key.isBlank() || consumed == request) return Result.WAIT
        if (signal == Signal.ERROR) return Result.RETRY
        if (signal != Signal.PAUSED && signal != Signal.STOPPED) return Result.WAIT
        if (evidence == null || evidence.request != request || evidence.key != key ||
            now - evidence.at !in 0L..15_000L || duration <= 3000) return Result.WAIT
        // A reset to zero after a real near-end report is common. A seek back is different.
        val position = if (raw == 0L) evidence.position else raw
        return if (position in (duration - 3000)..(duration + 3000)) Result.ADVANCE else Result.WAIT
    }

    fun expired(now: Long, deadline: Long, limit: Long): Boolean =
        deadline <= now || deadline - now > limit

    fun guardLoss(now: Long, deadline: Long, pending: Boolean, lastSeen: Long): String? =
        when {
            pending && expired(now, deadline, OPEN_MS) -> "切换超时，请重试"
            !pending && now - lastSeen !in 0L..SESSION_MS -> "播放会话已断开，请重试"
            else -> null
        }

    const val OPEN_MS = 12_000L
    const val SESSION_MS = 45_000L
    const val COLD_START_RETRY_MS = 4_800L
    const val PLAY_THROTTLE_MS = 1_000L
    const val MAX_PLAY_ATTEMPTS = 3
    private const val STATE_NONE = 0
    private const val STATE_STOPPED = 1
    private const val STATE_PAUSED = 2
}

object ExpiryPolicy {
    private val date = Regex("""(?:(\d{4})年)?(\d{1,2})月(\d{1,2})日""")

    fun remaining(value: String, confirmed: LocalDate?, today: LocalDate): Long? {
        if (confirmed == null || confirmed > today) return null
        val parts = date.matchEntire(value.trim())?.groupValues ?: return null
        val md = runCatching { MonthDay.of(parts[2].toInt(), parts[3].toInt()) }.getOrNull() ?: return null
        val year = parts[1].toIntOrNull() ?: (confirmed.year + if (md < MonthDay.from(confirmed)) 1 else 0)
        if (!md.isValidYear(year)) return null
        val end = md.atYear(year)
        // A yearless date is only meaningful near a confirmed grant.
        if (parts[1].isBlank() && ChronoUnit.DAYS.between(confirmed, end) !in 0L..90L) return null
        return ChronoUnit.DAYS.between(today, end)
    }

    fun label(value: String, days: Long?) = when {
        value.isBlank() -> "日期待确认"
        days == null || days < 0 -> "$value · 待确认"
        days == 0L -> "今天到期"
        days == 1L -> "明天到期"
        else -> "${value}到期"
    }

    fun browse(items: List<RedPacketItem>, urgent: Boolean, days: (RedPacketItem) -> Long?) =
        if (!urgent) items else items.sortedBy { days(it)?.takeIf { d -> d >= 0 } ?: Long.MAX_VALUE }
}
