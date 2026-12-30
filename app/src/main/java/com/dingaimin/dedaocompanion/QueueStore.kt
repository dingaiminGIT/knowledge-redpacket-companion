package com.dingaimin.dedaocompanion

import android.content.Context
import java.util.ArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import org.json.JSONArray
import org.json.JSONObject

object QueueStore {
    private val PREFS: String = "play_queue"
    private val ITEMS: String = "items"
    private val INDEX: String = "index"
    private val ioExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "queue-store-io").apply { isDaemon = true }
    }
    private val saveLock = Any()
    private var memoryItems: List<RedPacketItem>? = null
    private var memoryIndex: Int = 0
    private var memoryGeneration: Long = 0L

    fun save(context: Context, items: List<RedPacketItem>, index: Int) {
        val snapshot = items.toList()
        val generation: Long
        synchronized(saveLock) {
            memoryItems = snapshot
            memoryIndex = index
            generation = ++memoryGeneration
        }
        val app = context.applicationContext
        ioExecutor.execute {
            val array = JSONArray()
            for (item in snapshot) array.put(item.toJson())
            val encoded = array.toString()
            val shouldWrite = synchronized(saveLock) { generation == memoryGeneration }
            if (!shouldWrite) return@execute
            saved.seed(encoded, snapshot)
            app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(ITEMS, encoded)
                .putInt(INDEX, index)
                .apply()
        }
    }

    fun current(context: Context): RedPacketItem? {
        val items: List<RedPacketItem>
        val index: Int
        synchronized(saveLock) {
            val cached = memoryItems
            if (cached != null) {
                items = cached
                index = memoryIndex
            } else {
                items = load(context)
                index = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(INDEX, 0)
            }
        }
        return if (index >= 0 && index < items.size) items[index] else null
    }

    /** Read-only metadata lookup. A media callback never moves the saved cursor. */
    fun findTitle(context: Context, title: String?): RedPacketItem? {
        val items = load(context)
        return items.getOrNull(ListeningPolicy.titleIndex(items, title))
    }

    // Only retain one immutable parse per preference. Re-reading a new JSON string invalidates it.
    private class Parsed {
        private var json: String? = null
        private var values: List<RedPacketItem> = emptyList()
        @Synchronized fun peek(raw: String): List<RedPacketItem>? =
            if (json === raw || json == raw) values else null
        @Synchronized fun seed(raw: String, parsed: List<RedPacketItem>) {
            json = raw
            values = parsed
        }
        @Synchronized fun read(raw: String): List<RedPacketItem> {
            if (json !== raw && json != raw) {
                values = decode(raw)
                json = raw
            }
            return values
        }
    }
    private val saved = Parsed()
    private val rights = Parsed()

    fun peekScannedItems(raw: String): List<RedPacketItem>? {
        if (raw.isEmpty() || raw == "[]") return emptyList()
        return rights.peek(raw)
    }

    fun readScannedItems(raw: String): List<RedPacketItem> {
        if (raw.isEmpty() || raw == "[]") return emptyList()
        return rights.read(raw)
    }

    fun seedScannedItems(raw: String, items: List<RedPacketItem>) {
        rights.seed(raw, items.toList())
    }

    fun loadScannedItemsAsync(raw: String, onLoaded: (List<RedPacketItem>) -> Unit) {
        val cached = peekScannedItems(raw)
        if (cached != null) {
            onLoaded(cached)
            return
        }
        ioExecutor.execute {
            val parsed = readScannedItems(raw)
            onLoaded(parsed)
        }
    }

    fun snapshot(context: Context): List<RedPacketItem> {
        val items = load(context)
        val probe = context.getSharedPreferences("page_probe", Context.MODE_PRIVATE)
        if (!probe.getBoolean("rights_verified", false)) return items
        val latest = rights.read(probe.getString("scan_items", "[]").orEmpty())
        return ListeningPolicy.reconcile(items, latest, probe.getString("request_key", "").orEmpty())
    }

    fun eligible(context: Context, item: RedPacketItem): Boolean {
        val probe = context.getSharedPreferences("page_probe", Context.MODE_PRIVATE)
        return !probe.getBoolean("rights_verified", false) ||
            ListeningPolicy.index(rights.read(probe.getString("scan_items", "[]").orEmpty()),
                QueuePolicy.stableKey(item)) >= 0
    }

    fun retainValidAndSelectAdjacent(
        context: Context,
        validTitles: Set<String>,
        rejectedTitle: String,
        direction: Int,
    ): RedPacketItem? {
        val original: List<RedPacketItem> = load(context)
        if (ListeningPolicy.titleIndex(original, rejectedTitle) < 0 ||
            original.distinctBy { it.title }.size != original.size) return null
        val selection: QueueSelection =
            selectAfterReject(original, validTitles, rejectedTitle, direction)
        save(context, selection.retained, selection.selectedIndex)
        return selection.candidate
    }

    fun selectAfterReject(
        original: List<RedPacketItem>,
        validTitles: Set<String>,
        rejectedTitle: String,
        direction: Int,
    ): QueueSelection {
        var rejectedIndex: Int = -1
        for (i: Int in original.indices) {
            if (original.get(i).title == rejectedTitle) {
                rejectedIndex = i
                break
            }
        }

        var candidate: RedPacketItem? = null
        if (rejectedIndex >= 0 && direction > 0) {
            for (i: Int in rejectedIndex + 1 until original.size) {
                if (validTitles.contains(original.get(i).title)) {
                    candidate = original.get(i)
                    break
                }
            }
        } else if (rejectedIndex >= 0 && direction < 0) {
            for (i: Int in rejectedIndex - 1 downTo 0) {
                if (validTitles.contains(original.get(i).title)) {
                    candidate = original.get(i)
                    break
                }
            }
        }

        val retained: ArrayList<RedPacketItem> = ArrayList<RedPacketItem>()
        var selectedIndex: Int = 0
        for (item: RedPacketItem in original) {
            if (!validTitles.contains(item.title)) continue
            if (candidate != null && candidate!!.title == item.title) selectedIndex = retained.size
            retained.add(item)
        }
        val safeIndex: Int =
            if (retained.isEmpty()) 0 else Math.min(selectedIndex, retained.size - 1)
        return QueueSelection(retained, candidate, safeIndex)
    }

    class QueueSelection(
        val retained: List<RedPacketItem>,
        val candidate: RedPacketItem?,
        val selectedIndex: Int,
    )

    fun load(context: Context): List<RedPacketItem> {
        synchronized(saveLock) {
            memoryItems?.let { return it }
        }
        return saved.read(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(ITEMS, "[]").orEmpty())
    }

    fun decode(json: String): List<RedPacketItem> {
        val result: ArrayList<RedPacketItem> = ArrayList<RedPacketItem>()
        try {
            val array: JSONArray = JSONArray(json)
            for (i: Int in 0 until array.length()) {
                val value: JSONObject? = array.optJSONObject(i)
                if (value != null) result.add(RedPacketItem.fromStored(value!!))
            }
        } catch (ignored: Exception) {}

        return result
    }
}
