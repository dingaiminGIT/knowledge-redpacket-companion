package com.dingaimin.dedaocompanion

import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Test

class SortAndFilterPolicyTest {
    private val confirmed = LocalDate.of(2026, 12, 25)
    private val today = LocalDate.of(2026, 12, 30)

    private fun remaining(item: RedPacketItem): Long? =
        ExpiryPolicy.remaining(item.expiresOn, confirmed, today)

    private fun item(
        id: String,
        course: String,
        claimedAt: Long,
        expiresOn: String = "",
        completed: Boolean = false,
    ): RedPacketItem =
        RedPacketItem(
            id = id,
            type = 65,
            course = course,
            title = "标题-$id",
            deepLink = "",
            audioId = "audio-$id",
            claimedAtSeconds = claimedAt,
            completed = completed,
            expiresOn = expiresOn,
        )

    @Test
    fun legacySortOrderMigratesOnceAndIsIdempotent() {
        // Fresh install defaults to 0 (临期优先).
        assertEquals(SortAndFilterPolicy.SORT_URGENT, SortAndFilterPolicy.migrateSortOrder(null, false))
        // Legacy 0 (最新领取) -> new 1 (最新领取优先).
        assertEquals(SortAndFilterPolicy.SORT_NEWEST, SortAndFilterPolicy.migrateSortOrder(0, false))
        // Legacy 1 (最早领取, owner phone) & legacy 3 (临期优先) -> new 0 (临期优先).
        assertEquals(SortAndFilterPolicy.SORT_URGENT, SortAndFilterPolicy.migrateSortOrder(1, false))
        assertEquals(SortAndFilterPolicy.SORT_URGENT, SortAndFilterPolicy.migrateSortOrder(3, false))
        // Legacy 2 (自定义) -> new 2 (自定义顺序).
        assertEquals(SortAndFilterPolicy.SORT_CUSTOM, SortAndFilterPolicy.migrateSortOrder(2, false))
        // Unknown legacy value falls back safely to 0.
        assertEquals(SortAndFilterPolicy.SORT_URGENT, SortAndFilterPolicy.migrateSortOrder(99, false))

        // Already migrated: idempotent, never re-maps 0 <-> 1.
        assertEquals(SortAndFilterPolicy.SORT_URGENT, SortAndFilterPolicy.migrateSortOrder(0, true))
        assertEquals(SortAndFilterPolicy.SORT_NEWEST, SortAndFilterPolicy.migrateSortOrder(1, true))
        assertEquals(SortAndFilterPolicy.SORT_CUSTOM, SortAndFilterPolicy.migrateSortOrder(2, true))
        assertEquals(SortAndFilterPolicy.SORT_URGENT, SortAndFilterPolicy.migrateSortOrder(3, true))
        assertEquals(SortAndFilterPolicy.SORT_URGENT, SortAndFilterPolicy.migrateSortOrder(null, true))
    }

    @Test
    fun urgentSortOrdersByRemainingDaysAndBreaksSameDayTiesByEarliestClaimed() {
        val todayLate = item("today-late", "课程A", claimedAt = 500L, expiresOn = "12月30日")
        val todayEarly = item("today-early", "课程B", claimedAt = 100L, expiresOn = "12月30日")
        val tomorrowLate = item("tmrw-late", "课程A", claimedAt = 600L, expiresOn = "12月31日")
        val tomorrowEarly = item("tmrw-early", "课程C", claimedAt = 200L, expiresOn = "12月31日")
        val nextWeek = item("next-week", "课程A", claimedAt = 50L, expiresOn = "1月6日")
        val unknownLate = item("unknown-late", "课程B", claimedAt = 900L, expiresOn = "")
        val unknownEarly = item("unknown-early", "课程B", claimedAt = 300L, expiresOn = "")

        val input = listOf(unknownLate, nextWeek, tomorrowLate, todayLate, unknownEarly, todayEarly, tomorrowEarly)
        val sorted = SortAndFilterPolicy.sort(input, SortAndFilterPolicy.SORT_URGENT, remainingDays = ::remaining)

        assertEquals(
            listOf("today-early", "today-late", "tmrw-early", "tmrw-late", "next-week", "unknown-early", "unknown-late"),
            sorted.map { it.id },
        )
    }

