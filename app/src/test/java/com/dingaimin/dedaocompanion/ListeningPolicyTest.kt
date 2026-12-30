package com.dingaimin.dedaocompanion

import com.dingaimin.dedaocompanion.ListeningPolicy.Evidence
import com.dingaimin.dedaocompanion.ListeningPolicy.Result
import com.dingaimin.dedaocompanion.ListeningPolicy.Signal
import org.junit.Assert.*
import org.junit.Test

class ListeningPolicyTest {
    private fun item(id: String, title: String = id, type: Int = 65) =
        RedPacketItem(id, type, "course$id", title, "", "audio$id", 123L, false)
    private val order = listOf(item("a"), item("b"), item("c"))
    private val key = QueuePolicy.stableKey(order.first())

    @Test fun browsingNeverReplacesOwnedQueue() {
        val visible = order.drop(1).reversed()
        for (browse in listOf(visible, emptyList())) {
            val queue = ListeningPolicy.snapshot(order, browse, true)
            assertEquals("b", queue[ListeningPolicy.successor(queue, 0, key, "a")!!].id)
            assertEquals(browse, ListeningPolicy.snapshot(order, browse, false))
        }
    }

    @Test fun cannotAdvanceFromMissingOrMismatchedCursor() {
        assertNull(ListeningPolicy.successor(order.drop(1), 0, key, "a"))
        assertNull(ListeningPolicy.successor(order, 1, key, "a"))
        assertNull(ListeningPolicy.successor(order, 0, key, "b"))
        assertNull(ListeningPolicy.successor(order, 0, key, ""))
        assertNull(ListeningPolicy.successor(order, -1, key, "a"))
    }

    @Test fun lastItemIsNotAmbiguous() {
        assertEquals(3, ListeningPolicy.successor(order, 2, QueuePolicy.stableKey(order.last()), "c"))
    }

    @Test fun duplicateTitleNeedsExplicitIdentity() {
        val same = listOf(item("1", "开篇"), item("2", "开篇"))
        val second = QueuePolicy.stableKey(same[1])
        assertEquals("audio2", same[ListeningPolicy.index(same, second)].audioId)
        assertEquals(-1, ListeningPolicy.titleIndex(same, "开篇"))
        assertNull(ListeningPolicy.successor(same, 1, second, "开篇"))
    }

    @Test fun keyIncludesProductTypeAndRejectsDuplicates() {
        val same = listOf(item("a"), item("a", "other", 66))
        assertEquals(0, ListeningPolicy.index(same, key))
        assertEquals(-1, ListeningPolicy.index(same + item("a"), key))
    }

    @Test fun resumeRequiresConfirmedOrFailedTargetStillInSnapshot() {
        assertEquals(2, ListeningPolicy.resumeIndex(order.reversed(), key, key, false))
        assertEquals(-1, ListeningPolicy.resumeIndex(order, key, "old", false))
        assertEquals(0, ListeningPolicy.resumeIndex(order, key, "", true))
        assertEquals(-1, ListeningPolicy.resumeIndex(order.drop(1), key, key, true))
    }

    private val seen = Evidence(4L, key, 1000L, 711000L)
    private fun decision(signal: Signal = Signal.PAUSED, raw: Long = 712000L,
                         evidence: Evidence? = seen, active: Boolean = true,
                         consumed: Long = 3L, now: Long = 1400L, duration: Long = 713000L) =
        ListeningPolicy.decide(signal, 4L, key, now, raw, duration, evidence, active, consumed)

    @Test fun finalSecondSurvivesShortReconnect() {
        assertEquals(Result.ADVANCE, decision(now = 16000))
        assertEquals(Result.ADVANCE, decision(Signal.STOPPED, 0))
    }

    @Test fun staleOrFutureEvidenceCannotRearm() {
        assertEquals(Result.WAIT, decision(now = 16001))
        assertEquals(Result.WAIT, decision(now = 900))
        assertEquals(Result.WAIT, decision(evidence = null))
    }

