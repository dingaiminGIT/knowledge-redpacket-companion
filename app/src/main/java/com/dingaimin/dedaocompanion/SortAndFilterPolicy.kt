package com.dingaimin.dedaocompanion

object SortAndFilterPolicy {
    const val SORT_URGENT = 0
    const val SORT_NEWEST = 1
    const val SORT_CUSTOM = 2

    const val ALL_COURSES = "全部课程"

    enum class ListTab(val label: String) {
        PENDING("待听"),
        URGENT("今明"),
        COMPLETED("已学"),
        DISMISSED("不听"),
    }

    data class TabCounts(
        val pending: Int,
        val urgent: Int,
        val completed: Int,
        val dismissed: Int,
    ) {
        val totalValid: Int
            get() = pending + completed + dismissed

        fun countFor(tab: ListTab): Int =
            when (tab) {
                ListTab.PENDING -> pending
                ListTab.URGENT -> urgent
                ListTab.COMPLETED -> completed
                ListTab.DISMISSED -> dismissed
            }
    }

    data class SortOption(
        val id: Int,
        val title: String,
        val subtitle: String,
    )

    val SORT_OPTIONS: List<SortOption> = listOf(
        SortOption(
            id = SORT_URGENT,
            title = "临期优先",
            subtitle = "按到期日从近到远，同天最早领取在前",
        ),
        SortOption(
            id = SORT_NEWEST,
            title = "最新领取优先",
            subtitle = "刚领取的红包排在最前面",
        ),
        SortOption(
            id = SORT_CUSTOM,
            title = "自定义顺序",
            subtitle = "按手动调整的播放顺序排列",
        ),
    )

    fun sortOption(sortOrder: Int): SortOption =
        SORT_OPTIONS.firstOrNull { it.id == sortOrder } ?: SORT_OPTIONS.first()

    /**
     * One-time idempotent migration from legacy 4-option sort_order
     * (0=最新领取, 1=最早领取, 2=自定义, 3=临期优先)
     * to v2 3-option sort_order
     * (0=临期优先, 1=最新领取优先, 2=自定义顺序).
     */
    fun migrateSortOrder(savedSortOrder: Int?, alreadyMigrated: Boolean): Int {
        if (alreadyMigrated) {
            return savedSortOrder?.takeIf { it in SORT_URGENT..SORT_CUSTOM } ?: SORT_URGENT
        }
        if (savedSortOrder == null) return SORT_URGENT
        return when (savedSortOrder) {
            0 -> SORT_NEWEST
            1, 3 -> SORT_URGENT
            2 -> SORT_CUSTOM
            else -> SORT_URGENT
        }
    }

    /**
     * Valid non-expired items not in removedKeys.
     */
    private fun validNonExpired(
        source: List<RedPacketItem>?,
        removedKeys: Set<String>,
        remainingDays: (RedPacketItem) -> Long?,
    ): List<RedPacketItem> =
        source.orEmpty().filter { item ->
            val key = QueuePolicy.stableKey(item)
            val days = remainingDays(item)
            key !in removedKeys && (days == null || days >= 0L)
        }

    /**
     * Count all 4 positive views across ALL valid non-expired items (independent of course filter):
     * - PENDING: !completed && key !in ignoredKeys
     * - URGENT: subset of PENDING with remainingDays in 0L..1L
     * - COMPLETED: completed && key !in ignoredKeys
     * - DISMISSED: key in ignoredKeys
     */
    fun countTabs(
        source: List<RedPacketItem>?,
        ignoredKeys: Set<String>,
        removedKeys: Set<String> = emptySet(),
        remainingDays: (RedPacketItem) -> Long?,
    ): TabCounts {
        var pending = 0
        var urgent = 0
        var completed = 0
        var dismissed = 0
        for (item in validNonExpired(source, removedKeys, remainingDays)) {
            val key = QueuePolicy.stableKey(item)
            when {
                key in ignoredKeys -> dismissed++
                item.completed -> completed++
                else -> {
                    pending++
                    val days = remainingDays(item)
                    if (days != null && days in 0L..1L) urgent++
                }
            }
        }
        return TabCounts(
            pending = pending,
            urgent = urgent,
            completed = completed,
            dismissed = dismissed,
        )
    }

    /**
     * Filter valid non-expired items into the selected positive view before course filtering.
     */
    fun filterByTab(
        source: List<RedPacketItem>?,
        tab: ListTab,
        ignoredKeys: Set<String>,
        removedKeys: Set<String> = emptySet(),
        remainingDays: (RedPacketItem) -> Long?,
    ): List<RedPacketItem> =
        validNonExpired(source, removedKeys, remainingDays).filter { item ->
            val key = QueuePolicy.stableKey(item)
            when (tab) {
                ListTab.PENDING -> !item.completed && key !in ignoredKeys
                ListTab.URGENT -> {
                    val days = remainingDays(item)
                    !item.completed && key !in ignoredKeys && days != null && days in 0L..1L
                }
                ListTab.COMPLETED -> item.completed && key !in ignoredKeys
                ListTab.DISMISSED -> key in ignoredKeys
            }
        }

