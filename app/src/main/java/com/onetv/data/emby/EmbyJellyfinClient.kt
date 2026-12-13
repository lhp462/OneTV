package com.onetv.data.emby

import com.onetv.OneTvApp
import com.onetv.BuildConfig
import com.onetv.core.network.NetworkSecurityUtils
import com.onetv.core.network.executeCancellable
import com.onetv.model.AudioStreamSpec
import com.onetv.model.CastMemberModel
import com.onetv.model.ChapterMarker
import com.onetv.model.DynamicRangeType
import com.onetv.model.ExternalSubtitleStream
import com.onetv.model.MediaItemModel
import com.onetv.model.MediaItemType
import com.onetv.model.MediaLibraryView
import com.onetv.model.MediaServerConfig
import com.onetv.model.MediaSourceVersion
import com.onetv.model.ServerType
import com.onetv.model.VideoStreamSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URLEncoder
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeUnit

@Serializable
internal data class EmbyCatalogItemDto(
    @SerialName("Id") val id: String = "",
    @SerialName("Name") val name: String = "",
    @SerialName("OriginalTitle") val originalTitle: String = "",
    @SerialName("Type") val type: String = "",
    @SerialName("ProductionYear") val productionYear: Int? = null,
    @SerialName("CommunityRating") val communityRating: Float? = null,
    @SerialName("ImageTags") val imageTags: Map<String, String>? = null
)

@Serializable
internal data class EmbyCatalogPageDto(
    @SerialName("TotalRecordCount") val totalRecordCount: Int = 0,
    @SerialName("Items") val items: List<EmbyCatalogItemDto> = emptyList()
)

class EmbyJellyfinClient {

    private val json = Json { ignoreUnknownKeys = true }
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private val httpClient: OkHttpClient = OneTvApp.sharedOkHttpClient

    data class AuthResult(
        val resolvedBaseUrl: String,
        val userId: String,
        val accessToken: String,
        val serverName: String,
        val deviceId: String
    )

    fun buildAuthHeaders(config: MediaServerConfig): Map<String, String> {
        if (config.accessToken.isBlank()) return emptyMap()
        return mapOf(
            "X-Emby-Token" to config.accessToken,
            "X-Emby-Authorization" to buildAuthHeader(config.deviceId, config.accessToken)
        )
    }

    private fun buildAuthHeader(deviceId: String, token: String = ""): String {
        val base = """MediaBrowser Client="OneTV", Device="AndroidTV", DeviceId="$deviceId", Version="${BuildConfig.VERSION_NAME}""""
        return if (token.isNotBlank()) """$base, Token="$token"""" else base
    }

