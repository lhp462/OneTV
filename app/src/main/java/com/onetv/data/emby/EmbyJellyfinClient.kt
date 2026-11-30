package com.onetv.data.emby

import com.onetv.OneTvApp
import com.onetv.BuildConfig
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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
    @SerialName("CommunityRating") val communityRating: Float? = null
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
        val serverName: String
    )

    private fun buildAuthHeader(deviceId: String, token: String = ""): String {
        val base = """MediaBrowser Client="OneTV", Device="AndroidTV", DeviceId="$deviceId", Version="${BuildConfig.VERSION_NAME}""""
        return if (token.isNotBlank()) """$base, Token="$token"""" else base
    }

    suspend fun pingLatencyMs(config: MediaServerConfig): Long? = withContext(Dispatchers.IO) {
        runCatching {
            val t0 = System.nanoTime()
            val req = Request.Builder()
                .url("${config.baseUrl}/System/Info/Public")
                .header("X-Emby-Token", config.accessToken)
                .get()
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful && resp.code != 401) return@runCatching null
                ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
            }
        }.getOrNull()
    }

    suspend fun authenticate(
        rawUrl: String,
        username: String,
        password: String,
        serverType: ServerType
    ): Result<AuthResult> = withContext(Dispatchers.IO) {
        runCatching {
            val cleaned = normalizeUrl(rawUrl)
            val deviceId = "onetv-${UUID.nameUUIDFromBytes(cleaned.toByteArray())}"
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

                val resp = runCatching { httpClient.newCall(req).execute() }.getOrNull() ?: continue
                resp.use { r ->
                    if (r.isSuccessful) {
                        val root = json.parseToJsonElement(r.body?.string().orEmpty()).jsonObject
                        val token = root["AccessToken"]?.jsonPrimitive?.content.orEmpty()
                        val userObj = root["User"]?.jsonObject
                        val uid = userObj?.get("Id")?.jsonPrimitive?.content.orEmpty()
                        val srvName = getPublicServerName(prefix, token)
                            ?: userObj?.get("ServerName")?.jsonPrimitive?.content
                            ?: if (serverType == ServerType.EMBY) "Emby" else "Jellyfin"
                        if (token.isNotBlank() && uid.isNotBlank()) {
                            return@runCatching AuthResult(
                                resolvedBaseUrl = prefix,
                                userId = uid,
                                accessToken = token,
                                serverName = srvName
                            )
                        }
                    } else {
                        lastError = "验证未通过 (HTTP ${r.code})：请确认账号密码"
                    }
                }
            }
            throw IllegalStateException(lastError)
        }
    }

    private fun getPublicServerName(baseUrl: String, token: String): String? = runCatching {
        val req = Request.Builder()
            .url("$baseUrl/System/Info/Public")
            .header("X-Emby-Token", token)
            .get()
            .build()
        httpClient.newCall(req).execute().use { r ->
            if (!r.isSuccessful) return null
            val obj = json.parseToJsonElement(r.body?.string().orEmpty()).jsonObject
            obj.str("ServerName")?.takeIf { it.isNotBlank() }
        }
    }.getOrNull()

    suspend fun getLibraries(config: MediaServerConfig): List<MediaLibraryView> = withContext(Dispatchers.IO) {
        runCatching {
            val root = getJson(config, "/Users/${config.userId}/Views")?.jsonObject ?: return@withContext emptyList()
            val items = root["Items"]?.jsonArray ?: return@withContext emptyList()
            items.mapNotNull { el ->
                val obj = el.jsonObject
                val id = obj.str("Id") ?: return@mapNotNull null
                if (id in config.hiddenLibraryIds) return@mapNotNull null
                val colType = obj.str("CollectionType") ?: "mixed"
                if (colType.equals("playlists", true) || colType.equals("livetv", true)) return@mapNotNull null
                val name = obj.str("Name") ?: "媒体库"
                val imageTags = obj["ImageTags"]?.jsonObject
                val hasPrimary = imageTags?.containsKey("Primary") == true
                val hasThumb = imageTags?.containsKey("Thumb") == true
                val coverUrl = when {
                    hasPrimary -> imageUrl(config, id, "Primary", maxWidth = 720)
                    hasThumb -> imageUrl(config, id, "Thumb", maxWidth = 720)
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
                    backdropUrl = imageUrl(config, id, "Backdrop", maxWidth = 1280),
                    itemCount = obj.int("ChildCount") ?: 0
                )
            }
        }.getOrDefault(emptyList())
    }

    suspend fun getHeroFeaturedItems(config: MediaServerConfig, limit: Int = 6): List<MediaItemModel> =
        withContext(Dispatchers.IO) {
            val fields = "OriginalTitle,Overview,Taglines,Genres,CommunityRating,OfficialRating,MediaSources,MediaStreams,BackdropImageTags"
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
        val fields = "OriginalTitle,Overview,Genres,CommunityRating,MediaSources,MediaStreams"
        val path = "/Users/${config.userId}/Items?Recursive=true$parentQuery" +
            "&IncludeItemTypes=Movie,Episode&Filters=IsPlayed&SortBy=DatePlayed&SortOrder=Descending" +
            "&Limit=$limit&Fields=$fields"
        fetchItemsList(config, path)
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
        runCatching {
            val fields = "Overview,Genres,CommunityRating,OfficialRating,MediaSources,MediaStreams"
            val path = "/Users/${config.userId}/Items/Latest?ParentId=$libraryId&Limit=$limit&Fields=$fields"
            val el = getJson(config, path) ?: return@withContext emptyList()
            val arr = el as? JsonArray ?: el.jsonObject["Items"]?.jsonArray ?: return@withContext emptyList()
            arr.mapNotNull { parseMediaItem(config, it.jsonObject) }
        }.getOrDefault(emptyList())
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
    ): Pair<List<MediaItemModel>, Int> = withContext(Dispatchers.IO) {
        runCatching {
            val fields = "Overview,Genres,CommunityRating,OfficialRating,MediaStreams"
            val filterParam = if (extraFilters.isNotBlank()) "&Filters=$extraFilters" else ""
            val fourKParam = if (is4kOnly) "&Is4K=true" else ""
            val path = "/Users/${config.userId}/Items?ParentId=$libraryId&Recursive=true" +
                "&IncludeItemTypes=Movie,Series,BoxSet,Video$filterParam$fourKParam" +
                "&SortBy=$sortBy&SortOrder=$sortOrder&StartIndex=$startIndex&Limit=$limit&Fields=$fields"
            val root = getJson(config, path)?.jsonObject ?: return@withContext (emptyList<MediaItemModel>() to 0)
            val total = root.int("TotalRecordCount") ?: 0
            val arr = root["Items"]?.jsonArray ?: return@withContext (emptyList<MediaItemModel>() to total)
            arr.mapNotNull { parseMediaItem(config, it.jsonObject) } to total
        }.getOrDefault(emptyList<MediaItemModel>() to 0)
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
                val obj = getJson(config, "/Users/${config.userId}/Items/$itemId")?.jsonObject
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
    ): Pair<List<MediaItemModel>, Int> = withContext(Dispatchers.IO) {
        runCatching {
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
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext (emptyList<MediaItemModel>() to 0)
                val stream = resp.body?.byteStream() ?: return@withContext (emptyList<MediaItemModel>() to 0)
                // Streaming DTO decode avoids materializing giant Strings or JsonObject DOM trees!
                val pageDto = json.decodeFromStream<EmbyCatalogPageDto>(stream)
                val items = pageDto.items.mapNotNull { dto ->
                    if (dto.id.isBlank() || dto.name.isBlank()) return@mapNotNull null
                    val itemType = when (dto.type) {
                        "Series" -> MediaItemType.SERIES
                        "Movie" -> MediaItemType.MOVIE
                        else -> MediaItemType.MOVIE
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
                        posterUrl = imageUrl(config, dto.id, "Primary", maxWidth = 500)
                    )
                }
                items to pageDto.totalRecordCount
            }
        }.getOrDefault(emptyList<MediaItemModel>() to 0)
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

    private fun fetchItemsList(config: MediaServerConfig, path: String): List<MediaItemModel> {
        return runCatching {
            val root = getJson(config, path)?.jsonObject ?: return emptyList()
            val arr = root["Items"]?.jsonArray ?: return emptyList()
            arr.mapNotNull { parseMediaItem(config, it.jsonObject) }
        }.getOrDefault(emptyList())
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

        val userData = obj["UserData"]?.jsonObject
        val posTicks = userData?.long("PlaybackPositionTicks") ?: 0L
        val playedPct = userData?.float("PlayedPercentage") ?: 0f
        val isPlayed = userData?.bool("Played") ?: false
        val isFav = userData?.bool("IsFavorite") ?: false
        val lastPlayedMs = parseIsoToEpochMs(userData?.str("LastPlayedDate"))

        val imageTags = obj["ImageTags"]?.jsonObject
        val hasPrimary = imageTags?.containsKey("Primary") == true
        val hasLogo = imageTags?.containsKey("Logo") == true
        val hasThumb = imageTags?.containsKey("Thumb") == true
        val backdropTags = obj["BackdropImageTags"]?.jsonArray
        val parentBackdropTags = obj["ParentBackdropImageTags"]?.jsonArray
        val parentBackdropItemId = obj.str("ParentBackdropItemId") ?: obj.str("SeriesId")

        val posterId = if (!hasPrimary && itemType == MediaItemType.EPISODE) {
            obj.str("SeriesId") ?: id
        } else id

        val posterUrl = imageUrl(config, posterId, "Primary", maxWidth = 500)
        val backdropUrl = when {
            backdropTags != null && backdropTags.isNotEmpty() ->
                imageUrl(config, id, "Backdrop", maxWidth = 1920)
            parentBackdropTags != null && parentBackdropTags.isNotEmpty() && parentBackdropItemId != null ->
                imageUrl(config, parentBackdropItemId, "Backdrop", maxWidth = 1920)
            else -> imageUrl(config, id, "Backdrop", maxWidth = 1920)
        }
        val logoUrl = when {
            hasLogo -> imageUrl(config, id, "Logo", maxWidth = 600)
            obj.str("ParentLogoItemId") != null ->
                imageUrl(config, obj.str("ParentLogoItemId")!!, "Logo", maxWidth = 600)
            else -> null
        }
        val thumbUrl = when {
            itemType == MediaItemType.EPISODE && hasPrimary -> imageUrl(config, id, "Primary", maxWidth = 640)
            hasThumb -> imageUrl(config, id, "Thumb", maxWidth = 640)
            obj.str("ParentThumbItemId") != null ->
                imageUrl(config, obj.str("ParentThumbItemId")!!, "Thumb", maxWidth = 640)
            else -> backdropUrl
        }

        val mediaSources = parseMediaSources(config, id, obj["MediaSources"]?.jsonArray)
        val primarySource = mediaSources.firstOrNull()

        val fallbackStreamsPair = if (primarySource == null) {
            parseStreamsPair(config, id, id, obj["MediaStreams"]?.jsonArray)
        } else null
        val fallbackVideoSpec = primarySource?.videoSpec ?: fallbackStreamsPair?.first ?: VideoStreamSpec()
        val fallbackAudioSpec = primarySource?.audioStreams?.firstOrNull() ?: fallbackStreamsPair?.second?.firstOrNull()

        val genres = obj["Genres"]?.jsonArray
            ?.mapNotNull { it.jsonPrimitive.content }
            ?: emptyList()

        val taglines = obj["Taglines"]?.jsonArray
            ?.mapNotNull { it.jsonPrimitive.content }
            .orEmpty()

        val people = obj["People"]?.jsonArray?.take(18)?.mapNotNull { pEl ->
            val pObj = pEl.jsonObject
            val pId = pObj.str("Id").orEmpty()
            val pName = pObj.str("Name") ?: return@mapNotNull null
            val hasAvatar = pObj.str("PrimaryImageTag") != null
            CastMemberModel(
                id = pId,
                name = pName,
                role = pObj.str("Role").orEmpty(),
                type = pObj.str("Type") ?: "Actor",
                imageUrl = if (hasAvatar && pId.isNotBlank()) imageUrl(config, pId, "Primary", 260) else null
            )
        } ?: emptyList()

        val chapters = obj["Chapters"]?.jsonArray?.mapNotNull { cEl ->
            val cObj = cEl.jsonObject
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
            val sObj = sEl.jsonObject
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
                streams = sObj["MediaStreams"]?.jsonArray,
                container = container
            )

            MediaSourceVersion(
                id = sourceId,
                name = name,
                path = sObj.str("Path").orEmpty(),
                streamUrl = directStreamUrl,
                container = container,
                sizeBytes = sObj.long("Size") ?: 0L,
                bitrateBps = sObj.long("Bitrate") ?: vSpec.bitrateBps,
                httpHeaders = authHeaders,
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
        val audioList = mutableListOf<AudioStreamSpec>()
        val externalSubs = mutableListOf<ExternalSubtitleStream>()

        for (el in streams) {
            val st = el.jsonObject
            when (st.str("Type")) {
                "Video" -> {
                    val codec = st.str("Codec").orEmpty()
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
                        val deliveryUrl = st.str("DeliveryUrl")?.let { rel ->
                            if (rel.startsWith("http")) rel
                            else "${config.baseUrl}${if (rel.startsWith("/")) "" else "/"}$rel"
                        } ?: "${config.baseUrl}/Videos/$itemId/$sourceId/Subtitles/$subIdx/0/Stream.$subCodec?api_key=${config.accessToken}"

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
    }

    private fun inferDvProfileFromRangeType(videoRangeType: String, dvCompatId: Int?): Int? {
        val upper = videoRangeType.uppercase()
        if ("DOVI" !in upper) return null
        return when {
            "EL" in upper -> 7
            "HDR10" in upper || "HLG" in upper || "SDR" in upper -> 8
            dvCompatId == 6 -> 7
            dvCompatId in listOf(1, 2, 4) -> 8
            dvCompatId == 0 -> 5
            upper == "DOVI" -> 5
            else -> null
        }
    }

    private fun imageUrl(
        config: MediaServerConfig,
        itemId: String,
        imageType: String,
        maxWidth: Int
    ): String {
        return "${config.baseUrl}/Items/$itemId/Images/$imageType?maxWidth=$maxWidth&quality=90&api_key=${config.accessToken}"
    }

    private fun getJson(config: MediaServerConfig, relativePath: String): JsonElement? {
        val fullUrl = "${config.baseUrl}$relativePath"
        val req = Request.Builder()
            .url(fullUrl)
            .header("X-Emby-Token", config.accessToken)
            .header("X-Emby-Authorization", buildAuthHeader(config.deviceId, config.accessToken))
            .header("Accept", "application/json")
            .get()
            .build()
        return httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return null
            val body = resp.body?.string().orEmpty()
            if (body.isBlank()) null else json.parseToJsonElement(body)
        }
    }

    private fun postJson(config: MediaServerConfig, relativePath: String, payload: String): Boolean {
        val req = Request.Builder()
            .url("${config.baseUrl}$relativePath")
            .header("X-Emby-Token", config.accessToken)
            .header("X-Emby-Authorization", buildAuthHeader(config.deviceId, config.accessToken))
            .post(payload.toRequestBody(jsonMediaType))
            .build()
        return httpClient.newCall(req).execute().use { it.isSuccessful }
    }

    private fun sendEmptyMethod(config: MediaServerConfig, path: String, method: String): Boolean {
        val builder = Request.Builder()
            .url("${config.baseUrl}$path")
            .header("X-Emby-Token", config.accessToken)
            .header("X-Emby-Authorization", buildAuthHeader(config.deviceId, config.accessToken))
        if (method == "POST") {
            builder.post("".toRequestBody(null))
        } else {
            builder.delete()
        }
        return runCatching {
            httpClient.newCall(builder.build()).execute().use { it.isSuccessful }
        }.getOrDefault(false)
    }

    private fun normalizeUrl(raw: String): String {
        val trimmed = raw.trim().trimEnd('/')
        return if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            trimmed
        } else {
            "http://$trimmed"
        }
    }

    private fun JsonObject.str(key: String): String? =
        this[key]?.jsonPrimitive?.takeIf { it.isString }?.content

    private fun JsonObject.int(key: String): Int? =
        this[key]?.jsonPrimitive?.intOrNull

    private fun JsonObject.long(key: String): Long? =
        this[key]?.jsonPrimitive?.longOrNull

    private fun JsonObject.float(key: String): Float? =
        this[key]?.jsonPrimitive?.floatOrNull ?: this[key]?.jsonPrimitive?.doubleOrNull?.toFloat()

    private fun JsonObject.bool(key: String): Boolean? =
        this[key]?.jsonPrimitive?.booleanOrNull
}
