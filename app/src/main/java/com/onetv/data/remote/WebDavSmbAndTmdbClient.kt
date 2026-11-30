package com.onetv.data.remote

import com.onetv.OneTvApp
import com.onetv.model.AudioStreamSpec
import com.onetv.model.DynamicRangeType
import com.onetv.model.ExternalSubtitleStream
import com.onetv.model.MediaItemModel
import com.onetv.model.MediaItemType
import com.onetv.model.MediaServerConfig
import com.onetv.model.MediaSourceVersion
import com.onetv.model.ServerType
import com.onetv.model.VideoStreamSpec
import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.share.DiskShare
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.cio.CIO
import io.ktor.server.engine.ApplicationEngine
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.header
import io.ktor.server.response.respondOutputStream
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.StringReader
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.EnumSet
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

data class ParsedFilenameInfo(
    val cleanTitle: String,
    val year: Int?,
    val season: Int?,
    val episode: Int?,
    val videoSpec: VideoStreamSpec,
    val audioSpec: AudioStreamSpec?
)

object SmartFilenameParser {
    private val videoExtensions = setOf("mkv", "mp4", "ts", "m2ts", "mov", "avi", "webm", "iso", "flv")
    private val subExtensions = setOf("srt", "ass", "ssa", "vtt", "sup")

    private val SE_REGEX = Regex("""[Ss](\d{1,2})[Ee](\d{1,3})""")
    private val YEAR_REGEX = Regex("""(?:^|\.)((?:19|20)\d{2})(?:\.|$)""")
    private val STOP_TAG_REGEX = Regex("""(?i)\.(2160p|1080p|720p|4k|uhd|bluray|web-dl|webrip|remux|dv|dovi|hdr)""")
    private val DV_REGEX = Regex("""(?i)(^|\.)(DV|DOVI|DOLBY\.?VISION)(\.|$)""")
    private val DV_P5_REGEX = Regex("""(?i)(P5|PROFILE\.?5|DVHE\.?05)""")
    private val DV_P7_REGEX = Regex("""(?i)(P7|PROFILE\.?7|DVHE\.?07|REMUX)""")
    private val DV_P8_REGEX = Regex("""(?i)(P8|PROFILE\.?8|DVHE\.?08)""")

    fun isVideoFile(name: String): Boolean =
        name.substringAfterLast('.', "").lowercase() in videoExtensions

    fun isSubtitleFile(name: String): Boolean =
        name.substringAfterLast('.', "").lowercase() in subExtensions

