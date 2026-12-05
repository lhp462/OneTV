package com.onetv.core.player

import android.content.Context
import android.net.Uri
import androidx.media3.common.MimeTypes
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.ResponseBody
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

object SubtitleCharsetHelper {

    private const val MAX_SUBTITLE_BYTES = 20L * 1024 * 1024
    private val EXT_REGEX = Regex("[a-z0-9_]{1,24}")

    @Volatile
    private var lastCleanupMs: Long = 0L

    fun cleanupStaleCache(context: Context, maxAgeMs: Long = 24L * 3600_000L, maxFiles: Int = 24) {
        runCatching {
            val subDir = File(context.cacheDir, "normalized_subs")
            if (!subDir.isDirectory) return
            val files = subDir.listFiles()?.filter { it.isFile } ?: return
            val now = System.currentTimeMillis()
            val surviving = mutableListOf<File>()
            for (f in files) {
                if (now - f.lastModified() > maxAgeMs) {
                    f.delete()
                } else {
                    surviving += f
                }
            }
            if (surviving.size > maxFiles) {
                surviving.sortedBy { it.lastModified() }
                    .take(surviving.size - maxFiles)
                    .forEach { it.delete() }
            }
        }
    }

    fun inferSubtitleMimeType(codecOrExt: String): String {
        return when (codecOrExt.lowercase().trimStart('.')) {
            "ass", "ssa" -> MimeTypes.TEXT_SSA
            "vtt", "webvtt" -> MimeTypes.TEXT_VTT
            "ttml", "xml", "dfxp" -> MimeTypes.APPLICATION_TTML
            "pgs", "sup", "pgssub", "hdmv_pgs_subtitle" -> MimeTypes.APPLICATION_PGS
            "vobsub", "sub", "idx", "dvd_subtitle", "dvdsub" -> MimeTypes.APPLICATION_VOBSUB
            "tx3g", "mov_text" -> MimeTypes.APPLICATION_TX3G
            "subrip", "srt" -> MimeTypes.APPLICATION_SUBRIP
            else -> MimeTypes.APPLICATION_SUBRIP
        }
    }

    fun isBinarySubtitleMime(mime: String): Boolean {
        return mime == MimeTypes.APPLICATION_PGS || mime == MimeTypes.APPLICATION_VOBSUB
    }

    // Called from the Media3 loader, never the UI thread.
    fun fetchSubtitleUri(
        context: Context,
        httpClient: OkHttpClient,
        url: String,
        headers: Map<String, String>,
        extHint: String
    ): Uri? = runCatching {
        if (!url.startsWith("https://", true) && !url.startsWith("http://", true)) return Uri.parse(url)
        val reqBuilder = Request.Builder().url(url)
        headers.forEach { (k, v) -> reqBuilder.header(k, v) }
        val mime = inferSubtitleMimeType(extHint)
        httpClient.newCall(reqBuilder.build()).execute().use { resp ->
            if (!resp.isSuccessful) return null
            val body = resp.body ?: return null
            if (isBinarySubtitleMime(mime)) {
                // Stream binary PGS/VobSub directly to disk in 16KB chunks (eliminates 40MB heap spike on 2GB TVs!)
                streamBinaryBodyToTempFile(context, body, extHint)
            } else {
                val bytes = readBounded(body) ?: return null
                normalizeBytesToTempFile(context, bytes, extHint)
            }
        }
    }.getOrNull()

    internal fun readBounded(body: ResponseBody, limit: Long = MAX_SUBTITLE_BYTES): ByteArray? {
        if (body.contentLength() > limit) return null
        val source = body.source()
        if (source.request(limit + 1)) return null
        return source.readByteArray()
    }

    private fun prepareTempFile(context: Context, extHint: String): Pair<File, String> {
        val now = System.currentTimeMillis()
        if (now - lastCleanupMs > 10L * 60_000L) {
            lastCleanupMs = now
            cleanupStaleCache(context)
        }
        val cleanExt = extHint.lowercase().trimStart('.').takeIf { it.matches(EXT_REGEX) } ?: "srt"
        val subDir = File(context.cacheDir, "normalized_subs").apply { mkdirs() }
        return File.createTempFile("sub_", ".$cleanExt", subDir) to cleanExt
    }

