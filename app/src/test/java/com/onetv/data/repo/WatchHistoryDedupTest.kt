package com.onetv.data.repo

import com.onetv.model.MediaItemModel
import com.onetv.model.MediaItemType
import com.onetv.model.ServerType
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
}
