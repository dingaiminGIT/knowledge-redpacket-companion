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
        val eligible = SortAndFilterPolicy.filterEligiblePool(
            source = all,
            hideCompleted = true,
            hideIgnored = true,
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

        // When selected course drops to 0 (e.g. 课程F hidden by 隐藏不听), gracefully falls back to 全部课程.
        assertEquals(SortAndFilterPolicy.ALL_COURSES, SortAndFilterPolicy.resolveCourseFilter("课程F", snapshot))
        assertEquals("课程B", SortAndFilterPolicy.resolveCourseFilter("课程B", snapshot))
    }

    @Test
    fun summaryTextFormatsConciseCountsAndSyncNotice() {
        val items = listOf(
            item("1", "课程A", 100L, "12月30日"),
            item("2", "课程A", 200L, "12月31日"),
            item("3", "课程B", 300L, "1月6日"),
        )
        assertEquals("共 3 讲 · 今明到期 2", SortAndFilterPolicy.summaryText(items, ::remaining))
        assertEquals("共 3 讲 · 今明到期 2 · 部分待确认", SortAndFilterPolicy.summaryText(items, ::remaining, "部分待确认"))
        assertEquals("共 0 讲", SortAndFilterPolicy.summaryText(emptyList(), ::remaining))
        assertEquals("共 0 讲 · 刷新未完成", SortAndFilterPolicy.summaryText(emptyList(), ::remaining, "刷新未完成"))
        assertEquals("3 讲", SortAndFilterPolicy.countLabel(items.size))
        assertEquals("今明到期 2", SortAndFilterPolicy.urgentChipLabel(2, urgentOnly = false))
        assertEquals("✓ 今明 2", SortAndFilterPolicy.urgentChipLabel(2, urgentOnly = true))
        assertEquals("✓ 今明 0", SortAndFilterPolicy.urgentChipLabel(0, urgentOnly = true))
    }

    @Test
    fun urgentOnlyFilterLinksCoursesCountsAndPrimaryButton() {
        val aToday = item("a1", "贾行家", claimedAt = 100L, expiresOn = "12月30日") // 0d
        val aLater = item("a2", "贾行家", claimedAt = 200L, expiresOn = "1月4日") // 5d
        val bTomorrow = item("b1", "王路", claimedAt = 150L, expiresOn = "12月31日") // 1d
        val cLater = item("c1", "蔡钰", claimedAt = 300L, expiresOn = "1月5日") // 6d
        val dUnknown = item("d1", "刘勃", claimedAt = 400L, expiresOn = "") // null
        val expired = item("e1", "过期课", claimedAt = 50L, expiresOn = "12月28日") // -2d

        val source = listOf(aToday, aLater, bTomorrow, cLater, dUnknown, expired)

        val urgentPool = SortAndFilterPolicy.filterEligiblePool(
            source = source,
            hideCompleted = false,
            hideIgnored = false,
            ignoredKeys = emptySet(),
            removedKeys = emptySet(),
            urgentOnly = true,
            remainingDays = ::remaining,
        )
        assertEquals(listOf("a1", "b1"), urgentPool.map { it.id })
        assertEquals(2, SortAndFilterPolicy.countUrgent(source, ::remaining))

        val urgentSnapshot = SortAndFilterPolicy.summarizeCourses(urgentPool, remainingDays = ::remaining)
        assertEquals(2, urgentSnapshot.totalCount)
        assertEquals(2, urgentSnapshot.totalUrgentCount)
        assertEquals(listOf("贾行家", "王路"), urgentSnapshot.courses.map { it.course })
        assertEquals(listOf(1, 1), urgentSnapshot.courses.map { it.count })

        // Selected course with no urgent items falls back to 全部课程; course with urgent item stays selected.
        assertEquals(SortAndFilterPolicy.ALL_COURSES, SortAndFilterPolicy.resolveCourseFilter("蔡钰", urgentSnapshot))
        assertEquals("贾行家", SortAndFilterPolicy.resolveCourseFilter("贾行家", urgentSnapshot))

        // Primary button reflects urgent-only displayed count.
        assertEquals(
            ListeningPolicy.PrimaryButtonState("从头连续播放 · 2 条", true),
            ListeningPolicy.primaryButtonState(busy = false, displayedCount = urgentPool.size, totalCount = source.size),
        )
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
