package com.onetv.core.search

import android.os.Build
import com.onetv.core.network.NetworkSecurityUtils
import com.onetv.core.player.dv.NativeDoviBridge
import com.onetv.model.MediaItemModel
import com.onetv.model.MediaItemType
import com.onetv.model.ServerType
import java.io.File
import java.nio.charset.Charset
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReferenceArray

/**
 * High-speed Chinese Pinyin Initials + Full Pinyin + English Word Acronym matcher & indexer.
 *
 * Supports:
 * - Chinese Pinyin Initials: "wbsys" -> "我不是药神", "cqsl" -> "重庆森林", "zhz" -> "甄嬛传"
 * - Full Pinyin prefix/substring: "wobushi" -> "我不是药神"
 * - English Word Initials: "dh" -> "Desperate Housewives", "lotr" / "tlotr" -> "The Lord of the Rings"
 * - Mixed Chinese/English/Sequel titles: "aqzz" -> "阿Q正传", "lldq2" -> "流浪地球2", "twzd" -> "头文字D"
 */
object SmartPinyinMatcher {

    private val gbkCharset: Charset? = runCatching { Charset.forName("GBK") }.getOrNull()

    // Thread-safe cached single-CJK-character ASCII pinyin syllable for U+4E00..U+9FFF (20,992 chars)
    private const val CJK_START = 0x4E00
    private const val CJK_END = 0x9FFF
    private val cjkSyllableCache = AtomicReferenceArray<String>(CJK_END - CJK_START + 1)

