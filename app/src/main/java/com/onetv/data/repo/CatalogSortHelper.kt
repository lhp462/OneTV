package com.onetv.data.repo

import com.onetv.core.search.SmartPinyinMatcher
import com.onetv.model.MediaItemModel

/**
 * Shared catalog sorting rules for both server-side (Emby / Jellyfin) sort direction toggling
 * and client-side (WebDAV / SMB / Local) sorting & pagination.
 */
object CatalogSortHelper {
    const val SORT_DATE_CREATED = "DateCreated,SortName"
    const val SORT_RECENT_PLAYED = "RECENT_PLAYED"
    const val SORT_COMMUNITY_RATING = "CommunityRating,DateCreated"
    const val SORT_PRODUCTION_YEAR = "ProductionYear,SortName"
    const val SORT_NAME = "SortName"

    const val ORDER_ASC = "Ascending"
    const val ORDER_DESC = "Descending"

    fun normalizeOrder(sortOrder: String): String =
        if (sortOrder.equals(ORDER_ASC, ignoreCase = true)) ORDER_ASC else ORDER_DESC

    fun defaultOrderFor(sortKey: String): String =
        if (sortKey.startsWith(SORT_NAME)) ORDER_ASC else ORDER_DESC

    fun toggleOrder(currentOrder: String): String =
        if (currentOrder.equals(ORDER_ASC, ignoreCase = true)) ORDER_DESC else ORDER_ASC

    fun resolveNextSortOrder(
        currentSortKey: String,
        currentOrder: String,
        targetSortKey: String
    ): String {
        if (targetSortKey == SORT_RECENT_PLAYED) return ORDER_DESC
        return if (currentSortKey == targetSortKey) {
            toggleOrder(currentOrder)
        } else {
            defaultOrderFor(targetSortKey)
        }
    }

    /**
     * Builds a Pinyin-aware ASCII sort key so Chinese, English, and mixed titles sort
     * naturally in A-Z / Z-A order on WebDAV / SMB / Local libraries.
     */
    fun buildNameSortKey(item: MediaItemModel): String {
        val keys = SmartPinyinMatcher.buildSearchKeys(item.title, item.originalTitle)
        return keys.compactFullPinyin.ifBlank { keys.lowerTitle }
    }

    fun sortLocalItems(
        items: List<MediaItemModel>,
        sortBy: String,
        sortOrder: String
    ): List<MediaItemModel> {
        if (items.size <= 1) return items
        val asc = sortOrder.equals(ORDER_ASC, ignoreCase = true)

        // Date/year/rating sorts only need a pinyin key when primary keys tie.
        class SortEntry(val item: MediaItemModel) {
            val nameKey by lazy(LazyThreadSafetyMode.NONE) { buildNameSortKey(item) }
            val lowerTitle by lazy(LazyThreadSafetyMode.NONE) { item.title.trim().lowercase() }
        }

        val entries = items.map { SortEntry(it) }

        val comparator: Comparator<SortEntry> = when {
            sortBy.startsWith(SORT_NAME) -> {
                if (asc) {
                    compareBy<SortEntry> { it.nameKey }
                        .thenBy { it.lowerTitle }
                        .thenBy { it.item.id }
                } else {
                    compareByDescending<SortEntry> { it.nameKey }
                        .thenByDescending { it.lowerTitle }
                        .thenBy { it.item.id }
                }
            }

            sortBy.startsWith("ProductionYear") -> {
                compareBy<SortEntry> { it.item.productionYear == null }
                    .thenComparator { a, b ->
                        val ay = a.item.productionYear
                        val by = b.item.productionYear
                        when {
                            ay == null && by == null -> 0
                            ay == null -> 1
                            by == null -> -1
                            asc -> ay.compareTo(by)
                            else -> by.compareTo(ay)
                        }
                    }
                    .thenBy { it.nameKey }
                    .thenBy { it.item.id }
            }

            sortBy.startsWith("CommunityRating") -> {
                compareBy<SortEntry> { it.item.communityRating == null }
                    .thenComparator { a, b ->
                        val ar = a.item.communityRating
                        val br = b.item.communityRating
                        when {
                            ar == null && br == null -> 0
                            ar == null -> 1
                            br == null -> -1
                            asc -> ar.compareTo(br)
                            else -> br.compareTo(ar)
                        }
                    }
                    .thenByDescending { it.item.dateAddedEpochMs }
                    .thenBy { it.nameKey }
                    .thenBy { it.item.id }
            }

            else -> {
                // Default: DateCreated (known timestamps first regardless of asc/desc)
                compareBy<SortEntry> { it.item.dateAddedEpochMs <= 0L }
                    .thenComparator { a, b ->
                        val at = a.item.dateAddedEpochMs
                        val bt = b.item.dateAddedEpochMs
                        when {
                            at <= 0L && bt <= 0L -> 0
                            at <= 0L -> 1
                            bt <= 0L -> -1
                            asc -> at.compareTo(bt)
                            else -> bt.compareTo(at)
                        }
                    }
                    .thenBy { it.nameKey }
                    .thenBy { it.item.id }
            }
        }

        return entries.sortedWith(comparator).map { it.item }
    }

    fun paginate(
        items: List<MediaItemModel>,
        startIndex: Int,
        limit: Int
    ): Pair<List<MediaItemModel>, Int> {
        val safeStart = startIndex.coerceAtLeast(0)
        val safeLimit = limit.coerceAtLeast(0)
        if (safeStart >= items.size || safeLimit == 0) {
            return emptyList<MediaItemModel>() to items.size
        }
        val end = minOf(safeStart + safeLimit, items.size)
        return items.subList(safeStart, end).toList() to items.size
    }
}