    @Test
    fun newestAndCustomSortAreUnifiedForDisplayAndPlayback() {
        val a = item("a", "课程A", claimedAt = 100L, expiresOn = "12月30日")
        val b = item("b", "课程A", claimedAt = 300L, expiresOn = "1月5日")
        val c = item("c", "课程A", claimedAt = 200L, expiresOn = "12月31日")
        val d = item("d", "课程A", claimedAt = 400L, expiresOn = "1月10日")
        val pool = listOf(a, b, c, d)

        val newest = SortAndFilterPolicy.filterAndSort(
            eligiblePool = pool,
            selectedCourse = SortAndFilterPolicy.ALL_COURSES,
            sortOrder = SortAndFilterPolicy.SORT_NEWEST,
            remainingDays = ::remaining,
        )
        assertEquals(listOf("d", "b", "c", "a"), newest.map { it.id })

        // Custom order puts [c, a] first; unranked [d, b] append at end by claimedAtSeconds descending.
        val custom = SortAndFilterPolicy.filterAndSort(
            eligiblePool = pool,
            selectedCourse = SortAndFilterPolicy.ALL_COURSES,
            sortOrder = SortAndFilterPolicy.SORT_CUSTOM,
            customOrderKeys = listOf(QueuePolicy.stableKey(c), QueuePolicy.stableKey(a)),
            remainingDays = ::remaining,
        )
        assertEquals(listOf("c", "a", "d", "b"), custom.map { it.id })
    }

    @Test
    fun courseSummariesReflectEffectivePoolAndSortByCountThenUrgencyThenClaimed() {
        val a1 = item("a1", "课程A", claimedAt = 300L, expiresOn = "1月4日")
        val a2 = item("a2", "课程A", claimedAt = 200L, expiresOn = "1月5日")
        val a3Done = item("a3", "课程A", claimedAt = 100L, expiresOn = "12月30日", completed = true)
        val b1 = item("b1", "课程B", claimedAt = 400L, expiresOn = "12月31日") // tomorrow (1d)
        val b2 = item("b2", "课程B", claimedAt = 500L, expiresOn = "1月3日")
        val c1 = item("c1", "课程C", claimedAt = 150L, expiresOn = "12月31日") // tomorrow (1d), earlier claimed than B
        val c2 = item("c2", "课程C", claimedAt = 600L, expiresOn = "1月4日")
        val d1 = item("d1", "课程D", claimedAt = 50L, expiresOn = "12月30日") // today (0d)
        val d2 = item("d2", "课程D", claimedAt = 60L, expiresOn = "1月2日")
        val d3 = item("d3", "课程D", claimedAt = 70L, expiresOn = "1月3日")
        val expired = item("exp", "课程E", claimedAt = 10L, expiresOn = "12月28日")
        val ignored = item("ign", "课程F", claimedAt = 800L, expiresOn = "1月2日")

        val all = listOf(a1, a2, a3Done, b1, b2, c1, c2, d1, d2, d3, expired, ignored)
        val eligible = SortAndFilterPolicy.filterByTab(
            source = all,
            tab = SortAndFilterPolicy.ListTab.PENDING,
            ignoredKeys = setOf(QueuePolicy.stableKey(ignored)),
            removedKeys = emptySet(),
            remainingDays = ::remaining,
        )
        val snapshot = SortAndFilterPolicy.summarizeCourses(eligible, remainingDays = ::remaining)

        assertEquals(9, snapshot.totalCount)
        assertEquals(3, snapshot.totalUrgentCount) // d1 (today), b1 (tomorrow), c1 (tomorrow)
        // Expected course order:
        // 1) 课程D (3讲)
        // 2) 课程C (2讲, earliestRemaining=1, earliestClaimedAt=150)
        // 3) 课程B (2讲, earliestRemaining=1, earliestClaimedAt=400)
        // 4) 课程A (2讲, earliestRemaining=5)
        assertEquals(listOf("课程D", "课程C", "课程B", "课程A"), snapshot.courses.map { it.course })
        assertEquals(listOf(3, 2, 2, 2), snapshot.courses.map { it.count })
        assertEquals(listOf(1, 1, 1, 0), snapshot.courses.map { it.urgentCount })

        // Selecting a course matches the exact count reported in CourseSummary.
        val courseBItems = SortAndFilterPolicy.filterAndSort(
            eligiblePool = eligible,
            selectedCourse = "课程B",
            sortOrder = SortAndFilterPolicy.SORT_URGENT,
            remainingDays = ::remaining,
        )
        assertEquals(2, courseBItems.size)
        assertEquals(2, SortAndFilterPolicy.selectedCourseCount("课程B", snapshot))
        assertEquals(9, SortAndFilterPolicy.selectedCourseCount(SortAndFilterPolicy.ALL_COURSES, snapshot))

        // When selected course drops to 0 (e.g. 课程F is in DISMISSED), gracefully falls back to 全部课程.
        assertEquals(SortAndFilterPolicy.ALL_COURSES, SortAndFilterPolicy.resolveCourseFilter("课程F", snapshot))
        assertEquals("课程B", SortAndFilterPolicy.resolveCourseFilter("课程B", snapshot))
    }