    @Test fun wrongItemOrGenerationCannotRearm() {
        assertEquals(Result.WAIT, decision(evidence = seen.copy(key = "b")))
        assertEquals(Result.WAIT, decision(evidence = seen.copy(request = 3)))
    }

    @Test fun oncePerRequestAndManualPauseWins() {
        assertEquals(Result.ADVANCE, decision())
        assertEquals(Result.WAIT, decision(consumed = 4))
        assertEquals(Result.WAIT, decision(active = false))
    }

    @Test fun errorsAndNoneNeverComplete() {
        assertEquals(Result.RETRY, decision(Signal.ERROR))
        assertEquals(Result.RETRY, decision(Signal.ERROR, evidence = null))
        assertEquals(Result.WAIT, decision(Signal.OTHER))
        assertEquals(Result.WAIT, decision(Signal.PLAYING))
    }

    @Test fun extrapolationAndBackwardSeekCannotComplete() {
        assertEquals(Result.WAIT, decision(raw = 700000, evidence = seen.copy(position = 700000)))
        assertEquals(Result.WAIT, decision(raw = 2000))
        assertEquals(Result.WAIT, decision(raw = 0, evidence = seen.copy(position = 10000)))
        assertEquals(Result.WAIT, decision(raw = -1))
        assertEquals(Result.WAIT, decision(raw = 0, duration = 0))
    }

    @Test fun deadlineNeverExtendsOnRebind() {
        assertNull(ListeningPolicy.guardLoss(12999, 13000, true, 0))
        assertNotNull(ListeningPolicy.guardLoss(13000, 13000, true, 12999))
        assertNotNull(ListeningPolicy.guardLoss(0, 13000, true, 0))
    }

    @Test fun orphanedSessionExpiresWhileHealthySessionStays() {
        assertNull(ListeningPolicy.guardLoss(50000, 1000, false, 5000))
        assertNotNull(ListeningPolicy.guardLoss(50001, 1000, false, 5000))
        assertNotNull(ListeningPolicy.guardLoss(0, 1000, false, 5000))
    }

    @Test fun rightsChangePreservesCurrentButRemovesRevokedSuccessor() {
        val saved = listOf(order[0], order[2], order[1])
        val result = ListeningPolicy.reconcile(saved, listOf(order[1]), key)
        assertEquals(listOf(order[0], order[1]), result)
        assertEquals(listOf(order[0]), ListeningPolicy.reconcile(saved, emptyList(), key))
        assertEquals(saved, ListeningPolicy.reconcile(saved, order, key))
    }

    @Test fun restoringDoesNotResetListeningOrderOrDuplicateItems() {
        val snapshot = order.takeLast(2).reversed()
        val restored = ListeningPolicy.restore(snapshot, order, setOf(key))
        assertEquals(listOf("c", "b", "a"), restored.map { it.id })
        assertEquals(restored, ListeningPolicy.restore(restored, order, setOf(key)))
    }

    @Test fun timeoutKeepsRetryTargetButYieldsToUnrelatedSelection() {
        assertFalse(PlaybackOwnershipPolicy.shouldYield("b", "", "a", "a", retry = true))
        assertTrue(PlaybackOwnershipPolicy.shouldYield("b", "", "a", "c", retry = true))
        assertTrue(PlaybackOwnershipPolicy.shouldYield("b", "", "a", "a", true, true))
    }

    @Test fun previousPlayingSnapshotDoesNotConfirmNewSameTitleOpen() {
        assertFalse(ListeningPolicy.acceptsSnapshot(true, 200, 100))
        assertFalse(ListeningPolicy.acceptsSnapshot(true, 200, 0))
        assertTrue(ListeningPolicy.acceptsSnapshot(true, 200, 201))
        assertTrue(ListeningPolicy.acceptsSnapshot(false, 200, 0))
    }