    // Per-thread ICU Transliterator on Android 10+ (API 29+); android.icu.text.Transliterator is NOT thread-safe
    private val icuTransliteratorLocal: ThreadLocal<Any?> = ThreadLocal.withInitial {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                android.icu.text.Transliterator.getInstance("Han-Latin; Latin-ASCII")
            }.getOrNull()
        } else {
            null
        }
    }

    private val HYPHEN_SPLIT_REGEX = Regex("[^A-Za-z0-9]+")

    // GB 2312-80 Level-1 QuWei (1601..5589) boundary table for API 26-28 & JVM unit tests
    private val GB2312_BOUNDS = intArrayOf(
        1601, 1637, 1833, 2078, 2274, 2302, 2433, 2594,
        2787, 3106, 3212, 3472, 3635, 3722, 3730, 3858,
        4027, 4086, 4390, 4558, 4684, 4925, 5249, 5590
    )
    private val GB2312_INITIALS = charArrayOf(
        'a', 'b', 'c', 'd', 'e', 'f', 'g', 'h',
        'j', 'k', 'l', 'm', 'n', 'o', 'p', 'q',
        'r', 's', 't', 'w', 'x', 'y', 'z'
    )

    // High-frequency polyphones & Level-2/Traditional movie title Hanzi overrides
    private val POLYPHONE_AND_RARE_INITIALS: Map<Char, CharArray> = mapOf(
        '重' to charArrayOf('c', 'z'),
        '长' to charArrayOf('c', 'z'),
        '長' to charArrayOf('c', 'z'),
        '行' to charArrayOf('x', 'h'),
        '传' to charArrayOf('z', 'c'),
        '傳' to charArrayOf('z', 'c'),
        '调' to charArrayOf('t', 'd'),
        '調' to charArrayOf('t', 'd'),
        '乐' to charArrayOf('l', 'y'),
        '樂' to charArrayOf('l', 'y'),
        '朝' to charArrayOf('z', 'c'),
        '奇' to charArrayOf('q', 'j'),
        '藏' to charArrayOf('c', 'z'),
        '觉' to charArrayOf('j', 'x'),
        '覺' to charArrayOf('j', 'x'),
        '厦' to charArrayOf('x', 's'),
        '秘' to charArrayOf('m', 'b'),
        '宿' to charArrayOf('s', 'x'),
        '弹' to charArrayOf('d', 't'),
        '彈' to charArrayOf('d', 't'),
        '系' to charArrayOf('x', 'j'),
        '壳' to charArrayOf('k', 'q'),
        '血' to charArrayOf('x'),
        '嬛' to charArrayOf('h', 'x'),
        '琊' to charArrayOf('y'),
        '吒' to charArrayOf('z'),
        '哪' to charArrayOf('n'),
        '囧' to charArrayOf('j'),
        '芈' to charArrayOf('m'),
        '嬴' to charArrayOf('y'),
        '饕' to charArrayOf('t'),
        '餮' to charArrayOf('t'),
        '赘' to charArrayOf('z'),
        '婿' to charArrayOf('x'),
        '飙' to charArrayOf('b'),
        '飆' to charArrayOf('b'),
        '繁' to charArrayOf('f'),
        '慶' to charArrayOf('q'),
        '藥' to charArrayOf('y'),
        '俠' to charArrayOf('x'),
        '侶' to charArrayOf('l'),
        '劍' to charArrayOf('j'),
        '盜' to charArrayOf('d'),
        '記' to charArrayOf('j'),
        '愛' to charArrayOf('a'),
        '國' to charArrayOf('g'),
        '戰' to charArrayOf('z'),
        '龍' to charArrayOf('l'),
        '館' to charArrayOf('g'),
        '歡' to charArrayOf('h'),
        '迎' to charArrayOf('y'),
        '來' to charArrayOf('l')
    )

    private val ENGLISH_ARTICLES = setOf("the", "a", "an")

    data class TitleSearchKeys(
        val lowerTitle: String,
        val lowerOriginal: String,
        val compactFullPinyin: String,
        val initialVariants: List<String>
    )

    fun buildSearchKeys(title: String, originalTitle: String = ""): TitleSearchKeys {
        val cleanTitle = title.trim()
        val cleanOrig = originalTitle.trim()
        val variants = LinkedHashSet<String>(8)
        val fullPinyinBuilder = StringBuilder(cleanTitle.length * 3)

        if (cleanTitle.isNotEmpty()) {
            extractInitialsAndFullPinyin(cleanTitle, variants, fullPinyinBuilder)
        }
        if (cleanOrig.isNotEmpty() && !cleanOrig.equals(cleanTitle, ignoreCase = true)) {
            extractInitialsAndFullPinyin(cleanOrig, variants, null)
        }

        return TitleSearchKeys(
            lowerTitle = cleanTitle.lowercase(),
            lowerOriginal = cleanOrig.lowercase(),
            compactFullPinyin = fullPinyinBuilder.toString(),
            initialVariants = variants.toList()
        )
    }

    /**
     * Scores [keys] against user [rawQuery]. Returns 0 if not matched, or 60..100 by match quality.
     */
    fun scoreMatch(keys: TitleSearchKeys, rawQuery: String): Int {
        val q = rawQuery.trim().lowercase()
        if (q.isEmpty()) return 0
        val qCompact = q.replace(" ", "")

        // 1. Exact full title match
        if (keys.lowerTitle == q || (keys.lowerOriginal.isNotEmpty() && keys.lowerOriginal == q)) {
            return 100
        }

        // 2. Exact Pinyin Initials ("wbsys" == "wbsys") or Exact English Word Acronym ("dh" == "dh")
        for (initStr in keys.initialVariants) {
            if (initStr == qCompact) return 96
        }

        // 3. Title prefix match
        if (keys.lowerTitle.startsWith(q) || (keys.lowerOriginal.isNotEmpty() && keys.lowerOriginal.startsWith(q))) {
            return 92
        }

        // 4. Pinyin Initials or English Word Acronym prefix match ("wbs" -> "wbsys", "lot" -> "lotr")
        for (initStr in keys.initialVariants) {
            if (initStr.startsWith(qCompact)) return 88
        }

        // 5. Full Pinyin prefix match ("wobushi" -> "wobushiyaoshen")
        if (qCompact.length >= 2 && keys.compactFullPinyin.isNotEmpty()) {
            if (keys.compactFullPinyin == qCompact) return 90
            if (keys.compactFullPinyin.startsWith(qCompact)) return 84
        }

        // 6. Direct title / originalTitle substring match
        if (keys.lowerTitle.contains(q) || (keys.lowerOriginal.isNotEmpty() && keys.lowerOriginal.contains(q))) {
            return 80
        }

        // 7. Contiguous initials substring (2+ chars, e.g., "ys" in "wbsys", "lotr" in "tlotr")
        if (qCompact.length >= 2) {
            for (initStr in keys.initialVariants) {
                if (initStr.contains(qCompact)) return 74
            }
            if (keys.compactFullPinyin.length >= 4 && keys.compactFullPinyin.contains(qCompact)) {
                return 68
            }
        }

        return 0
    }

    private fun extractInitialsAndFullPinyin(
        text: String,
        outVariants: MutableSet<String>,
        fullPinyinOut: StringBuilder?
    ) {
        // Tokenize into:
        // - Single CJK character -> 1..2 candidate initial chars
        // - Contiguous ASCII word [A-Za-z]+ -> word's first lowercase char
        // - Contiguous digits [0-9]+ -> digit string
        val tokenOptions = ArrayList<List<String>>(text.length)
        val rawEnglishWords = ArrayList<String>(8)

        var i = 0
        val n = text.length
        while (i < n) {
            val ch = text[i]
            when {
                isCjk(ch) -> {
                    val syllable = getCjkPinyinSyllable(ch)
                    if (fullPinyinOut != null && syllable.isNotEmpty()) {
                        fullPinyinOut.append(syllable)
                    }
                    val poly = POLYPHONE_AND_RARE_INITIALS[ch]
                    val opts = when {
                        poly != null -> {
                            val list = ArrayList<String>(poly.size + 1)
                            for (p in poly) list.add(p.toString())
                            if (syllable.isNotEmpty()) {
                                val icuFirst = syllable[0].toString()
                                if (icuFirst !in list) list.add(icuFirst)
                            }
                            list
                        }
                        syllable.isNotEmpty() -> listOf(syllable[0].toString())
                        else -> emptyList()
                    }
                    if (opts.isNotEmpty()) tokenOptions.add(opts)
                    i++
                }

                ch in 'A'..'Z' || ch in 'a'..'z' -> {
                    val start = i
                    while (i < n && (text[i] in 'A'..'Z' || text[i] in 'a'..'z')) {
                        i++
                    }
                    val word = text.substring(start, i).lowercase()
                    rawEnglishWords.add(word)
                    fullPinyinOut?.append(word)
                    tokenOptions.add(listOf(word[0].toString()))
                }

                ch in '0'..'9' -> {
                    val start = i
                    while (i < n && text[i] in '0'..'9') {
                        i++
                    }
                    val digits = text.substring(start, i)
                    rawEnglishWords.add(digits)
                    fullPinyinOut?.append(digits)
                    tokenOptions.add(listOf(digits))
                }

                else -> {
                    i++
                }
            }
        }

        if (tokenOptions.isNotEmpty()) {
            // Expand up to 8 polyphone combinations cleanly
            var prefixes = listOf("")
            for (opts in tokenOptions) {
                val next = ArrayList<String>((prefixes.size * opts.size).coerceAtMost(8))
                for (pref in prefixes) {
                    for (opt in opts) {
                        if (next.size < 8) {
                            next.add(pref + opt)
                        }
                    }
                }
                prefixes = next
            }
            outVariants.addAll(prefixes)
        }

        // English bonus variants:
        // 1) Strip leading article ("The Shawshank Redemption" -> "sr" in addition to "tsr")
        if (rawEnglishWords.size >= 2 && rawEnglishWords[0] in ENGLISH_ARTICLES) {
            val withoutArticle = buildString {
                for (idx in 1 until rawEnglishWords.size) {
                    val w = rawEnglishWords[idx]
                    if (w[0] in '0'..'9') append(w) else append(w[0])
                }
            }
            if (withoutArticle.isNotEmpty()) outVariants.add(withoutArticle)
        }

        // 2) Hyphen-merged English words ("Spider-Man: No Way Home" -> "snwh" in addition to "smnwh")
        if (text.contains('-')) {
            val hyphenMergedWords = text.replace("-", "")
                .split(HYPHEN_SPLIT_REGEX)
                .filter { it.isNotEmpty() }
            if (hyphenMergedWords.size >= 2) {
                val mergedAcronym = buildString {
                    for (w in hyphenMergedWords) {
                        val lw = w.lowercase()
                        if (lw[0] in '0'..'9') append(lw) else append(lw[0])
                    }
                }
                if (mergedAcronym.isNotEmpty()) outVariants.add(mergedAcronym)
            }
        }
    }

    private fun isCjk(ch: Char): Boolean {
        val code = ch.code
        return code in CJK_START..CJK_END || code in 0x3400..0x4DBF
    }

    private fun getCjkPinyinSyllable(ch: Char): String {
        val code = ch.code
        if (code in CJK_START..CJK_END) {
            val cached = cjkSyllableCache.get(code - CJK_START)
            if (cached != null) return cached
        }

        var resolved = ""

        // 1. Primary on Android 10+ (SDK 29+): ICU Han-Latin; Latin-ASCII (all 20,992 Simplified & Traditional Hanzi)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val tr = icuTransliteratorLocal.get() as? android.icu.text.Transliterator
            if (tr != null) {
                val latin = runCatching { tr.transliterate(ch.toString()) }.getOrDefault("")
                val lettersOnly = buildString {
                    for (c in latin) {
                        val lc = c.lowercaseChar()
                        if (lc in 'a'..'z') append(lc)
                    }
                }
                if (lettersOnly.isNotEmpty()) {
                    resolved = lettersOnly
                }
            }
        }

        // 2. Fallback for Android 8/9 (SDK 26-28) & JVM unit tests: Polyphone/Rare map + GB2312 QuWei table
        if (resolved.isEmpty()) {
            val override = POLYPHONE_AND_RARE_INITIALS[ch]
            if (override != null && override.isNotEmpty()) {
                resolved = override[0].toString()
            } else if (gbkCharset != null) {
                val bytes = ch.toString().toByteArray(gbkCharset)
                if (bytes.size == 2) {
                    val b0 = (bytes[0].toInt() and 0xFF) - 160
                    val b1 = (bytes[1].toInt() and 0xFF) - 160
                    if (b0 in 16..55 && b1 in 1..94) {
                        val quwei = b0 * 100 + b1
                        for (k in GB2312_INITIALS.indices) {
                            if (quwei >= GB2312_BOUNDS[k] && quwei < GB2312_BOUNDS[k + 1]) {
                                resolved = GB2312_INITIALS[k].toString()
                                break
                            }
                        }
                    }
                }
            }
        }

        if (code in CJK_START..CJK_END) {
            cjkSyllableCache.set(code - CJK_START, resolved)
        }
        return resolved
    }
}