    fun parse(fileName: String): ParsedFilenameInfo {
        val baseName = fileName.substringBeforeLast('.')
        val normalized = baseName.replace('_', '.').replace(' ', '.')
        val upper = normalized.uppercase()

        val seMatch = SE_REGEX.find(normalized)
        val season = seMatch?.groupValues?.getOrNull(1)?.toIntOrNull()
        val episode = seMatch?.groupValues?.getOrNull(2)?.toIntOrNull()

        val yearMatch = YEAR_REGEX.find(normalized)
        val year = yearMatch?.groupValues?.getOrNull(1)?.toIntOrNull()

        val stopIdx = listOfNotNull(
            seMatch?.range?.first,
            yearMatch?.range?.first,
            STOP_TAG_REGEX.find(normalized)?.range?.first
        ).minOrNull() ?: normalized.length

        val rawTitle = normalized.substring(0, stopIdx)
            .replace('.', ' ')
            .trim()
            .ifBlank { baseName.replace('.', ' ').trim() }

        val width = when {
            "2160P" in upper || "4K" in upper || "UHD" in upper -> 3840
            "1080P" in upper -> 1920
            "720P" in upper -> 1280
            else -> 0
        }
        val height = when (width) {
            3840 -> 2160
            1920 -> 1080
            1280 -> 720
            else -> 0
        }

        val isDv = DV_REGEX.containsMatchIn(normalized)
        val dvProfile = when {
            DV_P5_REGEX.containsMatchIn(normalized) -> 5
            DV_P7_REGEX.containsMatchIn(normalized) && isDv -> 7
            DV_P8_REGEX.containsMatchIn(normalized) -> 8
            isDv && ("WEB-DL" in upper || "WEBRIP" in upper) -> 5
            isDv -> 8
            else -> null
        }

        val dynRange = when {
            dvProfile == 5 -> DynamicRangeType.DOLBY_VISION_P5
            dvProfile == 7 -> DynamicRangeType.DOLBY_VISION_P7
            dvProfile == 8 -> DynamicRangeType.DOLBY_VISION_P8
            isDv -> DynamicRangeType.DOLBY_VISION
            "HDR10+" in upper || "HDR10PLUS" in upper -> DynamicRangeType.HDR10_PLUS
            "HLG" in upper -> DynamicRangeType.HLG
            "HDR" in upper -> DynamicRangeType.HDR10
            else -> DynamicRangeType.SDR
        }

        val codec = when {
            "HEVC" in upper || "H265" in upper || "X265" in upper || isDv -> "hevc"
            "AV1" in upper -> "av1"
            "H264" in upper || "X264" in upper || "AVC" in upper -> "h264"
            else -> ""
        }

        val audioSpec = when {
            "TRUEHD" in upper && "ATMOS" in upper -> AudioStreamSpec(codec = "truehd", profile = "Atmos", channels = 8)
            "ATMOS" in upper -> AudioStreamSpec(codec = "eac3", profile = "Atmos", channels = 6)
            "DTS-HD" in upper || "DTSHD" in upper -> AudioStreamSpec(codec = "dts", profile = "DTS-HD MA", channels = 8)
            "DDP" in upper || "EAC3" in upper -> AudioStreamSpec(codec = "eac3", channels = 6)
            else -> null
        }

        return ParsedFilenameInfo(
            cleanTitle = rawTitle,
            year = year,
            season = season,
            episode = episode,
            videoSpec = VideoStreamSpec(
                width = width,
                height = height,
                codec = codec,
                dynamicRange = dynRange,
                dvProfile = dvProfile,
                bitDepth = if (dynRange != DynamicRangeType.SDR) 10 else 8,
                container = fileName.substringAfterLast('.', "mkv").lowercase()
            ),
            audioSpec = audioSpec
        )
    }
}

class WebDavAndSmbClient {
    private val httpClient = OneTvApp.sharedOkHttpClient.newBuilder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .build()

    private val json = Json { ignoreUnknownKeys = true }
    private val xmlMediaType = "application/xml; charset=utf-8".toMediaType()
    private val tmdbCache = ConcurrentHashMap<String, TmdbScrapedMeta>()
    private val originRegex = Regex("""^(https?://[^/]+)""")

    private val smbConfigs = ConcurrentHashMap<String, MediaServerConfig>()
    // Lazy-init SMBClient with 1MB streaming buffer, DFS & multi-protocol negotiation for high-bitrate 4K NAS playback
    @Volatile
    private var smbClientInitialized = false
    private val sharedSmbClient: SMBClient by lazy {
        smbClientInitialized = true
        val cfg = SmbConfig.builder()
            .withDfsEnabled(true)
            .withMultiProtocolNegotiate(true)
            .withBufferSize(1024 * 1024)
            .withReadBufferSize(1024 * 1024)
            .withTimeout(15, TimeUnit.SECONDS)
            .withSoTimeout(30, TimeUnit.SECONDS)
            .build()
        SMBClient(cfg)
    }
    private val cachedSmbShares = ConcurrentHashMap<String, DiskShare>()
    private var smbProxyEngine: ApplicationEngine? = null
    private var smbProxyPort: Int = 18689

    fun unregisterSmbServer(serverId: String) {
        smbConfigs.remove(serverId)
        cachedSmbShares.remove(serverId)?.let { runCatching { it.close() } }
    }