    @Test fun wakeableStatesIncludePausedStoppedAndNoneWithoutFreshDeadlock() {
        assertTrue(ListeningPolicy.needsPlayWake(null))
        assertTrue(ListeningPolicy.needsPlayWake(0)) // STATE_NONE
        assertTrue(ListeningPolicy.needsPlayWake(1)) // STATE_STOPPED
        assertTrue(ListeningPolicy.needsPlayWake(2)) // STATE_PAUSED
        assertFalse(ListeningPolicy.needsPlayWake(3)) // STATE_PLAYING
        assertFalse(ListeningPolicy.needsPlayWake(6)) // STATE_BUFFERING
        assertFalse(ListeningPolicy.needsPlayWake(7)) // STATE_ERROR
        assertFalse(ListeningPolicy.needsPlayWake(8)) // STATE_CONNECTING
        // Same-title stale PAUSED snapshot: playing confirmation stays blocked, wake play is allowed.
        assertFalse(ListeningPolicy.acceptsSnapshot(true, 500, 100))
        assertTrue(ListeningPolicy.needsPlayWake(2) && ListeningPolicy.canSendPlay(true, false, 0, 0L, 550L))
    }

    @Test fun playAttemptsThrottleEverySecondUpToThreeTimes() {
        assertTrue(ListeningPolicy.canSendPlay(true, false, 0, 0L, 1000L))
        assertFalse(ListeningPolicy.canSendPlay(true, false, 1, 1000L, 1999L))
        assertTrue(ListeningPolicy.canSendPlay(true, false, 1, 1000L, 2000L))
        assertFalse(ListeningPolicy.canSendPlay(true, false, 2, 2000L, 2500L))
        assertTrue(ListeningPolicy.canSendPlay(true, false, 2, 2000L, 3000L))
        assertFalse(ListeningPolicy.canSendPlay(true, false, 3, 3000L, 9000L))
        assertFalse(ListeningPolicy.canSendPlay(false, false, 0, 0L, 1000L))
        assertFalse(ListeningPolicy.canSendPlay(true, true, 0, 0L, 1000L))
    }

    @Test fun bridgeReturnFailedResetsStalePendingScanLock() {
        assertTrue(ListeningPolicy.shouldResetPendingScanOnBridgeReturn(true, "failed"))
        assertFalse(ListeningPolicy.shouldResetPendingScanOnBridgeReturn(true, "complete"))
        assertFalse(ListeningPolicy.shouldResetPendingScanOnBridgeReturn(false, "failed"))
        assertFalse(ListeningPolicy.shouldResetPendingScanOnBridgeReturn(true, null))
    }

