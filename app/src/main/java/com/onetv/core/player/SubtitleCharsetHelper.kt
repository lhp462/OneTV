package com.onetv.core.player

import android.content.Context
import android.net.Uri
import androidx.media3.common.MimeTypes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

object SubtitleCharsetHelper {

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
            "pgs", "sup", "hdmv_pgs_subtitle" -> MimeTypes.APPLICATION_PGS
            "subrip", "srt" -> MimeTypes.APPLICATION_SUBRIP
            else -> MimeTypes.APPLICATION_SUBRIP
        }
    }

    suspend fun downloadAndNormalizeToUtf8(
        context: Context,
        httpClient: OkHttpClient,
        url: String,
        headers: Map<String, String>,
        extHint: String
    ): Uri? = withContext(Dispatchers.IO) {
        runCatching {
            val reqBuilder = Request.Builder().url(url)
            headers.forEach { (k, v) -> reqBuilder.header(k, v) }
            val bytes = httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext null
                resp.body?.bytes() ?: return@withContext null
            }
            normalizeBytesToTempFile(context, bytes, extHint)
        }.getOrNull()
    }

    fun normalizeBytesToTempFile(context: Context, rawBytes: ByteArray, extHint: String): Uri {
        val now = System.currentTimeMillis()
        if (now - lastCleanupMs > 10L * 60_000L) {
            lastCleanupMs = now
            cleanupStaleCache(context)
        }
        val cleanExt = extHint.lowercase().trimStart('.').ifBlank { "srt" }
        val subDir = File(context.cacheDir, "normalized_subs").apply { mkdirs() }
        val outFile = File(subDir, "sub_${now}_${rawBytes.size}.$cleanExt")

        // Binary subtitle formats like PGS (.sup) should not be text-decoded
        if (cleanExt in setOf("pgs", "sup")) {
            outFile.writeBytes(rawBytes)
            return Uri.fromFile(outFile)
        }

        val decodedText = decodeSmartCharset(rawBytes)
        outFile.writeText(decodedText, Charsets.UTF_8)
        return Uri.fromFile(outFile)
    }

    fun decodeSmartCharset(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        // 1. Check BOMs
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
        val utf8Strict = runCatching {
            val decoder = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            decoder.decode(ByteBuffer.wrap(bytes)).toString()
        }.getOrNull()
        if (utf8Strict != null) return utf8Strict

        // 3. Fallback to GB18030 (supersets GBK/GB2312) or Big5
        val gbCharset = runCatching { Charset.forName("GB18030") }.getOrDefault(Charsets.UTF_8)
        return String(bytes, gbCharset)
    }
}