    /**
     * Resolves a port-independent logical SMB URI (`onetv-smb://<serverId>?path=...`) or a legacy
     * cached loopback proxy URL (`http://127.0.0.1:<oldPort>/smb/<serverId>?path=...`) into a live
     * HTTP URL on the currently running SMB proxy port, registering credentials and starting the
     * proxy lazily on demand so cached SMB media stays playable across app restarts and port shifts.
     */
    fun resolveSmbPlaybackUrl(rawUrl: String, servers: List<MediaServerConfig>): String {
        val (serverId, encodedPath) = parseSmbLogicalOrLegacyUrl(rawUrl) ?: return rawUrl
        val serverCfg = servers.firstOrNull { it.id == serverId }
        if (serverCfg != null) {
            val prev = smbConfigs.put(serverId, serverCfg)
            if (prev != null && (prev.baseUrl != serverCfg.baseUrl || prev.shareName != serverCfg.shareName ||
                    prev.username != serverCfg.username || prev.password != serverCfg.password)
            ) {
                cachedSmbShares.remove(serverId)?.let { runCatching { it.close() } }
            }
        }
        val activePort = ensureSmbProxyStarted()
        return "http://127.0.0.1:$activePort/smb/$serverId?path=$encodedPath"
    }

    private fun parseSmbLogicalOrLegacyUrl(url: String): Pair<String, String>? {
        val logicalPrefix = "onetv-smb://"
        if (url.startsWith(logicalPrefix)) {
            val rest = url.removePrefix(logicalPrefix)
            val qIdx = rest.indexOf("?path=")
            if (qIdx > 0) {
                return rest.substring(0, qIdx) to rest.substring(qIdx + 6)
            }
            return null
        }
        val legacyMatch = Regex("""^http://127\.0\.0\.1:\d+/smb/([^?]+)\?path=(.+)$""").matchEntire(url)
        if (legacyMatch != null) {
            return legacyMatch.groupValues[1] to legacyMatch.groupValues[2]
        }
        return null
    }

    fun close() {
        runCatching { smbProxyEngine?.stop(250, 500) }
        smbProxyEngine = null
        val shares = cachedSmbShares.values.toList()
        cachedSmbShares.clear()
        for (share in shares) {
            runCatching { share.close() }
        }
        if (smbClientInitialized) {
            runCatching { sharedSmbClient.close() }
        }
    }

    fun ensureSmbProxyStarted(): Int {
        if (smbProxyEngine != null) return smbProxyPort
        synchronized(this) {
            if (smbProxyEngine != null) return smbProxyPort
            for (candidate in 18689..18705) {
                val started = runCatching {
                    embeddedServer(CIO, host = "127.0.0.1", port = candidate) {
                        routing {
                            get("/smb/{serverId}") {
                                val srvId = call.parameters["serverId"].orEmpty()
                                val remotePath = call.request.queryParameters["path"].orEmpty()
                                val cfg = smbConfigs[srvId]
                                if (cfg == null || remotePath.isBlank()) {
                                    call.respondText("Missing SMB target", status = HttpStatusCode.NotFound)
                                    return@get
                                }
                                streamSmbFileWithRange(call, cfg, remotePath)
                            }
                        }
                    }.start(wait = false)
                }.getOrNull()
                if (started != null) {
                    smbProxyEngine = started
                    smbProxyPort = candidate
                    return smbProxyPort
                }
            }
        }
        return smbProxyPort
    }