/**
 * Per-server lightweight title & acronym search index with compact TSV disk persistence,
 * instant Pinyin/English-acronym search across tens of thousands of Emby/Jellyfin/WebDAV/SMB titles.
 */
class MediaSearchIndexManager(context: android.content.Context) {

    private val indexDir = File(context.filesDir, "onetv_store/search_index").apply { mkdirs() }

    /**
     * Compact 10-field catalog entry (~75% smaller heap footprint than full 35-field MediaItemModel).
     * Materializes MediaItemModel only for the top search hits returned to UI.
     */
    private class CatalogEntry(
        val id: String,
        val serverId: String,
        val serverName: String,
        val serverType: ServerType,
        val title: String,
        val originalTitle: String,
        val type: MediaItemType,
        val productionYear: Int?,
        val communityRating: Float?,
        val posterUrl: String?,
        val fullItem: MediaItemModel? = null
    ) {
        fun toMediaItemModel(): MediaItemModel = fullItem ?: MediaItemModel(
            id = id,
            serverId = serverId,
            serverName = serverName,
            serverType = serverType,
            title = title,
            originalTitle = originalTitle,
            type = type,
            productionYear = productionYear,
            communityRating = communityRating,
            posterUrl = posterUrl
        )
    }

    private class IndexedRecord(
        val entry: CatalogEntry,
        val keys: SmartPinyinMatcher.TitleSearchKeys?
    )