    suspend fun pingLatencyMs(config: MediaServerConfig): Long? = withContext(Dispatchers.IO) {
        try {
            val t0 = System.nanoTime()
            val req = Request.Builder()
                .url("${config.baseUrl}/System/Info/Public")
                .header("X-Emby-Token", config.accessToken)
                .get()
                .build()
            httpClient.executeCancellable(req).use { resp ->
                if (!resp.isSuccessful && resp.code != 401) return@withContext null
                ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }
    }

    suspend fun authenticate(
        rawUrl: String,
        username: String,
        password: String,
        serverType: ServerType
    ): Result<AuthResult> = withContext(Dispatchers.IO) {
        try {
            val cleaned = normalizeUrl(rawUrl)
            val deviceId = "onetv-${UUID.randomUUID()}"
            val bodyStr = buildJsonObject {
                put("Username", username.trim())
                put("Pw", password)
            }.toString()

            val candidatePrefixes = listOf(cleaned, "$cleaned/emby").distinct()
            var lastError = "无法连接到服务器，请检查地址与端口"

            for (prefix in candidatePrefixes) {
                val req = Request.Builder()
                    .url("$prefix/Users/AuthenticateByName")
                    .header("X-Emby-Authorization", buildAuthHeader(deviceId))
                    .header("Accept", "application/json")
                    .post(bodyStr.toRequestBody(jsonMediaType))
                    .build()

                val resp = try {
                    httpClient.executeCancellable(req)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    continue
                }
                resp.use { r ->
                    if (r.isSuccessful) {
                        val root = json.parseToJsonElement(r.body?.string().orEmpty()).asObj()
                        val token = root?.str("AccessToken").orEmpty()
                        val userObj = root?.obj("User")
                        val uid = userObj?.str("Id").orEmpty()
                        val srvName = getPublicServerName(prefix, token)
                            ?: userObj?.str("ServerName")
                            ?: if (serverType == ServerType.EMBY) "Emby" else "Jellyfin"
                        if (token.isNotBlank() && uid.isNotBlank()) {
                            return@withContext Result.success(
                                AuthResult(
                                    resolvedBaseUrl = prefix,
                                    userId = uid,
                                    accessToken = token,
                                    serverName = srvName,
                                    deviceId = deviceId
                                )
                            )
                        }
                    } else if (r.code == 401 || r.code == 403) {
                        // Credentials were rejected by the real endpoint — do not retry /emby and trigger lockout/fail2ban.
                        return@withContext Result.failure(
                            IllegalStateException("验证未通过 (HTTP ${r.code})：请确认账号密码")
                        )
                    } else {
                        lastError = "验证未通过 (HTTP ${r.code})：请确认地址或账号密码"
                    }
                }
            }
            Result.failure(IllegalStateException(lastError))
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    private suspend fun getPublicServerName(baseUrl: String, token: String): String? = try {
        val req = Request.Builder()
            .url("$baseUrl/System/Info/Public")
            .header("X-Emby-Token", token)
            .get()
            .build()
        httpClient.executeCancellable(req).use { r ->
            if (!r.isSuccessful) return null
            val obj = json.parseToJsonElement(r.body?.string().orEmpty()).asObj() ?: return null
            obj.str("ServerName")?.takeIf { it.isNotBlank() }
        }
    } catch (ce: CancellationException) {
        throw ce
    } catch (_: Throwable) {
        null
    }

    internal fun parseLibrariesElement(config: MediaServerConfig, element: JsonElement?): List<MediaLibraryView> {
        val items = element.asObj()?.arr("Items") ?: element.asArr() ?: return emptyList()
        return items.mapNotNull { el ->
            runCatching {
                val obj = el.asObj() ?: return@mapNotNull null
                val id = obj.str("Id") ?: return@mapNotNull null
                if (id in config.hiddenLibraryIds) return@mapNotNull null
                val colType = obj.str("CollectionType") ?: "mixed"
                if (colType.equals("playlists", true) || colType.equals("livetv", true)) return@mapNotNull null
                val name = obj.str("Name") ?: "媒体库"
                val imageTags = obj.obj("ImageTags")
                val primaryTag = imageTags?.str("Primary")
                val thumbTag = imageTags?.str("Thumb")
                val backdropTag = obj.firstStrInArray("BackdropImageTags")
                val coverUrl = when {
                    primaryTag != null -> imageUrl(config, id, "Primary", maxWidth = 720, tag = primaryTag)
                    thumbTag != null -> imageUrl(config, id, "Thumb", maxWidth = 720, tag = thumbTag)
                    else -> null
                }
                MediaLibraryView(
                    id = id,
                    serverId = config.id,
                    serverName = config.name,
                    serverType = config.type,
                    name = name,
                    collectionType = colType,
                    imageUrl = coverUrl,
                    backdropUrl = backdropTag?.let { imageUrl(config, id, "Backdrop", maxWidth = 1280, tag = it) },
                    itemCount = obj.int("ChildCount") ?: 0
                )
            }.getOrNull()
        }
    }

    internal fun parseLibrariesJson(config: MediaServerConfig, rawJson: String): List<MediaLibraryView> =
        runCatching { parseLibrariesElement(config, json.parseToJsonElement(rawJson)) }.getOrDefault(emptyList())

    suspend fun getLibraries(config: MediaServerConfig): List<MediaLibraryView> = withContext(Dispatchers.IO) {
        try {
            parseLibrariesElement(config, getJson(config, "/Users/${config.userId}/Views"))
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            emptyList()
        }
    }

    suspend fun getHeroFeaturedItems(config: MediaServerConfig, limit: Int = 6): List<MediaItemModel> =
        withContext(Dispatchers.IO) {
            // Omit heavy MediaSources on Home stage; DetailScreen fetches full sources on demand.
            val fields = "OriginalTitle,Overview,Taglines,Genres,CommunityRating,OfficialRating,MediaStreams,BackdropImageTags"
            val path = "/Users/${config.userId}/Items?Recursive=true" +
                "&IncludeItemTypes=Movie,Series&SortBy=DateCreated,CommunityRating" +
                "&SortOrder=Descending&ImageTypes=Backdrop&Limit=$limit&Fields=$fields"
            fetchItemsList(config, path)
        }

    suspend fun getResumeItems(
        config: MediaServerConfig,
        parentId: String? = null,
        limit: Int = 18
    ): List<MediaItemModel> =
        withContext(Dispatchers.IO) {
            val parentQuery = if (!parentId.isNullOrBlank()) "&ParentId=$parentId" else ""
            val fields = "OriginalTitle,Overview,Genres,CommunityRating,OfficialRating,MediaSources,MediaStreams,Chapters,SeriesInfo"
            val path = "/Users/${config.userId}/Items/Resume?Recursive=true$parentQuery&MediaTypes=Video&Limit=$limit&Fields=$fields"
            fetchItemsList(config, path)
        }

    suspend fun getRecentlyPlayedItems(
        config: MediaServerConfig,
        parentId: String? = null,
        limit: Int = 16
    ): List<MediaItemModel> = withContext(Dispatchers.IO) {
        val parentQuery = if (!parentId.isNullOrBlank()) "&ParentId=$parentId" else ""
        val fields = "OriginalTitle,Overview,Genres,CommunityRating,MediaSources,MediaStreams,SeriesInfo"
        val path = "/Users/${config.userId}/Items?Recursive=true$parentQuery" +
            "&IncludeItemTypes=Movie,Episode&Filters=IsPlayed&SortBy=DatePlayed&SortOrder=Descending" +
            "&Limit=$limit&Fields=$fields"
        fetchItemsList(config, path)
    }

    // Some servers omit SeriesInfo on IsPlayed queries even when explicitly requested.
    suspend fun getHistoryEpisodeMetadata(config: MediaServerConfig, ids: Set<String>): List<MediaItemModel> =
        withContext(Dispatchers.IO) {
            if (ids.isEmpty()) return@withContext emptyList()
            val encoded = ids.joinToString(",") { URLEncoder.encode(it, "UTF-8") }
            fetchItemsList(config, "/Users/${config.userId}/Items?Ids=$encoded&Fields=SeriesInfo,ParentId")
        }

    suspend fun getNextUpEpisodes(config: MediaServerConfig, limit: Int = 16): List<MediaItemModel> =
        withContext(Dispatchers.IO) {
            val fields = "Overview,MediaSources,MediaStreams,Chapters"
            val path = "/Shows/NextUp?UserId=${config.userId}&Limit=$limit&Fields=$fields"
            fetchItemsList(config, path)
        }

    suspend fun getLatestInLibrary(
        config: MediaServerConfig,
        libraryId: String,
        limit: Int = 18
    ): List<MediaItemModel> = withContext(Dispatchers.IO) {
        try {
            val fields = "Overview,Genres,CommunityRating,OfficialRating,MediaStreams,BackdropImageTags"
            val path = "/Users/${config.userId}/Items/Latest?ParentId=$libraryId&Limit=$limit&Fields=$fields"
            val el = getJson(config, path)
            val arr = el.asArr() ?: el.asObj()?.arr("Items")
            val latest = arr?.mapNotNull { itemEl ->
                itemEl.asObj()?.let { runCatching { parseMediaItem(config, it) }.getOrNull() }
            }.orEmpty()
            if (latest.isNotEmpty()) return@withContext latest

            // Fallback for custom Emby-compatible servers or mixed/all-watched folders where /Items/Latest returns empty
            val fallbackPath = "/Users/${config.userId}/Items?ParentId=$libraryId&Recursive=true" +
                "&IncludeItemTypes=Movie,Series,BoxSet,Video&SortBy=DateCreated,SortName&SortOrder=Descending" +
                "&Limit=$limit&Fields=$fields"
            fetchItemsList(config, fallbackPath)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            emptyList()
        }
    }

    suspend fun getLibraryItemsPaged(
        config: MediaServerConfig,
        libraryId: String,
        sortBy: String = "DateCreated,SortName",
        sortOrder: String = "Descending",
        extraFilters: String = "",
        is4kOnly: Boolean = false,
        startIndex: Int = 0,
        limit: Int = 60
    ): Pair<List<MediaItemModel>, Int>? = withContext(Dispatchers.IO) {
        try {
            val fields = "Overview,Genres,CommunityRating,OfficialRating,MediaStreams"
            val filterParam = if (extraFilters.isNotBlank()) "&Filters=$extraFilters" else ""
            val fourKParam = if (is4kOnly) "&Is4K=true" else ""
            val path = "/Users/${config.userId}/Items?ParentId=$libraryId&Recursive=true" +
                "&IncludeItemTypes=Movie,Series,BoxSet,Video$filterParam$fourKParam" +
                "&SortBy=$sortBy&SortOrder=$sortOrder&StartIndex=$startIndex&Limit=$limit&Fields=$fields"
            val root = getJson(config, path).asObj() ?: return@withContext null
            val total = root.int("TotalRecordCount") ?: 0
            val arr = root.arr("Items") ?: return@withContext null
            val items = arr.mapNotNull { el -> el.asObj()?.let { runCatching { parseMediaItem(config, it) }.getOrNull() } }
            if (items.isEmpty() && arr.isNotEmpty()) null else items to total
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    suspend fun getItemsByPerson(
        config: MediaServerConfig,
        personName: String,
        personId: String = "",
        limit: Int = 48
    ): List<MediaItemModel> = withContext(Dispatchers.IO) {
        if (personName.isBlank() && personId.isBlank()) return@withContext emptyList()
        val fields = "Overview,OriginalTitle,Genres,CommunityRating,MediaStreams"
        val queryParam = if (personId.isNotBlank()) {
            "PersonIds=${URLEncoder.encode(personId.trim(), "UTF-8")}"
        } else {
            "Person=${URLEncoder.encode(personName.trim(), "UTF-8")}"
        }
        val path = "/Users/${config.userId}/Items?$queryParam&Recursive=true" +
            "&IncludeItemTypes=Movie,Series&SortBy=CommunityRating,ProductionYear&SortOrder=Descending" +
            "&Limit=$limit&Fields=$fields"
        fetchItemsList(config, path)
    }

    suspend fun getItemDetail(config: MediaServerConfig, itemId: String): MediaItemModel? =
        withContext(Dispatchers.IO) {
            runCatching {
                val obj = getJson(config, "/Users/${config.userId}/Items/$itemId").asObj()
                    ?: return@withContext null
                parseMediaItem(config, obj)
            }.getOrNull()
        }

    suspend fun getSeasons(config: MediaServerConfig, seriesId: String): List<MediaItemModel> =
        withContext(Dispatchers.IO) {
            val path = "/Shows/$seriesId/Seasons?UserId=${config.userId}&Fields=Overview"
            fetchItemsList(config, path)
        }

    suspend fun getEpisodes(
        config: MediaServerConfig,
        seriesId: String,
        seasonId: String? = null,
        lightweight: Boolean = false
    ): List<MediaItemModel> = withContext(Dispatchers.IO) {
        val seasonParam = if (!seasonId.isNullOrBlank()) "&SeasonId=$seasonId" else ""
        val fields = if (lightweight) "Overview" else "Overview,MediaSources,MediaStreams,Chapters"
        val path = "/Shows/$seriesId/Episodes?UserId=${config.userId}$seasonParam&Fields=$fields"
        fetchItemsList(config, path)
    }

    suspend fun search(config: MediaServerConfig, query: String, limit: Int = 36): List<MediaItemModel> =
        withContext(Dispatchers.IO) {
            if (query.isBlank()) return@withContext emptyList()
            val encoded = URLEncoder.encode(query.trim(), "UTF-8")
            val fields = "Overview,OriginalTitle,Genres,CommunityRating,MediaSources,MediaStreams"
            val path = "/Users/${config.userId}/Items?SearchTerm=$encoded&Recursive=true" +
                "&IncludeItemTypes=Movie,Series,Episode&Limit=$limit&Fields=$fields"
            fetchItemsList(config, path)
        }

    @OptIn(ExperimentalSerializationApi::class)
    suspend fun fetchLightweightSearchCatalogPage(
        config: MediaServerConfig,
        startIndex: Int,
        limit: Int = 1500
    ): Pair<List<MediaItemModel>, Int>? = withContext(Dispatchers.IO) {
        try {
            val path = "/Users/${config.userId}/Items?Recursive=true" +
                "&IncludeItemTypes=Movie,Series" +
                "&Fields=OriginalTitle,ProductionYear,CommunityRating" +
                "&EnableUserData=false&ImageTypeLimit=1&EnableImageTypes=Primary" +
                "&StartIndex=$startIndex&Limit=$limit"
            val req = Request.Builder()
                .url("${config.baseUrl}$path")
                .header("X-Emby-Token", config.accessToken)
                .header("X-Emby-Authorization", buildAuthHeader(config.deviceId, config.accessToken))
                .header("Accept", "application/json")
                .get()
                .build()
            httpClient.executeCancellable(req).use { resp ->
                if (!resp.isSuccessful) return@withContext null
                val stream = resp.body?.byteStream() ?: return@withContext null
                // Streaming DTO decode avoids materializing giant Strings or JsonObject DOM trees!
                val pageDto = json.decodeFromStream<EmbyCatalogPageDto>(stream)
                val items = pageDto.items.mapNotNull { dto ->
                    if (dto.id.isBlank() || dto.name.isBlank()) return@mapNotNull null
                    val itemType = when (dto.type) {
                        "Series" -> MediaItemType.SERIES
                        "Movie" -> MediaItemType.MOVIE
                        else -> MediaItemType.MOVIE
                    }
                    val posterUrl = when {
                        dto.imageTags == null -> imageUrl(config, dto.id, "Primary", maxWidth = 500)
                        else -> dto.imageTags["Primary"]?.let { tag ->
                            imageUrl(config, dto.id, "Primary", maxWidth = 500, tag = tag)
                        }
                    }
                    MediaItemModel(
                        id = dto.id,
                        serverId = config.id,
                        serverName = config.name,
                        serverType = config.type,
                        title = dto.name,
                        originalTitle = dto.originalTitle,
                        type = itemType,
                        productionYear = dto.productionYear,
                        communityRating = dto.communityRating,
                        posterUrl = posterUrl
                    )
                }
                items to pageDto.totalRecordCount
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }
    }

    suspend fun toggleFavorite(config: MediaServerConfig, itemId: String, makeFavorite: Boolean): Boolean =
        withContext(Dispatchers.IO) {
            sendEmptyMethod(
                config = config,
                path = "/Users/${config.userId}/FavoriteItems/$itemId",
                method = if (makeFavorite) "POST" else "DELETE"
            )
        }

    suspend fun togglePlayed(config: MediaServerConfig, itemId: String, makePlayed: Boolean): Boolean =
        withContext(Dispatchers.IO) {
            sendEmptyMethod(
                config = config,
                path = "/Users/${config.userId}/PlayedItems/$itemId",
                method = if (makePlayed) "POST" else "DELETE"
            )
        }

    suspend fun reportPlaybackStart(
        config: MediaServerConfig,
        itemId: String,
        mediaSourceId: String,
        positionMs: Long,
        playSessionId: String? = null
    ) = withContext(Dispatchers.IO) {
        runCatching {
            val payload = buildJsonObject {
                put("ItemId", itemId)
                put("MediaSourceId", mediaSourceId)
                put("PositionTicks", positionMs * 10_000L)
                put("CanSeek", true)
                put("PlayMethod", "DirectPlay")
                if (!playSessionId.isNullOrBlank()) put("PlaySessionId", playSessionId)
            }.toString()
            postJson(config, "/Sessions/Playing", payload)
        }
    }

    suspend fun reportPlaybackProgress(
        config: MediaServerConfig,
        itemId: String,
        mediaSourceId: String,
        positionMs: Long,
        isPaused: Boolean,
        playSessionId: String? = null
    ) = withContext(Dispatchers.IO) {
        runCatching {
            val payload = buildJsonObject {
                put("ItemId", itemId)
                put("MediaSourceId", mediaSourceId)
                put("PositionTicks", positionMs * 10_000L)
                put("IsPaused", isPaused)
                put("CanSeek", true)
                put("PlayMethod", "DirectPlay")
                if (!playSessionId.isNullOrBlank()) put("PlaySessionId", playSessionId)
            }.toString()
            postJson(config, "/Sessions/Playing/Progress", payload)
        }
    }

    suspend fun reportPlaybackStopped(
        config: MediaServerConfig,
        itemId: String,
        mediaSourceId: String,
        positionMs: Long,
        playSessionId: String? = null
    ) = withContext(Dispatchers.IO) {
        runCatching {
            val payload = buildJsonObject {
                put("ItemId", itemId)
                put("MediaSourceId", mediaSourceId)
                put("PositionTicks", positionMs * 10_000L)
                if (!playSessionId.isNullOrBlank()) put("PlaySessionId", playSessionId)
            }.toString()
            postJson(config, "/Sessions/Playing/Stopped", payload)
        }
    }

    internal fun parseMediaItemsJson(config: MediaServerConfig, rawJson: String): List<MediaItemModel> = runCatching {
        val el = json.parseToJsonElement(rawJson)
        val arr = el.asArr() ?: el.asObj()?.arr("Items") ?: return@runCatching emptyList()
        arr.mapNotNull { itemEl -> itemEl.asObj()?.let { runCatching { parseMediaItem(config, it) }.getOrNull() } }
    }.getOrDefault(emptyList())

    private suspend fun fetchItemsList(config: MediaServerConfig, path: String): List<MediaItemModel> {
        return try {
            val el = getJson(config, path) ?: return emptyList()
            val arr = el.asArr() ?: el.asObj()?.arr("Items") ?: return emptyList()
            arr.mapNotNull { itemEl -> itemEl.asObj()?.let { runCatching { parseMediaItem(config, it) }.getOrNull() } }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun parseIsoToEpochMs(iso: String?): Long {
        if (iso.isNullOrBlank()) return 0L
        return runCatching { Instant.parse(iso).toEpochMilli() }.getOrDefault(0L)
    }

    private fun parseMediaItem(config: MediaServerConfig, obj: JsonObject): MediaItemModel? {
        val id = obj.str("Id") ?: return null
        val name = obj.str("Name") ?: "未命名"
        val rawType = obj.str("Type").orEmpty()
        val itemType = when (rawType) {
            "Movie" -> MediaItemType.MOVIE
            "Series" -> MediaItemType.SERIES
            "Season" -> MediaItemType.SEASON
            "Episode" -> MediaItemType.EPISODE
            "BoxSet" -> MediaItemType.BOXSET
            "Folder", "CollectionFolder" -> MediaItemType.FOLDER
            else -> MediaItemType.VIDEO_FILE
        }

        val userData = obj.obj("UserData")
        val posTicks = userData?.long("PlaybackPositionTicks") ?: 0L
        val playedPct = userData?.float("PlayedPercentage") ?: 0f
        val isPlayed = userData?.bool("Played") ?: false
        val isFav = userData?.bool("IsFavorite") ?: false
        val lastPlayedMs = parseIsoToEpochMs(userData?.str("LastPlayedDate"))

        val imageTags = obj.obj("ImageTags")
        val primaryTag = imageTags?.str("Primary")
        val logoTag = imageTags?.str("Logo")
        val thumbTag = imageTags?.str("Thumb")
        val backdropTag = obj.firstStrInArray("BackdropImageTags")
        val parentBackdropTag = obj.firstStrInArray("ParentBackdropImageTags")
        val parentBackdropItemId = obj.str("ParentBackdropItemId") ?: obj.str("SeriesId")
        val seriesIdStr = obj.str("SeriesId")
        val seriesPrimaryTag = obj.str("SeriesPrimaryImageTag")
        val parentLogoItemId = obj.str("ParentLogoItemId")
        val parentLogoTag = obj.str("ParentLogoImageTag")
        val parentThumbItemId = obj.str("ParentThumbItemId")
        val parentThumbTag = obj.str("ParentThumbImageTag")

        val posterUrl = when {
            primaryTag != null -> imageUrl(config, id, "Primary", maxWidth = 500, tag = primaryTag)
            itemType == MediaItemType.EPISODE && seriesIdStr != null ->
                imageUrl(config, seriesIdStr, "Primary", maxWidth = 500, tag = seriesPrimaryTag)
            imageTags == null -> imageUrl(config, id, "Primary", maxWidth = 500)
            else -> null
        }
        val backdropUrl = when {
            backdropTag != null ->
                imageUrl(config, id, "Backdrop", maxWidth = 1920, tag = backdropTag)
            parentBackdropTag != null && parentBackdropItemId != null ->
                imageUrl(config, parentBackdropItemId, "Backdrop", maxWidth = 1920, tag = parentBackdropTag)
            else -> null
        }
        val logoUrl = when {
            logoTag != null -> imageUrl(config, id, "Logo", maxWidth = 600, tag = logoTag)
            parentLogoItemId != null ->
                imageUrl(config, parentLogoItemId, "Logo", maxWidth = 600, tag = parentLogoTag)
            else -> null
        }
        val thumbUrl = when {
            itemType == MediaItemType.EPISODE && primaryTag != null ->
                imageUrl(config, id, "Primary", maxWidth = 640, tag = primaryTag)
            thumbTag != null -> imageUrl(config, id, "Thumb", maxWidth = 640, tag = thumbTag)
            parentThumbItemId != null ->
                imageUrl(config, parentThumbItemId, "Thumb", maxWidth = 640, tag = parentThumbTag)
            else -> backdropUrl
        }

        val mediaSources = parseMediaSources(config, id, obj.arr("MediaSources"))
        val primarySource = mediaSources.firstOrNull()

        val fallbackStreamsPair = if (primarySource == null) {
            parseStreamsPair(config, id, id, obj.arr("MediaStreams"))
        } else null
        val fallbackVideoSpec = primarySource?.videoSpec ?: fallbackStreamsPair?.first ?: VideoStreamSpec()
        val fallbackAudioSpec = primarySource?.audioStreams?.firstOrNull() ?: fallbackStreamsPair?.second?.firstOrNull()

        val genres = obj.arr("Genres")
            ?.mapNotNull { it.asStr() }
            ?: emptyList()

        val taglines = obj.arr("Taglines")
            ?.mapNotNull { it.asStr() }
            .orEmpty()

        val people = obj.arr("People")?.take(18)?.mapNotNull { pEl ->
            val pObj = pEl.asObj() ?: return@mapNotNull null
            val pId = pObj.str("Id").orEmpty()
            val pName = pObj.str("Name") ?: return@mapNotNull null
            val avatarTag = pObj.str("PrimaryImageTag")
            CastMemberModel(
                id = pId,
                name = pName,
                role = pObj.str("Role").orEmpty(),
                type = pObj.str("Type") ?: "Actor",
                imageUrl = if (avatarTag != null && pId.isNotBlank()) imageUrl(config, pId, "Primary", 260, tag = avatarTag) else null
            )
        } ?: emptyList()

        val chapters = obj.arr("Chapters")?.mapNotNull { cEl ->
            val cObj = cEl.asObj() ?: return@mapNotNull null
            val startTicks = cObj.long("StartPositionTicks") ?: return@mapNotNull null
            ChapterMarker(
                name = cObj.str("Name") ?: "章节",
                startPositionMs = startTicks / 10_000L,
                markerType = cObj.str("MarkerType") ?: "Chapter"
            )
        } ?: emptyList()

        return MediaItemModel(
            id = id,
            serverId = config.id,
            serverName = config.name,
            serverType = config.type,
            title = name,
            originalTitle = obj.str("OriginalTitle").orEmpty(),
            type = itemType,
            overview = obj.str("Overview").orEmpty(),
            tagline = taglines.firstOrNull().orEmpty(),
            productionYear = obj.int("ProductionYear"),
            communityRating = obj.float("CommunityRating"),
            officialRating = obj.str("OfficialRating"),
            genres = genres,
            posterUrl = posterUrl,
            backdropUrl = backdropUrl,
            logoUrl = logoUrl,
            thumbUrl = thumbUrl,
            runtimeTicks = obj.long("RunTimeTicks") ?: 0L,
            playbackPositionTicks = posTicks,
            playedPercentage = playedPct,
            lastPlayedEpochMs = lastPlayedMs,
            isPlayed = isPlayed,
            isFavorite = isFav,
            seriesId = obj.str("SeriesId"),
            seriesName = obj.str("SeriesName"),
            seasonId = obj.str("SeasonId"),
            seasonName = obj.str("SeasonName"),
            parentIndexNumber = obj.int("ParentIndexNumber"),
            indexNumber = obj.int("IndexNumber"),
            videoSpec = fallbackVideoSpec,
            primaryAudioSpec = fallbackAudioSpec,
            mediaSources = mediaSources,
            people = people,
            chapters = chapters
        )
    }

    private fun parseMediaSources(
        config: MediaServerConfig,
        itemId: String,
        arr: JsonArray?
    ): List<MediaSourceVersion> {
        if (arr == null) return emptyList()
        val authHeaders = mapOf(
            "X-Emby-Token" to config.accessToken,
            "X-Emby-Authorization" to buildAuthHeader(config.deviceId, config.accessToken)
        )

        return arr.mapNotNull { sEl ->
            val sObj = sEl.asObj() ?: return@mapNotNull null
            val sourceId = sObj.str("Id") ?: itemId
            val container = sObj.str("Container")?.substringBefore(',') ?: "mkv"
            val name = sObj.str("Name") ?: container.uppercase()
            val directStreamUrl = sObj.str("DirectStreamUrl")?.let { rel ->
                if (rel.startsWith("http")) rel else "${config.baseUrl}${if (rel.startsWith("/")) "" else "/"}$rel"
            } ?: "${config.baseUrl}/Videos/$itemId/stream.$container?Static=true&mediaSourceId=$sourceId&api_key=${config.accessToken}"

            val (vSpec, aList, subList) = parseStreamsTriple(
                config = config,
                itemId = itemId,
                sourceId = sourceId,
                streams = sObj.arr("MediaStreams"),
                container = container
            )

            val scopedHeaders = if (NetworkSecurityUtils.sameOrigin(directStreamUrl, config.baseUrl)) {
                authHeaders
            } else {
                emptyMap()
            }

            MediaSourceVersion(
                id = sourceId,
                name = name,
                path = sObj.str("Path").orEmpty(),
                streamUrl = directStreamUrl,
                container = container,
                sizeBytes = sObj.long("Size") ?: 0L,
                bitrateBps = sObj.long("Bitrate") ?: vSpec.bitrateBps,
                httpHeaders = scopedHeaders,
                videoSpec = vSpec,
                audioStreams = aList,
                subtitleStreams = subList
            )
        }
    }

    private fun parseStreamsPair(
        config: MediaServerConfig,
        itemId: String,
        sourceId: String,
        streams: JsonArray?
    ): Pair<VideoStreamSpec, List<AudioStreamSpec>> {
        val (v, a, _) = parseStreamsTriple(config, itemId, sourceId, streams, "mkv")
        return v to a
    }

    private fun parseStreamsTriple(
        config: MediaServerConfig,
        itemId: String,
        sourceId: String,
        streams: JsonArray?,
        container: String
    ): Triple<VideoStreamSpec, List<AudioStreamSpec>, List<ExternalSubtitleStream>> {
        if (streams == null) return Triple(VideoStreamSpec(container = container), emptyList(), emptyList())

        var videoSpec = VideoStreamSpec(container = container)
        var hasPrimaryVideo = false
        val audioList = mutableListOf<AudioStreamSpec>()
        val externalSubs = mutableListOf<ExternalSubtitleStream>()

        for (el in streams) {
            val st = el.asObj() ?: continue
            when (st.str("Type")) {
                "Video" -> {
                    val codec = st.str("Codec").orEmpty()
                    val codecLower = codec.lowercase()
                    // Ignore attached cover-art picture streams (mjpeg/png/webp) and secondary video tracks
                    if (hasPrimaryVideo || codecLower in COVER_ART_CODECS) continue
                    hasPrimaryVideo = true
                    val codecTag = st.str("CodecTag").orEmpty()
                    val videoRange = st.str("VideoRange").orEmpty()
                    val videoRangeType = st.str("VideoRangeType").orEmpty()
                    val doviTitle = st.str("DOVITitle").orEmpty()
                    val displayTitle = st.str("DisplayTitle").orEmpty()
                    val dvCompat = st.int("DvBlSignalCompatibilityId")
                    val dvProfile = st.int("DvProfile")
                        ?: extractProfileNumber(doviTitle, displayTitle, codecTag)
                        ?: inferDvProfileFromRangeType(videoRangeType, dvCompat)
                    val dvLevel = st.int("DvLevel")
                    val colorTransfer = st.str("ColorTransfer").orEmpty()
                    val colorSpace = st.str("ColorSpace").orEmpty()
                    val colorPrimaries = st.str("ColorPrimaries").orEmpty()

                    val combinedRangeHint = "$videoRange $videoRangeType $doviTitle $displayTitle".uppercase()
                    val dynRange = when {
                        "DOVI" in combinedRangeHint || "DOLBY VISION" in combinedRangeHint || dvProfile != null -> {
                            when (dvProfile) {
                                5 -> DynamicRangeType.DOLBY_VISION_P5
                                7 -> DynamicRangeType.DOLBY_VISION_P7
                                8 -> DynamicRangeType.DOLBY_VISION_P8
                                else -> DynamicRangeType.DOLBY_VISION
                            }
                        }
                        "HDR10+" in combinedRangeHint || "HDR10PLUS" in combinedRangeHint ->
                            DynamicRangeType.HDR10_PLUS
                        "HLG" in combinedRangeHint || colorTransfer.contains("arib-std-b67", true) ->
                            DynamicRangeType.HLG
                        "HDR" in combinedRangeHint || colorTransfer.contains("smpte2084", true) ->
                            DynamicRangeType.HDR10
                        else -> DynamicRangeType.SDR
                    }

                    videoSpec = VideoStreamSpec(
                        width = st.int("Width") ?: 0,
                        height = st.int("Height") ?: 0,
                        codec = codec,
                        profile = st.str("Profile").orEmpty(),
                        dynamicRange = dynRange,
                        dvProfile = dvProfile,
                        dvLevel = dvLevel,
                        dvBlCompatId = dvCompat,
                        bitDepth = st.int("BitDepth") ?: if (dynRange != DynamicRangeType.SDR) 10 else 8,
                        bitrateBps = st.long("BitRate") ?: 0L,
                        frameRate = st.float("RealFrameRate") ?: st.float("AverageFrameRate") ?: 0f,
                        container = container,
                        colorSpace = colorSpace,
                        colorTransfer = colorTransfer,
                        colorPrimaries = colorPrimaries
                    )
                }

                "Audio" -> {
                    audioList += AudioStreamSpec(
                        index = st.int("Index") ?: audioList.size,
                        title = st.str("DisplayTitle") ?: st.str("Title").orEmpty(),
                        language = st.str("Language").orEmpty(),
                        codec = st.str("Codec").orEmpty(),
                        profile = st.str("Profile").orEmpty(),
                        channels = st.int("Channels") ?: 2,
                        channelLayout = st.str("ChannelLayout").orEmpty(),
                        sampleRate = st.int("SampleRate") ?: 48000,
                        bitrateBps = st.long("BitRate") ?: 0L,
                        isDefault = st.bool("IsDefault") ?: false
                    )
                }

                "Subtitle" -> {
                    val isExternal = st.bool("IsExternal") ?: false
                    if (isExternal) {
                        val subIdx = st.int("Index") ?: 0
                        val subCodec = (st.str("Codec") ?: "srt").lowercase()
                        val rawDeliveryUrl = st.str("DeliveryUrl")?.let { rel ->
                            if (rel.startsWith("http", ignoreCase = true)) rel
                            else "${config.baseUrl}${if (rel.startsWith("/")) "" else "/"}$rel"
                        } ?: "${config.baseUrl}/Videos/$itemId/$sourceId/Subtitles/$subIdx/0/Stream.$subCodec?api_key=${config.accessToken}"
                        // Attach api_key to same-origin DeliveryUrl when omitted so cross-origin 302 video streams never 401 subtitles
                        val deliveryUrl = if (config.accessToken.isNotBlank() &&
                            !rawDeliveryUrl.contains("api_key=", ignoreCase = true) &&
                            NetworkSecurityUtils.sameOrigin(rawDeliveryUrl, config.baseUrl)
                        ) {
                            val sep = if (rawDeliveryUrl.contains('?')) '&' else '?'
                            "${rawDeliveryUrl}${sep}api_key=${config.accessToken}"
                        } else {
                            rawDeliveryUrl
                        }

                        externalSubs += ExternalSubtitleStream(
                            index = subIdx,
                            title = st.str("DisplayTitle") ?: st.str("Language") ?: "外挂字幕",
                            language = st.str("Language") ?: "zh",
                            codec = subCodec,
                            url = deliveryUrl,
                            isExternal = true,
                            isForced = st.bool("IsForced") ?: false
                        )
                    }
                }
            }
        }

        return Triple(videoSpec, audioList, externalSubs)
    }

    private fun extractProfileNumber(vararg texts: String): Int? {
        for (t in texts) {
            if (t.isBlank()) continue
            PROFILE_REGEX.find(t)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }
            DV_TAG_REGEX.find(t)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }
        }
        return null
    }

    companion object {
        private val PROFILE_REGEX = Regex("""Profile\s*(\d+)""", RegexOption.IGNORE_CASE)
        private val DV_TAG_REGEX = Regex("""(?:dvhe|dvh1|dvav|dva1)\.0?(\d{1,2})""", RegexOption.IGNORE_CASE)
        private val COVER_ART_CODECS = setOf("mjpeg", "png", "bmp", "gif", "webp", "jpeg")
    }

    private fun inferDvProfileFromRangeType(videoRangeType: String, dvCompatId: Int?): Int? {
        val upper = videoRangeType.uppercase()
        if ("DOVI" !in upper) return null
        return when {
            "EL" in upper -> 7
            "HDR10" in upper || "HLG" in upper || "SDR" in upper -> 8
            dvCompatId == 6 -> 7
            dvCompatId == 1 || dvCompatId == 2 || dvCompatId == 4 -> 8
            dvCompatId == 0 -> 5
            upper == "DOVI" -> 5
            else -> null
        }
    }

    private fun imageUrl(
        config: MediaServerConfig,
        itemId: String,
        imageType: String,
        maxWidth: Int,
        tag: String? = null
    ): String {
        val tagParam = if (!tag.isNullOrBlank()) "&tag=${URLEncoder.encode(tag, "UTF-8")}" else ""
        return "${config.baseUrl}/Items/$itemId/Images/$imageType?maxWidth=$maxWidth&quality=90$tagParam&api_key=${config.accessToken}"
    }

    private suspend fun getJson(config: MediaServerConfig, relativePath: String): JsonElement? {
        val fullUrl = "${config.baseUrl}$relativePath"
        val req = Request.Builder()
            .url(fullUrl)
            .header("X-Emby-Token", config.accessToken)
            .header("X-Emby-Authorization", buildAuthHeader(config.deviceId, config.accessToken))
            .header("Accept", "application/json")
            .get()
            .build()
        return httpClient.executeCancellable(req).use { resp ->
            if (!resp.isSuccessful) return null
            val body = resp.body?.string().orEmpty()
            if (body.isBlank()) null else json.parseToJsonElement(body)
        }
    }

    private suspend fun postJson(config: MediaServerConfig, relativePath: String, payload: String): Boolean {
        val req = Request.Builder()
            .url("${config.baseUrl}$relativePath")
            .header("X-Emby-Token", config.accessToken)
            .header("X-Emby-Authorization", buildAuthHeader(config.deviceId, config.accessToken))
            .post(payload.toRequestBody(jsonMediaType))
            .build()
        return httpClient.executeCancellable(req).use { it.isSuccessful }
    }

    private suspend fun sendEmptyMethod(config: MediaServerConfig, path: String, method: String): Boolean {
        val builder = Request.Builder()
            .url("${config.baseUrl}$path")
            .header("X-Emby-Token", config.accessToken)
            .header("X-Emby-Authorization", buildAuthHeader(config.deviceId, config.accessToken))
        if (method == "POST") {
            builder.post("".toRequestBody(null))
        } else {
            builder.delete()
        }
        return try {
            httpClient.executeCancellable(builder.build()).use { it.isSuccessful }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            false
        }
    }

    private fun normalizeUrl(raw: String): String {
        val trimmed = raw.trim().trimEnd('/')
        return if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            trimmed
        } else {
            "http://$trimmed"
        }
    }

    private fun JsonElement?.asObj(): JsonObject? = this as? JsonObject

    private fun JsonElement?.asArr(): JsonArray? = this as? JsonArray

    private fun JsonElement?.asStr(): String? =
        (this as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject

    private fun JsonObject.arr(key: String): JsonArray? = this[key] as? JsonArray

    private fun JsonObject.firstStrInArray(key: String): String? =
        arr(key)?.firstNotNullOfOrNull { it.asStr()?.takeIf { s -> s.isNotBlank() } }

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun JsonObject.int(key: String): Int? =
        (this[key] as? JsonPrimitive)?.intOrNull

    private fun JsonObject.long(key: String): Long? =
        (this[key] as? JsonPrimitive)?.longOrNull

    private fun JsonObject.float(key: String): Float? =
        (this[key] as? JsonPrimitive)?.let { it.floatOrNull ?: it.doubleOrNull?.toFloat() }

    private fun JsonObject.bool(key: String): Boolean? =
        (this[key] as? JsonPrimitive)?.booleanOrNull
}