    private fun acquirePooledSmbShare(cfg: MediaServerConfig): DiskShare {
        val existing = cachedSmbShares[cfg.id]
        if (existing != null && existing.isConnected) {
            return existing
        }
        synchronized(cachedSmbShares) {
            val again = cachedSmbShares[cfg.id]
            if (again != null && again.isConnected) return again
            val hostParts = cfg.baseUrl.removePrefix("smb://").split(':')
            val host = hostParts[0]
            val port = hostParts.getOrNull(1)?.toIntOrNull() ?: 445
            val connection = sharedSmbClient.connect(host, port)
            val auth = if (cfg.username.isBlank()) {
                AuthenticationContext.anonymous()
            } else {
                AuthenticationContext(cfg.username, cfg.password.toCharArray(), "")
            }
            val session = connection.authenticate(auth)
            val share = session.connectShare(cfg.shareName) as DiskShare
            cachedSmbShares[cfg.id] = share
            return share
        }
    }

    private suspend fun streamSmbFileWithRange(
        call: io.ktor.server.application.ApplicationCall,
        cfg: MediaServerConfig,
        remotePath: String
    ) {
        var smbFile: com.hierynomus.smbj.share.File? = null
        var ownershipTransferredToStream = false
        try {
            val share = withContext(Dispatchers.IO) { acquirePooledSmbShare(cfg) }
            val openedFile = withContext(Dispatchers.IO) {
                share.openFile(
                    remotePath.trimStart('/', '\\').replace('/', '\\'),
                    EnumSet.of(AccessMask.GENERIC_READ),
                    null,
                    SMB2ShareAccess.ALL,
                    SMB2CreateDisposition.FILE_OPEN,
                    null
                )
            }
            smbFile = openedFile
            val totalSize = withContext(Dispatchers.IO) {
                openedFile.fileInformation.standardInformation.endOfFile
            }
            if (totalSize <= 0L) {
                runCatching { openedFile.close() }
                smbFile = null
                call.response.header(HttpHeaders.AcceptRanges, "bytes")
                call.response.header(HttpHeaders.ContentLength, "0")
                call.respondText("", status = HttpStatusCode.OK)
                return
            }

            val rangeHeader = call.request.headers[HttpHeaders.Range]
            var startOffset = 0L
            var endOffset = totalSize - 1L
            var isPartial = false

            if (!rangeHeader.isNullOrBlank() && rangeHeader.startsWith("bytes=")) {
                val spec = rangeHeader.removePrefix("bytes=").substringBefore(',').trim().split('-')
                val rawStart = spec.getOrNull(0)?.trim().orEmpty()
                val rawEnd = spec.getOrNull(1)?.trim().orEmpty()
                if (rawStart.isEmpty() && rawEnd.isNotEmpty()) {
                    // Suffix byte range: bytes=-N
                    val suffixLen = rawEnd.toLongOrNull() ?: 0L
                    startOffset = (totalSize - suffixLen).coerceAtLeast(0L)
                    endOffset = totalSize - 1L
                } else {
                    startOffset = rawStart.toLongOrNull() ?: 0L
                    endOffset = rawEnd.takeIf { it.isNotBlank() }?.toLongOrNull() ?: (totalSize - 1L)
                    endOffset = endOffset.coerceAtMost(totalSize - 1L)
                }
                if (startOffset < 0L || startOffset >= totalSize || endOffset < startOffset) {
                    runCatching { openedFile.close() }
                    smbFile = null
                    call.response.header(HttpHeaders.ContentRange, "bytes */$totalSize")
                    call.respondText("Range Not Satisfiable", status = HttpStatusCode.RequestedRangeNotSatisfiable)
                    return
                }
                isPartial = true
            }

            val contentLen = (endOffset - startOffset + 1L).coerceAtLeast(0L)
            call.response.header(HttpHeaders.AcceptRanges, "bytes")
            call.response.header(HttpHeaders.ContentLength, contentLen.toString())
            if (isPartial) {
                call.response.header(HttpHeaders.ContentRange, "bytes $startOffset-$endOffset/$totalSize")
            }

            val contentType = when {
                SmartFilenameParser.isSubtitleFile(remotePath) -> ContentType.Text.Plain
                else -> ContentType.Video.Any
            }

            ownershipTransferredToStream = true
            call.respondOutputStream(
                contentType = contentType,
                status = if (isPartial) HttpStatusCode.PartialContent else HttpStatusCode.OK
            ) {
                // Async 4 x 512 KB pre-read pipeline for zero-stall 4K Remux streaming over LAN SMB
                val chunkChannel = Channel<Pair<ByteArray, Int>>(capacity = 4)
                val outStream = this
                try {
                    coroutineScope {
                        val readerJob = launch(Dispatchers.IO) {
                            var pos = startOffset
                            try {
                                while (pos <= endOffset) {
                                    val toRead = minOf(512L * 1024L, endOffset - pos + 1L).toInt()
                                    val buf = ByteArray(toRead)
                                    val read = openedFile.read(buf, pos, 0, toRead)
                                    if (read <= 0) break
                                    chunkChannel.send(buf to read)
                                    pos += read
                                }
                            } finally {
                                chunkChannel.close()
                            }
                        }
                        try {
                            for ((buf, count) in chunkChannel) {
                                outStream.write(buf, 0, count)
                            }
                        } finally {
                            readerJob.cancel()
                        }
                    }
                } finally {
                    runCatching { openedFile.close() }
                }
            }
        } catch (e: Exception) {
            if (!ownershipTransferredToStream) {
                runCatching { smbFile?.close() }
            }
            cachedSmbShares.remove(cfg.id)?.let { runCatching { it.close() } }
            runCatching {
                call.respondText(
                    "SMB streaming error: ${e.message ?: "I/O failure"}",
                    status = HttpStatusCode.BadGateway
                )
            }
        }
    }