    // serverId -> Map<itemId, IndexedRecord> (when Rust native core is active, `keys` stays null -> 0 JVM key bloat!)
    private val serverMap = ConcurrentHashMap<String, ConcurrentHashMap<String, IndexedRecord>>()
    private val fullyIndexedServers = ConcurrentHashMap.newKeySet<String>()
    private val diskCacheLoadedServers = ConcurrentHashMap.newKeySet<String>()
    private val diskCacheSyncedAtMs = ConcurrentHashMap<String, Long>()

    private val _totalIndexedCount = kotlinx.coroutines.flow.MutableStateFlow(0)
    val totalIndexedCount: kotlinx.coroutines.flow.StateFlow<Int> = _totalIndexedCount

    companion object {
        private const val RUST_INGEST_BATCH_LINES = 2000
        private const val TS_HEADER_PREFIX = "#ts="
    }

    private fun indexFileFor(serverId: String): File =
        File(indexDir, "idx_${NetworkSecurityUtils.sha256Hex(serverId, 16)}.tsv")

    private fun legacyIndexFileFor(serverId: String): File =
        File(indexDir, "idx_${serverId.hashCode()}.tsv")

    private fun sanitizeTsvField(raw: String): String =
        raw.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ')

    private fun updateTotalCount() {
        var total = 0
        for (bucket in serverMap.values) total += bucket.size
        _totalIndexedCount.value = total
    }

