package com.onetv.core.network

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.security.MessageDigest
import kotlin.coroutines.resumeWithException

/**
 * Coroutine-cancellation-aware OkHttp execution: cancelling the calling coroutine
 * immediately calls `Call.cancel()` and closes the socket instead of leaking a thread
 * and host slot until `readTimeout` expires.
 */
@OptIn(ExperimentalCoroutinesApi::class)
suspend fun OkHttpClient.executeCancellable(request: Request): Response {
    val call = newCall(request)
    return suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation {
            runCatching { call.cancel() }
        }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) {
                    cont.resumeWithException(e)
                }
            }

            override fun onResponse(call: Call, response: Response) {
                if (cont.isActive) {
                    cont.resume(response) {
                        runCatching { response.close() }
                    }
                } else {
                    runCatching { response.close() }
                }
            }
        })
    }
}

object NetworkSecurityUtils {

    private val API_KEY_REGEX = Regex("""(?i)([?&](?:api_key|token|access_token)=)[^&\s"'<>]+""")
    private val STRIP_API_KEY_PARAM_REGEX = Regex("""(?i)([?&])api_key=[^&]*(&?)""")
    private val TOKEN_QUOTED_REGEX = Regex("""(?i)(Token\s*=\s*")[^"]+(")""")
    private val AUTH_HEADER_REGEX = Regex("""(?i)(Authorization:\s*(?:Basic|Bearer)\s+)\S+""")
    private val EMBY_TOKEN_HEADER_REGEX = Regex("""(?i)(X-Emby-Token:\s*)\S+""")
    private val PASSWORD_JSON_REGEX = Regex("""(?i)("(?:Pw|password)"\s*:\s*")[^"]*(")""")

    fun sanitizeSensitiveText(raw: String): String {
        var out = API_KEY_REGEX.replace(raw, "$1<redacted>")
        out = TOKEN_QUOTED_REGEX.replace(out, "$1<redacted>$2")
        out = AUTH_HEADER_REGEX.replace(out, "$1<redacted>")
        out = EMBY_TOKEN_HEADER_REGEX.replace(out, "$1<redacted>")
        out = PASSWORD_JSON_REGEX.replace(out, "$1<redacted>$2")
        return out
    }

    /**
     * Removes `api_key=...` query parameter cleanly whether it is the first, middle, or last parameter.
     */
    fun stripApiKeyParam(url: String): String {
        if (!url.contains("api_key=", ignoreCase = true)) return url
        return STRIP_API_KEY_PARAM_REGEX.replace(url) { m ->
            if (m.groupValues[2] == "&") m.groupValues[1] else ""
        }.trimEnd('?', '&')
    }

    fun sameOrigin(urlA: String, urlB: String): Boolean {
        val a = urlA.trim().toHttpUrlOrNull() ?: return false
        val b = urlB.trim().toHttpUrlOrNull() ?: return false
        return a.scheme.equals(b.scheme, ignoreCase = true) &&
            a.host.equals(b.host, ignoreCase = true) &&
            a.port == b.port
    }

    fun isAllowedHttpUrl(rawUrl: String, allowLoopback: Boolean = true): Boolean {
        val httpUrl = rawUrl.trim().toHttpUrlOrNull() ?: return false
        val scheme = httpUrl.scheme.lowercase()
        if (scheme != "http" && scheme != "https") return false
        val host = httpUrl.host.lowercase().removeSurrounding("[", "]")
        if (host.isBlank()) return false
        if (!allowLoopback) {
            if (host == "localhost" ||
                host == "::1" ||
                host == "0:0:0:0:0:0:0:1" ||
                host == "::" ||
                host.startsWith("127.") ||
                host.startsWith("::ffff:127.") ||
                host == "169.254.169.254" ||
                host == "0.0.0.0"
            ) {
                return false
            }
        }
        return true
    }

    fun sha256Hex(input: String, length: Int = 24): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            sb.append(String.format("%02x", b))
        }
        return sb.substring(0, length.coerceIn(8, sb.length))
    }
}
