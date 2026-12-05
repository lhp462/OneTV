package com.onetv.data.repo

import android.content.ContentUris
import android.content.Context
import android.provider.MediaStore
import androidx.compose.runtime.Immutable
import com.onetv.core.network.NetworkSecurityUtils
import com.onetv.core.search.MediaSearchIndexManager
import com.onetv.data.emby.EmbyJellyfinClient
import com.onetv.data.remote.SmartFilenameParser
import com.onetv.data.remote.WebDavAndSmbClient
import com.onetv.data.store.SettingsStore
import com.onetv.model.LocalWatchHistoryEntry
import com.onetv.model.MediaItemModel
import com.onetv.model.MediaItemType
import com.onetv.model.MediaLibraryView
import com.onetv.model.MediaServerConfig
import com.onetv.model.MediaSourceVersion
import com.onetv.model.SERVER_SCOPE_ALL
import com.onetv.model.ServerType
import com.onetv.model.VideoStreamSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

@Immutable
@Serializable
data class HomeLibraryRow(
    val library: MediaLibraryView,
    val items: List<MediaItemModel>,
    val showServerBadge: Boolean = false
)

@Immutable
@Serializable
data class ServerLibraryGroup(
    val server: MediaServerConfig,
    val libraries: List<MediaLibraryView>,
    val latencyMs: Long? = null
)

@Immutable
@Serializable
data class HomeDashboardData(
    val scopeId: String = SERVER_SCOPE_ALL,
    val activeServer: MediaServerConfig? = null,
    val heroItems: List<MediaItemModel> = emptyList(),
    val resumeItems: List<MediaItemModel> = emptyList(),
    val nextUpItems: List<MediaItemModel> = emptyList(),
    val libraryViews: List<MediaLibraryView> = emptyList(),
    val serverGroups: List<ServerLibraryGroup> = emptyList(),
    val libraryRows: List<HomeLibraryRow> = emptyList()
)