    fun isServerIndexed(serverId: String): Boolean = serverId in fullyIndexedServers

    fun isDiskCacheFresh(serverId: String, maxAgeMs: Long = 6L * 3600_000L): Boolean {
        val ts = diskCacheSyncedAtMs[serverId] ?: return false
        return (System.currentTimeMillis() - ts) in 0L..maxAgeMs
    }

    fun getIndexedCount(serverId: String): Int = serverMap[serverId]?.size ?: 0

    private fun flushRustBatch(batch: StringBuilder) {
        if (batch.isNotEmpty()) {
            NativeDoviBridge.nativeSearchIngestBatch(batch.toString().toByteArray(Charsets.UTF_8))
            batch.setLength(0)
        }
    }

    fun ingestItems(items: Collection<MediaItemModel>, markServerCompleteId: String? = null) {
        if (items.isEmpty() && markServerCompleteId == null) return
        val useRust = NativeDoviBridge.isNativeAvailable
        val rustBatch = if (useRust && items.isNotEmpty()) StringBuilder(64 * 1024) else null
        var pendingRustLines = 0

        for (item in items) {
            if (item.id.isBlank() || item.serverId.isBlank() || item.serverId == "direct") continue
            val bucket = serverMap.getOrPut(item.serverId) { ConcurrentHashMap(1024) }
            val existing = bucket[item.id]
            // Preserve non-Emby fullItem (WebDAV/SMB/Local directPath & mediaSources) so playback works directly from search hits
            val keepFullItem = when {
                item.serverType == ServerType.WEBDAV || item.serverType == ServerType.SMB || item.serverType == ServerType.LOCAL ->
                    if (item.mediaSources.isNotEmpty() || !item.directPath.isNullOrBlank()) item else existing?.entry?.fullItem
                else -> null
            }
            val mergedPoster = item.posterUrl ?: existing?.entry?.posterUrl
            val mergedRating = item.communityRating ?: existing?.entry?.communityRating
            val mergedYear = item.productionYear ?: existing?.entry?.productionYear
            val mergedOrig = item.originalTitle.ifBlank { existing?.entry?.originalTitle.orEmpty() }
            val entry = CatalogEntry(
                id = item.id,
                serverId = item.serverId,
                serverName = item.serverName.ifBlank { existing?.entry?.serverName.orEmpty() },
                serverType = item.serverType,
                title = item.title,
                originalTitle = mergedOrig,
                type = item.type,
                productionYear = mergedYear,
                communityRating = mergedRating,
                posterUrl = mergedPoster,
                fullItem = keepFullItem
            )
            val titleChanged = existing == null ||
                existing.entry.title != entry.title ||
                existing.entry.originalTitle != entry.originalTitle

            if (useRust) {
                if (titleChanged && rustBatch != null) {
                    rustBatch.append(sanitizeTsvField(entry.serverId)).append('\t')
                        .append(sanitizeTsvField(entry.id)).append('\t')
                        .append(sanitizeTsvField(entry.title)).append('\t')
                        .append(sanitizeTsvField(entry.originalTitle)).append('\t')
                        .append(entry.communityRating ?: 0f).append('\n')
                    pendingRustLines++
                    if (pendingRustLines >= RUST_INGEST_BATCH_LINES) {
                        flushRustBatch(rustBatch)
                        pendingRustLines = 0
                    }
                }
                bucket[item.id] = IndexedRecord(entry, null)
            } else {
                val keys = if (!titleChanged && existing?.keys != null) {
                    existing.keys
                } else {
                    SmartPinyinMatcher.buildSearchKeys(entry.title, entry.originalTitle)
                }
                bucket[item.id] = IndexedRecord(entry, keys)
            }
        }
        if (rustBatch != null && pendingRustLines > 0) {
            flushRustBatch(rustBatch)
        }
        if (markServerCompleteId != null) {
            fullyIndexedServers.add(markServerCompleteId)
        }
        updateTotalCount()
    }