    @Test fun singlePrimaryButtonAdaptsToAllFourViewsAndBusyOrEmptyStates() {
        // Busy always disables with switching copy regardless of tab.
        for (tab in SortAndFilterPolicy.ListTab.values()) {
            assertEquals(
                ListeningPolicy.PrimaryButtonState("正在切换…", false),
                ListeningPolicy.primaryButtonState(busy = true, displayedCount = 8, totalCount = 10, tab = tab),
            )
        }
        // Unsynced / zero valid total always prompts refresh regardless of tab.
        for (tab in SortAndFilterPolicy.ListTab.values()) {
            assertEquals(
                ListeningPolicy.PrimaryButtonState("刷新有效红包", true),
                ListeningPolicy.primaryButtonState(busy = false, displayedCount = 0, totalCount = 0, tab = tab),
            )
        }
        // PENDING
        assertEquals(
            ListeningPolicy.PrimaryButtonState("从头连续播放 · 8 条", true),
            ListeningPolicy.primaryButtonState(busy = false, displayedCount = 8, totalCount = 10, tab = SortAndFilterPolicy.ListTab.PENDING),
        )
        assertEquals(
            ListeningPolicy.PrimaryButtonState("暂无待听内容", false),
            ListeningPolicy.primaryButtonState(busy = false, displayedCount = 0, totalCount = 10, tab = SortAndFilterPolicy.ListTab.PENDING),
        )
        // URGENT
        assertEquals(
            ListeningPolicy.PrimaryButtonState("从头连续播放 · 3 条", true),
            ListeningPolicy.primaryButtonState(busy = false, displayedCount = 3, totalCount = 10, tab = SortAndFilterPolicy.ListTab.URGENT),
        )
        assertEquals(
            ListeningPolicy.PrimaryButtonState("今明暂无到期内容", false),
            ListeningPolicy.primaryButtonState(busy = false, displayedCount = 0, totalCount = 10, tab = SortAndFilterPolicy.ListTab.URGENT),
        )
        // COMPLETED
        assertEquals(
            ListeningPolicy.PrimaryButtonState("从头重听 · 5 条", true),
            ListeningPolicy.primaryButtonState(busy = false, displayedCount = 5, totalCount = 10, tab = SortAndFilterPolicy.ListTab.COMPLETED),
        )
        assertEquals(
            ListeningPolicy.PrimaryButtonState("暂无有效期内已学内容", false),
            ListeningPolicy.primaryButtonState(busy = false, displayedCount = 0, totalCount = 10, tab = SortAndFilterPolicy.ListTab.COMPLETED),
        )
        // DISMISSED
        assertEquals(
            ListeningPolicy.PrimaryButtonState("点上方「恢复」可回到待听", false),
            ListeningPolicy.primaryButtonState(busy = false, displayedCount = 4, totalCount = 10, tab = SortAndFilterPolicy.ListTab.DISMISSED),
        )
        assertEquals(
            ListeningPolicy.PrimaryButtonState("暂无不听内容", false),
            ListeningPolicy.primaryButtonState(busy = false, displayedCount = 0, totalCount = 10, tab = SortAndFilterPolicy.ListTab.DISMISSED),
        )
    }

    @Test fun coldStartBridgeRetriesStrictlyOnceWhenStuckInInitialStage() {
        val threshold = ListeningPolicy.COLD_START_RETRY_MS
        // Stuck at js_bridge_ready past threshold -> retry once.
        assertTrue(
            ListeningPolicy.shouldRetryColdStartBridge(
                scanRequested = true,
                scanSource = "bridge_pending",
                attemptId = "a1",
                retriedAttemptId = null,
                bridgeStage = "js_bridge_ready",
                scanStartedAt = 1_000L,
                stageAt = 1_500L,
                now = 1_500L + threshold,
            )
        )
        // Before threshold -> wait.
        assertFalse(
            ListeningPolicy.shouldRetryColdStartBridge(
                scanRequested = true,
                scanSource = "bridge_pending",
                attemptId = "a1",
                retriedAttemptId = null,
                bridgeStage = "js_bridge_ready",
                scanStartedAt = 1_000L,
                stageAt = 1_500L,
                now = 1_500L + threshold - 1L,
            )
        )
        // Already retried this attempt -> never retry again.
        assertFalse(
            ListeningPolicy.shouldRetryColdStartBridge(
                scanRequested = true,
                scanSource = "bridge_pending",
                attemptId = "a1",
                retriedAttemptId = "a1",
                bridgeStage = "js_bridge_ready",
                scanStartedAt = 1_000L,
                stageAt = 1_500L,
                now = 20_000L,
            )
        )
        // Active fetching or saving stages -> never interrupt.
        for (activeStage in listOf("list_fetching", "query_active", "api_query_complete", "result_received", "result_saved")) {
            assertFalse(
                ListeningPolicy.shouldRetryColdStartBridge(
                    scanRequested = true,
                    scanSource = "bridge_pending",
                    attemptId = "a2",
                    retriedAttemptId = null,
                    bridgeStage = activeStage,
                    scanStartedAt = 1_000L,
                    stageAt = 1_500L,
                    now = 20_000L,
                )
            )
        }
        // Non-bridge scan or inactive -> false.
        assertFalse(
            ListeningPolicy.shouldRetryColdStartBridge(
                scanRequested = false,
                scanSource = "bridge_pending",
                attemptId = "a3",
                retriedAttemptId = null,
                bridgeStage = "",
                scanStartedAt = 1_000L,
                stageAt = 1_000L,
                now = 20_000L,
            )
        )
        assertFalse(
            ListeningPolicy.shouldRetryColdStartBridge(
                scanRequested = true,
                scanSource = "accessibility_fallback",
                attemptId = "a4",
                retriedAttemptId = null,
                bridgeStage = "",
                scanStartedAt = 1_000L,
                stageAt = 1_000L,
                now = 20_000L,
            )
        )
    }

