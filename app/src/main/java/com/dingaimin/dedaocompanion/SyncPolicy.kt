package com.dingaimin.dedaocompanion

import java.time.LocalDate

object SyncPolicy {
    enum class Outcome(val source: String) {
        COMPLETE("authenticated_bridge"), EMPTY("bridge_empty"),
        PARTIAL("bridge_partial"), FAILED("bridge_failed")
    }

    data class Snapshot(val outcome: Outcome, val items: List<RedPacketItem>, val stale: Set<String>) {
        val confirmed get() = outcome == Outcome.COMPLETE || outcome == Outcome.EMPTY
    }

    fun merge(
        previous: List<RedPacketItem>,
        incoming: List<RedPacketItem>,
        status: String,
        listComplete: Boolean,
        submitted: Int,
        listCapped: Boolean = false,
        confirmedDate: LocalDate? = null,
        today: LocalDate? = null,
    ): Snapshot {
        val old = previous.associateBy(QueuePolicy::stableKey)
        val validList = listComplete && submitted == incoming.size
        val cleanWindow = (listComplete || listCapped) && submitted == incoming.size
        if (status == "empty" && cleanWindow && submitted == 0)
            return Snapshot(Outcome.EMPTY, emptyList(), emptySet())
        if (status !in setOf("complete", "partial") || incoming.isEmpty())
            return Snapshot(Outcome.FAILED, previous, old.keys)
        val stale = mutableSetOf<String>()
        val result = incoming.map { item ->
            val key = QueuePolicy.stableKey(item)
            val cached = old[key]
            if (item.expiresOn.isNotBlank()) return@map item
            stale.add(key)
            if (cached == null || item.claimedAtSeconds <= 0 ||
                cached.claimedAtSeconds != item.claimedAtSeconds) return@map item
            RedPacketItem(item.id, item.type, item.course, item.title, item.deepLink,
                item.audioId, item.claimedAtSeconds, item.completed, cached.expiresOn)
        }.toMutableList()
        if (!cleanWindow) {
            val loaded = result.map(QueuePolicy::stableKey).toSet()
            previous.filter { prev ->
                if (QueuePolicy.stableKey(prev) in loaded) return@filter false
                val days = if (confirmedDate != null && today != null) {
                    ExpiryPolicy.remaining(prev.expiresOn, confirmedDate, today)
                } else null
                days == null || days >= 0L
            }.forEach {
                result.add(it)
                stale.add(QueuePolicy.stableKey(it))
            }
        }
        val full = (status == "complete" && validList && stale.isEmpty()) ||
            (listCapped && submitted == incoming.size && stale.isEmpty())
        return Snapshot(if (full) Outcome.COMPLETE else Outcome.PARTIAL, result, stale)
    }

    data class KnownExpiry(val expiresOn: String, val claimedAtSeconds: Long)

    /**
     * Build a lightweight cache of verified, non-expired expiry dates keyed by audioId
     * so the bridge page can skip redundant /player/info requests for unchanged grants.
     */
    fun buildKnownExpiryMap(
        items: List<RedPacketItem>,
        confirmedDate: LocalDate?,
        today: LocalDate,
        staleKeys: Set<String> = emptySet(),
    ): Map<String, KnownExpiry> {
        if (confirmedDate == null || confirmedDate > today) return emptyMap()
        val result = linkedMapOf<String, KnownExpiry>()
        for (item in items) {
            if (item.audioId.isBlank() || item.expiresOn.isBlank()) continue
            if (QueuePolicy.stableKey(item) in staleKeys) continue
            val days = ExpiryPolicy.remaining(item.expiresOn, confirmedDate, today)
            if (days == null || days < 0L) continue
            result[item.audioId] = KnownExpiry(item.expiresOn.trim(), item.claimedAtSeconds)
        }
        return result
    }
}
