package com.onetv.data.repo

import com.onetv.data.HistoryGroups
import com.onetv.model.LocalWatchHistoryEntry
import com.onetv.model.MediaItemModel
import com.onetv.model.MediaItemType
import com.onetv.model.ServerType
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class WatchHistoryDedupTest {

    private fun ep(
        id: String,
        seriesId: String?,
        seriesName: String,
        season: Int,
        epNum: Int,
        lastPlayedMs: Long,
        resumeMs: Long = 0L,
        isPlayed: Boolean = false,
        serverId: String = "srv1"
    ) = MediaItemModel(
        id = id,
        serverId = serverId,
        serverType = ServerType.EMBY,
        title = "第${epNum}集",
        type = MediaItemType.EPISODE,
        seriesId = seriesId,
        seriesName = seriesName,
        parentIndexNumber = season,
        indexNumber = epNum,
        playbackPositionTicks = resumeMs * 10_000L,
        runtimeTicks = 2_700_000L * 10_000L,
        isPlayed = isPlayed,
        lastPlayedEpochMs = lastPlayedMs
    )

    @Test fun remakesAndAliasesAreIndependentOfInputOrder() {
        val items = listOf(
            ep("1", "A", "First", 1, 1, 60000), ep("2", "B", "Other", 1, 2, 50000),
            ep("3", "B", "Alias", 1, 3, 40000), ep("4", "A", "Other", 1, 4, 30000),
            ep("5", null, "Alias", 1, 5, 20000)
        )
        for (order in listOf(items, items.reversed(), items.drop(2) + items.take(2))) {
            assertEquals(setOf("1", "2"), MediaRepository.deduplicateWatchHistoryBySeries(order).map { it.id }.toSet())
        }
    }

    @Test fun ambiguousNameCannotReplaceEitherRemake() {
        val items = listOf("A", "B", null).mapIndexed { i, sid -> ep("$i", sid, "同名", 1, 1, i.toLong()) }
        assertEquals(2, MediaRepository.deduplicateWatchHistoryBySeries(items.take(2)).size)
        assertEquals(3, MediaRepository.deduplicateWatchHistoryBySeries(items).size)
    }

    @Test fun localHistoryKeepsLatestProgressAndKnownId() {
        fun entry(id: String, sid: String?, time: Long) = LocalWatchHistoryEntry(
            itemId = id, serverId = "s", itemType = MediaItemType.EPISODE, seriesName = "兰香如故",
            seriesId = sid, title = id, updatedAtEpochMs = time, positionMs = time, durationMs = 500000
        )
        val items = listOf(entry("2", null, 2000), entry("1", "A", 1000))
        assertEquals(entry("2", "A", 2000), HistoryGroups.local(items).single())
        assertEquals(3, HistoryGroups.local(items + entry("3", "B", 3000)).size)
    }

    @Test
    fun collapsesMultipleEpisodesOfSameSeriesKeepingMostRecent() {
        val items = listOf(
            ep("ep1", "ser1", "狂飙", 1, 1, lastPlayedMs = 100_000L, isPlayed = true),
            ep("ep2", "ser1", "狂飙", 1, 2, lastPlayedMs = 200_000L, isPlayed = true),
            ep("ep3", "ser1", "狂飙", 1, 3, lastPlayedMs = 300_000L, resumeMs = 600_000L),
            ep("ep10", "ser2", "庆余年", 1, 10, lastPlayedMs = 250_000L, resumeMs = 120_000L)
        )
        val dedup = MediaRepository.deduplicateWatchHistoryBySeries(items)
        assertEquals(2, dedup.size)
        assertEquals("ep3", dedup[0].id)
        assertEquals("ep10", dedup[1].id)
    }

    @Test
    fun collapsesCrossSeasonAndMissingSeriesIdBySeriesName() {
        val items = listOf(
            ep("ep_s1", "ser_qyn", "庆余年", 1, 46, lastPlayedMs = 100_000L, isPlayed = true),
            ep("ep_s2", "ser_qyn", "庆余年", 2, 3, lastPlayedMs = 500_000L, resumeMs = 450_000L),
            ep("ep_local_orphan", null, "庆余年", 2, 1, lastPlayedMs = 300_000L, resumeMs = 100_000L)
        )
        val dedup = MediaRepository.deduplicateWatchHistoryBySeries(items)
        assertEquals(1, dedup.size)
        assertEquals("ep_s2", dedup[0].id)
    }

    @Test
    fun collapsesSeriesStubAndEpisodeIntoSingleEpisodeEntry() {
        val seriesStub = MediaItemModel(
            id = "ser1",
            serverId = "srv1",
            serverType = ServerType.EMBY,
            title = "三体",
            type = MediaItemType.SERIES,
            lastPlayedEpochMs = 400_000L
        )
        val activeEp = ep("ep5", "ser1", "三体", 1, 5, lastPlayedMs = 400_000L, resumeMs = 900_000L)
        val dedup = MediaRepository.deduplicateWatchHistoryBySeries(listOf(seriesStub, activeEp))
        assertEquals(1, dedup.size)
        assertEquals("ep5", dedup[0].id)
    }

    @Test
    fun preservesDistinctMoviesAlongsideCollapsedSeries() {
        val movie1 = MediaItemModel(
            id = "m1",
            serverId = "srv1",
            serverType = ServerType.EMBY,
            title = "我不是药神",
            type = MediaItemType.MOVIE,
            lastPlayedEpochMs = 600_000L
        )
        val items = listOf(
            ep("ep1", "ser1", "狂飙", 1, 1, lastPlayedMs = 100_000L, isPlayed = true),
            ep("ep2", "ser1", "狂飙", 1, 2, lastPlayedMs = 500_000L, resumeMs = 200_000L),
            movie1
        )
        val dedup = MediaRepository.deduplicateWatchHistoryBySeries(items)
        assertEquals(2, dedup.size)
        assertEquals("m1", dedup[0].id)
        assertEquals("ep2", dedup[1].id)
    }

    @Test
    fun batchesMissingSeriesMetadataAndKeepsPlaybackFromHistory() = runBlocking {
        val played = (10..12).map { number ->
            ep("e$number", null, "", 1, number, number * 10_000L, isPlayed = true)
                .copy(title = "单集标题 $number", seriesName = null, parentIndexNumber = null)
        }
        val latest = played.last().copy(playbackPositionTicks = 2_640_000L * 10_000L)
        val resume = ep("e16", "s", "示例剧集", 1, 16, 105_000L, resumeMs = 120_000L)
        val movie = resume.copy(id = "film", type = MediaItemType.MOVIE, seriesId = null, seriesName = null)
        var calls = 0
        val enriched = MediaRepository.completeHistorySeriesInfo(listOf(resume, movie, latest) + played) { ids ->
            calls++
            assertEquals(setOf("e10", "e11", "e12"), ids)
            played.reversed().map { it.copy(seriesName = "示例剧集", seriesId = "s", parentIndexNumber = 1,
                seasonId = "season", lastPlayedEpochMs = 0L, isPlayed = false) }
        }
        assertEquals(1, calls)
        val result = MediaRepository.deduplicateWatchHistoryBySeries(enriched)
        assertEquals(listOf(latest.copy(seriesName = "示例剧集", seriesId = "s", parentIndexNumber = 1,
            seasonId = "season"), movie), result)
    }

    @Test
    fun skipsBatchWhenHistoryAlreadyHasSeriesInfo() = runBlocking {
        val items = listOf(ep("e1", "s", "三体", 1, 1, 100_000L))
        val result = MediaRepository.completeHistorySeriesInfo(items) { error("Unexpected metadata request") }
        assertEquals(items, result)
    }

    @Test
    fun incompleteBatchCannotMergeUnrelatedEpisodesOrServers() = runBlocking {
        val first = ep("e1", null, "", 1, 1, 100_000L).copy(seriesName = null)
        val second = first.copy(id = "e2")
        val items = listOf(first, second)
        assertEquals(items, MediaRepository.completeHistorySeriesInfo(items) { emptyList() })
        val result = MediaRepository.completeHistorySeriesInfo(items) {
            listOf(first.copy(serverId = "other", seriesId = "s"), second.copy(seriesId = "s"))
        }
        assertEquals(listOf(first, second.copy(seriesId = "s")), MediaRepository.deduplicateWatchHistoryBySeries(result))
    }
}