    @Test
    fun fourPositiveTabsPartitionValidItemsAndRestoreUpdatesCountsImmediately() {
        val pendingToday = item("p-today", "贾行家", claimedAt = 100L, expiresOn = "12月30日") // 0d
        val pendingTomorrow = item("p-tmrw", "王路", claimedAt = 150L, expiresOn = "12月31日") // 1d
        val pendingLater = item("p-later", "贾行家", claimedAt = 200L, expiresOn = "1月5日") // 6d
        val pendingUnknown = item("p-unknown", "刘勃", claimedAt = 250L, expiresOn = "") // null
        val completedToday = item("c-today", "贾行家", claimedAt = 300L, expiresOn = "12月30日", completed = true)
        val completedLater = item("c-later", "蔡钰", claimedAt = 350L, expiresOn = "1月6日", completed = true)
        val dismissedPendingToday = item("d-pending", "王路", claimedAt = 400L, expiresOn = "12月30日")
        val dismissedCompletedLater = item("d-done", "蔡钰", claimedAt = 450L, expiresOn = "1月6日", completed = true)
        val expiredPending = item("exp-p", "过期课", claimedAt = 10L, expiresOn = "12月28日")
        val expiredCompleted = item("exp-c", "过期课", claimedAt = 20L, expiresOn = "12月29日", completed = true)
        val expiredDismissed = item("exp-d", "过期课", claimedAt = 30L, expiresOn = "12月29日")
        val removedPending = item("rem-p", "已移除", claimedAt = 40L, expiresOn = "1月2日")

        val source = listOf(
            pendingToday,
            pendingTomorrow,
            pendingLater,
            pendingUnknown,
            completedToday,
            completedLater,
            dismissedPendingToday,
            dismissedCompletedLater,
            expiredPending,
            expiredCompleted,
            expiredDismissed,
            removedPending,
        )
        val ignoredKeys = setOf(
            QueuePolicy.stableKey(dismissedPendingToday),
            QueuePolicy.stableKey(dismissedCompletedLater),
            QueuePolicy.stableKey(expiredDismissed),
        )
        val removedKeys = setOf(QueuePolicy.stableKey(removedPending))

        val counts = SortAndFilterPolicy.countTabs(source, ignoredKeys, removedKeys, ::remaining)
        assertEquals(4, counts.pending)
        assertEquals(2, counts.urgent) // only pendingToday & pendingTomorrow (excludes completedToday & dismissedPendingToday)
        assertEquals(2, counts.completed) // completedToday & completedLater (excludes dismissedCompletedLater & expired)
        assertEquals(2, counts.dismissed) // dismissedPendingToday & dismissedCompletedLater (excludes expiredDismissed)
        assertEquals(8, counts.totalValid)

        assertEquals("待听 4", SortAndFilterPolicy.tabLabel(SortAndFilterPolicy.ListTab.PENDING, counts))
        assertEquals("今明 2", SortAndFilterPolicy.tabLabel(SortAndFilterPolicy.ListTab.URGENT, counts))
        assertEquals("已学 2", SortAndFilterPolicy.tabLabel(SortAndFilterPolicy.ListTab.COMPLETED, counts))
        assertEquals("不听 2", SortAndFilterPolicy.tabLabel(SortAndFilterPolicy.ListTab.DISMISSED, counts))

        assertEquals(
            listOf("p-today", "p-tmrw", "p-later", "p-unknown"),
            SortAndFilterPolicy.filterByTab(source, SortAndFilterPolicy.ListTab.PENDING, ignoredKeys, removedKeys, ::remaining)
                .map { it.id },
        )
        assertEquals(
            listOf("p-today", "p-tmrw"),
            SortAndFilterPolicy.filterByTab(source, SortAndFilterPolicy.ListTab.URGENT, ignoredKeys, removedKeys, ::remaining)
                .map { it.id },
        )
        assertEquals(
            listOf("c-today", "c-later"),
            SortAndFilterPolicy.filterByTab(source, SortAndFilterPolicy.ListTab.COMPLETED, ignoredKeys, removedKeys, ::remaining)
                .map { it.id },
        )
        assertEquals(
            listOf("d-pending", "d-done"),
            SortAndFilterPolicy.filterByTab(source, SortAndFilterPolicy.ListTab.DISMISSED, ignoredKeys, removedKeys, ::remaining)
                .map { it.id },
        )

        // Restoring dismissedPendingToday removes it from DISMISSED and immediately puts it back in PENDING & URGENT.
        val afterRestorePending = ignoredKeys - QueuePolicy.stableKey(dismissedPendingToday)
        val countsAfterRestorePending = SortAndFilterPolicy.countTabs(source, afterRestorePending, removedKeys, ::remaining)
        assertEquals(5, countsAfterRestorePending.pending)
        assertEquals(3, countsAfterRestorePending.urgent)
        assertEquals(2, countsAfterRestorePending.completed)
        assertEquals(1, countsAfterRestorePending.dismissed)
        assertEquals(8, countsAfterRestorePending.totalValid)

        // Restoring dismissedCompletedLater moves it back to COMPLETED and leaves DISMISSED at 0.
        val afterRestoreAll = afterRestorePending - QueuePolicy.stableKey(dismissedCompletedLater)
        val countsAfterRestoreAll = SortAndFilterPolicy.countTabs(source, afterRestoreAll, removedKeys, ::remaining)
        assertEquals(5, countsAfterRestoreAll.pending)
        assertEquals(3, countsAfterRestoreAll.urgent)
        assertEquals(3, countsAfterRestoreAll.completed)
        assertEquals(0, countsAfterRestoreAll.dismissed)
    }

