package com.dingaimin.dedaocompanion

import java.time.LocalDate
import org.junit.Assert.*
import org.junit.Test
import com.dingaimin.dedaocompanion.SyncPolicy.Outcome

class SyncPolicyTest {
    private val today = LocalDate.of(2026, 12, 31)
    private fun item(id: String, day: String, claimed: Long = 100) =
        RedPacketItem(id, 65, "course", "开篇", "", "audio$id", claimed, false, day)
    private val old = listOf(item("1", "1月1日"), item("2", "12月31日"))
    private fun merge(items: List<RedPacketItem>, status: String, complete: Boolean = true,
                      count: Int = items.size) = SyncPolicy.merge(old, items, status, complete, count)

    @Test fun partialPageKeepsUnseenEntries() {
        val result = merge(listOf(item("1", "1月2日")), "partial", false)
        assertEquals(Outcome.PARTIAL, result.outcome)
        assertEquals(listOf("1月2日", "12月31日"), result.items.map { it.expiresOn })
        assertFalse(result.confirmed)
        assertTrue(QueuePolicy.stableKey(old[1]) in result.stale)
    }

    @Test fun cappedRefreshPrunesAbsentExpiredItemsWithoutError() {
        val previous = (1..28).map { item(it.toString(), "12月25日") }
        val current = (1..16).map { item(it.toString(), "12月28日") }
        val result = SyncPolicy.merge(previous, current, "partial", false, current.size, listCapped = true)
        assertEquals(Outcome.COMPLETE, result.outcome)
        assertTrue(result.confirmed)
        assertEquals(current, result.items)
        assertTrue(result.stale.isEmpty())
    }

    @Test fun cappedRefreshWithMissingDateStillReusesSameGrantWithoutResurrectingAbsent() {
        val previous = listOf(item("1", "12月31日"), item("2", "12月25日"))
        val current = listOf(item("1", ""))
        val result = SyncPolicy.merge(previous, current, "partial", false, 1, listCapped = true)
        assertEquals(Outcome.PARTIAL, result.outcome)
        assertFalse(result.confirmed)
        assertEquals(listOf("1"), result.items.map { it.id })
        assertEquals("12月31日", result.items.single().expiresOn)
        assertEquals(setOf(QueuePolicy.stableKey(previous[0])), result.stale)
    }

    @Test fun interruptedRefreshKeepsValidUnseenButDropsConfirmedExpired() {
        val previous = listOf(
            item("1", "1月2日"),
            item("2", "12月28日"), // expired before 12/31
            item("3", "1月5日"),   // still valid on 12/31
        )
        val current = listOf(item("1", "1月2日"))
        val result = SyncPolicy.merge(
            previous, current, "partial", false, 1,
            listCapped = false,
            confirmedDate = LocalDate.of(2026, 12, 25),
            today = today,
        )
        assertEquals(Outcome.PARTIAL, result.outcome)
        assertFalse(result.confirmed)
        assertEquals(listOf("1", "3"), result.items.map { it.id })
        assertEquals(setOf(QueuePolicy.stableKey(previous[2])), result.stale)
    }

    @Test fun expiryFailureReusesOnlySameGrant() {
        val result = merge(listOf(item("1", "")), "partial")
        assertEquals("1月1日", result.items.single().expiresOn)
        assertTrue(QueuePolicy.stableKey(old[0]) in result.stale)
        assertFalse(result.confirmed)
        for (claim in listOf(0L, 101L))
            assertEquals("", merge(listOf(item("1", "", claim)), "partial").items.single().expiresOn)
    }

    @Test fun brokenRowsCannotMasqueradeAsComplete() {
        val result = merge(old.take(1), "complete", count = 2)
        assertEquals(2, result.items.size)
        assertEquals(Outcome.PARTIAL, result.outcome)
        assertEquals(Outcome.PARTIAL, merge(listOf(item("1", "")), "complete").outcome)
    }