    suspend fun scanWebDavVideos(
        config: MediaServerConfig,
        tmdbApiKey: String,
        maxDepthDirs: Int = 2
    ): List<MediaItemModel> = withContext(Dispatchers.IO) {
        val base = config.baseUrl.trimEnd('/')
        val rootPath = if (config.rootPath.startsWith("/")) config.rootPath else "/${config.rootPath}"
        val authHeader = if (config.username.isNotBlank()) {
            mapOf("Authorization" to Credentials.basic(config.username, config.password, Charsets.UTF_8))
        } else emptyMap()

        val foundVideos = mutableListOf<WebDavEntry>()
        val foundSubsByDir = mutableMapOf<String, MutableList<WebDavEntry>>()

        fun crawl(dirUrl: String, depth: Int) {
            if (depth > maxDepthDirs) return
            val entries = propfindOnce(dirUrl, authHeader)
            for (e in entries) {
                if (e.fullUrl.trimEnd('/') == dirUrl.trimEnd('/')) continue
                if (e.isDirectory) {
                    crawl(e.fullUrl, depth + 1)
                } else if (SmartFilenameParser.isVideoFile(e.displayName)) {
                    foundVideos += e
                } else if (SmartFilenameParser.isSubtitleFile(e.displayName)) {
                    val parent = e.fullUrl.substringBeforeLast('/')
                    foundSubsByDir.getOrPut(parent) { mutableListOf() } += e
                }
            }
        }

        runCatching {
            val startUrl = if (base.endsWith(rootPath.trimEnd('/'))) base else "$base$rootPath"
            crawl(startUrl, 0)
        }

        val scrapeGate = Semaphore(5)
        coroutineScope {
            foundVideos.map { video ->
                async(Dispatchers.IO) {
                    val parsed = SmartFilenameParser.parse(video.displayName)
                    val parentUrl = video.fullUrl.substringBeforeLast('/')
                    val videoStem = video.displayName.substringBeforeLast('.').lowercase()
                    val matchingSubs = foundSubsByDir[parentUrl].orEmpty()
                        .filter { it.displayName.lowercase().startsWith(videoStem) }
                        .mapIndexed { idx, sub ->
                            ExternalSubtitleStream(
                                index = idx,
                                title = sub.displayName,
                                language = "zh",
                                codec = sub.displayName.substringAfterLast('.', "srt"),
                                url = sub.fullUrl,
                                isExternal = true
                            )
                        }

                    val scraped = if (tmdbApiKey.isNotBlank()) {
                        scrapeGate.withPermit {
                            scrapeFromTmdb(parsed.cleanTitle, parsed.year, parsed.season != null, tmdbApiKey)
                        }
                    } else null

                    val itemId = "webdav_${video.fullUrl.hashCode()}"
                    MediaItemModel(
                        id = itemId,
                        serverId = config.id,
                        serverType = ServerType.WEBDAV,
                        title = scraped?.title ?: parsed.cleanTitle,
                        originalTitle = video.displayName,
                        type = if (parsed.season != null) MediaItemType.EPISODE else MediaItemType.MOVIE,
                        overview = scraped?.overview ?: "WebDAV 直连文件: ${video.displayName}",
                        productionYear = scraped?.year ?: parsed.year,
                        communityRating = scraped?.rating,
                        posterUrl = scraped?.posterUrl,
                        backdropUrl = scraped?.backdropUrl,
                        parentIndexNumber = parsed.season,
                        indexNumber = parsed.episode,
                        videoSpec = parsed.videoSpec,
                        primaryAudioSpec = parsed.audioSpec,
                        mediaSources = listOf(
                            MediaSourceVersion(
                                id = itemId,
                                name = video.displayName,
                                path = video.fullUrl,
                                streamUrl = video.fullUrl,
                                container = parsed.videoSpec.container,
                                sizeBytes = video.sizeBytes,
                                httpHeaders = authHeader,
                                videoSpec = parsed.videoSpec,
                                audioStreams = listOfNotNull(parsed.audioSpec),
                                subtitleStreams = matchingSubs
                            )
                        ),
                        directPath = video.fullUrl
                    )
                }
            }.awaitAll()
        }
    }