    private fun stripApiKeyFromUrl(url: String): String =
        NetworkSecurityUtils.stripApiKeyParam(url)

    private fun reattachApiKey(url: String?, accessToken: String): String? {
        if (url.isNullOrBlank()) return null
        if (accessToken.isBlank() || url.contains("api_key=")) return url
        if (!url.contains("/Items/") || !url.contains("/Images/")) return url
        val sep = if (url.contains('?')) '&' else '?'
        return "${url}${sep}api_key=$accessToken"
    }

    fun removeServer(serverId: String) {
        serverMap.remove(serverId)
        fullyIndexedServers.remove(serverId)
        diskCacheLoadedServers.remove(serverId)
        diskCacheSyncedAtMs.remove(serverId)
        runCatching {
            val hashed = indexFileFor(serverId)
            hashed.delete()
            File(hashed.parentFile, "${hashed.name}.tmp").delete()
            val legacy = legacyIndexFileFor(serverId)
            legacy.delete()
            File(legacy.parentFile, "${legacy.name}.tmp").delete()
        }
        if (NativeDoviBridge.isNativeAvailable) {
            runCatching { NativeDoviBridge.nativeSearchRemoveServer(serverId) }
        }
        updateTotalCount()
    }

    fun loadDiskCacheIfPresent(
        serverId: String,
        serverName: String,
        serverType: ServerType,
        accessToken: String = ""
    ): Int {
        if (!diskCacheLoadedServers.add(serverId)) {
            return getIndexedCount(serverId)
        }
        val hashedFile = indexFileFor(serverId)
        val legacyFile = legacyIndexFileFor(serverId)
        val file = when {
            hashedFile.exists() -> hashedFile
            legacyFile.exists() -> legacyFile
            else -> return getIndexedCount(serverId)
        }
        val useRust = NativeDoviBridge.isNativeAvailable
        val rustBatch = if (useRust) StringBuilder(64 * 1024) else null
        var pendingRustLines = 0
        runCatching {
            val bucket = serverMap.getOrPut(serverId) { ConcurrentHashMap(2048) }
            file.bufferedReader(Charsets.UTF_8).useLines { lines ->
                lines.forEach { line ->
                    if (line.startsWith(TS_HEADER_PREFIX)) {
                        line.removePrefix(TS_HEADER_PREFIX).trim().toLongOrNull()?.let {
                            diskCacheSyncedAtMs[serverId] = it
                        }
                        return@forEach
                    }
                    val parts = line.split('\t')
                    if (parts.size >= 6) {
                        val id = parts[0]
                        val typeName = parts[1]
                        val year = parts[2].toIntOrNull()
                        val rating = parts[3].toFloatOrNull()
                        val posterUrl = reattachApiKey(parts[4].ifBlank { null }, accessToken)
                        val title = parts[5]
                        val origTitle = parts.getOrNull(6).orEmpty()
                        if (id.isNotBlank() && title.isNotBlank() && !bucket.containsKey(id)) {
                            val type = runCatching { MediaItemType.valueOf(typeName) }.getOrDefault(MediaItemType.MOVIE)
                            val entry = CatalogEntry(
                                id = id,
                                serverId = serverId,
                                serverName = serverName,
                                serverType = serverType,
                                title = title,
                                originalTitle = origTitle,
                                type = type,
                                productionYear = year,
                                communityRating = rating,
                                posterUrl = posterUrl
                            )
                            if (useRust) {
                                bucket[id] = IndexedRecord(entry, null)
                                rustBatch?.append(sanitizeTsvField(serverId))?.append('\t')
                                    ?.append(sanitizeTsvField(id))?.append('\t')
                                    ?.append(sanitizeTsvField(title))?.append('\t')
                                    ?.append(sanitizeTsvField(origTitle))?.append('\t')
                                    ?.append(rating ?: 0f)?.append('\n')
                                pendingRustLines++
                                if (pendingRustLines >= RUST_INGEST_BATCH_LINES && rustBatch != null) {
                                    flushRustBatch(rustBatch)
                                    pendingRustLines = 0
                                }
                            } else {
                                bucket[id] = IndexedRecord(entry, SmartPinyinMatcher.buildSearchKeys(title, origTitle))
                            }
                        }
                    }
                }
            }
            if (!diskCacheSyncedAtMs.containsKey(serverId) && file.lastModified() > 0L) {
                diskCacheSyncedAtMs[serverId] = file.lastModified()
            }
        }
        if (rustBatch != null && pendingRustLines > 0) {
            flushRustBatch(rustBatch)
        }
        updateTotalCount()
        return getIndexedCount(serverId)
    }

