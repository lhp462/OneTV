package com.onetv.data.repo

import com.onetv.data.remote.mapBounded
import com.onetv.model.MediaItemModel
import com.onetv.model.MediaItemType
import com.onetv.model.PlayerSettings
import com.onetv.model.ServerType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowseRegressionTest {
    private val query = LocalCatalogSnapshot.Key("server", "library", CatalogSortHelper.SORT_DATE_CREATED, "Descending", "ALL")
    private fun movie(i: Int) = MediaItemModel(
        id = i.toString(), title = "影片 $i", serverId = "server", serverType = ServerType.SMB,
        type = MediaItemType.MOVIE, dateAddedEpochMs = i.toLong(), isFavorite = i % 2 == 0
    )

    @Test fun tenPagesReuseOneSnapshotAndRefreshRebuilds() = runBlocking {
        val catalog = LocalCatalogSnapshot()
        var scans = 0
        val seen = mutableListOf<String>()
        repeat(10) { page ->
            val (items, total) = catalog.page(query, page * 60, 60) {
                scans++
                (1..600).map(::movie)
            }
            assertEquals(600, total)
            seen.addAll(items.map { it.id })
        }
        assertEquals(1, scans)
        assertEquals((600 downTo 1).map { it.toString() }, seen)
        val fresh = catalog.page(query, 0, 60) { listOf(movie(900)) }
        assertEquals("900", fresh.first.single().id)
    }

    @Test fun serverFilterOrderAndClearInvalidateSnapshot() = runBlocking {
        val catalog = LocalCatalogSnapshot()
        var scans = 0
        fun load() = (1..10).map(::movie).also { scans++ }
        catalog.page(query, 0, 1) { load() }
        val favorites = query.copy(filter = "FAVORITE")
        assertEquals("8", catalog.page(favorites, 1, 1) { load() }.first.single().id)
        val ascending = favorites.copy(order = "Ascending")
        assertEquals("4", catalog.page(ascending, 1, 1) { load() }.first.single().id)
        val other = ascending.copy(server = "other")
        catalog.page(other, 1, 1) { load() }
        catalog.clear()
        catalog.page(other, 1, 1) { load() }
        assertEquals(5, scans)
    }

    @Test fun cancellingRefreshDoesNotReplacePreviousSnapshot() = runBlocking {
        val catalog = LocalCatalogSnapshot()
        catalog.page(query, 0, 1) { listOf(movie(1), movie(2)) }
        val entered = CompletableDeferred<Unit>()
        val request = launch {
            catalog.page(query, 0, 1) { entered.complete(Unit); awaitCancellation() }
        }
        entered.await()
        request.cancelAndJoin()
        assertEquals("1", catalog.page(query, 1, 1) { error("unexpected reload") }.first.single().id)
    }

    @Test fun boundedScanRetainsOrderAndNeverExceedsLimit() = runBlocking {
        val items = (0 until 10_000).toList()
        var running = 0
        var peak = 0
        val output = items.mapBounded(5) {
            running++
            peak = maxOf(peak, running)
            if (it % 2 == 0) yield()
            running--
            it * 3
        }
        assertEquals(5, peak)
        assertEquals(items.map { it * 3 }, output)
        assertTrue(emptyList<Int>().mapBounded(5) { it }.isEmpty())
    }

    @Test fun cancelledScanDoesNotStartWaitingFiles() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        var started = 0
        val job = launch {
            (1..1000).toList().mapBounded(5) {
                if (++started == 5) entered.complete(Unit)
                awaitCancellation()
            }
        }
        entered.await()
        job.cancelAndJoin()
        assertEquals(5, started)
    }

    @Test fun legacySettingsPreserveDefaultVisualsAndNewSettingsRoundTrip() {
        val old = Json.decodeFromString<PlayerSettings>("""{"overscanMarginPercent":4}""")
        assertFalse(old.smoothUi || old.largeUiText || old.densePosters)
        assertTrue(old.dynamicBackdrop)
        val updated = old.copy(smoothUi = true, largeUiText = true, densePosters = true, dynamicBackdrop = false)
        assertEquals(updated, Json.decodeFromString<PlayerSettings>(Json.encodeToString(updated)))
    }
}