    @Test fun previewQueueAfterRefreshReplacesExpiredWhenIdleAndPreservesPlayingOrValid() {
        val valid1 = RedPacketItem("v1", 65, "课程", "有效1", "", "a1", 100L, false, "1月2日")
        val expiredInStore = RedPacketItem("old", 65, "课程", "已过期", "", "aold", 50L, false, "12月28日")
        val expiredInList = RedPacketItem("v2", 65, "课程", "刚过期", "", "a2", 80L, false, "12月29日")
        val confirmed = java.time.LocalDate.of(2026, 12, 25)
        val today = java.time.LocalDate.of(2026, 12, 30)
        val rem: (RedPacketItem) -> Long? = { ExpiryPolicy.remaining(it.expiresOn, confirmed, today) }

        // Idle + current removed from valid list -> replace with displayedItems[0].
        assertEquals(
            ListeningPolicy.PreviewQueueAction.REPLACE_WITH_DISPLAYED,
            ListeningPolicy.decidePreviewQueueAfterRefresh(
                isPlaying = false,
                isSwitching = false,
                currentItem = expiredInStore,
                validItems = listOf(valid1),
                displayedItems = listOf(valid1),
                remainingDays = rem,
            )
        )
        // Idle + current still in list but remaining < 0 -> replace.
        assertEquals(
            ListeningPolicy.PreviewQueueAction.REPLACE_WITH_DISPLAYED,
            ListeningPolicy.decidePreviewQueueAfterRefresh(
                isPlaying = false,
                isSwitching = false,
                currentItem = expiredInList,
                validItems = listOf(valid1, expiredInList),
                displayedItems = listOf(valid1),
                remainingDays = rem,
            )
        )
        // Currently playing -> never disturb.
        assertEquals(
            ListeningPolicy.PreviewQueueAction.KEEP,
            ListeningPolicy.decidePreviewQueueAfterRefresh(
                isPlaying = true,
                isSwitching = false,
                currentItem = expiredInStore,
                validItems = listOf(valid1),
                displayedItems = listOf(valid1),
                remainingDays = rem,
            )
        )
        // Currently switching -> never disturb.
        assertEquals(
            ListeningPolicy.PreviewQueueAction.KEEP,
            ListeningPolicy.decidePreviewQueueAfterRefresh(
                isPlaying = false,
                isSwitching = true,
                currentItem = expiredInStore,
                validItems = listOf(valid1),
                displayedItems = listOf(valid1),
                remainingDays = rem,
            )
        )
        // Current item is still valid -> keep.
        assertEquals(
            ListeningPolicy.PreviewQueueAction.KEEP,
            ListeningPolicy.decidePreviewQueueAfterRefresh(
                isPlaying = false,
                isSwitching = false,
                currentItem = valid1,
                validItems = listOf(valid1),
                displayedItems = listOf(valid1),
                remainingDays = rem,
            )
        )
        // Idle + expired current + empty displayed -> clear.
        assertEquals(
            ListeningPolicy.PreviewQueueAction.CLEAR,
            ListeningPolicy.decidePreviewQueueAfterRefresh(
                isPlaying = false,
                isSwitching = false,
                currentItem = expiredInStore,
                validItems = emptyList(),
                displayedItems = emptyList(),
                remainingDays = rem,
            )
        )
    }

