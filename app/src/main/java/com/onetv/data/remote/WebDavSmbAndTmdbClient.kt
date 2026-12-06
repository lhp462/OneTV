package com.onetv.data.remote

import com.onetv.OneTvApp
import com.onetv.core.network.NetworkSecurityUtils
import com.onetv.core.network.executeCancellable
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
import com.hierynomus.smbj.connection.Connection
import com.hierynomus.smbj.session.Session
import com.hierynomus.smbj.share.DiskShare
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.cio.CIO
import io.ktor.server.engine.ApplicationEngine
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondOutputStream
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.head
import io.ktor.server.routing.routing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.floatOrNull
import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Collections
import java.util.EnumSet
import java.util.LinkedHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.coroutineContext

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
    private val subExtensions = setOf("srt", "ass", "ssa", "vtt", "sup", "sub", "idx")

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
    private val webDavHttpClient = OneTvApp.sharedOkHttpClient.newBuilder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .build()

    // Strict public HTTPS client for TMDB API (no LAN self-signed bypass, no HTTPS->HTTP downgrade)
    private val tmdbHttpClient = OneTvApp.strictPublicOkHttpClient.newBuilder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    private val json = Json { ignoreUnknownKeys = true }
    private val xmlMediaType = "application/xml; charset=utf-8".toMediaType()
    private val originRegex = Regex("""^(https?://[^/]+)""")
    private val legacySmbUrlRegex = Regex("""^http://127\.0\.0\.1:\d+/smb/([^?]+)\?path=(.+)$""")

    private val xmlParserFactory: XmlPullParserFactory by lazy {
        XmlPullParserFactory.newInstance().apply {
            isNamespaceAware = true
            runCatching { setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false) }
        }
    }

    // Bounded LRU TMDB cache with negative-hit sentinel + single-flight in-flight request deduplication
    private data class TmdbCacheEntry(val meta: TmdbScrapedMeta?)
    private val tmdbCache: MutableMap<String, TmdbCacheEntry> = Collections.synchronizedMap(
        object : LinkedHashMap<String, TmdbCacheEntry>(256, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, TmdbCacheEntry>?): Boolean =
                size > 2000
        }
    )
    private val inFlightTmdb = ConcurrentHashMap<String, CompletableDeferred<TmdbScrapedMeta?>>()

    // Per-process 256-bit random token authenticating local SMB proxy requests against other apps on the device
    private val smbProxyToken: String = ByteArray(32).also { SecureRandom().nextBytes(it) }
        .joinToString("") { "%02x".format(it) }
    private val smbProxyTokenBytes = smbProxyToken.toByteArray(Charsets.UTF_8)

    fun smbProxyAuthHeaders(): Map<String, String> = mapOf(SMB_PROXY_AUTH_HEADER to smbProxyToken)

    fun webDavAuthHeaders(config: MediaServerConfig): Map<String, String> {
        return if (config.username.isNotBlank()) {
            mapOf("Authorization" to Credentials.basic(config.username, config.password, Charsets.UTF_8))
        } else {
            emptyMap()
        }
    }

    private class PooledSmbConnection(
        val connection: Connection,
        val session: Session,
        val share: DiskShare
    ) {
        val isAlive: Boolean
            get() = connection.isConnected && share.isConnected

        fun closeQuietly() {
            runCatching { share.close() }
            runCatching { session.close() }
            runCatching { connection.close() }
        }
    }

    private val smbConfigs = ConcurrentHashMap<String, MediaServerConfig>()
    @Volatile
    private var smbClientInitialized = false
    private val sharedSmbClient: SMBClient by lazy {
        smbClientInitialized = true
        val cfg = SmbConfig.builder()
            .withDfsEnabled(true)
            .withMultiProtocolNegotiate(true)
            .withSigningRequired(false)
            .withBufferSize(1024 * 1024)
            .withReadBufferSize(1024 * 1024)
            .withTimeout(15, TimeUnit.SECONDS)
            .withSoTimeout(30, TimeUnit.SECONDS)
            .build()
        SMBClient(cfg)
    }
    private val pooledSmbConnections = ConcurrentHashMap<String, PooledSmbConnection>()
    private val smbServerLocks = ConcurrentHashMap<String, Any>()
    private var smbProxyEngine: ApplicationEngine? = null
    @Volatile
    private var smbProxyPort: Int = 0

    fun unregisterSmbServer(serverId: String) {
        smbConfigs.remove(serverId)
        pooledSmbConnections.remove(serverId)?.closeQuietly()
        smbServerLocks.remove(serverId)
    }

    fun resolveSmbPlaybackUrl(rawUrl: String, servers: List<MediaServerConfig>): String {
        val (serverId, encodedPath) = parseSmbLogicalOrLegacyUrl(rawUrl) ?: return rawUrl
        val serverCfg = servers.firstOrNull { it.id == serverId }
        if (serverCfg != null) {
            val prev = smbConfigs.put(serverId, serverCfg)
            if (prev != null && (prev.baseUrl != serverCfg.baseUrl || prev.shareName != serverCfg.shareName ||
                    prev.username != serverCfg.username || prev.password != serverCfg.password)
            ) {
                pooledSmbConnections.remove(serverId)?.closeQuietly()
            }
        }
        val activePort = ensureSmbProxyStarted()
        return "http://127.0.0.1:$activePort/smb/$serverId?path=$encodedPath"
    }

    fun isSmbUrl(rawUrl: String): Boolean = parseSmbLogicalOrLegacyUrl(rawUrl) != null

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
        val legacyMatch = legacySmbUrlRegex.matchEntire(url)
        if (legacyMatch != null) {
            return legacyMatch.groupValues[1] to legacyMatch.groupValues[2]
        }
        return null
    }

    fun close() {
        runCatching { smbProxyEngine?.stop(250, 500) }
        smbProxyEngine = null
        smbProxyPort = 0
        val conns = pooledSmbConnections.values.toList()
        pooledSmbConnections.clear()
        for (c in conns) c.closeQuietly()
        if (smbClientInitialized) {
            runCatching { sharedSmbClient.close() }
        }
    }

    private fun isSmbProxyAuthorized(call: ApplicationCall): Boolean {
        val token = call.request.headers[SMB_PROXY_AUTH_HEADER] ?: return false
        return MessageDigest.isEqual(token.toByteArray(Charsets.UTF_8), smbProxyTokenBytes)
    }

    /**
     * Canonicalizes and confines an SMB share path strictly under `cfg.rootPath`
     * while allowing only recognized video or subtitle files (prevents `..` path traversal).
     */
    internal fun sanitizeSmbRelativePath(rawPath: String, rootPath: String): String? {
        if (rawPath.isBlank() || '\u0000' in rawPath) return null
        val normalized = rawPath.replace('\\', '/').trim()
        val segments = normalized.split('/').filter { it.isNotEmpty() }
        if (segments.isEmpty()) return null
        for (seg in segments) {
            if (seg == "." || seg == ".." || seg.contains(':')) return null
        }
        val cleanRootSegs = rootPath.replace('\\', '/').split('/').filter { it.isNotEmpty() && it != "." && it != ".." }
        if (cleanRootSegs.isNotEmpty()) {
            if (segments.size < cleanRootSegs.size) return null
            for (i in cleanRootSegs.indices) {
                if (!segments[i].equals(cleanRootSegs[i], ignoreCase = true)) return null
            }
        }
        val fileName = segments.last()
        if (!SmartFilenameParser.isVideoFile(fileName) && !SmartFilenameParser.isSubtitleFile(fileName)) {
            return null
        }
        return segments.joinToString("\\")
    }

    fun ensureSmbProxyStarted(): Int {
        if (smbProxyEngine != null && smbProxyPort > 0) return smbProxyPort
        synchronized(this) {
            if (smbProxyEngine != null && smbProxyPort > 0) return smbProxyPort
            // Bind to OS-assigned ephemeral port 0 on loopback to eliminate port collisions completely!
            val started = embeddedServer(CIO, host = "127.0.0.1", port = 0) {
                routing {
                    head("/smb/{serverId}") {
                        if (!isSmbProxyAuthorized(call)) {
                            call.respondText("Forbidden", status = HttpStatusCode.Forbidden)
                            return@head
                        }
                        val srvId = call.parameters["serverId"].orEmpty()
                        val remotePath = call.request.queryParameters["path"].orEmpty()
                        val cfg = smbConfigs[srvId]
                        val safePath = cfg?.let { sanitizeSmbRelativePath(remotePath, it.rootPath) }
                        if (cfg == null || safePath == null) {
                            call.respond(HttpStatusCode.NotFound)
                            return@head
                        }
                        streamSmbFileWithRange(call, cfg, safePath, headOnly = true)
                    }
                    get("/smb/{serverId}") {
                        if (!isSmbProxyAuthorized(call)) {
                            call.respondText("Forbidden", status = HttpStatusCode.Forbidden)
                            return@get
                        }
                        val srvId = call.parameters["serverId"].orEmpty()
                        val remotePath = call.request.queryParameters["path"].orEmpty()
                        val cfg = smbConfigs[srvId]
                        val safePath = cfg?.let { sanitizeSmbRelativePath(remotePath, it.rootPath) }
                        if (cfg == null || safePath == null) {
                            call.respondText("Missing SMB target", status = HttpStatusCode.NotFound)
                            return@get
                        }
                        streamSmbFileWithRange(call, cfg, safePath, headOnly = false)
                    }
                }
            }.start(wait = false)
            val resolvedPort = runBlocking { started.resolvedConnectors().firstOrNull()?.port ?: 0 }
            check(resolvedPort > 0) { "本地 SMB 流媒体代理启动失败" }
            smbProxyEngine = started
            smbProxyPort = resolvedPort
            return resolvedPort
        }
    }

    private fun parseSmbHostPort(baseUrl: String): Pair<String, Int> {
        val raw = baseUrl.trim()
        val withScheme = if (raw.startsWith("smb://", ignoreCase = true)) raw else "smb://$raw"
        val uri = runCatching { URI(withScheme) }.getOrNull()
        val host = uri?.host?.removeSurrounding("[", "]")?.takeIf { it.isNotBlank() }
            ?: raw.removePrefix("smb://").substringBefore('/').substringBefore(':')
        val port = uri?.port?.takeIf { it in 1..65535 } ?: 445
        return host to port
    }

    /**
     * Per-server locked SMB connection pool that properly tracks AND closes (Connection, Session, DiskShare)
     * on failure or eviction — eliminating TCP FD & smbj PacketReader thread leaks.
     */
    private fun acquirePooledSmbConnection(cfg: MediaServerConfig): PooledSmbConnection {
        pooledSmbConnections[cfg.id]?.takeIf { it.isAlive }?.let { return it }
        val lock = smbServerLocks.computeIfAbsent(cfg.id) { Any() }
        synchronized(lock) {
            pooledSmbConnections[cfg.id]?.takeIf { it.isAlive }?.let { return it }
            pooledSmbConnections.remove(cfg.id)?.closeQuietly()

            val (host, port) = parseSmbHostPort(cfg.baseUrl)
            var conn: Connection? = null
            var sess: Session? = null
            var share: DiskShare? = null
            try {
                conn = sharedSmbClient.connect(host, port)
                val auth = if (cfg.username.isBlank()) {
                    AuthenticationContext.anonymous()
                } else {
                    AuthenticationContext(cfg.username, cfg.password.toCharArray(), "")
                }
                sess = conn.authenticate(auth)
                share = sess.connectShare(cfg.shareName) as DiskShare
                val pooled = PooledSmbConnection(conn, sess, share)
                pooledSmbConnections[cfg.id] = pooled
                return pooled
            } catch (t: Throwable) {
                runCatching { share?.close() }
                runCatching { sess?.close() }
                runCatching { conn?.close() }
                throw t
            }
        }
    }

    private fun evictPooledSmbConnection(serverId: String, broken: PooledSmbConnection?) {
        val lock = smbServerLocks.computeIfAbsent(serverId) { Any() }
        synchronized(lock) {
            val current = pooledSmbConnections[serverId]
            if (broken == null || current === broken) {
                pooledSmbConnections.remove(serverId)?.closeQuietly()
            }
        }
    }

    private suspend fun streamSmbFileWithRange(
        call: ApplicationCall,
        cfg: MediaServerConfig,
        sanitizedSmbPath: String,
        headOnly: Boolean
    ) {
        var pooledConn: PooledSmbConnection? = null
        var smbFile: com.hierynomus.smbj.share.File? = null
        var ownershipTransferredToStream = false
        try {
            val conn = withContext(Dispatchers.IO) { acquirePooledSmbConnection(cfg) }
            pooledConn = conn
            val openedFile = withContext(Dispatchers.IO) {
                conn.share.openFile(
                    sanitizedSmbPath,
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
                call.respond(HttpStatusCode.OK)
                return
            }

            val rangeHeader = call.request.headers[HttpHeaders.Range]
            var startOffset = 0L
            var endOffset = totalSize - 1L
            var isPartial = false

            if (!rangeHeader.isNullOrBlank()) {
                if (!rangeHeader.startsWith("bytes=")) {
                    runCatching { openedFile.close() }
                    smbFile = null
                    call.response.header(HttpHeaders.ContentRange, "bytes */$totalSize")
                    call.respondText("Range Not Satisfiable", status = HttpStatusCode.RequestedRangeNotSatisfiable)
                    return
                }
                val firstRange = rangeHeader.removePrefix("bytes=").substringBefore(',').trim()
                val dashIdx = firstRange.indexOf('-')
                if (dashIdx < 0) {
                    runCatching { openedFile.close() }
                    smbFile = null
                    call.response.header(HttpHeaders.ContentRange, "bytes */$totalSize")
                    call.respondText("Range Not Satisfiable", status = HttpStatusCode.RequestedRangeNotSatisfiable)
                    return
                }
                val rawStart = firstRange.substring(0, dashIdx).trim()
                val rawEnd = firstRange.substring(dashIdx + 1).trim()
                val validRange = if (rawStart.isEmpty() && rawEnd.isNotEmpty()) {
                    val suffixLen = rawEnd.toLongOrNull()
                    if (suffixLen == null || suffixLen <= 0L) false else {
                        startOffset = (totalSize - suffixLen).coerceAtLeast(0L)
                        endOffset = totalSize - 1L
                        true
                    }
                } else {
                    val parsedStart = rawStart.toLongOrNull()
                    val parsedEnd = if (rawEnd.isEmpty()) totalSize - 1L else rawEnd.toLongOrNull()
                    if (parsedStart == null || parsedEnd == null) false else {
                        startOffset = parsedStart
                        endOffset = parsedEnd.coerceAtMost(totalSize - 1L)
                        true
                    }
                }
                if (!validRange || startOffset < 0L || startOffset >= totalSize || endOffset < startOffset) {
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

            if (headOnly) {
                runCatching { openedFile.close() }
                smbFile = null
                call.respond(if (isPartial) HttpStatusCode.PartialContent else HttpStatusCode.OK)
                return
            }

            val contentType = if (SmartFilenameParser.isSubtitleFile(sanitizedSmbPath)) {
                ContentType.Text.Plain
            } else {
                ContentType.Video.Any
            }

            ownershipTransferredToStream = true
            call.respondOutputStream(
                contentType = contentType,
                status = if (isPartial) HttpStatusCode.PartialContent else HttpStatusCode.OK
            ) {
                // Recycled 5 x 512KB buffer ring: 0 bytes/sec steady-state LOS allocation during 4K Remux streaming!
                val chunkChannel = Channel<Pair<ByteArray, Int>>(capacity = 4)
                val freeBuffers = Channel<ByteArray>(capacity = 5).apply {
                    repeat(5) { trySend(ByteArray(SMB_CHUNK_BYTES)) }
                }
                val outStream = this
                val smbReadError = AtomicReference<Throwable?>(null)
                try {
                    coroutineScope {
                        val readerJob = launch(Dispatchers.IO) {
                            var pos = startOffset
                            try {
                                while (pos <= endOffset && isActive) {
                                    val buf = freeBuffers.receive()
                                    val toRead = minOf(SMB_CHUNK_BYTES.toLong(), endOffset - pos + 1L).toInt()
                                    val read = try {
                                        openedFile.read(buf, pos, 0, toRead)
                                    } catch (e: Throwable) {
                                        freeBuffers.trySend(buf)
                                        // Only mark SMB read error if we weren't deliberately cancelled by client seek!
                                        if (isActive && e !is CancellationException) {
                                            smbReadError.set(e)
                                        }
                                        break
                                    }
                                    if (read <= 0) {
                                        freeBuffers.trySend(buf)
                                        break
                                    }
                                    chunkChannel.send(buf to read)
                                    pos += read
                                }
                            } finally {
                                chunkChannel.close()
                            }
                        }
                        try {
                            for ((buf, count) in chunkChannel) {
                                try {
                                    outStream.write(buf, 0, count)
                                } finally {
                                    freeBuffers.trySend(buf)
                                }
                            }
                        } catch (_: Throwable) {
                            // Downstream ExoPlayer seek/close aborted HTTP write — healthy SMB pool MUST stay alive!
                        } finally {
                            // Cancel readerJob BEFORE closing openedFile so intentional seek abort never flags smbReadError!
                            readerJob.cancel()
                            runCatching { openedFile.close() }
                        }
                    }
                } finally {
                    runCatching { openedFile.close() }
                    // Evict pooled SMB connection on any genuine upstream read error (including expired sessions)
                    if (smbReadError.get() != null) {
                        evictPooledSmbConnection(cfg.id, conn)
                    }
                }
            }
        } catch (ce: CancellationException) {
            if (!ownershipTransferredToStream) runCatching { smbFile?.close() }
            throw ce
        } catch (e: Exception) {
            if (!ownershipTransferredToStream) {
                runCatching { smbFile?.close() }
                // Upstream open/auth/stat error: evict broken pooled connection cleanly
                evictPooledSmbConnection(cfg.id, pooledConn)
                runCatching {
                    call.respondText(
                        "SMB streaming error: ${e.message ?: "I/O failure"}",
                        status = HttpStatusCode.BadGateway
                    )
                }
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
        val visitedDirs = HashSet<String>()

        suspend fun crawl(dirUrl: String, depth: Int) {
            coroutineContext.ensureActive()
            if (depth > maxDepthDirs) return
            val canonicalDir = dirUrl.trimEnd('/').lowercase()
            if (!visitedDirs.add(canonicalDir)) return
            val entries = propfindOnce(dirUrl, authHeader)
            for (e in entries) {
                coroutineContext.ensureActive()
                if (e.fullUrl.trimEnd('/').equals(dirUrl.trimEnd('/'), ignoreCase = true)) continue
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

                    val itemId = "webdav_${NetworkSecurityUtils.sha256Hex(video.fullUrl, 16)}"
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
                        dateAddedEpochMs = video.lastModifiedEpochMs,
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
                                // Auth header injected dynamically at playback time (never persisted in plaintext cache!)
                                httpHeaders = emptyMap(),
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
            val sizeBytes: Long,
            val lastModifiedEpochMs: Long = 0L
        )

        val foundVideos = mutableListOf<SmbFoundFile>()
        val subsByFolder = mutableMapOf<String, MutableList<SmbFoundFile>>()

        runCatching {
            val (host, port) = parseSmbHostPort(config.baseUrl)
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
                                    val smbTimeMs = runCatching {
                                        fileInfo.lastWriteTime?.toEpochMillis()?.takeIf { it > 0L }
                                            ?: fileInfo.creationTime?.toEpochMillis()?.takeIf { it > 0L }
                                            ?: 0L
                                    }.getOrDefault(0L)
                                    foundVideos += SmbFoundFile(relPath, folder, name, fileInfo.endOfFile, smbTimeMs)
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
                    val itemId = "smb_${config.id}_${NetworkSecurityUtils.sha256Hex(vid.relPath, 16)}"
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
                        dateAddedEpochMs = vid.lastModifiedEpochMs,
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
        val sizeBytes: Long,
        val lastModifiedEpochMs: Long = 0L
    )

    /** RFC 3986 percent-decoding for URL path segments (preserves literal `+` and raw UTF-8/CJK characters!). */
    internal fun decodeUrlPathSegment(encoded: String): String {
        if (!encoded.contains('%')) return encoded
        val out = ByteArrayOutputStream(encoded.length * 2)
        var i = 0
        while (i < encoded.length) {
            val ch = encoded[i]
            if (ch == '%' && i + 2 < encoded.length) {
                val hi = Character.digit(encoded[i + 1], 16)
                val lo = Character.digit(encoded[i + 2], 16)
                if (hi >= 0 && lo >= 0) {
                    out.write((hi shl 4) or lo)
                    i += 3
                    continue
                }
            }
            if (ch.code < 0x80) {
                out.write(ch.code)
                i++
            } else {
                val cp = Character.codePointAt(encoded, i)
                val charCount = Character.charCount(cp)
                val utf8 = encoded.substring(i, i + charCount).toByteArray(Charsets.UTF_8)
                out.write(utf8)
                i += charCount
            }
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }

    private suspend fun propfindOnce(dirUrl: String, headers: Map<String, String>): List<WebDavEntry> {
        // Minimal PROPFIND requesting only resourcetype, getcontentlength, and timestamp fields instead of heavy <D:allprop/>!
        val body = """<?xml version="1.0" encoding="utf-8" ?><D:propfind xmlns:D="DAV:"><D:prop><D:resourcetype/><D:getcontentlength/><D:getlastmodified/><D:creationdate/></D:prop></D:propfind>"""
        val reqBuilder = Request.Builder()
            .url(if (dirUrl.endsWith("/")) dirUrl else "$dirUrl/")
            .header("Depth", "1")
            .method("PROPFIND", body.toRequestBody(xmlMediaType))
        headers.forEach { (k, v) -> reqBuilder.header(k, v) }

        val entries = mutableListOf<WebDavEntry>()
        runCatching {
            webDavHttpClient.executeCancellable(reqBuilder.build()).use { resp ->
                if (!resp.isSuccessful && resp.code != 207) return emptyList()
                val stream = resp.body?.byteStream() ?: return emptyList()
                val originMatch = originRegex.find(dirUrl)?.value.orEmpty()
                val parser = xmlParserFactory.newPullParser()
                parser.setInput(stream, "UTF-8")

                val hrefBuilder = StringBuilder(128)
                val sizeBuilder = StringBuilder(24)
                val lastModBuilder = StringBuilder(40)
                val creationBuilder = StringBuilder(40)
                var isCollection = false
                var currentTag = ""

                var event = parser.eventType
                while (event != XmlPullParser.END_DOCUMENT) {
                    when (event) {
                        XmlPullParser.START_TAG -> {
                            currentTag = parser.name.lowercase()
                            if (currentTag == "response") {
                                hrefBuilder.setLength(0)
                                sizeBuilder.setLength(0)
                                lastModBuilder.setLength(0)
                                creationBuilder.setLength(0)
                                isCollection = false
                            } else if (currentTag == "collection") {
                                isCollection = true
                            }
                        }

                        XmlPullParser.TEXT -> {
                            val txt = parser.text.orEmpty()
                            if (txt.isNotEmpty()) {
                                when (currentTag) {
                                    "href" -> hrefBuilder.append(txt)
                                    "getcontentlength" -> sizeBuilder.append(txt)
                                    "getlastmodified" -> lastModBuilder.append(txt)
                                    "creationdate" -> creationBuilder.append(txt)
                                }
                            }
                        }

                        XmlPullParser.END_TAG -> {
                            val tag = parser.name
                            if (tag.equals("response", true)) {
                                val href = hrefBuilder.toString().trim()
                                if (href.isNotBlank()) {
                                    val resolvedUrl = if (href.startsWith("http", ignoreCase = true)) href else "$originMatch$href"
                                    val decodedName = decodeUrlPathSegment(href.trimEnd('/').substringAfterLast('/'))
                                    val lastModifiedMs = parseWebDavDateToEpochMs(lastModBuilder.toString())
                                        .takeIf { it > 0L }
                                        ?: parseWebDavDateToEpochMs(creationBuilder.toString())
                                    entries += WebDavEntry(
                                        fullUrl = resolvedUrl,
                                        displayName = decodedName,
                                        isDirectory = isCollection || href.endsWith("/"),
                                        sizeBytes = sizeBuilder.toString().trim().toLongOrNull() ?: 0L,
                                        lastModifiedEpochMs = lastModifiedMs
                                    )
                                }
                            }
                            currentTag = ""
                        }
                    }
                    event = parser.next()
                }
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

    private data class TmdbFetchOutcome(
        val meta: TmdbScrapedMeta?,
        val cacheable: Boolean
    )

    /**
     * Single-flight deduplicated TMDB scraper with bounded LRU cache (caching negative hits ONLY
     * on definitive 200-empty/404 responses, never on transient network errors) and HTTP 429 backoff.
     */
    private suspend fun scrapeFromTmdb(
        query: String,
        year: Int?,
        isTv: Boolean,
        apiKey: String
    ): TmdbScrapedMeta? {
        val keyTag = com.onetv.core.network.NetworkSecurityUtils.sha256Hex(apiKey, 8)
        val cacheKey = "${keyTag}_${query.lowercase()}_${year ?: 0}_$isTv"
        tmdbCache[cacheKey]?.let { return it.meta }

        val newDeferred = CompletableDeferred<TmdbScrapedMeta?>()
        val existing = inFlightTmdb.putIfAbsent(cacheKey, newDeferred)
        if (existing != null) {
            return existing.await()
        }

        try {
            val outcome = fetchTmdbWithRetry(query, year, isTv, apiKey)
            if (outcome.cacheable) {
                tmdbCache[cacheKey] = TmdbCacheEntry(outcome.meta)
            }
            newDeferred.complete(outcome.meta)
            return outcome.meta
        } catch (ce: CancellationException) {
            newDeferred.cancel(ce)
            throw ce
        } catch (_: Throwable) {
            newDeferred.complete(null)
            return null
        } finally {
            inFlightTmdb.remove(cacheKey, newDeferred)
        }
    }

    private suspend fun fetchTmdbWithRetry(
        query: String,
        year: Int?,
        isTv: Boolean,
        apiKey: String
    ): TmdbFetchOutcome {
        val typeSeg = if (isTv) "tv" else "movie"
        val yearParam = if (year != null) {
            if (isTv) "&first_air_date_year=$year" else "&year=$year"
        } else ""
        val encoded = URLEncoder.encode(query, "UTF-8")
        val url = "https://api.themoviedb.org/3/search/$typeSeg?api_key=$apiKey&language=zh-CN&query=$encoded$yearParam"
        val req = Request.Builder().url(url).get().build()

        repeat(2) { attempt ->
            val res = runCatching {
                tmdbHttpClient.executeCancellable(req).use { resp ->
                    if (resp.code == 429 && attempt == 0) {
                        val retrySec = resp.header("Retry-After")?.toLongOrNull()?.coerceIn(1L, 10L) ?: 2L
                        return@use Pair(retrySec, TmdbFetchOutcome(null, cacheable = false))
                    }
                    if (resp.code == 404) return@use Pair(0L, TmdbFetchOutcome(null, cacheable = true))
                    if (!resp.isSuccessful) return@use Pair(0L, TmdbFetchOutcome(null, cacheable = false))
                    val root = json.parseToJsonElement(resp.body?.string().orEmpty()) as? JsonObject
                        ?: return@use Pair(0L, TmdbFetchOutcome(null, cacheable = false))
                    val first = (root["results"] as? JsonArray)?.firstOrNull() as? JsonObject
                        ?: return@use Pair(0L, TmdbFetchOutcome(null, cacheable = true))
                    fun JsonObject.str(key: String): String? =
                        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
                    val title = first.str("title") ?: first.str("name") ?: query
                    val overview = first.str("overview").orEmpty()
                    val dateStr = first.str("release_date") ?: first.str("first_air_date") ?: ""
                    val parsedYear = dateStr.take(4).toIntOrNull() ?: year
                    val rating = (first["vote_average"] as? JsonPrimitive)?.floatOrNull
                    val poster = first.str("poster_path")?.let { "https://image.tmdb.org/t/p/w500$it" }
                    val backdrop = first.str("backdrop_path")?.let { "https://image.tmdb.org/t/p/w1280$it" }
                    Pair(0L, TmdbFetchOutcome(TmdbScrapedMeta(title, overview, parsedYear, rating, poster, backdrop), cacheable = true))
                }
            }.getOrNull() ?: return TmdbFetchOutcome(null, cacheable = false)

            if (res.first > 0L) {
                delay(res.first * 1000L)
            } else {
                return res.second
            }
        }
        return TmdbFetchOutcome(null, cacheable = false)
    }

    companion object {
        const val SMB_PROXY_AUTH_HEADER = "X-OneTV-Proxy-Auth"
        private const val SMB_CHUNK_BYTES = 512 * 1024

        internal fun parseWebDavDateToEpochMs(raw: String): Long {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return 0L
            return runCatching {
                ZonedDateTime.parse(trimmed, DateTimeFormatter.RFC_1123_DATE_TIME)
                    .toInstant()
                    .toEpochMilli()
            }.recoverCatching {
                Instant.parse(trimmed).toEpochMilli()
            }.recoverCatching {
                OffsetDateTime.parse(trimmed).toInstant().toEpochMilli()
            }.getOrDefault(0L)
        }
    }
}
