package com.onetv.data

import com.onetv.model.LocalWatchHistoryEntry
import com.onetv.model.MediaItemModel
import com.onetv.model.MediaItemType

/** Resolve names only after seeing all explicit IDs. An alias must never join two known series. */
internal object HistoryGroups {
    private data class Key(val server: String, val kind: String, val value: String)
    private data class Identity(val item: Key, val series: Key?, val name: Key?)

    private fun identity(server: String, id: String, type: MediaItemType, title: String,
                         seriesId: String?, seriesName: String?): Identity {
        val container = type == MediaItemType.SERIES
        val series = seriesId?.takeIf { it.isNotBlank() } ?: id.takeIf { container }
        val name = seriesName?.takeIf { it.isNotBlank() } ?: title.takeIf { container }
        return Identity(
            Key(server, "item", id),
            series?.takeIf { it.isNotBlank() }?.let { Key(server, "series", it) },
            name?.takeIf { it.isNotBlank() }?.let { Key(server, "name", it.trim().lowercase()) }
        )
    }

    private fun <T> group(items: List<T>, identify: (T) -> Identity, choose: (T, T) -> T): List<T> {
        if (items.size <= 1) return items
        val identities = items.map(identify)
        val known = HashMap<Key, Key>()
        val ambiguous = HashSet<Key>()
        fun index(key: Key, series: Key) {
            val previous = known.putIfAbsent(key, series)
            if (previous != null && previous != series) ambiguous.add(key)
        }
        for (entry in identities) {
            val series = entry.series ?: continue
            index(entry.item, series)
            entry.name?.let { index(it, series) }
        }
        val winners = LinkedHashMap<Key, T>()
        items.forEachIndexed { i, item ->
            val entry = identities[i]
            val key = entry.series ?: known[entry.item]?.takeUnless { entry.item in ambiguous }
                ?: entry.name?.takeUnless { it in ambiguous }?.let { known[it] ?: it } ?: entry.item
            winners[key] = winners[key]?.let { choose(it, item) } ?: item
        }
        return winners.values.toList()
    }

    fun media(items: List<MediaItemModel>, choose: (MediaItemModel, MediaItemModel) -> MediaItemModel) =
        group(items, { identity(it.serverId, it.id, it.type, it.title, it.seriesId, it.seriesName) }, choose)

    fun local(items: List<LocalWatchHistoryEntry>): List<LocalWatchHistoryEntry> =
        group(items, { identity(it.serverId, it.itemId, it.itemType, it.title, it.seriesId, it.seriesName) }) { a, b ->
            val latest = if (b.updatedAtEpochMs > a.updatedAtEpochMs) b else a
            val other = if (latest === a) b else a
            if (latest.seriesId.isNullOrBlank() && !other.seriesId.isNullOrBlank()) {
                latest.copy(seriesId = other.seriesId)
            } else latest
        }.sortedByDescending { it.updatedAtEpochMs }.take(80)
}
