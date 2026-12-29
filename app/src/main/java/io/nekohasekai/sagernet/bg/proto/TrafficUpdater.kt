package io.nekohasekai.sagernet.bg.proto

class TrafficUpdater(
    private val box: libcore.BoxInstance,
    val items: List<TrafficLooperData>, // contain "bypass"
) {

    class TrafficLooperData(
        // Don't associate proxyEntity
        var tag: String,
        var tx: Long = 0,
        var rx: Long = 0,
        var txBase: Long = 0,
        var rxBase: Long = 0,
        var txRate: Long = 0,
        var rxRate: Long = 0,
        var lastUpdate: Long = 0,
        var ignore: Boolean = false,
    )

    private var cachedTags: String = ""
    private var cachedItemTags: Array<String?> = emptyArray()
    private var cachedItemIgnored: BooleanArray = BooleanArray(0)

    /**
     * Drains any bytes accumulated in Go counters during screen-off/Doze suspension,
     * folding them into [TrafficLooperData.tx]/[TrafficLooperData.rx] totals while
     * keeping instantaneous rates at 0 and resetting timestamps so waking up never
     * produces a bogus multi-GB/s speed spike.
     */
    fun drainAndResetTimestamps() {
        val tagsQuery = buildActiveTagsQuery()
        if (tagsQuery.isNotEmpty()) {
            val raw = box.queryStatsBatch(tagsQuery)
            val deltas = parseBatchDeltas(raw)
            if (deltas.isNotEmpty()) {
                items.forEach { item ->
                    if (item.ignore) return@forEach
                    val pair = deltas[item.tag] ?: return@forEach
                    item.tx += pair.first
                    item.rx += pair.second
                }
            }
        }
        val now = System.currentTimeMillis()
        items.forEach { item ->
            item.lastUpdate = now
            item.rxRate = 0L
            item.txRate = 0L
        }
    }

    private fun parseBatchDeltas(raw: String): HashMap<String, Pair<Long, Long>> {
        val deltas = HashMap<String, Pair<Long, Long>>()
        if (raw.isEmpty()) return deltas
        var start = 0
        while (start < raw.length) {
            val nl = raw.indexOf('\n', start).let { if (it < 0) raw.length else it }
            if (nl > start) {
                val t1 = raw.indexOf('\t', start)
                val t2 = if (t1 in (start + 1) until nl) raw.indexOf('\t', t1 + 1) else -1
                if (t1 > start && t2 > t1 && t2 < nl) {
                    val tag = raw.substring(start, t1)
                    val tx = raw.substring(t1 + 1, t2).toLongOrNull() ?: 0L
                    val rx = raw.substring(t2 + 1, nl).toLongOrNull() ?: 0L
                    deltas[tag] = tx to rx
                }
            }
            start = nl + 1
        }
        return deltas
    }

    private fun buildActiveTagsQuery(): String {
        val n = items.size
        if (n == cachedItemTags.size && n > 0) {
            var unchanged = true
            for (i in 0 until n) {
                val item = items[i]
                if (cachedItemIgnored[i] != item.ignore || cachedItemTags[i] != item.tag) {
                    unchanged = false
                    break
                }
            }
            if (unchanged) return cachedTags
        }

        if (cachedItemTags.size != n) {
            cachedItemTags = arrayOfNulls(n)
            cachedItemIgnored = BooleanArray(n)
        }
        val unique = LinkedHashSet<String>(n)
        for (i in 0 until n) {
            val item = items[i]
            cachedItemTags[i] = item.tag
            cachedItemIgnored[i] = item.ignore
            if (!item.ignore && item.tag.isNotEmpty()) {
                unique.add(item.tag)
            }
        }
        cachedTags = unique.joinToString("\n")
        return cachedTags
    }

    /**
     * Reads and resets traffic counters for all active tags in a single JNI crossing
     * via [libcore.BoxInstance.queryStatsBatch], returning true if any byte flowed.
     */
    fun updateAllBatch(): Boolean {
        val tagsQuery = buildActiveTagsQuery()
        if (tagsQuery.isEmpty()) return false

        val now = System.currentTimeMillis()
        val raw = box.queryStatsBatch(tagsQuery)
        val deltas = parseBatchDeltas(raw)

        var anyTraffic = false
        items.forEach { item ->
            if (item.ignore) return@forEach
            val interval = now - item.lastUpdate
            item.lastUpdate = now
            val pair = deltas[item.tag]
            val tx = pair?.first ?: 0L
            val rx = pair?.second ?: 0L
            if (tx != 0L || rx != 0L) {
                anyTraffic = true
                item.tx += tx
                item.rx += rx
            }
            if (interval > 0L) {
                item.txRate = tx * 1000L / interval
                item.rxRate = rx * 1000L / interval
            } else {
                item.txRate = 0L
                item.rxRate = 0L
            }
        }
        return anyTraffic
    }

    suspend fun updateAll(): Boolean = updateAllBatch()
}
