package com.onetv.data.repo

import com.onetv.data.remote.WebDavAndSmbClient
import com.onetv.model.MediaItemModel
import com.onetv.model.MediaItemType
import com.onetv.model.ServerType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CatalogSortHelperTest {

    private fun movie(
        id: String,
        title: String,
        year: Int? = null,
        rating: Float? = null,
        dateAddedMs: Long = 0L,
        serverType: ServerType = ServerType.WEBDAV
    ) = MediaItemModel(
        id = id,
        serverId = "srv_1",
        serverType = serverType,
        title = title,
        type = MediaItemType.MOVIE,
        productionYear = year,
        communityRating = rating,
        dateAddedEpochMs = dateAddedMs
    )

    @Test
    fun togglesSortDirectionOnRepeatedSelectionAndUsesDefaultOnNewKey() {
        // Initial switch to SortName defaults to Ascending (A-Z)
        assertEquals(
            CatalogSortHelper.ORDER_ASC,
            CatalogSortHelper.resolveNextSortOrder(
                currentSortKey = CatalogSortHelper.SORT_DATE_CREATED,
                currentOrder = CatalogSortHelper.ORDER_DESC,
                targetSortKey = CatalogSortHelper.SORT_NAME
            )
        )
        // Clicking SortName again flips A-Z -> Z-A
        assertEquals(
            CatalogSortHelper.ORDER_DESC,
            CatalogSortHelper.resolveNextSortOrder(
                currentSortKey = CatalogSortHelper.SORT_NAME,
                currentOrder = CatalogSortHelper.ORDER_ASC,
                targetSortKey = CatalogSortHelper.SORT_NAME
            )
        )
        // Clicking SortName a third time flips Z-A -> A-Z
        assertEquals(
            CatalogSortHelper.ORDER_ASC,
            CatalogSortHelper.resolveNextSortOrder(
                currentSortKey = CatalogSortHelper.SORT_NAME,
                currentOrder = CatalogSortHelper.ORDER_DESC,
                targetSortKey = CatalogSortHelper.SORT_NAME
            )
        )
        // Switching to ProductionYear defaults to Descending (newest first)
        assertEquals(
            CatalogSortHelper.ORDER_DESC,
            CatalogSortHelper.resolveNextSortOrder(
                currentSortKey = CatalogSortHelper.SORT_NAME,
                currentOrder = CatalogSortHelper.ORDER_ASC,
                targetSortKey = CatalogSortHelper.SORT_PRODUCTION_YEAR
            )
        )
        // Clicking ProductionYear again flips to Ascending (oldest first)
        assertEquals(
            CatalogSortHelper.ORDER_ASC,
            CatalogSortHelper.resolveNextSortOrder(
                currentSortKey = CatalogSortHelper.SORT_PRODUCTION_YEAR,
                currentOrder = CatalogSortHelper.ORDER_DESC,
                targetSortKey = CatalogSortHelper.SORT_PRODUCTION_YEAR
            )
        )
        // RECENT_PLAYED always stays Descending
        assertEquals(
            CatalogSortHelper.ORDER_DESC,
            CatalogSortHelper.resolveNextSortOrder(
                currentSortKey = CatalogSortHelper.SORT_RECENT_PLAYED,
                currentOrder = CatalogSortHelper.ORDER_DESC,
                targetSortKey = CatalogSortHelper.SORT_RECENT_PLAYED
            )
        )
    }

    @Test
    fun sortsByNameAscendingAndDescendingWithChinesePinyinAndEnglish() {
        val items = listOf(
            movie("1", "我不是药神"),    // w...
            movie("2", "阿凡达"),        // a...
            movie("3", "Dune"),          // d...
            movie("4", "霸王别姬"),      // b...
            movie("5", "Zootopia")       // z...
        )

        val asc = CatalogSortHelper.sortLocalItems(
            items = items,
            sortBy = CatalogSortHelper.SORT_NAME,
            sortOrder = CatalogSortHelper.ORDER_ASC
        )
        assertEquals(listOf("2", "4", "3", "1", "5"), asc.map { it.id })

        val desc = CatalogSortHelper.sortLocalItems(
            items = items,
            sortBy = CatalogSortHelper.SORT_NAME,
            sortOrder = CatalogSortHelper.ORDER_DESC
        )
        assertEquals(listOf("5", "1", "3", "4", "2"), desc.map { it.id })
    }

    @Test
    fun sortsByProductionYearKeepingNullYearsLastInBothDirections() {
        val items = listOf(
            movie("no_year", "Alpha", year = null),
            movie("y2020_b", "Bravo", year = 2020),
            movie("y2024", "Dune", year = 2024),
            movie("y2020_a", "Avatar", year = 2020),
            movie("y1999", "Matrix", year = 1999)
        )

        val desc = CatalogSortHelper.sortLocalItems(
            items = items,
            sortBy = CatalogSortHelper.SORT_PRODUCTION_YEAR,
            sortOrder = CatalogSortHelper.ORDER_DESC
        )
        assertEquals(listOf("y2024", "y2020_a", "y2020_b", "y1999", "no_year"), desc.map { it.id })

        val asc = CatalogSortHelper.sortLocalItems(
            items = items,
            sortBy = CatalogSortHelper.SORT_PRODUCTION_YEAR,
            sortOrder = CatalogSortHelper.ORDER_ASC
        )
        assertEquals(listOf("y1999", "y2020_a", "y2020_b", "y2024", "no_year"), asc.map { it.id })
    }

    @Test
    fun sortsByCommunityRatingKeepingUnratedItemsLastInBothDirections() {
        val items = listOf(
            movie("unrated", "Unknown", rating = null, dateAddedMs = 999L),
            movie("r75", "Mid", rating = 7.5f, dateAddedMs = 200L),
            movie("r92_old", "Top Old", rating = 9.2f, dateAddedMs = 100L),
            movie("r92_new", "Top New", rating = 9.2f, dateAddedMs = 500L),
            movie("r60", "Low", rating = 6.0f, dateAddedMs = 300L)
        )

        val desc = CatalogSortHelper.sortLocalItems(
            items = items,
            sortBy = CatalogSortHelper.SORT_COMMUNITY_RATING,
            sortOrder = CatalogSortHelper.ORDER_DESC
        )
        assertEquals(listOf("r92_new", "r92_old", "r75", "r60", "unrated"), desc.map { it.id })

        val asc = CatalogSortHelper.sortLocalItems(
            items = items,
            sortBy = CatalogSortHelper.SORT_COMMUNITY_RATING,
            sortOrder = CatalogSortHelper.ORDER_ASC
        )
        assertEquals(listOf("r60", "r75", "r92_new", "r92_old", "unrated"), asc.map { it.id })
    }

    @Test
    fun sortsByDateCreatedKeepingUnknownTimestampsLastInBothDirections() {
        val items = listOf(
            movie("unknown", "Aaa", dateAddedMs = 0L),
            movie("t2", "Second", dateAddedMs = 2_000L),
            movie("t1", "First", dateAddedMs = 1_000L),
            movie("t3", "Third", dateAddedMs = 3_000L)
        )

        val desc = CatalogSortHelper.sortLocalItems(
            items = items,
            sortBy = CatalogSortHelper.SORT_DATE_CREATED,
            sortOrder = CatalogSortHelper.ORDER_DESC
        )
        assertEquals(listOf("t3", "t2", "t1", "unknown"), desc.map { it.id })

        val asc = CatalogSortHelper.sortLocalItems(
            items = items,
            sortBy = CatalogSortHelper.SORT_DATE_CREATED,
            sortOrder = CatalogSortHelper.ORDER_ASC
        )
        assertEquals(listOf("t1", "t2", "t3", "unknown"), asc.map { it.id })
    }

    @Test
    fun paginatesSortedListSafely() {
        val items = (1..5).map { movie("id_$it", "Movie $it") }

        val (page1, total1) = CatalogSortHelper.paginate(items, startIndex = 0, limit = 2)
        assertEquals(5, total1)
        assertEquals(listOf("id_1", "id_2"), page1.map { it.id })

        val (page3, total3) = CatalogSortHelper.paginate(items, startIndex = 4, limit = 2)
        assertEquals(5, total3)
        assertEquals(listOf("id_5"), page3.map { it.id })

        val (outOfRange, total4) = CatalogSortHelper.paginate(items, startIndex = 10, limit = 2)
        assertEquals(5, total4)
        assertTrue(outOfRange.isEmpty())
    }

    @Test
    fun parsesWebDavRfc1123AndIsoDates() {
        val rfcMs = WebDavAndSmbClient.parseWebDavDateToEpochMs("Mon, 20 Nov 2023 14:30:00 GMT")
        assertEquals(1_700_490_600_000L, rfcMs)

        val isoMs = WebDavAndSmbClient.parseWebDavDateToEpochMs("2023-11-20T14:30:00Z")
        assertEquals(1_700_490_600_000L, isoMs)

        assertEquals(0L, WebDavAndSmbClient.parseWebDavDateToEpochMs("invalid-date"))
    }
}