    fun tabLabel(tab: ListTab, counts: TabCounts): String =
        "${tab.label} ${counts.countFor(tab)}"

    fun countUrgent(
        items: List<RedPacketItem>,
        remainingDays: (RedPacketItem) -> Long?,
    ): Int =
        items.count { item ->
            val days = remainingDays(item)
            days != null && days in 0L..1L
        }

    fun togglePinnedCourse(current: List<String>, course: String): List<String> {
        val trimmed = course.trim()
        if (trimmed.isEmpty() || trimmed == ALL_COURSES) return current
        val normalized = normalizePinnedCourses(current)
        return if (trimmed in normalized) {
            normalized.filterNot { it == trimmed }
        } else {
            normalized + trimmed
        }
    }

    fun normalizePinnedCourses(courses: Iterable<String>): List<String> {
        val seen = linkedSetOf<String>()
        for (course in courses) {
            val trimmed = course.trim()
            if (trimmed.isNotEmpty() && trimmed != ALL_COURSES) {
                seen.add(trimmed)
            }
        }
        return seen.toList()
    }

    /**
     * Pure-Kotlin JSON string array encoder for ui_preferences["pinned_courses"],
     * compatible with standard JSON parsers and pure JVM unit tests.
     */
    fun encodePinnedCourses(courses: List<String>): String {
        val normalized = normalizePinnedCourses(courses)
        if (normalized.isEmpty()) return "[]"
        val sb = StringBuilder("[")
        normalized.forEachIndexed { index, course ->
            if (index > 0) sb.append(',')
            sb.append('"')
            for (ch in course) {
                when (ch) {
                    '"' -> sb.append("\\\"")
                    '\\' -> sb.append("\\\\")
                    '\b' -> sb.append("\\b")
                    '\u000C' -> sb.append("\\f")
                    '\n' -> sb.append("\\n")
                    '\r' -> sb.append("\\r")
                    '\t' -> sb.append("\\t")
                    else -> {
                        if (ch.code < 0x20) {
                            sb.append("\\u")
                            sb.append(ch.code.toString(16).padStart(4, '0'))
                        } else {
                            sb.append(ch)
                        }
                    }
                }
            }
            sb.append('"')
        }
        sb.append(']')
        return sb.toString()
    }

    /**
     * Pure-Kotlin JSON string array decoder for ui_preferences["pinned_courses"].
     * Preserves pin order, trims & deduplicates entries, and safely ignores malformed input.
     */
    fun decodePinnedCourses(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        val text = raw.trim()
        if (text.length < 2 || text.first() != '[' || text.last() != ']') return emptyList()
        val result = linkedSetOf<String>()
        var i = 1
        val end = text.length - 1
        while (i < end) {
            while (i < end && text[i].isWhitespace()) i++
            if (i >= end) break
            if (text[i] != '"') return emptyList()
            i++
            val token = StringBuilder()
            var closed = false
            while (i < end) {
                val ch = text[i++]
                if (ch == '"') {
                    closed = true
                    break
                }
                if (ch == '\\') {
                    if (i >= end) return emptyList()
                    when (val esc = text[i++]) {
                        '"' -> token.append('"')
                        '\\' -> token.append('\\')
                        '/' -> token.append('/')
                        'b' -> token.append('\b')
                        'f' -> token.append('\u000C')
                        'n' -> token.append('\n')
                        'r' -> token.append('\r')
                        't' -> token.append('\t')
                        'u' -> {
                            if (i + 4 > end) return emptyList()
                            val hex = text.substring(i, i + 4)
                            val code = hex.toIntOrNull(16) ?: return emptyList()
                            token.append(code.toChar())
                            i += 4
                        }
                        else -> return emptyList()
                    }
                } else {
                    token.append(ch)
                }
            }
            if (!closed) return emptyList()
            val trimmed = token.toString().trim()
            if (trimmed.isNotEmpty() && trimmed != ALL_COURSES) {
                result.add(trimmed)
            }
            while (i < end && text[i].isWhitespace()) i++
            if (i < end) {
                if (text[i] != ',') return emptyList()
                i++
                while (i < end && text[i].isWhitespace()) i++
                if (i >= end) return emptyList()
            }
        }
        return result.toList()
    }

    data class CourseSummary(
        val course: String,
        val count: Int,
        val urgentCount: Int,
        val earliestRemaining: Long,
        val earliestClaimedAt: Long,
        val pinned: Boolean = false,
    )

    data class CourseFilterSnapshot(
        val totalCount: Int,
        val totalUrgentCount: Int,
        val courses: List<CourseSummary>,
    )