    suspend fun scanSmbVideos(
        config: MediaServerConfig,
        tmdbApiKey: String,
        maxDepthDirs: Int = 2
    ): List<MediaItemModel> = withContext(Dispatchers.IO) {
        smbConfigs[config.id] = config
        ensureSmbProxyStarted()

        data class SmbFoundFile(
            val relPath: String,
            val parentFolder: String,
            val fileName: String,
            val sizeBytes: Long
        )

        val foundVideos = mutableListOf<SmbFoundFile>()
        val subsByFolder = mutableMapOf<String, MutableList<SmbFoundFile>>()

        runCatching {
            val hostParts = config.baseUrl.removePrefix("smb://").split(':')
            val host = hostParts[0]
            val port = hostParts.getOrNull(1)?.toIntOrNull() ?: 445
            sharedSmbClient.connect(host, port).use { conn ->
                val auth = if (config.username.isBlank()) {
                    AuthenticationContext.anonymous()
                } else {
                    AuthenticationContext(config.username, config.password.toCharArray(), "")
                }
                conn.authenticate(auth).use { session ->
                    (session.connectShare(config.shareName) as DiskShare).use { share ->
                        fun crawlSmbDir(folder: String, depth: Int) {
                            if (depth > maxDepthDirs) return
                            val listing = runCatching { share.list(folder) }.getOrDefault(emptyList())
                            for (fileInfo in listing) {
                                val name = fileInfo.fileName
                                if (name == "." || name == ".." || name.startsWith(".")) continue
                                val relPath = if (folder.isBlank()) name else "$folder/$name"
                                val isDir = (fileInfo.fileAttributes and 0x10L) != 0L
                                if (isDir) {
                                    crawlSmbDir(relPath, depth + 1)
                                } else if (SmartFilenameParser.isVideoFile(name)) {
                                    foundVideos += SmbFoundFile(relPath, folder, name, fileInfo.endOfFile)
                                } else if (SmartFilenameParser.isSubtitleFile(name)) {
                                    subsByFolder.getOrPut(folder) { mutableListOf() } +=
                                        SmbFoundFile(relPath, folder, name, fileInfo.endOfFile)
                                }
                            }
                        }
                        crawlSmbDir(config.rootPath.trim('/', '\\'), 0)
                    }
                }
            }
        }

        val scrapeGate = Semaphore(5)
        coroutineScope {
            foundVideos.map { vid ->
                async(Dispatchers.IO) {
                    val encodedPath = URLEncoder.encode(vid.relPath, "UTF-8")
                    // Port-independent logical URI resolved dynamically to active proxy port on playback
                    val logicalUri = "onetv-smb://${config.id}?path=$encodedPath"
                    val parsed = SmartFilenameParser.parse(vid.fileName)
                    val videoStem = vid.fileName.substringBeforeLast('.').lowercase()
                    val matchingSubs = subsByFolder[vid.parentFolder].orEmpty()
                        .filter { it.fileName.lowercase().startsWith(videoStem) }
                        .mapIndexed { idx, sub ->
                            val encSub = URLEncoder.encode(sub.relPath, "UTF-8")
                            ExternalSubtitleStream(
                                index = idx,
                                title = sub.fileName,
                                language = "zh",
                                codec = sub.fileName.substringAfterLast('.', "srt"),
                                url = "onetv-smb://${config.id}?path=$encSub",
                                isExternal = true
                            )
                        }
                    val scraped = if (tmdbApiKey.isNotBlank()) {
                        scrapeGate.withPermit {
                            scrapeFromTmdb(parsed.cleanTitle, parsed.year, parsed.season != null, tmdbApiKey)
                        }
                    } else null
                    val itemId = "smb_${config.id}_${vid.relPath.hashCode()}"
                    MediaItemModel(
                        id = itemId,
                        serverId = config.id,
                        serverType = ServerType.SMB,
                        title = scraped?.title ?: parsed.cleanTitle,
                        originalTitle = vid.fileName,
                        type = if (parsed.season != null) MediaItemType.EPISODE else MediaItemType.MOVIE,
                        overview = scraped?.overview ?: "SMB 局域网共享: ${vid.relPath}",
                        productionYear = scraped?.year ?: parsed.year,
                        communityRating = scraped?.rating,
                        posterUrl = scraped?.posterUrl,
                        backdropUrl = scraped?.backdropUrl,
                        parentIndexNumber = parsed.season,
                        indexNumber = parsed.episode,
                        videoSpec = parsed.videoSpec,
                        primaryAudioSpec = parsed.audioSpec,
                        mediaSources = listOf(
                            MediaSourceVersion(
                                id = itemId,
                                name = vid.fileName,
                                path = vid.relPath,
                                streamUrl = logicalUri,
                                container = parsed.videoSpec.container,
                                sizeBytes = vid.sizeBytes,
                                videoSpec = parsed.videoSpec,
                                audioStreams = listOfNotNull(parsed.audioSpec),
                                subtitleStreams = matchingSubs
                            )
                        ),
                        directPath = logicalUri
                    )
                }
            }.awaitAll()
        }
    }

