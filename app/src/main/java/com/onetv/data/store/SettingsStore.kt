package com.onetv.data.store

import android.content.Context
import com.onetv.model.LocalWatchHistoryEntry
import com.onetv.model.MediaItemModel
import com.onetv.model.MediaServerConfig
import com.onetv.model.PerSeriesSkipConfig
import com.onetv.model.PlayerSettings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.concurrent.Executors

/**
 * Non-blocking, crash-safe JSON persistence store:
 * - Only tiny critical configs (`servers.json`, `player_settings.json`) are loaded synchronously at startup.
 * - Larger secondary caches (`watch_history`, `scraped_items`, `series_skip`, `recent_searches`) hydrate on a
 *   dedicated single-threaded IO executor so `MainActivity.onCreate()` never stalls on disk I/O.
 * - All mutations update in-memory StateFlows in 0ms and persist asynchronously via atomic `.tmp -> rename` writes.
 */
class SettingsStore(context: Context) {
    private val appDir = File(context.filesDir, "onetv_store").apply { mkdirs() }
    private val serversFile = File(appDir, "servers.json")
    private val settingsFile = File(appDir, "player_settings.json")
    private val historyFile = File(appDir, "watch_history.json")
    private val skipFile = File(appDir, "series_skip.json")
    private val scrapedCacheFile = File(appDir, "scraped_items.json")
    private val recentSearchesFile = File(appDir, "recent_searches.json")
    private val homeCacheFile = File(appDir, "home_dashboard_cache.json")

    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "OneTvStoreIO").apply { isDaemon = true }
    }

    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = false
        encodeDefaults = true
    }

    private val _servers = MutableStateFlow(loadServers())
    val servers: StateFlow<List<MediaServerConfig>> = _servers.asStateFlow()

    private val _settings = MutableStateFlow(loadSettings())
    val settings: StateFlow<PlayerSettings> = _settings.asStateFlow()

    private val _history = MutableStateFlow<List<LocalWatchHistoryEntry>>(emptyList())
    val history: StateFlow<List<LocalWatchHistoryEntry>> = _history.asStateFlow()

    private val _skipConfigs = MutableStateFlow<Map<String, PerSeriesSkipConfig>>(emptyMap())
    val skipConfigs: StateFlow<Map<String, PerSeriesSkipConfig>> = _skipConfigs.asStateFlow()

    private val _scrapedItems = MutableStateFlow<List<MediaItemModel>>(emptyList())
    val scrapedItems: StateFlow<List<MediaItemModel>> = _scrapedItems.asStateFlow()

    private val _recentSearches = MutableStateFlow<List<String>>(emptyList())
    val recentSearches: StateFlow<List<String>> = _recentSearches.asStateFlow()

    @Volatile private var historyMutated = false
    @Volatile private var skipsMutated = false
    @Volatile private var scrapedMutated = false
    @Volatile private var searchesMutated = false
    private val hydrationLatch = java.util.concurrent.CountDownLatch(1)

    fun awaitInitialHydration(timeoutMs: Long = 1500L) {
        runCatching { hydrationLatch.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS) }
    }

    init {
        // Hydrate secondary stores off the main thread immediately on startup
        ioExecutor.execute {
            try {
                val loadedHistory = loadHistory()
                synchronized(this) {
                    if (!historyMutated) {
                        _history.value = loadedHistory
                    } else if (loadedHistory.isNotEmpty()) {
                        val existingKeys = _history.value.mapTo(HashSet()) { "${it.serverId}::${it.itemId}" }
                        val merged = (_history.value + loadedHistory.filterNot { "${it.serverId}::${it.itemId}" in existingKeys })
                            .take(80)
                        _history.value = merged
                    }
                }
                val loadedSkips = loadSkipConfigs()
                synchronized(this) {
                    if (!skipsMutated) _skipConfigs.value = loadedSkips
                    else if (loadedSkips.isNotEmpty()) _skipConfigs.value = loadedSkips + _skipConfigs.value
                }
                val loadedScraped = loadScrapedItems()
                synchronized(this) {
                    if (!scrapedMutated) _scrapedItems.value = loadedScraped
                }
                val loadedSearches = loadRecentSearches()
                synchronized(this) {
                    if (!searchesMutated) _recentSearches.value = loadedSearches
                }
            } finally {
                hydrationLatch.countDown()
            }
        }
    }

    private fun writeAtomicAsync(targetFile: File, payloadProvider: () -> String) {
        ioExecutor.execute {
            runCatching {
                val content = payloadProvider()
                val tmp = File(targetFile.parentFile, "${targetFile.name}.tmp")
                tmp.writeText(content, Charsets.UTF_8)
                if (!tmp.renameTo(targetFile)) {
                    targetFile.writeText(content, Charsets.UTF_8)
                    tmp.delete()
                }
            }
        }
    }

    private fun loadRecentSearches(): List<String> = runCatching {
        if (recentSearchesFile.exists()) json.decodeFromString<List<String>>(recentSearchesFile.readText())
        else emptyList()
    }.getOrDefault(emptyList())

    @Synchronized
    fun recordSearchQuery(query: String) {
        val cleaned = query.trim()
        if (cleaned.length < 2) return
        searchesMutated = true
        val updated = (listOf(cleaned) + _recentSearches.value.filterNot { it.equals(cleaned, ignoreCase = true) })
            .take(12)
        _recentSearches.value = updated
        writeAtomicAsync(recentSearchesFile) { json.encodeToString(updated) }
    }

    @Synchronized
    fun clearRecentSearches() {
        searchesMutated = true
        _recentSearches.value = emptyList()
        ioExecutor.execute { runCatching { if (recentSearchesFile.exists()) recentSearchesFile.delete() } }
    }

    fun loadHomeDashboardCacheRaw(): String? = runCatching {
        if (homeCacheFile.exists()) homeCacheFile.readText() else null
    }.getOrNull()

    fun saveHomeDashboardCacheRaw(rawJson: String) {
        writeAtomicAsync(homeCacheFile) { rawJson }
    }

    private fun loadServers(): List<MediaServerConfig> = runCatching {
        if (serversFile.exists()) json.decodeFromString<List<MediaServerConfig>>(serversFile.readText())
        else emptyList()
    }.getOrDefault(emptyList())

    private fun loadSettings(): PlayerSettings = runCatching {
        if (settingsFile.exists()) json.decodeFromString<PlayerSettings>(settingsFile.readText())
        else PlayerSettings()
    }.getOrDefault(PlayerSettings())

    private fun loadHistory(): List<LocalWatchHistoryEntry> = runCatching {
        if (historyFile.exists()) {
            val raw = json.decodeFromString<List<LocalWatchHistoryEntry>>(historyFile.readText())
            val cleaned = deduplicateLocalHistory(raw.filterNot { it.serverId == "direct" })
            if (cleaned.size != raw.size) {
                writeAtomicAsync(historyFile) { json.encodeToString(cleaned) }
            }
            cleaned
        } else emptyList()
    }.getOrDefault(emptyList())

    private fun localSeriesMatch(a: LocalWatchHistoryEntry, b: LocalWatchHistoryEntry): Boolean {
        if (a.serverId != b.serverId) return false
        if (a.itemId == b.itemId) return true
        val aSid = a.seriesId?.takeIf { it.isNotBlank() } ?: if (a.itemType == com.onetv.model.MediaItemType.SERIES) a.itemId else null
        val bSid = b.seriesId?.takeIf { it.isNotBlank() } ?: if (b.itemType == com.onetv.model.MediaItemType.SERIES) b.itemId else null
        if (aSid != null && bSid != null && aSid == bSid) return true
        val aSname = (a.seriesName?.takeIf { it.isNotBlank() }
            ?: if (a.itemType == com.onetv.model.MediaItemType.SERIES) a.title else null)
            ?.trim()?.lowercase()
        val bSname = (b.seriesName?.takeIf { it.isNotBlank() }
            ?: if (b.itemType == com.onetv.model.MediaItemType.SERIES) b.title else null)
            ?.trim()?.lowercase()
        return aSname != null && bSname != null && aSname == bSname
    }

    private fun deduplicateLocalHistory(entries: List<LocalWatchHistoryEntry>): List<LocalWatchHistoryEntry> {
        val sorted = entries.sortedByDescending { it.updatedAtEpochMs }
        val result = ArrayList<LocalWatchHistoryEntry>(sorted.size)
        for (entry in sorted) {
            if (result.none { localSeriesMatch(it, entry) }) {
                result.add(entry)
            }
        }
        return result.take(80)
    }

    private fun loadSkipConfigs(): Map<String, PerSeriesSkipConfig> = runCatching {
        if (skipFile.exists()) {
            json.decodeFromString<List<PerSeriesSkipConfig>>(skipFile.readText())
                .associateBy { it.seriesId }
        } else emptyMap()
    }.getOrDefault(emptyMap())

    private fun loadScrapedItems(): List<MediaItemModel> = runCatching {
        if (scrapedCacheFile.exists()) json.decodeFromString<List<MediaItemModel>>(scrapedCacheFile.readText())
        else emptyList()
    }.getOrDefault(emptyList())

    @Synchronized
    fun upsertServer(config: MediaServerConfig) {
        val current = _servers.value.toMutableList()
        if (config.isDefaultHome) {
            for (i in current.indices) {
                current[i] = current[i].copy(isDefaultHome = false)
            }
        }
        val idx = current.indexOfFirst { it.id == config.id }
        val assigned = if (idx >= 0) {
            config.copy(sortOrder = current[idx].sortOrder)
        } else {
            val nextOrder = (current.maxOfOrNull { it.sortOrder } ?: -1) + 1
            config.copy(sortOrder = nextOrder)
        }
        if (idx >= 0) current[idx] = assigned else current.add(assigned)
        val sorted = current.sortedBy { it.sortOrder }
        _servers.value = sorted
        writeAtomicAsync(serversFile) { json.encodeToString(sorted) }
    }

    @Synchronized
    fun moveServer(serverId: String, direction: Int) {
        val list = _servers.value.sortedBy { it.sortOrder }.toMutableList()
        val idx = list.indexOfFirst { it.id == serverId }
        if (idx < 0) return
        val target = (idx + direction).coerceIn(0, list.lastIndex)
        if (target == idx) return
        val item = list.removeAt(idx)
        list.add(target, item)
        val reindexed = list.mapIndexed { i, srv -> srv.copy(sortOrder = i) }
        _servers.value = reindexed
        writeAtomicAsync(serversFile) { json.encodeToString(reindexed) }
    }

    @Synchronized
    fun removeServer(serverId: String) {
        val updated = _servers.value.filterNot { it.id == serverId }
        _servers.value = updated
        writeAtomicAsync(serversFile) { json.encodeToString(updated) }
    }

    @Synchronized
    fun updateSettings(transform: (PlayerSettings) -> PlayerSettings) {
        val updated = transform(_settings.value)
        _settings.value = updated
        writeAtomicAsync(settingsFile) { json.encodeToString(updated) }
    }

    @Synchronized
    fun recordWatchHistory(entry: LocalWatchHistoryEntry) {
        historyMutated = true
        val current = _history.value
            .filterNot { localSeriesMatch(it, entry) }
            .toMutableList()
        current.add(0, entry)
        val trimmed = current.take(80)
        _history.value = trimmed
        writeAtomicAsync(historyFile) { json.encodeToString(trimmed) }
    }

    @Synchronized
    fun clearWatchHistory() {
        historyMutated = true
        _history.value = emptyList()
        ioExecutor.execute { runCatching { if (historyFile.exists()) historyFile.delete() } }
    }

    @Synchronized
    fun upsertSeriesSkip(config: PerSeriesSkipConfig) {
        skipsMutated = true
        val updated = _skipConfigs.value.toMutableMap()
        updated[config.seriesId] = config
        _skipConfigs.value = updated
        writeAtomicAsync(skipFile) { json.encodeToString(updated.values.toList()) }
    }

    @Synchronized
    fun saveScrapedItems(serverId: String, items: List<MediaItemModel>) {
        scrapedMutated = true
        val others = _scrapedItems.value.filterNot { it.serverId == serverId }
        val merged = others + items
        _scrapedItems.value = merged
        writeAtomicAsync(scrapedCacheFile) { json.encodeToString(merged) }
    }
}