    @Test
    fun courseFilterLinksPerTabAndFallsBackWhenCourseEmptyInTargetTab() {
        val jiaPendingToday = item("jia-1", "贾行家", claimedAt = 100L, expiresOn = "12月30日")
        val jiaPendingLater = item("jia-2", "贾行家", claimedAt = 200L, expiresOn = "1月4日")
        val jiaDone = item("jia-3", "贾行家", claimedAt = 250L, expiresOn = "1月5日", completed = true)
        val wangPendingTomorrow = item("wang-1", "王路", claimedAt = 150L, expiresOn = "12月31日")
        val caiDone = item("cai-1", "蔡钰", claimedAt = 300L, expiresOn = "1月6日", completed = true)
        val liuDismissed = item("liu-1", "刘勃", claimedAt = 400L, expiresOn = "1月2日")

        val source = listOf(jiaPendingToday, jiaPendingLater, jiaDone, wangPendingTomorrow, caiDone, liuDismissed)
        val ignored = setOf(QueuePolicy.stableKey(liuDismissed))

        // Tab counts always reflect ALL valid non-expired items regardless of course selection.
        val tabCounts = SortAndFilterPolicy.countTabs(source, ignored, remainingDays = ::remaining)
        assertEquals(SortAndFilterPolicy.TabCounts(pending = 3, urgent = 2, completed = 2, dismissed = 1), tabCounts)

        // In PENDING: 贾行家 (2), 王路 (1).
        val pendingPool = SortAndFilterPolicy.filterByTab(source, SortAndFilterPolicy.ListTab.PENDING, ignored, remainingDays = ::remaining)
        val pendingCourses = SortAndFilterPolicy.summarizeCourses(pendingPool, remainingDays = ::remaining)
        assertEquals(3, pendingCourses.totalCount)
        assertEquals(listOf("贾行家", "王路"), pendingCourses.courses.map { it.course })
        assertEquals(listOf(2, 1), pendingCourses.courses.map { it.count })

        // In URGENT: 贾行家 (1), 王路 (1). 蔡钰 is not present -> falls back to 全部课程.
        val urgentPool = SortAndFilterPolicy.filterByTab(source, SortAndFilterPolicy.ListTab.URGENT, ignored, remainingDays = ::remaining)
        val urgentCourses = SortAndFilterPolicy.summarizeCourses(urgentPool, remainingDays = ::remaining)
        assertEquals(2, urgentCourses.totalCount)
        assertEquals(listOf("贾行家", "王路"), urgentCourses.courses.map { it.course })
        assertEquals(listOf(1, 1), urgentCourses.courses.map { it.count })
        assertEquals("贾行家", SortAndFilterPolicy.resolveCourseFilter("贾行家", urgentCourses))
        assertEquals(SortAndFilterPolicy.ALL_COURSES, SortAndFilterPolicy.resolveCourseFilter("蔡钰", urgentCourses))

        // In COMPLETED: 贾行家 (1), 蔡钰 (1). 王路 drops to 0 -> falls back to 全部课程; 贾行家 stays selected.
        val completedPool = SortAndFilterPolicy.filterByTab(source, SortAndFilterPolicy.ListTab.COMPLETED, ignored, remainingDays = ::remaining)
        val completedCourses = SortAndFilterPolicy.summarizeCourses(completedPool, remainingDays = ::remaining)
        assertEquals(2, completedCourses.totalCount)
        assertEquals(listOf("贾行家", "蔡钰"), completedCourses.courses.map { it.course })
        assertEquals(listOf(1, 1), completedCourses.courses.map { it.count })
        assertEquals("贾行家", SortAndFilterPolicy.resolveCourseFilter("贾行家", completedCourses))
        assertEquals(SortAndFilterPolicy.ALL_COURSES, SortAndFilterPolicy.resolveCourseFilter("王路", completedCourses))

        // In DISMISSED: 刘勃 (1). 贾行家 drops to 0 -> falls back to 全部课程.
        val dismissedPool = SortAndFilterPolicy.filterByTab(source, SortAndFilterPolicy.ListTab.DISMISSED, ignored, remainingDays = ::remaining)
        val dismissedCourses = SortAndFilterPolicy.summarizeCourses(dismissedPool, remainingDays = ::remaining)
        assertEquals(1, dismissedCourses.totalCount)
        assertEquals(listOf("刘勃"), dismissedCourses.courses.map { it.course })
        assertEquals(SortAndFilterPolicy.ALL_COURSES, SortAndFilterPolicy.resolveCourseFilter("贾行家", dismissedCourses))
        assertEquals("刘勃", SortAndFilterPolicy.resolveCourseFilter("刘勃", dismissedCourses))

        assertEquals("2 讲", SortAndFilterPolicy.countLabel(urgentPool.size))
    }