    /**
     * Summarize courses from the effective eligible pool (before course filter).
     * Pinned courses are placed first (in pin order), followed by unpinned courses
     * ordered by count descending, earliestRemaining ascending, earliestClaimedAt ascending.
     */
    fun summarizeCourses(
        eligiblePool: List<RedPacketItem>,
        pinnedCourses: List<String> = emptyList(),
        remainingDays: (RedPacketItem) -> Long?,
    ): CourseFilterSnapshot {
        val pinnedOrder = linkedMapOf<String, Int>()
        normalizePinnedCourses(pinnedCourses).forEachIndexed { idx, name ->
            pinnedOrder[name] = idx
        }
        val grouped = linkedMapOf<String, MutableList<RedPacketItem>>()
        var totalUrgent = 0
        for (item in eligiblePool) {
            val days = remainingDays(item)
            if (days != null && days in 0L..1L) totalUrgent++
            if (item.course.isNotBlank()) {
                grouped.getOrPut(item.course) { mutableListOf() }.add(item)
            }
        }
        val summaries = grouped.map { (course, items) ->
            var urgent = 0
            var earliestRem = Long.MAX_VALUE
            var earliestClaim = Long.MAX_VALUE
            for (item in items) {
                val days = remainingDays(item)
                if (days != null && days >= 0L) {
                    if (days <= 1L) urgent++
                    if (days < earliestRem) earliestRem = days
                }
                if (item.claimedAtSeconds < earliestClaim) {
                    earliestClaim = item.claimedAtSeconds
                }
            }
            CourseSummary(
                course = course,
                count = items.size,
                urgentCount = urgent,
                earliestRemaining = earliestRem,
                earliestClaimedAt = earliestClaim,
                pinned = course in pinnedOrder,
            )
        }.sortedWith(
            compareBy<CourseSummary> { if (it.pinned) 0 else 1 }
                .thenBy { pinnedOrder[it.course] ?: Int.MAX_VALUE }
                .thenByDescending { it.count }
                .thenBy { it.earliestRemaining }
                .thenBy { it.earliestClaimedAt }
                .thenBy { it.course }
        )
        return CourseFilterSnapshot(
            totalCount = eligiblePool.size,
            totalUrgentCount = totalUrgent,
            courses = summaries,
        )
    }

    fun resolveCourseFilter(selectedCourse: String?, snapshot: CourseFilterSnapshot): String {
        val candidate = selectedCourse?.takeUnless { it.isBlank() } ?: ALL_COURSES
        if (candidate == ALL_COURSES) return ALL_COURSES
        return if (snapshot.courses.any { it.course == candidate && it.count > 0 }) candidate else ALL_COURSES
    }

    fun selectedCourseCount(selectedCourse: String, snapshot: CourseFilterSnapshot): Int =
        if (selectedCourse == ALL_COURSES) snapshot.totalCount
        else snapshot.courses.firstOrNull { it.course == selectedCourse }?.count ?: 0

    /**
     * Unified 3-mode sorting used identically for both displayedItems and playOrder.
     * Under SORT_URGENT (0) and SORT_NEWEST (1), items belonging to pinnedCourses are placed
     * ahead of unpinned items, while each group strictly obeys the active sort rule.
     * Under SORT_CUSTOM (2), the user's manual custom order is respected verbatim.
     */
    fun sort(
        items: List<RedPacketItem>,
        sortOrder: Int,
        customOrderKeys: List<String> = emptyList(),
        pinnedCourses: Set<String> = emptySet(),
        remainingDays: (RedPacketItem) -> Long?,
    ): List<RedPacketItem> =
        when (sortOrder) {
            SORT_NEWEST -> items.sortedWith(
                compareBy<RedPacketItem> { if (it.course in pinnedCourses) 0 else 1 }
                    .thenByDescending { it.claimedAtSeconds }
            )
            SORT_CUSTOM -> {
                val newestBase = items.sortedByDescending { it.claimedAtSeconds }
                QueuePolicy.applyCustomOrder(newestBase, customOrderKeys)
            }
            else -> items.sortedWith(
                compareBy<RedPacketItem> { if (it.course in pinnedCourses) 0 else 1 }
                    .thenBy { item ->
                        remainingDays(item)?.takeIf { it >= 0L } ?: Long.MAX_VALUE
                    }
                    .thenBy { it.claimedAtSeconds }
            )
        }

    fun filterAndSort(
        eligiblePool: List<RedPacketItem>,
        selectedCourse: String?,
        sortOrder: Int,
        customOrderKeys: List<String> = emptyList(),
        pinnedCourses: Set<String> = emptySet(),
        remainingDays: (RedPacketItem) -> Long?,
    ): List<RedPacketItem> {
        val course = selectedCourse?.takeUnless { it.isBlank() } ?: ALL_COURSES
        val scoped = if (course == ALL_COURSES) eligiblePool
        else eligiblePool.filter { it.course == course }
        return sort(scoped, sortOrder, customOrderKeys, pinnedCourses, remainingDays)
    }

    fun countLabel(total: Int): String = "$total 讲"
}
