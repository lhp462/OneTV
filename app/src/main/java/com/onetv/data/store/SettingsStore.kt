package com.onetv.data.store

import android.content.Context
import com.onetv.core.network.NetworkSecurityUtils
import com.onetv.model.LocalWatchHistoryEntry
import com.onetv.model.MediaItemModel
import com.onetv.model.MediaItemType
import com.onetv.model.MediaServerConfig
import com.onetv.model.PerSeriesSkipConfig
import com.onetv.model.PlayerSettings
import com.onetv.model.ServerType
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Race-free, power-loss durable persistence store:
 * - Secrets (`password`, `accessToken`, `tmdbApiKey`) are stored encrypted in `CredentialStore` (Android Keystore AES-GCM)
 *   and stripped before writing `servers.json`, `player_settings.json`, `watch_history.json`, and per-server scraped shards.
 * - Initial secondary hydration runs FIRST on the single-threaded FIFO `ioExecutor`; every subsequent write reads the
 *   latest live `StateFlow.value` INSIDE `ioExecutor` after hydration, eliminating pre-hydration overwrite/data-loss races!
 * - Atomic writes call `FileOutputStream.fd.sync()` before rename to survive sudden TV box power loss.
 */
class SettingsStore(context: Context) {
    private val appDir = File(context.filesDir, "onetv_store").apply { mkdirs() }
    private val serversFile = File(appDir, "servers.json")
    private val settingsFile = File(appDir, "player_settings.json")
    private val historyFile = File(appDir, "watch_history.json")
    private val skipFile = File(appDir, "series_skip.json")
    private val legacyScrapedCacheFile = File(appDir, "scraped_items.json")
    private val scrapedDir = File(appDir, "scraped_shards").apply { mkdirs() }
    private val recentSearchesFile = File(appDir, "recent_searches.json")
    private val homeCacheFile = File(appDir, "home_dashboard_cache.json")