    @Test fun onlyExplicitCompleteEmptyClearsLibrary() {
        val result = merge(emptyList(), "empty")
        assertTrue(result.confirmed)
        assertTrue(result.items.isEmpty())
        assertEquals(Outcome.EMPTY, result.outcome)
        assertEquals(old, merge(emptyList(), "empty", false).items)
        assertEquals(old, merge(emptyList(), "empty", count = 1).items)
    }

    @Test fun malformedOrFailedResponsesPreserveLastSuccess() {
        for (status in listOf("failed", "complete", "partial", "unknown")) {
            val result = merge(emptyList(), status)
            assertEquals(Outcome.FAILED, result.outcome)
            assertEquals(old, result.items)
            assertFalse(result.confirmed)
        }
    }

    @Test fun fullSnapshotPrunesRevokedRights() {
        val result = merge(old.take(1), "complete")
        assertEquals(Outcome.COMPLETE, result.outcome)
        assertTrue(result.confirmed)
        assertEquals(old.take(1), result.items)
    }

    @Test fun todayTomorrowAndRollover() {
        assertEquals("今天到期", ExpiryPolicy.label("12月31日", ExpiryPolicy.remaining("12月31日", today, today)))
        assertEquals("明天到期", ExpiryPolicy.label("1月1日", ExpiryPolicy.remaining("1月1日", today, today)))
        assertEquals(-1L, ExpiryPolicy.remaining("12月31日", today, today.plusDays(1)))
    }

    @Test fun malformedOrUnknownDatesNeverAppearUrgent() {
        for (input in listOf("", "12月32日", "2月29日", "昨天", "12月30日"))
            assertNull(ExpiryPolicy.remaining(input, today, today))
        assertNull(ExpiryPolicy.remaining("12月31日", null, today))
        assertEquals("日期待确认", ExpiryPolicy.label("", null))
        assertTrue(ExpiryPolicy.label("12月31日", -1).contains("待确认"))
    }

    @Test fun urgencyIsStableAndDoesNotReorderPlayback() {
        val playback = old + listOf(item("3", ""), item("4", "12月31日"))
        val ordered = ExpiryPolicy.browse(playback, true) { ExpiryPolicy.remaining(it.expiresOn, today, today) }
        assertEquals(listOf("2","4","1","3"), ordered.map { it.id })
        assertEquals(listOf("1","2","3","4"), playback.map { it.id })
        assertSame(playback, ExpiryPolicy.browse(playback, false) { 0L })
    }

    @Test fun cappedEmptyEarlyStopConfirmsEmptyLibrary() {
        val result = SyncPolicy.merge(old, emptyList(), "empty", listComplete = false, submitted = 0, listCapped = true)
        assertEquals(Outcome.EMPTY, result.outcome)
        assertTrue(result.confirmed)
        assertTrue(result.items.isEmpty())
    }

    @Test fun knownExpiryMapIncludesOnlyVerifiedUnexpiredEntries() {
        val confirmedDate = LocalDate.of(2026, 12, 30)
        val valid = item("1", "1月2日", claimed = 500L)
        val todayItem = item("2", "12月31日", claimed = 600L)
        val expired = item("3", "12月30日", claimed = 400L)
        val blank = item("4", "", claimed = 700L)
        val stale = item("5", "1月5日", claimed = 800L)

        val map = SyncPolicy.buildKnownExpiryMap(
            items = listOf(valid, todayItem, expired, blank, stale),
            confirmedDate = confirmedDate,
            today = today,
            staleKeys = setOf(QueuePolicy.stableKey(stale)),
        )
        assertEquals(
            mapOf(
                "audio1" to SyncPolicy.KnownExpiry("1月2日", 500L),
                "audio2" to SyncPolicy.KnownExpiry("12月31日", 600L),
            ),
            map,
        )
        assertTrue(SyncPolicy.buildKnownExpiryMap(listOf(valid), null, today).isEmpty())
    }
}