    @Test
    fun multiplePinnedCoursesLeadInUrgentAndNewestModesWhileCustomRespectsManualOrder() {
        val liuLater = item("liu-5d", "刘勃奇书", claimedAt = 500L, expiresOn = "1月4日") // pinned, 5d, newest claim
        val jiaTomorrow = item("jia-1d", "贾行家", claimedAt = 200L, expiresOn = "12月31日") // pinned, 1d
        val wangToday = item("wang-0d", "王路", claimedAt = 300L, expiresOn = "12月30日") // pinned, 0d
        val wangTomorrowEarly = item("wang-1d-early", "王路", claimedAt = 100L, expiresOn = "12月31日") // pinned, 1d earlier
        val otherToday = item("other-0d", "非置顶课", claimedAt = 50L, expiresOn = "12月30日") // unpinned, 0d
        val otherNewest = item("other-new", "非置顶新课", claimedAt = 900L, expiresOn = "1月8日") // unpinned, newest claim

        val pinned = setOf("刘勃奇书", "贾行家", "王路")
        val pool = listOf(otherToday, liuLater, otherNewest, jiaTomorrow, wangToday, wangTomorrowEarly)

        // 1) SORT_URGENT (0): pinned group first (ordered by remaining ASC, claimedAt ASC), then unpinned group (same rule).
        val urgentSorted = SortAndFilterPolicy.sort(
            items = pool,
            sortOrder = SortAndFilterPolicy.SORT_URGENT,
            pinnedCourses = pinned,
            remainingDays = ::remaining,
        )
        assertEquals(
            listOf("wang-0d", "wang-1d-early", "jia-1d", "liu-5d", "other-0d", "other-new"),
            urgentSorted.map { it.id },
        )

        // 2) SORT_NEWEST (1): pinned group first (ordered by claimedAt DESC), then unpinned group (ordered by claimedAt DESC).
        val newestSorted = SortAndFilterPolicy.sort(
            items = pool,
            sortOrder = SortAndFilterPolicy.SORT_NEWEST,
            pinnedCourses = pinned,
            remainingDays = ::remaining,
        )
        assertEquals(
            listOf("liu-5d", "wang-0d", "jia-1d", "wang-1d-early", "other-new", "other-0d"),
            newestSorted.map { it.id },
        )

        // 3) SORT_CUSTOM (2): completely respects user's manual order, ignoring pinnedCourses.
        val customKeys = listOf(
            QueuePolicy.stableKey(otherToday),
            QueuePolicy.stableKey(otherNewest),
            QueuePolicy.stableKey(jiaTomorrow),
        )
        val customSorted = SortAndFilterPolicy.sort(
            items = pool,
            sortOrder = SortAndFilterPolicy.SORT_CUSTOM,
            customOrderKeys = customKeys,
            pinnedCourses = pinned,
            remainingDays = ::remaining,
        )
        assertEquals(
            listOf("other-0d", "other-new", "jia-1d", "liu-5d", "wang-0d", "wang-1d-early"),
            customSorted.map { it.id },
        )

        // Course picker summary puts pinned courses first in pin order, then unpinned courses by default rule.
        val snapshot = SortAndFilterPolicy.summarizeCourses(
            eligiblePool = pool,
            pinnedCourses = listOf("刘勃奇书", "贾行家", "王路"),
            remainingDays = ::remaining,
        )
        assertEquals(
            listOf("刘勃奇书", "贾行家", "王路", "非置顶课", "非置顶新课"),
            snapshot.courses.map { it.course },
        )
        assertEquals(
            listOf(true, true, true, false, false),
            snapshot.courses.map { it.pinned },
        )
    }