    private val credentialStore = CredentialStore(appDir)

    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "OneTvStoreIO").apply { isDaemon = true }
    }

    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = false
        encodeDefaults = false
    }

    private val _servers = MutableStateFlow(loadServersWithMigration())
    val servers: StateFlow<List<MediaServerConfig>> = _servers.asStateFlow()

    private val _settings = MutableStateFlow(loadSettingsWithMigration())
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
    @Volatile private var historyCleared = false
    @Volatile private var skipsMutated = false
    @Volatile private var searchesMutated = false
    @Volatile private var searchesCleared = false
    private val mutatedScrapedServerIds = HashSet<String>()
    private val removedServerIds = HashSet<String>()
    private val hydrationLatch = CountDownLatch(1)

    fun awaitInitialHydration(timeoutMs: Long = 1500L) {
        runCatching { hydrationLatch.await(timeoutMs, TimeUnit.MILLISECONDS) }
    }

    /** Drains queued writes on the single-threaded IO executor cleanly before process teardown. */
    fun flush(timeoutMs: Long = 1500L) {
        runCatching {
            val done = CountDownLatch(1)
            ioExecutor.execute { done.countDown() }
            done.await(timeoutMs, TimeUnit.MILLISECONDS)
        }
    }

    init {
        ioExecutor.execute {
            try {
                // 1. Hydrate watch history (respecting clearWatchHistory & removeServer called before hydration!)
                val loadedHistory = loadHistoryRaw()
                val cleanedDisk = deduplicateLocalHistory(loadedHistory.filterNot { it.serverId == "direct" })
                var historyNeedsRewrite = cleanedDisk.size != loadedHistory.size
                synchronized(this) {
                    val activeDisk = cleanedDisk.filterNot { it.serverId in removedServerIds }
                    when {
                        historyCleared -> {
                            // Never resurrect cleared history!
                            if (_history.value.isNotEmpty()) {
                                _history.value = _history.value.filterNot { it.serverId in removedServerIds }
                            }
                            historyNeedsRewrite = true
                        }
                        !historyMutated -> {
                            _history.value = activeDisk
                            if (activeDisk.size != cleanedDisk.size) historyNeedsRewrite = true
                        }
                        else -> {
                            _history.value = deduplicateLocalHistory(_history.value + activeDisk)
                            historyNeedsRewrite = true
                        }
                    }
                }
                if (historyNeedsRewrite) {
                    val snap = synchronized(this) { _history.value }
                    if (snap.isEmpty()) {
                        runCatching { if (historyFile.exists()) historyFile.delete() }
                    } else {
                        writeAtomicDurable(historyFile, json.encodeToString(snap.map { sanitizeHistoryEntry(it) }))
                    }
                }

                // 2. Hydrate per-series skip configs
                val loadedSkips = loadSkipConfigsRaw()
                synchronized(this) {
                    if (!skipsMutated) {
                        _skipConfigs.value = loadedSkips
                    } else if (loadedSkips.isNotEmpty()) {
                        _skipConfigs.value = loadedSkips + _skipConfigs.value
                    }
                }

                // 3. Hydrate per-server sharded scraped items (migrating legacy monolithic scraped_items.json if present)
                val loadedScraped = loadAllScrapedShardsWithMigration()
                synchronized(this) {
                    val keepFromDisk = loadedScraped.filter {
                        it.serverId !in removedServerIds && it.serverId !in mutatedScrapedServerIds
                    }
                    if (keepFromDisk.isNotEmpty()) {
                        _scrapedItems.value = _scrapedItems.value + keepFromDisk
                    }
                }

                // 4. Hydrate recent searches
                val loadedSearches = loadRecentSearchesRaw()
                synchronized(this) {
                    when {
                        searchesCleared -> Unit
                        !searchesMutated -> _recentSearches.value = loadedSearches
                        else -> _recentSearches.value = (_recentSearches.value + loadedSearches)
                            .distinctBy { it.lowercase() }
                            .take(12)
                    }
                }
            } finally {
                hydrationLatch.countDown()
            }
        }
    }

    private fun writeAtomicDurable(targetFile: File, content: String) {
        runCatching {
            targetFile.parentFile?.mkdirs()
            val bytes = content.toByteArray(Charsets.UTF_8)
            val tmp = File(targetFile.parentFile, "${targetFile.name}.tmp")
            FileOutputStream(tmp).use { fos ->
                fos.write(bytes)
                fos.fd.sync()
            }
            if (!tmp.renameTo(targetFile)) {
                FileOutputStream(targetFile).use { fos ->
                    fos.write(bytes)
                    fos.fd.sync()
                }
                tmp.delete()
            }
        }
    }

    private fun persistVaultAsync(explicitCredentialMutation: Boolean = false) {
        ioExecutor.execute {
            val (serversSnap, tmdbKey) = synchronized(this) {
                _servers.value to _settings.value.tmdbApiKey
            }
            val secretMap = HashMap<String, ServerSecretRecord>(serversSnap.size)
            for (srv in serversSnap) {
                val safePass = if (srv.type == ServerType.EMBY || srv.type == ServerType.JELLYFIN) "" else srv.password
                if (safePass.isNotEmpty() || srv.accessToken.isNotEmpty()) {
                    secretMap[srv.id] = ServerSecretRecord(password = safePass, accessToken = srv.accessToken)
                }
            }
            credentialStore.saveVault(
                CredentialVaultPayload(servers = secretMap, tmdbApiKey = tmdbKey),
                forceOverwriteCorrupt = explicitCredentialMutation && (secretMap.isNotEmpty() || tmdbKey.isNotEmpty())
            )
        }
    }

    private fun persistServersSnapshotAsync() {
        persistVaultAsync(explicitCredentialMutation = true)
        ioExecutor.execute {
            val stripped = synchronized(this) { _servers.value }.map { it.withoutSecrets() }
            writeAtomicDurable(serversFile, json.encodeToString(stripped))
        }
    }

    private fun persistSettingsSnapshotAsync() {
        persistVaultAsync(explicitCredentialMutation = false)
        ioExecutor.execute {
            val stripped = synchronized(this) { _settings.value }.copy(tmdbApiKey = "")
            writeAtomicDurable(settingsFile, json.encodeToString(stripped))
        }
    }

    private fun loadServersWithMigration(): List<MediaServerConfig> = runCatching {
        if (!serversFile.exists()) return@runCatching emptyList()
        val rawList = json.decodeFromString<List<MediaServerConfig>>(serversFile.readText())
        val vault = credentialStore.loadVault()
        var needsMigration = false
        val hydrated = rawList.map { srv ->
            val fromVault = vault.servers[srv.id]
            val isEmbyOrJellyfin = srv.type == ServerType.EMBY || srv.type == ServerType.JELLYFIN
            val hasPlaintextOnDisk = srv.password.isNotEmpty() || srv.accessToken.isNotEmpty()
            if (hasPlaintextOnDisk) needsMigration = true
            val effectiveToken = srv.accessToken.ifEmpty { fromVault?.accessToken.orEmpty() }
            val effectivePass = if (isEmbyOrJellyfin) "" else srv.password.ifEmpty { fromVault?.password.orEmpty() }
            srv.copy(password = effectivePass, accessToken = effectiveToken)
        }
        if (needsMigration) {
            ioExecutor.execute {
                val newSecrets = hydrated.associate {
                    it.id to ServerSecretRecord(
                        password = if (it.type == ServerType.EMBY || it.type == ServerType.JELLYFIN) "" else it.password,
                        accessToken = it.accessToken
                    )
                }.filterValues { it.password.isNotEmpty() || it.accessToken.isNotEmpty() }
                val curVault = credentialStore.loadVault()
                // Only strip plaintext secrets from servers.json AFTER the encrypted vault write succeeds!
                if (credentialStore.saveVault(curVault.copy(servers = newSecrets), forceOverwriteCorrupt = true)) {
                    writeAtomicDurable(serversFile, json.encodeToString(hydrated.map { it.withoutSecrets() }))
                }
            }
        }
        hydrated
    }.getOrDefault(emptyList())

    private fun loadSettingsWithMigration(): PlayerSettings = runCatching {
        val raw = if (settingsFile.exists()) {
            json.decodeFromString<PlayerSettings>(settingsFile.readText())
        } else {
            PlayerSettings()
        }
        val vault = credentialStore.loadVault()
        val effectiveTmdb = raw.tmdbApiKey.ifEmpty { vault.tmdbApiKey }
        if (raw.tmdbApiKey.isNotEmpty()) {
            ioExecutor.execute {
                val curVault = credentialStore.loadVault()
                if (credentialStore.saveVault(curVault.copy(tmdbApiKey = effectiveTmdb), forceOverwriteCorrupt = true)) {
                    writeAtomicDurable(settingsFile, json.encodeToString(raw.copy(tmdbApiKey = "")))
                }
            }
        }
        raw.copy(tmdbApiKey = effectiveTmdb)
    }.getOrDefault(PlayerSettings())

    private fun loadRecentSearchesRaw(): List<String> = runCatching {
        if (recentSearchesFile.exists()) json.decodeFromString<List<String>>(recentSearchesFile.readText())
        else emptyList()
    }.getOrDefault(emptyList())

    @Synchronized
    fun recordSearchQuery(query: String) {
        val cleaned = query.trim()
        if (cleaned.length < 2) return
        searchesMutated = true
        searchesCleared = false
        val updated = (listOf(cleaned) + _recentSearches.value.filterNot { it.equals(cleaned, ignoreCase = true) })
            .take(12)
        _recentSearches.value = updated
        ioExecutor.execute {
            val latest = synchronized(this) { _recentSearches.value }
            writeAtomicDurable(recentSearchesFile, json.encodeToString(latest))
        }
    }

    @Synchronized
    fun clearRecentSearches() {
        searchesMutated = true
        searchesCleared = true
        _recentSearches.value = emptyList()
        ioExecutor.execute {
            val latest = synchronized(this) { _recentSearches.value }
            if (latest.isEmpty()) {
                runCatching { if (recentSearchesFile.exists()) recentSearchesFile.delete() }
            }
        }
    }

    fun loadHomeDashboardCacheRaw(): String? = runCatching {
        synchronized(homeCacheFile) {
            if (homeCacheFile.exists()) homeCacheFile.readText() else null
        }
    }.getOrNull()

    fun saveHomeDashboardCacheRaw(rawJson: String) {
        ioExecutor.execute {
            synchronized(homeCacheFile) {
                writeAtomicDurable(homeCacheFile, rawJson)
            }
        }
    }

    fun clearHomeDashboardCache() {
        ioExecutor.execute {
            synchronized(homeCacheFile) {
                runCatching { if (homeCacheFile.exists()) homeCacheFile.delete() }
            }
        }
    }

    private fun loadHistoryRaw(): List<LocalWatchHistoryEntry> = runCatching {
        if (historyFile.exists()) {
            json.decodeFromString<List<LocalWatchHistoryEntry>>(historyFile.readText())
        } else emptyList()
    }.getOrDefault(emptyList())

    private fun sanitizeHistoryEntry(entry: LocalWatchHistoryEntry): LocalWatchHistoryEntry {
        val cleanStream = stripApiKeyParam(entry.streamUrl)
        val cleanPoster = entry.posterUrl?.let { stripApiKeyParam(it) }
        val cleanBackdrop = entry.backdropUrl?.let { stripApiKeyParam(it) }
        val cleanThumb = entry.thumbUrl?.let { stripApiKeyParam(it) }
        return if (cleanStream == entry.streamUrl && cleanPoster == entry.posterUrl &&
            cleanBackdrop == entry.backdropUrl && cleanThumb == entry.thumbUrl
        ) {
            entry
        } else {
            entry.copy(
                streamUrl = cleanStream,
                posterUrl = cleanPoster,
                backdropUrl = cleanBackdrop,
                thumbUrl = cleanThumb
            )
        }
    }

    private fun stripApiKeyParam(url: String): String =
        com.onetv.core.network.NetworkSecurityUtils.stripApiKeyParam(url)

    private fun historyGroupKeys(entry: LocalWatchHistoryEntry): List<String> {
        val keys = ArrayList<String>(3)
        keys.add("id::${entry.serverId}::${entry.itemId}")
        val sid = entry.seriesId?.takeIf { it.isNotBlank() }
            ?: if (entry.itemType == MediaItemType.SERIES) entry.itemId else null
        if (sid != null) {
            keys.add("sid::${entry.serverId}::$sid")
        }
        val sname = (entry.seriesName?.takeIf { it.isNotBlank() }
            ?: if (entry.itemType == MediaItemType.SERIES) entry.title else null)
            ?.trim()?.lowercase()
        if (sname != null) {
            keys.add("sname::${entry.serverId}::$sname")
        }
        return keys
    }

    /** O(N) HashMap-indexed series deduplication preserving the most recently updated entry. */
    private fun deduplicateLocalHistory(entries: List<LocalWatchHistoryEntry>): List<LocalWatchHistoryEntry> {
        if (entries.size <= 1) return entries.take(80)
        val sorted = entries.sortedByDescending { it.updatedAtEpochMs }
        val seenKeys = HashSet<String>(sorted.size * 3)
        val result = ArrayList<LocalWatchHistoryEntry>(sorted.size.coerceAtMost(80))
        for (entry in sorted) {
            val keys = historyGroupKeys(entry)
            if (keys.any { it in seenKeys }) continue
            seenKeys.addAll(keys)
            result.add(entry)
            if (result.size >= 80) break
        }
        return result
    }

    private fun loadSkipConfigsRaw(): Map<String, PerSeriesSkipConfig> = runCatching {
        if (skipFile.exists()) {
            json.decodeFromString<List<PerSeriesSkipConfig>>(skipFile.readText())
                .associateBy { it.seriesId }
        } else emptyMap()
    }.getOrDefault(emptyMap())

    private fun scrapedShardFile(serverId: String): File {
        val hash = NetworkSecurityUtils.sha256Hex(serverId, 16)
        return File(scrapedDir, "scraped_$hash.json")
    }

    private fun stripSecretsFromScraped(items: List<MediaItemModel>): List<MediaItemModel> {
        return items.map { item ->
            if (item.mediaSources.any { it.httpHeaders.isNotEmpty() }) {
                item.copy(mediaSources = item.mediaSources.map { it.copy(httpHeaders = emptyMap()) })
            } else {
                item
            }
        }
    }

    private fun loadAllScrapedShardsWithMigration(): List<MediaItemModel> {
        val result = mutableListOf<MediaItemModel>()
        val loadedServers = HashSet<String>()
        runCatching {
            scrapedDir.listFiles()?.forEach { file ->
                if (file.isFile && file.name.startsWith("scraped_") && file.name.endsWith(".json")) {
                    runCatching {
                        val list = json.decodeFromString<List<MediaItemModel>>(file.readText())
                        result.addAll(list)
                        list.firstOrNull()?.serverId?.let { loadedServers.add(it) }
                    }
                }
            }
        }
        // Migrate legacy monolithic `scraped_items.json` into per-server shards without plaintext Basic Auth headers
        if (legacyScrapedCacheFile.exists()) {
            runCatching {
                val legacy = json.decodeFromString<List<MediaItemModel>>(legacyScrapedCacheFile.readText())
                val byServer = legacy.groupBy { it.serverId }
                for ((srvId, list) in byServer) {
                    if (srvId !in loadedServers) {
                        val clean = stripSecretsFromScraped(list)
                        result.addAll(clean)
                        writeAtomicDurable(scrapedShardFile(srvId), json.encodeToString(clean))
                    }
                }
                legacyScrapedCacheFile.delete()
            }
        }
        return result
    }

    @Synchronized
    fun upsertServer(config: MediaServerConfig) {
        val sanitized = if (config.type == ServerType.EMBY || config.type == ServerType.JELLYFIN) {
            config.copy(password = "")
        } else {
            config
        }
        removedServerIds.remove(sanitized.id)
        val current = _servers.value.toMutableList()
        if (sanitized.isDefaultHome) {
            for (i in current.indices) {
                current[i] = current[i].copy(isDefaultHome = false)
            }
        }
        val idx = current.indexOfFirst { it.id == sanitized.id }
        val assigned = if (idx >= 0) {
            sanitized.copy(sortOrder = current[idx].sortOrder)
        } else {
            val nextOrder = (current.maxOfOrNull { it.sortOrder } ?: -1) + 1
            sanitized.copy(sortOrder = nextOrder)
        }
        if (idx >= 0) current[idx] = assigned else current.add(assigned)
        val sorted = current.sortedBy { it.sortOrder }
        _servers.value = sorted
        persistServersSnapshotAsync()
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
        persistServersSnapshotAsync()
    }

    @Synchronized
    fun removeServer(serverId: String) {
        removedServerIds.add(serverId)
        mutatedScrapedServerIds.add(serverId)
        val updatedServers = _servers.value.filterNot { it.id == serverId }
        _servers.value = updatedServers

        // Purge server's scraped items & watch history from memory and disk
        val remainingScraped = _scrapedItems.value.filterNot { it.serverId == serverId }
        if (remainingScraped.size != _scrapedItems.value.size) {
            _scrapedItems.value = remainingScraped
        }
        val remainingHistory = _history.value.filterNot { it.serverId == serverId }
        if (remainingHistory.size != _history.value.size) {
            historyMutated = true
            _history.value = remainingHistory
        }

        persistServersSnapshotAsync()
        clearHomeDashboardCache()
        ioExecutor.execute {
            runCatching { scrapedShardFile(serverId).delete() }
            val latestHist = synchronized(this) { _history.value }
            if (latestHist.isEmpty()) {
                runCatching { if (historyFile.exists()) historyFile.delete() }
            } else {
                writeAtomicDurable(historyFile, json.encodeToString(latestHist.map { sanitizeHistoryEntry(it) }))
            }
        }
    }

    @Synchronized
    fun updateSettings(transform: (PlayerSettings) -> PlayerSettings) {
        val updated = transform(_settings.value)
        _settings.value = updated
        persistSettingsSnapshotAsync()
    }

    @Synchronized
    fun recordWatchHistory(entry: LocalWatchHistoryEntry) {
        historyMutated = true
        historyCleared = false
        val cleanEntry = sanitizeHistoryEntry(entry)
        val entryKeys = historyGroupKeys(cleanEntry).toHashSet()
        val current = _history.value
            .filterNot { existing -> historyGroupKeys(existing).any { it in entryKeys } }
            .toMutableList()
        current.add(0, cleanEntry)
        val trimmed = current.take(80)
        _history.value = trimmed
        ioExecutor.execute {
            // Always read live post-hydration StateFlow snapshot so early startup writes NEVER erase older disk history!
            val latest = synchronized(this) { _history.value }
            writeAtomicDurable(historyFile, json.encodeToString(latest.map { sanitizeHistoryEntry(it) }))
        }
    }

    @Synchronized
    fun clearWatchHistory() {
        historyMutated = true
        historyCleared = true
        _history.value = emptyList()
        ioExecutor.execute {
            val latest = synchronized(this) { _history.value }
            if (latest.isEmpty()) {
                runCatching { if (historyFile.exists()) historyFile.delete() }
            }
        }
    }

    @Synchronized
    fun upsertSeriesSkip(config: PerSeriesSkipConfig) {
        skipsMutated = true
        val updated = _skipConfigs.value.toMutableMap()
        updated[config.seriesId] = config
        _skipConfigs.value = updated
        ioExecutor.execute {
            val latest = synchronized(this) { _skipConfigs.value.values.toList() }
            writeAtomicDurable(skipFile, json.encodeToString(latest))
        }
    }

    @Synchronized
    fun saveScrapedItems(serverId: String, items: List<MediaItemModel>) {
        mutatedScrapedServerIds.add(serverId)
        val cleanItems = stripSecretsFromScraped(items)
        val others = _scrapedItems.value.filterNot { it.serverId == serverId }
        _scrapedItems.value = others + cleanItems
        ioExecutor.execute {
            val latestForServer = synchronized(this) {
                _scrapedItems.value.filter { it.serverId == serverId }
            }
            if (latestForServer.isEmpty()) {
                runCatching { scrapedShardFile(serverId).delete() }
            } else {
                writeAtomicDurable(scrapedShardFile(serverId), json.encodeToString(latestForServer))
            }
        }
    }

    companion object {
        private val API_KEY_PARAM_REGEX = Regex("""(?i)([?&])api_key=[^&]*(&?)""")
    }
}