class MediaRepository(
    private val context: Context,
    val settingsStore: SettingsStore,
    val embyClient: EmbyJellyfinClient = EmbyJellyfinClient(),
    val remoteClient: WebDavAndSmbClient = WebDavAndSmbClient()
) {
    private val cacheJson = Json { ignoreUnknownKeys = true; encodeDefaults = false }
    val searchIndex = MediaSearchIndexManager(context)
    private val indexScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeIndexingJobs = ConcurrentHashMap<String, Deferred<Unit>>()
    private val activePlaySessionIds = ConcurrentHashMap<String, String>()
    private val activeProgressJobs = ConcurrentHashMap<String, Job>()

    /**
     * Resolves logical SMB URLs (and legacy cached loopback proxy URLs) onto the live SMB proxy port,
     * attaches per-process SMB proxy auth headers, and dynamically re-injects WebDAV/Emby auth headers
     * that are intentionally omitted from at-rest disk caches.
     */
    fun resolvePlayableSource(source: MediaSourceVersion, serverId: String? = null): MediaSourceVersion {
        val servers = settingsStore.servers.value
        val isSmbStream = remoteClient.isSmbUrl(source.streamUrl)
        val resolvedStreamUrl = remoteClient.resolveSmbPlaybackUrl(source.streamUrl, servers)
        val resolvedSubs = if (source.subtitleStreams.any { remoteClient.isSmbUrl(it.url) }) {
            source.subtitleStreams.map { sub ->
                sub.copy(url = remoteClient.resolveSmbPlaybackUrl(sub.url, servers))
            }
        } else {
            source.subtitleStreams
        }

        val dynamicHeaders: Map<String, String> = when {
            isSmbStream || resolvedStreamUrl.startsWith("http://127.0.0.1:") -> {
                source.httpHeaders + remoteClient.smbProxyAuthHeaders()
            }
            source.httpHeaders.isEmpty() -> {
                val exactServer = serverId?.let { id -> servers.firstOrNull { it.id == id } }
                val matchedWebDav = exactServer?.takeIf {
                    it.type == ServerType.WEBDAV &&
                        it.username.isNotBlank() &&
                        NetworkSecurityUtils.sameOrigin(resolvedStreamUrl, it.baseUrl)
                } ?: servers.firstOrNull { srv ->
                    srv.type == ServerType.WEBDAV &&
                        srv.username.isNotBlank() &&
                        NetworkSecurityUtils.sameOrigin(resolvedStreamUrl, srv.baseUrl)
                }
                if (matchedWebDav != null) {
                    remoteClient.webDavAuthHeaders(matchedWebDav)
                } else {
                    val matchedEmby = exactServer?.takeIf {
                        (it.type == ServerType.EMBY || it.type == ServerType.JELLYFIN) &&
                            it.accessToken.isNotBlank() &&
                            NetworkSecurityUtils.sameOrigin(resolvedStreamUrl, it.baseUrl)
                    } ?: servers.firstOrNull { srv ->
                        (srv.type == ServerType.EMBY || srv.type == ServerType.JELLYFIN) &&
                            srv.accessToken.isNotBlank() &&
                            NetworkSecurityUtils.sameOrigin(resolvedStreamUrl, srv.baseUrl)
                    }
                    if (matchedEmby != null) embyClient.buildAuthHeaders(matchedEmby) else emptyMap()
                }
            }
            else -> source.httpHeaders
        }

        return if (resolvedStreamUrl != source.streamUrl ||
            resolvedSubs !== source.subtitleStreams ||
            dynamicHeaders != source.httpHeaders
        ) {
            source.copy(
                streamUrl = resolvedStreamUrl,
                httpHeaders = dynamicHeaders,
                subtitleStreams = resolvedSubs
            )
        } else {
            source
        }
    }

    fun removeServerData(serverId: String) {
        activeIndexingJobs.remove(serverId)?.cancel()
        searchIndex.removeServer(serverId)
        remoteClient.unregisterSmbServer(serverId)
    }

    fun close() {
        indexScope.cancel()
        remoteClient.close()
    }

    // Pauses background 30,000-item catalog sync while video playback is active so Emby JSON parsing
    // and GC cycles NEVER steal CPU/network bandwidth or drop frames during 4K/60fps playback!
    @Volatile
    var isVideoPlaybackActive: Boolean = false

    fun loadCachedHomeDashboard(): HomeDashboardData? = runCatching {
        val raw = settingsStore.loadHomeDashboardCacheRaw() ?: return null
        val cached = cacheJson.decodeFromString<HomeDashboardData>(raw)
        if (cached.heroItems.isEmpty() && cached.libraryRows.isEmpty() && cached.resumeItems.isEmpty()) {
            return null
        }
        val liveServers = settingsStore.servers.value.associateBy { it.id }
        val rehydratedActive = cached.activeServer?.let { liveServers[it.id] }
        val rehydratedGroups = cached.serverGroups.mapNotNull { group ->
            val liveSrv = liveServers[group.server.id] ?: return@mapNotNull null
            group.copy(
                server = liveSrv,
                libraries = group.libraries.map { reattachLibraryImages(it, liveSrv) }
            )
        }
        val rehydratedViews = cached.libraryViews.mapNotNull { view ->
            val liveSrv = liveServers[view.serverId] ?: return@mapNotNull null
            reattachLibraryImages(view, liveSrv)
        }
        val rehydratedRows = cached.libraryRows.mapNotNull { row ->
            val liveSrv = liveServers[row.library.serverId] ?: return@mapNotNull null
            row.copy(
                library = reattachLibraryImages(row.library, liveSrv),
                items = row.items.map { reattachItemImages(it, liveSrv) }
            )
        }
        cached.copy(
            activeServer = rehydratedActive,
            heroItems = cached.heroItems.mapNotNull { item ->
                val srv = liveServers[item.serverId] ?: return@mapNotNull null
                reattachItemImages(item, srv)
            },
            resumeItems = deduplicateWatchHistoryBySeries(
                cached.resumeItems.mapNotNull { item ->
                    val srv = liveServers[item.serverId] ?: return@mapNotNull null
                    reattachItemImages(item, srv)
                },
                limit = 30
            ),
            nextUpItems = cached.nextUpItems.mapNotNull { item ->
                val srv = liveServers[item.serverId] ?: return@mapNotNull null
                reattachItemImages(item, srv)
            },
            libraryViews = rehydratedViews,
            serverGroups = rehydratedGroups,
            libraryRows = rehydratedRows
        )
    }.getOrNull()

    fun saveCachedHomeDashboard(data: HomeDashboardData) {
        if (data.heroItems.isEmpty() && data.libraryRows.isEmpty() && data.resumeItems.isEmpty()) return
        indexScope.launch {
            runCatching {
                val sanitized = sanitizeDashboardForCache(data)
                settingsStore.saveHomeDashboardCacheRaw(cacheJson.encodeToString(sanitized))
            }
        }
    }

    private fun stripApiKeyFromUrl(url: String?): String? {
        if (url.isNullOrBlank()) return url
        return NetworkSecurityUtils.stripApiKeyParam(url)
    }

    private fun reattachApiKeyToImageUrl(url: String?, token: String): String? {
        if (url.isNullOrBlank()) return null
        if (token.isBlank() || url.contains("api_key=")) return url
        if (!url.contains("/Items/") || !url.contains("/Images/")) return url
        val sep = if (url.contains('?')) '&' else '?'
        return "${url}${sep}api_key=$token"
    }

    private fun sanitizeLibraryForCache(view: MediaLibraryView): MediaLibraryView = view.copy(
        imageUrl = stripApiKeyFromUrl(view.imageUrl),
        backdropUrl = stripApiKeyFromUrl(view.backdropUrl)
    )

    private fun reattachLibraryImages(view: MediaLibraryView, srv: MediaServerConfig): MediaLibraryView {
        if (srv.type != ServerType.EMBY && srv.type != ServerType.JELLYFIN) return view
        return view.copy(
            imageUrl = reattachApiKeyToImageUrl(view.imageUrl, srv.accessToken),
            backdropUrl = reattachApiKeyToImageUrl(view.backdropUrl, srv.accessToken)
        )
    }

    private fun sanitizeItemForCache(item: MediaItemModel): MediaItemModel = item.copy(
        posterUrl = stripApiKeyFromUrl(item.posterUrl),
        backdropUrl = stripApiKeyFromUrl(item.backdropUrl),
        logoUrl = stripApiKeyFromUrl(item.logoUrl),
        thumbUrl = stripApiKeyFromUrl(item.thumbUrl),
        directPath = stripApiKeyFromUrl(item.directPath),
        mediaSources = item.mediaSources.map { src ->
            src.copy(
                streamUrl = stripApiKeyFromUrl(src.streamUrl).orEmpty(),
                httpHeaders = emptyMap(),
                subtitleStreams = src.subtitleStreams.map { sub ->
                    sub.copy(url = stripApiKeyFromUrl(sub.url).orEmpty())
                }
            )
        }
    )

    private fun reattachItemImages(item: MediaItemModel, srv: MediaServerConfig): MediaItemModel {
        if (srv.type != ServerType.EMBY && srv.type != ServerType.JELLYFIN) return item
        val tok = srv.accessToken
        return item.copy(
            posterUrl = reattachApiKeyToImageUrl(item.posterUrl, tok),
            backdropUrl = reattachApiKeyToImageUrl(item.backdropUrl, tok),
            logoUrl = reattachApiKeyToImageUrl(item.logoUrl, tok),
            thumbUrl = reattachApiKeyToImageUrl(item.thumbUrl, tok)
        )
    }

    private fun sanitizeDashboardForCache(data: HomeDashboardData): HomeDashboardData = data.copy(
        activeServer = data.activeServer?.withoutSecrets(),
        heroItems = data.heroItems.map(::sanitizeItemForCache),
        resumeItems = data.resumeItems.map(::sanitizeItemForCache),
        nextUpItems = data.nextUpItems.map(::sanitizeItemForCache),
        libraryViews = data.libraryViews.map(::sanitizeLibraryForCache),
        serverGroups = data.serverGroups.map { grp ->
            grp.copy(
                server = grp.server.withoutSecrets(),
                libraries = grp.libraries.map(::sanitizeLibraryForCache)
            )
        },
        libraryRows = data.libraryRows.map { row ->
            row.copy(
                library = sanitizeLibraryForCache(row.library),
                items = row.items.map(::sanitizeItemForCache)
            )
        }
    )

    private fun triggerBackgroundIndexWarmup(servers: List<MediaServerConfig>) {
        for (srv in servers) {
            when (srv.type) {
                ServerType.EMBY, ServerType.JELLYFIN -> {
                    if (searchIndex.isServerIndexed(srv.id) || activeIndexingJobs.containsKey(srv.id)) continue
                    lateinit var deferred: Deferred<Unit>
                    deferred = indexScope.async(start = kotlinx.coroutines.CoroutineStart.LAZY) {
                        try {
                            val cachedCount = searchIndex.loadDiskCacheIfPresent(
                                srv.id, srv.name, srv.type, srv.accessToken
                            )
                            // Warm-launch fast path: if disk TSV index is fresh (<6h) and populated, skip full 36k re-crawl
                            if (cachedCount > 0 && searchIndex.isDiskCacheFresh(srv.id)) {
                                searchIndex.ingestItems(emptyList(), markServerCompleteId = srv.id)
                                return@async
                            }
                            var offset = 0
                            val pageSize = 1500
                            val maxCatalogItems = 36_000
                            var completedCleanly = true
                            while (offset < maxCatalogItems) {
                                while (isVideoPlaybackActive) {
                                    delay(1_500L)
                                }
                                val fetched = embyClient.fetchLightweightSearchCatalogPage(
                                    config = srv,
                                    startIndex = offset,
                                    limit = pageSize
                                )
                                if (fetched == null) {
                                    // Network error — do NOT mark complete so next reload retries
                                    completedCleanly = false
                                    break
                                }
                                val (page, total) = fetched
                                if (page.isEmpty()) break
                                searchIndex.ingestItems(page)
                                offset += page.size
                                if (total in 1..offset || page.size < pageSize) break
                                delay(120L)
                            }
                            if (completedCleanly) {
                                searchIndex.ingestItems(emptyList(), markServerCompleteId = srv.id)
                                searchIndex.saveDiskCache(srv.id)
                            }
                        } finally {
                            activeIndexingJobs.remove(srv.id, deferred)
                        }
                    }
                    if (activeIndexingJobs.putIfAbsent(srv.id, deferred) == null) {
                        deferred.start()
                    } else {
                        deferred.cancel()
                    }
                }
                ServerType.WEBDAV, ServerType.SMB -> {
                    if (searchIndex.isServerIndexed(srv.id)) continue
                    val cached = settingsStore.scrapedItems.value.filter { it.serverId == srv.id }
                    if (cached.isNotEmpty()) {
                        searchIndex.ingestItems(cached, markServerCompleteId = srv.id)
                    }
                }
                ServerType.LOCAL -> Unit
            }
        }
    }

    /**
     * Loads Home + Resource Library dashboard supporting BOTH:
     * 1. Multi-Emby Aggregated Scope (`SERVER_SCOPE_ALL`): concurrently aggregates Continue Watching,
     *    Watch History, Next Up, Hero Featured, and Libraries across ALL configured Emby/Jellyfin/WebDAV/SMB servers!
     * 2. Single-Server Scope (`serverId`): focuses on one specific server while still preserving its watch history.
     */
    suspend fun loadHomeDashboard(scopeOrServerId: String? = null): HomeDashboardData = coroutineScope {
        val allServers = settingsStore.servers.value
        if (allServers.isEmpty()) {
            val localOnlyHistory = settingsStore.history.value.map { it.toMediaItemModel() }
            return@coroutineScope HomeDashboardData(
                scopeId = SERVER_SCOPE_ALL,
                activeServer = null,
                resumeItems = localOnlyHistory
            )
        }

        val resolvedScope = when {
            scopeOrServerId == SERVER_SCOPE_ALL -> SERVER_SCOPE_ALL
            scopeOrServerId != null && allServers.any { it.id == scopeOrServerId } -> scopeOrServerId
            allServers.size > 1 -> SERVER_SCOPE_ALL
            else -> allServers.first().id
        }

        val targetServers = if (resolvedScope == SERVER_SCOPE_ALL) {
            allServers
        } else {
            allServers.filter { it.id == resolvedScope }
        }
        val isMultiServerView = allServers.size > 1 && resolvedScope == SERVER_SCOPE_ALL

        // Load all servers' data in parallel with per-request isolation (and generous budget for cold WebDAV/SMB scans)
        val perServerSlices = targetServers.map { srv ->
            async {
                val sliceTimeoutMs = if (srv.type == ServerType.WEBDAV || srv.type == ServerType.SMB) 45_000L else 22_000L
                withTimeoutOrNull(sliceTimeoutMs) {
                    loadSingleServerSlice(srv, isMultiServerView)
                } ?: SingleServerSlice(server = srv)
            }
        }.awaitAll()

        // Also fetch libraries for ALL servers if we're in single-server Home view so Resource Library tab always sees all servers!
        val allServerGroups = if (resolvedScope == SERVER_SCOPE_ALL) {
            perServerSlices.map { ServerLibraryGroup(it.server, it.libraryViews, it.latencyMs) }
        } else {
            allServers.map { srv ->
                val already = perServerSlices.firstOrNull { it.server.id == srv.id }
                if (already != null) {
                    async { ServerLibraryGroup(srv, already.libraryViews, already.latencyMs) }
                } else {
                    async {
                        val views = withTimeoutOrNull(10_000L) { fetchViewsOnly(srv) }.orEmpty()
                        ServerLibraryGroup(srv, views, null)
                    }
                }
            }.awaitAll()
        }

        // Merge Emby Resume + Emby Recently Played + Local Watch History into a unified Watch History list
        val remoteResume = perServerSlices.flatMap { it.resumeItems }
        val mergedHistory = mergeUnifiedWatchHistory(
            remoteResumeItems = remoteResume,
            localEntries = settingsStore.history.value,
            filterServerId = if (resolvedScope == SERVER_SCOPE_ALL) null else resolvedScope
        )

        // Interleave Hero items fairly across multiple Emby servers so no single server monopolizes the stage
        val interleavedHeroes = interleaveLists(perServerSlices.map { it.heroItems }).take(8)
        val fallbackHeroes = if (interleavedHeroes.isNotEmpty()) {
            interleavedHeroes
        } else {
            perServerSlices.flatMap { it.libraryRows }.flatMap { it.items }.take(6)
        }

        val mergedNextUp = interleaveLists(perServerSlices.map { it.nextUpItems }).take(20)
        val mergedViews = perServerSlices.flatMap { it.libraryViews }
        val mergedRows = perServerSlices.flatMap { it.libraryRows }

        // Immediately seed Pinyin & English-acronym search index with Home items & kick off full catalog sync
        searchIndex.ingestItems(fallbackHeroes)
        searchIndex.ingestItems(mergedHistory)
        searchIndex.ingestItems(mergedNextUp)
        mergedRows.forEach { searchIndex.ingestItems(it.items) }
        triggerBackgroundIndexWarmup(allServers)

        HomeDashboardData(
            scopeId = resolvedScope,
            activeServer = if (resolvedScope == SERVER_SCOPE_ALL) null else targetServers.firstOrNull(),
            heroItems = fallbackHeroes,
            resumeItems = mergedHistory,
            nextUpItems = mergedNextUp,
            libraryViews = mergedViews,
            serverGroups = allServerGroups,
            libraryRows = mergedRows
        )
    }

    /**
     * Loads unified playback history across ALL servers (or filtered to a single server) for the Resource Library tab.
     */
    suspend fun loadUnifiedWatchHistoryForServers(filterServerId: String? = null): List<MediaItemModel> = coroutineScope {
        val targets = settingsStore.servers.value.filter {
            (filterServerId == null || it.id == filterServerId) &&
                (it.type == ServerType.EMBY || it.type == ServerType.JELLYFIN)
        }
        val remoteItems = targets.map { srv ->
            async {
                withTimeoutOrNull(10_000L) {
                    val resume = async { embyClient.getResumeItems(srv, limit = 14) }
                    val recentPlayed = async { embyClient.getRecentlyPlayedItems(srv, limit = 10) }
                    resume.await() + recentPlayed.await()
                }.orEmpty()
            }
        }.awaitAll().flatten()

        mergeUnifiedWatchHistory(
            remoteResumeItems = remoteItems,
            localEntries = settingsStore.history.value,
            filterServerId = filterServerId
        )
    }

    private fun mergeUnifiedWatchHistory(
        remoteResumeItems: List<MediaItemModel>,
        localEntries: List<LocalWatchHistoryEntry>,
        filterServerId: String?
    ): List<MediaItemModel> {
        val map = LinkedHashMap<String, MediaItemModel>()

        val filteredLocal = if (filterServerId != null) {
            localEntries.filter { it.serverId == filterServerId && it.serverId != "direct" }
        } else {
            localEntries.filter { it.serverId != "direct" }
        }

        // 1. Seed with remote Emby/Jellyfin items (which carry rich server metadata & image URLs)
        for (item in remoteResumeItems) {
            val key = "${item.serverId}::${item.id}"
            val existing = map[key]
            if (existing == null || item.lastPlayedEpochMs > existing.lastPlayedEpochMs) {
                map[key] = item
            }
        }

        // 2. Overlay or insert local watch history entries (fresher local positionMs or WebDAV/SMB/Local items)
        for (loc in filteredLocal) {
            val key = "${loc.serverId}::${loc.itemId}"
            val existing = map[key]
            if (existing != null) {
                if (loc.updatedAtEpochMs > existing.lastPlayedEpochMs && loc.positionMs > 0L) {
                    val pct = if (loc.durationMs > 0L) {
                        (loc.positionMs.toFloat() * 100f / loc.durationMs.toFloat()).coerceIn(0f, 100f)
                    } else existing.playedPercentage
                    map[key] = existing.copy(
                        playbackPositionTicks = loc.positionMs * 10_000L,
                        playedPercentage = pct,
                        lastPlayedEpochMs = loc.updatedAtEpochMs
                    )
                }
            } else {
                // Skip orphan local movie entries missing images if the same movie already exists from the server
                val duplicateMovieInServer = loc.itemType == MediaItemType.MOVIE &&
                    map.values.any {
                        it.serverId == loc.serverId &&
                            it.type == MediaItemType.MOVIE &&
                            it.title.trim().equals(loc.title.trim(), ignoreCase = true)
                    }
                if (!duplicateMovieInServer) {
                    map[key] = loc.toMediaItemModel()
                }
            }
        }

        // 3. Collapse multiple episodes of the SAME TV series into a single most-recent entry!
        return deduplicateWatchHistoryBySeries(map.values.toList(), limit = 30)
    }

    companion object {
        private val API_KEY_REGEX = Regex("""([?&])api_key=[^&]*(&?)""")

        /**
         * O(N) collapsing of multiple episodes (or Series + Episode records) belonging to the SAME TV series
         * on a server into a SINGLE entry — keeping the most recently watched (or currently active) episode.
         */
        fun deduplicateWatchHistoryBySeries(
            items: List<MediaItemModel>,
            limit: Int = 30
        ): List<MediaItemModel> {
            if (items.size <= 1) return items.take(limit)

            val slots = ArrayList<MediaItemModel?>(items.size)
            val byItemKey = HashMap<String, Int>(items.size * 2)
            val bySeriesId = HashMap<String, Int>(items.size)
            val bySeriesName = HashMap<String, Int>(items.size)

            fun itemKeyOf(m: MediaItemModel): String = "${m.serverId}::${m.id}"
            fun seriesIdKeyOf(m: MediaItemModel): String? {
                val sid = m.seriesId?.takeIf { it.isNotBlank() }
                    ?: if (m.type == MediaItemType.SERIES) m.id else null
                return sid?.let { "${m.serverId}::$it" }
            }
            fun seriesNameKeyOf(m: MediaItemModel): String? {
                val sname = (m.seriesName?.takeIf { it.isNotBlank() }
                    ?: if (m.type == MediaItemType.SERIES) m.title else null)
                    ?.trim()?.lowercase()
                return sname?.let { "${m.serverId}::$it" }
            }
            fun registerKeys(m: MediaItemModel, slotIdx: Int) {
                byItemKey[itemKeyOf(m)] = slotIdx
                seriesIdKeyOf(m)?.let { bySeriesId[it] = slotIdx }
                seriesNameKeyOf(m)?.let { bySeriesName[it] = slotIdx }
            }
            fun pickWinner(cur: MediaItemModel, cand: MediaItemModel): MediaItemModel {
                return if (shouldPreferCandidate(cur, cand)) {
                    if (cand.id == cur.id && cand.thumbUrl.isNullOrBlank() && !cur.thumbUrl.isNullOrBlank()) {
                        cand.copy(
                            posterUrl = cand.posterUrl ?: cur.posterUrl,
                            backdropUrl = cand.backdropUrl ?: cur.backdropUrl,
                            thumbUrl = cur.thumbUrl
                        )
                    } else cand
                } else {
                    if (cur.id == cand.id && cur.thumbUrl.isNullOrBlank() && !cand.thumbUrl.isNullOrBlank()) {
                        cur.copy(
                            posterUrl = cur.posterUrl ?: cand.posterUrl,
                            backdropUrl = cur.backdropUrl ?: cand.backdropUrl,
                            thumbUrl = cand.thumbUrl
                        )
                    } else cur
                }
            }

            for (candidate in items) {
                val iKey = itemKeyOf(candidate)
                val sidKey = seriesIdKeyOf(candidate)
                val snameKey = seriesNameKeyOf(candidate)

                val matchedSlot1 = byItemKey[iKey]
                val matchedSlot2 = sidKey?.let { bySeriesId[it] }
                val matchedSlot3 = snameKey?.let { bySeriesName[it] }

                val primarySlot = matchedSlot1 ?: matchedSlot2 ?: matchedSlot3
                if (primarySlot == null) {
                    val newIdx = slots.size
                    slots.add(candidate)
                    registerKeys(candidate, newIdx)
                } else {
                    var winner = pickWinner(slots[primarySlot]!!, candidate)
                    // Handle rare transitive merge across two previously separate slots
                    val extraSlots = intArrayOf(matchedSlot2 ?: -1, matchedSlot3 ?: -1)
                    for (other in extraSlots) {
                        if (other >= 0 && other != primarySlot) {
                            val otherItem = slots[other]
                            if (otherItem != null) {
                                winner = pickWinner(winner, otherItem)
                                slots[other] = null
                                registerKeys(otherItem, primarySlot)
                            }
                        }
                    }
                    val prev = slots[primarySlot]!!
                    slots[primarySlot] = winner
                    registerKeys(prev, primarySlot)
                    registerKeys(candidate, primarySlot)
                    registerKeys(winner, primarySlot)
                }
            }

            return slots.asSequence()
                .filterNotNull()
                .sortedByDescending {
                    if (it.lastPlayedEpochMs > 0L) it.lastPlayedEpochMs else 1L
                }
                .take(limit)
                .toList()
        }

        private fun shouldPreferCandidate(existing: MediaItemModel, candidate: MediaItemModel): Boolean {
            // 1. Most recently played timestamp wins (if timestamps differ by > 2 seconds)
            val timeDiff = candidate.lastPlayedEpochMs - existing.lastPlayedEpochMs
            if (timeDiff > 2_000L) return true
            if (timeDiff < -2_000L) return false

            // 2. If timestamps tie, prefer an in-progress (mid-episode) item over a finished one
            val candInProgress = candidate.resumePositionMs > 5_000L && !candidate.isPlayed
            val existInProgress = existing.resumePositionMs > 5_000L && !existing.isPlayed
            if (candInProgress != existInProgress) return candInProgress

            // 3. Prefer Episode item over bare Series container
            if (candidate.type == MediaItemType.EPISODE && existing.type == MediaItemType.SERIES) return true
            if (existing.type == MediaItemType.EPISODE && candidate.type == MediaItemType.SERIES) return false

            // 4. Prefer higher Season / Episode number
            val candSeason = candidate.parentIndexNumber ?: 0
            val existSeason = existing.parentIndexNumber ?: 0
            if (candSeason != existSeason) return candSeason > existSeason
            val candEp = candidate.indexNumber ?: 0
            val existEp = existing.indexNumber ?: 0
            if (candEp != existEp) return candEp > existEp

            // 5. Prefer item with richer artwork
            val candHasImg = !candidate.thumbUrl.isNullOrBlank() || !candidate.posterUrl.isNullOrBlank()
            val existHasImg = !existing.thumbUrl.isNullOrBlank() || !existing.posterUrl.isNullOrBlank()
            return candHasImg && !existHasImg
        }
    }

    private fun LocalWatchHistoryEntry.toMediaItemModel(): MediaItemModel {
        val matchedServer = settingsStore.servers.value.firstOrNull { it.id == serverId }
        val srvName = serverName.ifBlank { matchedServer?.name.orEmpty() }
        val tok = if (matchedServer != null && (matchedServer.type == ServerType.EMBY || matchedServer.type == ServerType.JELLYFIN)) {
            matchedServer.accessToken
        } else ""
        val resolvedPoster = reattachApiKeyToImageUrl(posterUrl, tok)
        val resolvedBackdrop = reattachApiKeyToImageUrl(backdropUrl, tok)
        val resolvedThumb = reattachApiKeyToImageUrl(thumbUrl, tok) ?: resolvedBackdrop ?: resolvedPoster
        val pct = if (durationMs > 0L) {
            (positionMs.toFloat() * 100f / durationMs.toFloat()).coerceIn(0f, 100f)
        } else 0f
        val spec = VideoStreamSpec(dynamicRange = dynamicRange)
        val fallbackSources = if (streamUrl.isNotBlank()) {
            listOf(
                MediaSourceVersion(
                    id = itemId,
                    name = title,
                    streamUrl = streamUrl,
                    videoSpec = spec
                )
            )
        } else emptyList()

        return MediaItemModel(
            id = itemId,
            serverId = serverId,
            serverName = srvName,
            serverType = serverType,
            title = title,
            type = itemType,
            overview = subtitle,
            posterUrl = resolvedPoster,
            backdropUrl = resolvedBackdrop,
            thumbUrl = resolvedThumb,
            runtimeTicks = durationMs * 10_000L,
            playbackPositionTicks = positionMs * 10_000L,
            playedPercentage = pct,
            lastPlayedEpochMs = updatedAtEpochMs,
            seriesId = seriesId,
            seriesName = seriesName,
            parentIndexNumber = parentIndexNumber,
            indexNumber = indexNumber,
            videoSpec = spec,
            mediaSources = fallbackSources,
            directPath = streamUrl.ifBlank { null }
        )
    }

    private data class SingleServerSlice(
        val server: MediaServerConfig,
        val latencyMs: Long? = null,
        val heroItems: List<MediaItemModel> = emptyList(),
        val resumeItems: List<MediaItemModel> = emptyList(),
        val nextUpItems: List<MediaItemModel> = emptyList(),
        val libraryViews: List<MediaLibraryView> = emptyList(),
        val libraryRows: List<HomeLibraryRow> = emptyList()
    )

    private suspend fun fetchViewsOnly(server: MediaServerConfig): List<MediaLibraryView> {
        return when (server.type) {
            ServerType.EMBY, ServerType.JELLYFIN -> embyClient.getLibraries(server)
            ServerType.WEBDAV, ServerType.SMB -> {
                val count = settingsStore.scrapedItems.value.count { it.serverId == server.id }
                listOf(
                    MediaLibraryView(
                        id = server.id,
                        serverId = server.id,
                        serverName = server.name,
                        serverType = server.type,
                        name = server.name,
                        collectionType = "movies",
                        itemCount = count
                    )
                )
            }
            ServerType.LOCAL -> listOf(
                MediaLibraryView(
                    id = "local_usb",
                    serverId = server.id,
                    serverName = server.name,
                    serverType = ServerType.LOCAL,
                    name = server.name.ifBlank { "本地与 USB 存储" },
                    collectionType = "videos"
                )
            )
        }
    }

    private suspend fun loadSingleServerSlice(
        active: MediaServerConfig,
        showServerBadgeInRow: Boolean
    ): SingleServerSlice = coroutineScope {
        when (active.type) {
            ServerType.EMBY, ServerType.JELLYFIN -> {
                // Per-request timeouts ensure 1 slow endpoint or library never blanks the entire server!
                val pingDeferred = async { withTimeoutOrNull(4_000L) { embyClient.pingLatencyMs(active) } }
                val heroDeferred = async { withTimeoutOrNull(7_000L) { embyClient.getHeroFeaturedItems(active, limit = 6) }.orEmpty() }
                val resumeDeferred = async { withTimeoutOrNull(7_000L) { embyClient.getResumeItems(active, limit = 16) }.orEmpty() }
                val recentDeferred = async { withTimeoutOrNull(7_000L) { embyClient.getRecentlyPlayedItems(active, limit = 8) }.orEmpty() }
                val nextUpDeferred = async { withTimeoutOrNull(7_000L) { embyClient.getNextUpEpisodes(active, limit = 12) }.orEmpty() }
                val viewsDeferred = async { withTimeoutOrNull(7_000L) { embyClient.getLibraries(active) }.orEmpty() }

                val views = viewsDeferred.await()
                val libSemaphore = Semaphore(4)
                val rows = views.map { view ->
                    async {
                        libSemaphore.withPermit {
                            val latest = withTimeoutOrNull(7_000L) {
                                embyClient.getLatestInLibrary(active, view.id, limit = 16)
                            }.orEmpty()
                            HomeLibraryRow(view, latest, showServerBadge = showServerBadgeInRow)
                        }
                    }
                }.awaitAll().filter { it.items.isNotEmpty() }

                val heroes = heroDeferred.await().ifEmpty {
                    rows.flatMap { it.items }.take(5)
                }

                // Combine active Resume + recent Played and collapse episodes of the same TV series!
                val combinedHistory = deduplicateWatchHistoryBySeries(
                    resumeDeferred.await() + recentDeferred.await(),
                    limit = 24
                )

                SingleServerSlice(
                    server = active,
                    latencyMs = pingDeferred.await(),
                    heroItems = heroes,
                    resumeItems = combinedHistory,
                    nextUpItems = nextUpDeferred.await(),
                    libraryViews = views,
                    libraryRows = rows
                )
            }

            ServerType.WEBDAV, ServerType.SMB -> {
                withContext(Dispatchers.IO) { settingsStore.awaitInitialHydration() }
                val tmdbKey = settingsStore.settings.value.tmdbApiKey
                val cached = settingsStore.scrapedItems.value
                    .filter { it.serverId == active.id }
                    .map { if (it.serverName.isBlank()) it.copy(serverName = active.name) else it }
                val items = cached.ifEmpty {
                    val scanned = if (active.type == ServerType.WEBDAV) {
                        remoteClient.scanWebDavVideos(active, tmdbKey)
                    } else {
                        remoteClient.scanSmbVideos(active, tmdbKey)
                    }.map { it.copy(serverName = active.name) }
                    settingsStore.saveScrapedItems(active.id, scanned)
                    if (scanned.isNotEmpty()) {
                        searchIndex.ingestItems(scanned, markServerCompleteId = active.id)
                    }
                    scanned
                }
                val libView = MediaLibraryView(
                    id = active.id,
                    serverId = active.id,
                    serverName = active.name,
                    serverType = active.type,
                    name = active.name,
                    collectionType = "movies",
                    backdropUrl = items.firstOrNull()?.backdropUrl,
                    imageUrl = items.firstOrNull()?.backdropUrl ?: items.firstOrNull()?.posterUrl,
                    itemCount = items.size
                )
                SingleServerSlice(
                    server = active,
                    heroItems = items.take(5),
                    libraryViews = listOf(libView),
                    libraryRows = if (items.isNotEmpty()) {
                        listOf(HomeLibraryRow(libView, items, showServerBadge = showServerBadgeInRow))
                    } else emptyList()
                )
            }

            ServerType.LOCAL -> {
                val localItems = scanLocalDeviceVideos(
                    serverId = active.id,
                    serverName = active.name.ifBlank { "本地存储" }
                )
                val libView = MediaLibraryView(
                    id = "local_usb",
                    serverId = active.id,
                    serverName = active.name,
                    serverType = ServerType.LOCAL,
                    name = active.name.ifBlank { "本机与 USB 存储" },
                    collectionType = "videos",
                    itemCount = localItems.size
                )
                SingleServerSlice(
                    server = active,
                    heroItems = localItems.take(5),
                    libraryViews = listOf(libView),
                    libraryRows = if (localItems.isNotEmpty()) {
                        listOf(HomeLibraryRow(libView, localItems, showServerBadge = showServerBadgeInRow))
                    } else emptyList()
                )
            }
        }
    }

    private fun <T> interleaveLists(lists: List<List<T>>): List<T> {
        if (lists.isEmpty()) return emptyList()
        if (lists.size == 1) return lists[0]
        val maxLen = lists.maxOfOrNull { it.size } ?: 0
        val out = ArrayList<T>(lists.sumOf { it.size })
        for (i in 0 until maxLen) {
            for (list in lists) {
                if (i < list.size) out.add(list[i])
            }
        }
        return out
    }

    suspend fun pingAllEmbyServers(): Map<String, Long?> = coroutineScope {
        settingsStore.servers.value
            .filter { it.type == ServerType.EMBY || it.type == ServerType.JELLYFIN }
            .map { srv -> async { srv.id to embyClient.pingLatencyMs(srv) } }
            .awaitAll()
            .toMap()
    }

    suspend fun rescanRemoteSource(config: MediaServerConfig): List<MediaItemModel> {
        val tmdbKey = settingsStore.settings.value.tmdbApiKey
        val items = when (config.type) {
            ServerType.WEBDAV -> remoteClient.scanWebDavVideos(config, tmdbKey)
            ServerType.SMB -> remoteClient.scanSmbVideos(config, tmdbKey)
            else -> emptyList()
        }.map { it.copy(serverName = config.name) }
        settingsStore.saveScrapedItems(config.id, items)
        searchIndex.removeServer(config.id)
        if (items.isNotEmpty()) {
            searchIndex.ingestItems(items, markServerCompleteId = config.id)
        }
        return items
    }

    private fun filterAndSortLocalCatalog(
        raw: List<MediaItemModel>,
        sortBy: String,
        sortOrder: String,
        filterKey: String,
        startIndex: Int,
        limit: Int
    ): Pair<List<MediaItemModel>, Int> {
        val filtered = when (filterKey) {
            "4K" -> raw.filter { it.videoSpec.width >= 3800 || it.videoSpec.height >= 2000 }
            "UNPLAYED" -> raw.filter { !it.isPlayed }
            "FAVORITE" -> raw.filter { it.isFavorite }
            else -> raw
        }
        val asc = sortOrder.equals("Ascending", ignoreCase = true)
        val sorted = when {
            sortBy.contains("SortName", ignoreCase = true) && !sortBy.startsWith("DateCreated", true) ->
                if (asc) filtered.sortedBy { it.title.lowercase() } else filtered.sortedByDescending { it.title.lowercase() }
            sortBy.contains("CommunityRating", ignoreCase = true) ->
                if (asc) filtered.sortedBy { it.communityRating ?: 0f } else filtered.sortedByDescending { it.communityRating ?: 0f }
            sortBy.contains("PremiereDate", ignoreCase = true) || sortBy.contains("ProductionYear", ignoreCase = true) ->
                if (asc) filtered.sortedBy { it.productionYear ?: 0 } else filtered.sortedByDescending { it.productionYear ?: 0 }
            else -> if (asc) filtered.reversed() else filtered
        }
        val total = sorted.size
        if (startIndex >= total) return emptyList<MediaItemModel>() to total
        val end = (startIndex + limit).coerceAtMost(total)
        return sorted.subList(startIndex, end) to total
    }

    suspend fun loadLibraryCatalogPaged(
        library: MediaLibraryView,
        sortBy: String = "DateCreated,SortName",
        sortOrder: String = "Descending",
        filterKey: String = "ALL",
        startIndex: Int = 0,
        limit: Int = 60
    ): Pair<List<MediaItemModel>, Int> {
        val server = settingsStore.servers.value.firstOrNull { it.id == library.serverId }
            ?: return (emptyList<MediaItemModel>() to 0)
        return when (server.type) {
            ServerType.EMBY, ServerType.JELLYFIN -> {
                val extraFilters = when (filterKey) {
                    "UNPLAYED" -> "IsUnplayed"
                    "FAVORITE" -> "IsFavorite"
                    else -> ""
                }
                embyClient.getLibraryItemsPaged(
                    config = server,
                    libraryId = library.id,
                    sortBy = sortBy,
                    sortOrder = sortOrder,
                    extraFilters = extraFilters,
                    is4kOnly = (filterKey == "4K"),
                    startIndex = startIndex,
                    limit = limit
                )
            }
            ServerType.WEBDAV, ServerType.SMB -> {
                val all = settingsStore.scrapedItems.value
                    .filter { it.serverId == server.id }
                    .map { it.copy(serverName = server.name) }
                filterAndSortLocalCatalog(all, sortBy, sortOrder, filterKey, startIndex, limit)
            }
            ServerType.LOCAL -> {
                val all = scanLocalDeviceVideos(serverId = server.id, serverName = server.name.ifBlank { "本地存储" })
                filterAndSortLocalCatalog(all, sortBy, sortOrder, filterKey, startIndex, limit)
            }
        }
    }

    suspend fun searchByPerson(
        personName: String,
        personId: String = "",
        preferredServerId: String? = null
    ): List<MediaItemModel> = coroutineScope {
        val embyServers = settingsStore.servers.value.filter {
            it.type == ServerType.EMBY || it.type == ServerType.JELLYFIN
        }
        val jobs = embyServers.map { srv ->
            async {
                withTimeoutOrNull(8_000L) {
                    // Use exact personId only on the server it originated from; match by name on other servers!
                    val pid = if (srv.id == preferredServerId) personId else ""
                    embyClient.getItemsByPerson(srv, personName, pid, limit = 40)
                }.orEmpty()
            }
        }
        interleaveLists(jobs.awaitAll()).distinctBy { "${it.serverId}::${it.id}" }.take(60)
    }

    suspend fun loadLibraryWatchHistory(library: MediaLibraryView): List<MediaItemModel> {
        val server = settingsStore.servers.value.firstOrNull { it.id == library.serverId } ?: return emptyList()
        return if (server.type == ServerType.EMBY || server.type == ServerType.JELLYFIN) {
            val playedInLib = embyClient.getRecentlyPlayedItems(server, parentId = library.id, limit = 20)
            val resumeInLib = embyClient.getResumeItems(server, parentId = library.id, limit = 16)
            deduplicateWatchHistoryBySeries(resumeInLib + playedInLib, limit = 24)
        } else {
            deduplicateWatchHistoryBySeries(
                settingsStore.history.value
                    .filter { it.serverId == library.serverId }
                    .map { it.toMediaItemModel() },
                limit = 24
            )
        }
    }

    suspend fun loadItemDetail(item: MediaItemModel): MediaItemModel {
        val server = settingsStore.servers.value.firstOrNull { it.id == item.serverId } ?: return item
        return if (server.type == ServerType.EMBY || server.type == ServerType.JELLYFIN) {
            embyClient.getItemDetail(server, item.id) ?: item
        } else {
            item
        }
    }

    suspend fun loadSeasons(series: MediaItemModel): List<MediaItemModel> {
        val server = settingsStore.servers.value.firstOrNull { it.id == series.serverId } ?: return emptyList()
        return if (server.type == ServerType.EMBY || server.type == ServerType.JELLYFIN) {
            embyClient.getSeasons(server, series.id)
        } else emptyList()
    }

    suspend fun loadEpisodes(
        seriesId: String,
        serverId: String,
        seasonId: String?,
        lightweight: Boolean = false
    ): List<MediaItemModel> {
        val server = settingsStore.servers.value.firstOrNull { it.id == serverId } ?: return emptyList()
        return if (server.type == ServerType.EMBY || server.type == ServerType.JELLYFIN) {
            embyClient.getEpisodes(server, seriesId, seasonId, lightweight = lightweight)
        } else emptyList()
    }

    fun instantLocalSearch(query: String, filterServerId: String? = null): List<MediaItemModel> {
        if (query.isBlank()) return emptyList()
        val activeServerIds = settingsStore.servers.value.mapTo(HashSet()) { it.id }
        return searchIndex.searchLocalIndex(
            query = query,
            filterServerId = filterServerId,
            allowedServerIds = activeServerIds,
            limit = 48
        )
    }

    suspend fun globalSearch(query: String, filterServerId: String? = null): List<MediaItemModel> = coroutineScope {
        val cleanQuery = query.trim()
        if (cleanQuery.isEmpty()) return@coroutineScope emptyList()

        val allServers = settingsStore.servers.value
        val activeServerIds = allServers.mapTo(HashSet()) { it.id }
        triggerBackgroundIndexWarmup(allServers)

        val embyServers = allServers.filter {
            (filterServerId == null || it.id == filterServerId) &&
                (it.type == ServerType.EMBY || it.type == ServerType.JELLYFIN)
        }

        // Ensure disk cache or initial catalog page is ready without duplicating in-flight background warmup
        val ensureIndexJobs = embyServers.map { srv ->
            async(Dispatchers.IO) {
                val cachedCount = searchIndex.loadDiskCacheIfPresent(srv.id, srv.name, srv.type, srv.accessToken)
                if (cachedCount < 40) {
                    val existingWarmup = activeIndexingJobs[srv.id]
                    if (existingWarmup != null) {
                        withTimeoutOrNull(4_000L) { existingWarmup.await() }
                    } else {
                        withTimeoutOrNull(6_000L) {
                            val fetched = embyClient.fetchLightweightSearchCatalogPage(srv, startIndex = 0, limit = 1500)
                            if (fetched != null && fetched.first.isNotEmpty()) {
                                searchIndex.ingestItems(fetched.first)
                            }
                        }
                    }
                }
            }
        }

        val embyJobs = embyServers.map { srv ->
            async {
                withTimeoutOrNull(9_000L) {
                    val res = embyClient.search(srv, cleanQuery, limit = 28)
                    if (res.isNotEmpty()) searchIndex.ingestItems(res)
                    res
                }.orEmpty()
            }
        }

        ensureIndexJobs.awaitAll()

        // 1. Pinyin Initials ("wbsys") + Full Pinyin + English Word Acronym ("dh", "lotr") local index hits
        //    (covers Emby, Jellyfin, WebDAV, and SMB items without redundant O(N) re-keying!)
        val indexHits = searchIndex.searchLocalIndex(
            query = cleanQuery,
            filterServerId = filterServerId,
            allowedServerIds = activeServerIds,
            limit = 48
        )

        // 2. Server-side Emby search hits (covers actor names, plot keywords, episode titles, or unindexed pages)
        val remoteHits = interleaveLists(embyJobs.awaitAll())

        // Merge & deduplicate preserving Pinyin/Acronym exact ranking first, enriched by remote metadata
        val merged = LinkedHashMap<String, MediaItemModel>(64)
        for (item in indexHits) {
            merged["${item.serverId}::${item.id}"] = item
        }
        for (item in remoteHits) {
            val k = "${item.serverId}::${item.id}"
            // Prefer remote item when same key so Overview / MediaStreams are already populated
            merged[k] = item
        }

        // Precompute scores ONCE (O(N) JNI calls instead of O(N log N) inside comparator!)
        merged.values
            .map { item ->
                val sc = searchIndex.scoreItemCachedOrCompute(item, cleanQuery)
                item to (if (sc > 0) sc else 50)
            }
            .sortedByDescending { it.second }
            .take(60)
            .map { it.first }
    }

    suspend fun toggleFavorite(item: MediaItemModel): Boolean {
        val server = settingsStore.servers.value.firstOrNull { it.id == item.serverId } ?: return false
        return if (server.type == ServerType.EMBY || server.type == ServerType.JELLYFIN) {
            embyClient.toggleFavorite(server, item.id, !item.isFavorite)
        } else false
    }

    suspend fun togglePlayed(item: MediaItemModel): Boolean {
        val server = settingsStore.servers.value.firstOrNull { it.id == item.serverId } ?: return false
        return if (server.type == ServerType.EMBY || server.type == ServerType.JELLYFIN) {
            embyClient.togglePlayed(server, item.id, !item.isPlayed)
        } else false
    }

    private val reporting = kotlinx.coroutines.sync.Mutex()

    suspend fun reportStart(item: MediaItemModel, sourceId: String, streamUrl: String, positionMs: Long) {
        // Persist local watch history IMMEDIATELY outside network lock so slow servers never delay or drop progress!
        recordLocalHistorySnapshot(item, streamUrl, positionMs, item.durationMs)
        val server = settingsStore.servers.value.firstOrNull { it.id == item.serverId }
        if (server != null && (server.type == ServerType.EMBY || server.type == ServerType.JELLYFIN)) {
            reporting.withLock {
                val sessionKey = "${item.serverId}::${item.id}"
                val sessionId = "onetv_${UUID.randomUUID().toString().replace("-", "")}"
                activePlaySessionIds[sessionKey] = sessionId
                withTimeoutOrNull(5_000L) {
                    embyClient.reportPlaybackStart(server, item.id, sourceId, positionMs, sessionId)
                }
            }
        }
    }

    suspend fun reportProgress(
        item: MediaItemModel,
        sourceId: String,
        streamUrl: String,
        positionMs: Long,
        durationMs: Long,
        isPaused: Boolean
    ) {
        recordLocalHistorySnapshot(item, streamUrl, positionMs, durationMs)
        val server = settingsStore.servers.value.firstOrNull { it.id == item.serverId }
        if (server != null && (server.type == ServerType.EMBY || server.type == ServerType.JELLYFIN)) {
            val sessionKey = "${item.serverId}::${item.id}"
            // Supersede any stale/hung in-flight progress report for this item before acquiring reporting lock
            val myJob = SupervisorJob(currentCoroutineContext()[Job])
            activeProgressJobs.put(sessionKey, myJob)?.cancel()
            try {
                withContext(myJob) {
                    reporting.withLock {
                        val sessionId = activePlaySessionIds.computeIfAbsent(sessionKey) {
                            "onetv_${UUID.randomUUID().toString().replace("-", "")}"
                        }
                        withTimeoutOrNull(5_000L) {
                            embyClient.reportPlaybackProgress(server, item.id, sourceId, positionMs, isPaused, sessionId)
                        }
                    }
                }
            } catch (ce: CancellationException) {
                if (!currentCoroutineContext().isActive) throw ce
            } finally {
                activeProgressJobs.remove(sessionKey, myJob)
                myJob.complete()
            }
        }
    }

    suspend fun reportStop(item: MediaItemModel, sourceId: String, streamUrl: String, positionMs: Long, durationMs: Long) {
        recordLocalHistorySnapshot(item, streamUrl, positionMs, durationMs)
        val server = settingsStore.servers.value.firstOrNull { it.id == item.serverId }
        if (server != null && (server.type == ServerType.EMBY || server.type == ServerType.JELLYFIN)) {
            val sessionKey = "${item.serverId}::${item.id}"
            // Immediately cancel any hung in-flight progress POST so Stopped reports without head-of-line blocking!
            activeProgressJobs.remove(sessionKey)?.cancel()
            reporting.withLock {
                val sessionId = activePlaySessionIds.remove(sessionKey)
                withTimeoutOrNull(5_000L) {
                    embyClient.reportPlaybackStopped(server, item.id, sourceId, positionMs, sessionId)
                }
            }
        }
    }

    private fun recordLocalHistorySnapshot(
        item: MediaItemModel,
        streamUrl: String,
        positionMs: Long,
        durationMs: Long
    ) {
        if (item.serverId == "direct") return
        val srvName = item.serverName.ifBlank {
            settingsStore.servers.value.firstOrNull { it.id == item.serverId }?.name.orEmpty()
        }
        settingsStore.recordWatchHistory(
            LocalWatchHistoryEntry(
                itemId = item.id,
                serverId = item.serverId,
                serverName = srvName,
                serverType = item.serverType,
                itemType = item.type,
                title = item.title,
                subtitle = item.seriesName ?: item.productionYear?.toString().orEmpty(),
                seriesId = item.seriesId,
                seriesName = item.seriesName,
                parentIndexNumber = item.parentIndexNumber,
                indexNumber = item.indexNumber,
                dynamicRange = item.videoSpec.dynamicRange,
                posterUrl = item.posterUrl,
                backdropUrl = item.backdropUrl,
                thumbUrl = item.thumbUrl ?: item.backdropUrl,
                streamUrl = streamUrl,
                positionMs = positionMs,
                durationMs = durationMs.coerceAtLeast(item.durationMs),
                updatedAtEpochMs = System.currentTimeMillis()
            )
        )
    }

    suspend fun scanLocalDeviceVideos(
        serverId: String = "local",
        serverName: String = "本地存储"
    ): List<MediaItemModel> = withContext(Dispatchers.IO) {
        val list = mutableListOf<MediaItemModel>()
        runCatching {
            val projection = arrayOf(
                MediaStore.Video.Media._ID,
                MediaStore.Video.Media.DISPLAY_NAME,
                MediaStore.Video.Media.DURATION,
                MediaStore.Video.Media.SIZE,
                MediaStore.Video.Media.WIDTH,
                MediaStore.Video.Media.HEIGHT
            )
            context.contentResolver.query(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                projection,
                null,
                null,
                "${MediaStore.Video.Media.DATE_ADDED} DESC"
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
                val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
                val durCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DURATION)
                val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.SIZE)
                val wCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.WIDTH)
                val hCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.HEIGHT)

                while (cursor.moveToNext()) {
                    val id = cursor.getLong(idCol)
                    val name = cursor.getString(nameCol) ?: "本地视频_$id"
                    val durMs = cursor.getLong(durCol)
                    val size = cursor.getLong(sizeCol)
                    val w = cursor.getInt(wCol)
                    val h = cursor.getInt(hCol)
                    val uri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id).toString()
                    val parsed = SmartFilenameParser.parse(name)
                    val mergedSpec = parsed.videoSpec.copy(
                        width = if (w > 0) w else parsed.videoSpec.width,
                        height = if (h > 0) h else parsed.videoSpec.height
                    )

                    list += MediaItemModel(
                        id = "local_$id",
                        serverId = serverId,
                        serverName = serverName,
                        serverType = ServerType.LOCAL,
                        title = parsed.cleanTitle,
                        originalTitle = name,
                        type = MediaItemType.VIDEO_FILE,
                        overview = name,
                        runtimeTicks = durMs * 10_000L,
                        videoSpec = mergedSpec,
                        primaryAudioSpec = parsed.audioSpec,
                        mediaSources = listOf(
                            MediaSourceVersion(
                                id = "local_$id",
                                name = name,
                                path = uri,
                                streamUrl = uri,
                                sizeBytes = size,
                                videoSpec = mergedSpec
                            )
                        ),
                        directPath = uri
                    )
                }
            }
        }
        list
    }
}