    fun scoreItemCachedOrCompute(item: MediaItemModel, query: String): Int {
        if (NativeDoviBridge.isNativeAvailable) {
            return NativeDoviBridge.nativeSearchScoreCachedOrCompute(
                serverId = item.serverId,
                itemId = item.id,
                title = item.title,
                origTitle = item.originalTitle,
                query = query
            )
        }
        val cachedKeys = serverMap[item.serverId]?.get(item.id)?.keys
            ?: SmartPinyinMatcher.buildSearchKeys(item.title, item.originalTitle)
        return SmartPinyinMatcher.scoreMatch(cachedKeys, query)
    }

    fun saveDiskCache(serverId: String) {
        val bucket = serverMap[serverId] ?: return
        if (bucket.isEmpty()) return
        val file = indexFileFor(serverId)
        val tmp = File(file.parentFile, "${file.name}.tmp")
        val now = System.currentTimeMillis()
        runCatching {
            tmp.bufferedWriter(Charsets.UTF_8).use { writer ->
                writer.write("$TS_HEADER_PREFIX$now\n")
                for (rec in bucket.values) {
                    val it = rec.entry
                    val cleanTitle = sanitizeTsvField(it.title)
                    val cleanOrig = sanitizeTsvField(it.originalTitle)
                    val poster = sanitizeTsvField(stripApiKeyFromUrl(it.posterUrl.orEmpty()))
                    writer.write("${sanitizeTsvField(it.id)}\t${it.type.name}\t${it.productionYear ?: ""}\t${it.communityRating ?: ""}\t$poster\t$cleanTitle\t$cleanOrig\n")
                }
            }
            if (!tmp.renameTo(file)) {
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
            }
            diskCacheSyncedAtMs[serverId] = now
            // Clean up legacy hashCode-named file once migrated
            val legacy = legacyIndexFileFor(serverId)
            if (legacy != file && legacy.exists()) legacy.delete()
        }
    }

    fun searchLocalIndex(
        query: String,
        filterServerId: String? = null,
        allowedServerIds: Set<String>? = null,
        limit: Int = 48
    ): List<MediaItemModel> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()

        if (NativeDoviBridge.isNativeAvailable) {
            val allowedTsv = allowedServerIds?.joinToString("\t")
            val nativeKeys = NativeDoviBridge.nativeSearchQuery(q, filterServerId, allowedTsv, limit)
            if (nativeKeys != null) {
                val resolved = ArrayList<MediaItemModel>(nativeKeys.size)
                for (k in nativeKeys) {
                    val tab = k.indexOf('\t')
                    if (tab <= 0) continue
                    val srv = k.substring(0, tab)
                    val id = k.substring(tab + 1)
                    serverMap[srv]?.get(id)?.entry?.toMediaItemModel()?.let { resolved.add(it) }
                }
                return resolved
            }
        }

        val scored = ArrayList<Pair<Int, CatalogEntry>>(64)
        for ((srvId, bucket) in serverMap) {
            if (filterServerId != null && srvId != filterServerId) continue
            if (allowedServerIds != null && srvId !in allowedServerIds) continue
            for (rec in bucket.values) {
                val keys = rec.keys ?: SmartPinyinMatcher.buildSearchKeys(rec.entry.title, rec.entry.originalTitle)
                val score = SmartPinyinMatcher.scoreMatch(keys, q)
                if (score > 0) {
                    scored.add(score to rec.entry)
                }
            }
        }

        scored.sortWith(
            compareByDescending<Pair<Int, CatalogEntry>> { it.first }
                .thenBy { it.second.title.length }
                .thenByDescending { it.second.communityRating ?: 0f }
        )

        return scored.take(limit).map { it.second.toMediaItemModel() }
    }
}