    @Test fun dismissCurrentAdvancesWhilePlayingPreviewsWhilePausedAndStopsAtEnd() {
        val a = item("a")
        val b = item("b")
        val c = item("c")
        val d = item("d")
        val queue = listOf(a, b, c, d)

        // Playing A -> immediately PLAY_NEXT to B, removing A from updatedQueue.
        val playingPlan = ListeningPolicy.planDismissCurrent(
            queue = queue,
            currentKey = QueuePolicy.stableKey(a),
            ignoredKeys = setOf(QueuePolicy.stableKey(a)),
            isPlaying = true,
        )
        assertEquals(ListeningPolicy.DismissAction.PLAY_NEXT, playingPlan.action)
        assertEquals("b", playingPlan.nextItem?.id)
        assertEquals(listOf("b", "c", "d"), playingPlan.updatedQueue.map { it.id })
        assertEquals(0, playingPlan.nextIndex)

        // Paused on A -> PREVIEW_NEXT to B silently without starting audio.
        val pausedPlan = ListeningPolicy.planDismissCurrent(
            queue = queue,
            currentKey = QueuePolicy.stableKey(a),
            ignoredKeys = setOf(QueuePolicy.stableKey(a)),
            isPlaying = false,
        )
        assertEquals(ListeningPolicy.DismissAction.PREVIEW_NEXT, pausedPlan.action)
        assertEquals("b", pausedPlan.nextItem?.id)
        assertEquals(listOf("b", "c", "d"), pausedPlan.updatedQueue.map { it.id })
        assertEquals(0, pausedPlan.nextIndex)

        // Skips already-ignored B -> jumps directly to C.
        val skipIgnoredPlan = ListeningPolicy.planDismissCurrent(
            queue = queue,
            currentKey = QueuePolicy.stableKey(a),
            ignoredKeys = setOf(QueuePolicy.stableKey(a), QueuePolicy.stableKey(b)),
            isPlaying = true,
        )
        assertEquals(ListeningPolicy.DismissAction.PLAY_NEXT, skipIgnoredPlan.action)
        assertEquals("c", skipIgnoredPlan.nextItem?.id)
        assertEquals(listOf("c", "d"), skipIgnoredPlan.updatedQueue.map { it.id })
        assertEquals(0, skipIgnoredPlan.nextIndex)

        // Dismissing middle item B keeps earlier A in updatedQueue and points nextIndex at C.
        val middlePlan = ListeningPolicy.planDismissCurrent(
            queue = queue,
            currentKey = QueuePolicy.stableKey(b),
            ignoredKeys = setOf(QueuePolicy.stableKey(b)),
            isPlaying = true,
        )
        assertEquals(ListeningPolicy.DismissAction.PLAY_NEXT, middlePlan.action)
        assertEquals("c", middlePlan.nextItem?.id)
        assertEquals(listOf("a", "c", "d"), middlePlan.updatedQueue.map { it.id })
        assertEquals(1, middlePlan.nextIndex)

        // Dismissing last item D -> STOP_AND_CLEAR (no successor).
        val lastPlan = ListeningPolicy.planDismissCurrent(
            queue = queue,
            currentKey = QueuePolicy.stableKey(d),
            ignoredKeys = setOf(QueuePolicy.stableKey(d)),
            isPlaying = true,
        )
        assertEquals(ListeningPolicy.DismissAction.STOP_AND_CLEAR, lastPlan.action)
        assertNull(lastPlan.nextItem)
        assertTrue(lastPlan.updatedQueue.isEmpty())
        assertEquals(-1, lastPlan.nextIndex)

        // Single-item queue -> STOP_AND_CLEAR.
        val singlePlan = ListeningPolicy.planDismissCurrent(
            queue = listOf(a),
            currentKey = QueuePolicy.stableKey(a),
            ignoredKeys = setOf(QueuePolicy.stableKey(a)),
            isPlaying = false,
        )
        assertEquals(ListeningPolicy.DismissAction.STOP_AND_CLEAR, singlePlan.action)
        assertNull(singlePlan.nextItem)
    }
}