    @Test
    fun pinnedCoursesJsonSerializationAndToggleAreCompatibleAndSafe() {
        val initial = listOf("刘勃·奇书", "贾行家·年度人文课堂2（更新中）", "王路\"深度\"\\课")
        val encoded = SortAndFilterPolicy.encodePinnedCourses(initial)
        assertEquals(initial, SortAndFilterPolicy.decodePinnedCourses(encoded))

        // Order preservation, trimming, deduplication, and ALL_COURSES rejection.
        val messy = SortAndFilterPolicy.encodePinnedCourses(
            listOf("  刘勃  ", "", "全部课程", "贾行家", "刘勃", "王路")
        )
        assertEquals(listOf("刘勃", "贾行家", "王路"), SortAndFilterPolicy.decodePinnedCourses(messy))

        // Toggle adds at end and removes cleanly without disrupting remaining pin order.
        val afterAdd = SortAndFilterPolicy.togglePinnedCourse(listOf("刘勃", "贾行家"), "王路")
        assertEquals(listOf("刘勃", "贾行家", "王路"), afterAdd)
        val afterRemove = SortAndFilterPolicy.togglePinnedCourse(afterAdd, "贾行家")
        assertEquals(listOf("刘勃", "王路"), afterRemove)
        assertEquals(afterRemove, SortAndFilterPolicy.togglePinnedCourse(afterRemove, SortAndFilterPolicy.ALL_COURSES))

        // Safe handling of null, blank, empty array, and malformed JSON.
        assertEquals(emptyList<String>(), SortAndFilterPolicy.decodePinnedCourses(null))
        assertEquals(emptyList<String>(), SortAndFilterPolicy.decodePinnedCourses(""))
        assertEquals(emptyList<String>(), SortAndFilterPolicy.decodePinnedCourses("[]"))
        assertEquals(emptyList<String>(), SortAndFilterPolicy.decodePinnedCourses("{bad"))
        assertEquals(emptyList<String>(), SortAndFilterPolicy.decodePinnedCourses("[123]"))
        assertEquals(emptyList<String>(), SortAndFilterPolicy.decodePinnedCourses("[\"unterminated"))
        // Escaped unicode round-trip compatibility with org.json / standard JSON parsers.
        assertEquals(listOf("刘勃"), SortAndFilterPolicy.decodePinnedCourses("[\"\\u5218\\u52c3\"]"))
    }
}