    private fun streamBinaryBodyToTempFile(
        context: Context,
        body: ResponseBody,
        extHint: String,
        limit: Long = MAX_SUBTITLE_BYTES
    ): Uri? {
        if (body.contentLength() > limit) return null
        val (outFile, _) = prepareTempFile(context, extHint)
        val buf = ByteArray(16 * 1024)
        var total = 0L
        return try {
            body.byteStream().use { input ->
                FileOutputStream(outFile).use { output ->
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > limit) {
                            outFile.delete()
                            return null
                        }
                        output.write(buf, 0, n)
                    }
                    output.flush()
                }
            }
            Uri.fromFile(outFile)
        } catch (_: Throwable) {
            outFile.delete()
            null
        }
    }

    fun normalizeBytesToTempFile(context: Context, rawBytes: ByteArray, extHint: String): Uri {
        val (outFile, cleanExt) = prepareTempFile(context, extHint)

        // Binary subtitle formats like PGS (.sup / pgssub) / VobSub must never be text-decoded
        if (isBinarySubtitleMime(inferSubtitleMimeType(cleanExt))) {
            outFile.writeBytes(rawBytes)
            return Uri.fromFile(outFile)
        }

        val decodedText = decodeSmartCharset(rawBytes)
        outFile.writeText(decodedText, Charsets.UTF_8)
        return Uri.fromFile(outFile)
    }

    fun decodeSmartCharset(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        // 1. Check 4-byte UTF-32 BOMs BEFORE 2-byte UTF-16 BOMs (UTF-32LE starts with FF FE 00 00!)
        if (bytes.size >= 4) {
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            val b2 = bytes[2].toInt() and 0xFF
            val b3 = bytes[3].toInt() and 0xFF
            if (b0 == 0xFF && b1 == 0xFE && b2 == 0x00 && b3 == 0x00) {
                val cs = runCatching { Charset.forName("UTF-32LE") }.getOrDefault(Charsets.UTF_8)
                return String(bytes, 4, bytes.size - 4, cs)
            }
            if (b0 == 0x00 && b1 == 0x00 && b2 == 0xFE && b3 == 0xFF) {
                val cs = runCatching { Charset.forName("UTF-32BE") }.getOrDefault(Charsets.UTF_8)
                return String(bytes, 4, bytes.size - 4, cs)
            }
        }
        if (bytes.size >= 3 &&
            (bytes[0].toInt() and 0xFF) == 0xEF &&
            (bytes[1].toInt() and 0xFF) == 0xBB &&
            (bytes[2].toInt() and 0xFF) == 0xBF
        ) {
            return String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
        }
        if (bytes.size >= 2 &&
            (bytes[0].toInt() and 0xFF) == 0xFF &&
            (bytes[1].toInt() and 0xFF) == 0xFE
        ) {
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
        }
        if (bytes.size >= 2 &&
            (bytes[0].toInt() and 0xFF) == 0xFE &&
            (bytes[1].toInt() and 0xFF) == 0xFF
        ) {
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
        }

        // 2. Strict UTF-8 validation
        decodeStrict(bytes, Charsets.UTF_8)?.let { return it }

        // 3. Tolerant UTF-8 check: if >= 95% of multi-byte sequences are valid UTF-8, prefer UTF-8
        // (prevents 1 corrupt byte in a huge UTF-8 SRT from scrambling the whole file into GB18030 mojibake!)
        if (looksMostlyValidUtf8(bytes)) {
            return String(bytes, Charsets.UTF_8)
        }

        // 4. Try GB18030 vs Big5 by comparing strict decoding & CJK score (supports both Simplified & Traditional Chinese)
        val gbCs = runCatching { Charset.forName("GB18030") }.getOrNull()
        val big5Cs = runCatching { Charset.forName("Big5") }.getOrNull()
        val gbStrict = gbCs?.let { decodeStrict(bytes, it) }
        val big5Strict = big5Cs?.let { decodeStrict(bytes, it) }
        if (gbStrict != null && big5Strict != null) {
            return if (scoreChineseReadability(big5Strict) > scoreChineseReadability(gbStrict) + 4) {
                big5Strict
            } else {
                gbStrict
            }
        }
        if (gbStrict != null) return gbStrict
        if (big5Strict != null) return big5Strict

        return String(bytes, gbCs ?: Charsets.UTF_8)
    }

    private fun decodeStrict(bytes: ByteArray, charset: Charset): String? = runCatching {
        val decoder = charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        decoder.decode(ByteBuffer.wrap(bytes)).toString()
    }.getOrNull()

    private fun looksMostlyValidUtf8(bytes: ByteArray): Boolean {
        var i = 0
        var validMulti = 0
        var invalid = 0
        val limit = bytes.size.coerceAtMost(64 * 1024)
        while (i < limit) {
            val b = bytes[i].toInt() and 0xFF
            when {
                b < 0x80 -> i++
                b in 0xC2..0xDF && i + 1 < limit && (bytes[i + 1].toInt() and 0xC0) == 0x80 -> {
                    validMulti++; i += 2
                }
                b in 0xE0..0xEF && i + 2 < limit &&
                    (bytes[i + 1].toInt() and 0xC0) == 0x80 &&
                    (bytes[i + 2].toInt() and 0xC0) == 0x80 -> {
                    validMulti++; i += 3
                }
                b in 0xF0..0xF4 && i + 3 < limit &&
                    (bytes[i + 1].toInt() and 0xC0) == 0x80 &&
                    (bytes[i + 2].toInt() and 0xC0) == 0x80 &&
                    (bytes[i + 3].toInt() and 0xC0) == 0x80 -> {
                    validMulti++; i += 4
                }
                else -> {
                    invalid++; i++
                }
            }
        }
        return validMulti >= 16 && invalid * 20 <= validMulti
    }

    private fun scoreChineseReadability(text: String): Int {
        var score = 0
        val len = text.length.coerceAtMost(4096)
        for (i in 0 until len) {
            val ch = text[i]
            val code = ch.code
            when {
                code in 0x4E00..0x9FFF -> score += 2
                ch in "，。！？、：「」『』（）—…" -> score += 3
                ch == '\uFFFD' -> score -= 10
                code in 0xE000..0xF8FF -> score -= 5 // Private Use Area = typical wrong-charset artifact
            }
        }
        return score
    }
}