    private data class WebDavEntry(
        val fullUrl: String,
        val displayName: String,
        val isDirectory: Boolean,
        val sizeBytes: Long
    )

    private fun propfindOnce(dirUrl: String, headers: Map<String, String>): List<WebDavEntry> {
        val body = """<?xml version="1.0" encoding="utf-8" ?><D:propfind xmlns:D="DAV:"><D:allprop/></D:propfind>"""
        val reqBuilder = Request.Builder()
            .url(if (dirUrl.endsWith("/")) dirUrl else "$dirUrl/")
            .header("Depth", "1")
            .method("PROPFIND", body.toRequestBody(xmlMediaType))
        headers.forEach { (k, v) -> reqBuilder.header(k, v) }

        val xml = runCatching {
            httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful && resp.code != 207) return emptyList()
                resp.body?.string().orEmpty()
            }
        }.getOrDefault("")

        if (xml.isBlank()) return emptyList()

        val entries = mutableListOf<WebDavEntry>()
        runCatching {
            val originMatch = originRegex.find(dirUrl)?.value.orEmpty()
            val parser = XmlPullParserFactory.newInstance().apply { isNamespaceAware = true }.newPullParser()
            parser.setInput(StringReader(xml))

            var href = ""
            var isCollection = false
            var size = 0L
            var currentTag = ""

            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                when (event) {
                    XmlPullParser.START_TAG -> {
                        currentTag = parser.name.lowercase()
                        if (currentTag == "response") {
                            href = ""
                            isCollection = false
                            size = 0L
                        } else if (currentTag == "collection") {
                            isCollection = true
                        }
                    }

                    XmlPullParser.TEXT -> {
                        val txt = parser.text.trim()
                        if (txt.isNotEmpty()) {
                            when (currentTag) {
                                "href" -> href = txt
                                "getcontentlength" -> size = txt.toLongOrNull() ?: 0L
                            }
                        }
                    }

                    XmlPullParser.END_TAG -> {
                        if (parser.name.equals("response", true) && href.isNotBlank()) {
                            val resolvedUrl = if (href.startsWith("http")) href else "$originMatch$href"
                            val decodedName = URLDecoder.decode(
                                href.trimEnd('/').substringAfterLast('/'),
                                "UTF-8"
                            )
                            entries += WebDavEntry(
                                fullUrl = resolvedUrl,
                                displayName = decodedName,
                                isDirectory = isCollection || href.endsWith("/"),
                                sizeBytes = size
                            )
                        }
                        currentTag = ""
                    }
                }
                event = parser.next()
            }
        }
        return entries
    }

    private data class TmdbScrapedMeta(
        val title: String,
        val overview: String,
        val year: Int?,
        val rating: Float?,
        val posterUrl: String?,
        val backdropUrl: String?
    )

    private fun scrapeFromTmdb(
        query: String,
        year: Int?,
        isTv: Boolean,
        apiKey: String
    ): TmdbScrapedMeta? {
        val cacheKey = "${query.lowercase()}_${year ?: 0}_$isTv"
        tmdbCache[cacheKey]?.let { return it }
        return runCatching {
            val typeSeg = if (isTv) "tv" else "movie"
            val yearParam = if (year != null) {
                if (isTv) "&first_air_date_year=$year" else "&year=$year"
            } else ""
            val encoded = URLEncoder.encode(query, "UTF-8")
            val url = "https://api.themoviedb.org/3/search/$typeSeg?api_key=$apiKey&language=zh-CN&query=$encoded$yearParam"
            val req = Request.Builder().url(url).get().build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val root = json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
                val first = root["results"]?.jsonArray?.firstOrNull()?.jsonObject ?: return null
                val title = (first["title"] ?: first["name"])?.jsonPrimitive?.content ?: query
                val overview = first["overview"]?.jsonPrimitive?.content.orEmpty()
                val dateStr = (first["release_date"] ?: first["first_air_date"])?.jsonPrimitive?.content.orEmpty()
                val parsedYear = dateStr.take(4).toIntOrNull() ?: year
                val rating = first["vote_average"]?.jsonPrimitive?.floatOrNull
                val poster = first["poster_path"]?.jsonPrimitive?.content?.let { "https://image.tmdb.org/t/p/w500$it" }
                val backdrop = first["backdrop_path"]?.jsonPrimitive?.content?.let { "https://image.tmdb.org/t/p/w1280$it" }
                TmdbScrapedMeta(title, overview, parsedYear, rating, poster, backdrop).also {
                    tmdbCache[cacheKey] = it
                }
            }
        }.getOrNull()
    }
}
