package com.onetv.core.update

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.runtime.Immutable
import androidx.core.content.FileProvider
import com.onetv.BuildConfig
import com.onetv.OneTvApp
import com.onetv.core.network.executeCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.net.URI
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

@Immutable
data class GitHubReleaseInfo(
    val tagName: String,
    val versionName: String,
    val title: String,
    val releaseNotes: String,
    val publishedAt: String,
    val htmlUrl: String,
    val apkName: String,
    val apkDownloadUrl: String,
    val apkSizeBytes: Long
)

enum class UpdateStatus {
    IDLE,
    CHECKING,
    UP_TO_DATE,
    AVAILABLE,
    DOWNLOADING,
    READY_TO_INSTALL,
    ERROR
}

@Immutable
data class AppUpdateUiState(
    val currentVersionName: String = BuildConfig.VERSION_NAME,
    val currentVersionCode: Int = BuildConfig.VERSION_CODE,
    val status: UpdateStatus = UpdateStatus.IDLE,
    val latestRelease: GitHubReleaseInfo? = null,
    val downloadProgress: Float = 0f,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val downloadedApkPath: String? = null,
    val errorMessage: String? = null,
    val lastCheckedAtMs: Long = 0L
) {
    val hasUpdate: Boolean
        get() = latestRelease != null && status in setOf(
            UpdateStatus.AVAILABLE,
            UpdateStatus.DOWNLOADING,
            UpdateStatus.READY_TO_INSTALL
        )
}

enum class InstallLaunchResult {
    LAUNCHED,
    NEEDS_UNKNOWN_SOURCE_PERMISSION,
    FAILED
}

/**
 * Pure Kotlin GitHub Release parser & SemVer comparator (100% JVM unit-testable without Android mocks).
 */
object AppUpdateParser {
    const val GITHUB_OWNER = "lhp462"
    const val GITHUB_REPO = "OneTV"
    const val GITHUB_LATEST_RELEASE_API = "https://api.github.com/repos/$GITHUB_OWNER/$GITHUB_REPO/releases/latest"

    private val ALLOWED_DOWNLOAD_HOSTS = setOf(
        "github.com",
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com"
    )

    private val json = Json { ignoreUnknownKeys = true }

    fun isTrustedDownloadUrl(url: String): Boolean {
        val uri = runCatching { URI(url.trim()) }.getOrNull() ?: return false
        if (!uri.scheme.equals("https", ignoreCase = true)) return false
        val host = uri.host?.lowercase() ?: return false
        if (host == "github.com") {
            val path = uri.rawPath.orEmpty()
            return path.startsWith("/$GITHUB_OWNER/$GITHUB_REPO/releases/download/", ignoreCase = true)
        }
        return host in ALLOWED_DOWNLOAD_HOSTS || host.endsWith(".githubusercontent.com")
    }

    fun normalizeVersion(raw: String): String {
        return raw.trim().removePrefix("v").removePrefix("V").trim()
    }

    /**
     * Compares two semantic version strings (e.g. "v2.10.0" vs "2.3.0").
     * Returns > 0 if [remote] is newer than [current], 0 if equal, < 0 if older.
     */
    fun compareVersions(remote: String, current: String): Int {
        val rClean = normalizeVersion(remote)
        val cClean = normalizeVersion(current)
        if (rClean.isEmpty() || cClean.isEmpty()) return 0

        val rCore = rClean.substringBefore('-').substringBefore('+')
        val cCore = cClean.substringBefore('-').substringBefore('+')
        val rParts = rCore.split('.').map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
        val cParts = cCore.split('.').map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
        val maxLen = maxOf(rParts.size, cParts.size)
        for (i in 0 until maxLen) {
            val rv = rParts.getOrElse(i) { 0 }
            val cv = cParts.getOrElse(i) { 0 }
            if (rv != cv) return rv.compareTo(cv)
        }
        val rPre = rClean.contains('-')
        val cPre = cClean.contains('-')
        if (rPre != cPre) {
            return if (rPre) -1 else 1
        }
        return 0
    }

    fun isNewerVersion(remote: String, current: String): Boolean = compareVersions(remote, current) > 0

    fun parseLatestReleaseJson(jsonText: String): GitHubReleaseInfo? = runCatching {
        val root = json.parseToJsonElement(jsonText) as? JsonObject ?: return null
        val isDraft = root["draft"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() == true
        val isPrerelease = root["prerelease"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() == true
        if (isDraft || isPrerelease) return null

        val tagName = root["tag_name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (tagName.isBlank()) return null

        val versionName = normalizeVersion(tagName)
        val title = root["name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty().ifBlank { "OneTV $tagName" }
        val body = root["body"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val publishedAt = root["published_at"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val htmlUrl = root["html_url"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()

        val assets = root["assets"] as? JsonArray ?: return null
        var bestName = ""
        var bestUrl = ""
        var bestSize = 0L
        var bestScore = -1

        for (elem in assets) {
            val obj = elem as? JsonObject ?: continue
            val name = obj["name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val url = obj["browser_download_url"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val size = obj["size"]?.jsonPrimitive?.longOrNull ?: 0L
            if (!name.endsWith(".apk", ignoreCase = true) || url.isBlank() || !isTrustedDownloadUrl(url)) continue

            val lower = name.lowercase()
            val score = when {
                lower.startsWith("onetv-") && lower.contains("release") -> 100
                lower.contains("release") -> 80
                !lower.contains("debug") -> 60
                else -> 20
            }
            if (score > bestScore) {
                bestScore = score
                bestName = name
                bestUrl = url
                bestSize = size
            }
        }
        if (bestUrl.isBlank()) return null

        GitHubReleaseInfo(
            tagName = tagName,
            versionName = versionName,
            title = title,
            releaseNotes = body,
            publishedAt = publishedAt,
            htmlUrl = htmlUrl,
            apkName = bestName,
            apkDownloadUrl = bestUrl,
            apkSizeBytes = bestSize
        )
    }.getOrNull()
}

class AppUpdateManager(private val context: Context) {

    private val updatesDir: File
        get() = File(context.cacheDir, "updates").apply { mkdirs() }

    private val metaPrefs by lazy {
        context.getSharedPreferences("onetv_update_meta", Context.MODE_PRIVATE)
    }

    // Strict public-internet HTTPS clients (system CAs only, no LAN self-signed bypass, no HTTPS->HTTP downgrade)
    private val checkClient = OneTvApp.strictPublicOkHttpClient.newBuilder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    private val downloadClient = OneTvApp.strictPublicOkHttpClient.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .addNetworkInterceptor { chain ->
            val req = chain.request()
            if (!req.url.isHttps) {
                throw SecurityException("Refusing non-HTTPS APK update redirect")
            }
            chain.proceed(req)
        }
        .build()

    fun cleanupStaleApks() {
        runCatching {
            val dir = File(context.cacheDir, "updates")
            if (dir.exists()) {
                dir.listFiles()?.forEach { file ->
                    if (file.isFile) file.delete()
                }
            }
        }
    }

    suspend fun fetchLatestRelease(
        currentVersion: String = BuildConfig.VERSION_NAME,
        forceRefresh: Boolean = true
    ): Result<GitHubReleaseInfo?> = withContext(Dispatchers.IO) {
        runCatching {
            val now = System.currentTimeMillis()
            val lastCheck = metaPrefs.getLong(KEY_LAST_CHECK_MS, 0L)
            val cachedJson = metaPrefs.getString(KEY_CACHED_JSON, null)
            if (!forceRefresh && cachedJson != null && (now - lastCheck) < SILENT_CHECK_COOLDOWN_MS) {
                return@runCatching AppUpdateParser.parseLatestReleaseJson(cachedJson)
            }

            val reqBuilder = Request.Builder()
                .url(AppUpdateParser.GITHUB_LATEST_RELEASE_API)
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "OneTV/$currentVersion (AndroidTV)")
                .get()
            if (cachedJson != null) {
                metaPrefs.getString(KEY_ETAG, null)?.takeIf { it.isNotBlank() }?.let { etag ->
                    reqBuilder.header("If-None-Match", etag)
                }
            }

            checkClient.executeCancellable(reqBuilder.build()).use { resp ->
                if (resp.code == 304 && cachedJson != null) {
                    metaPrefs.edit().putLong(KEY_LAST_CHECK_MS, now).apply()
                    return@use AppUpdateParser.parseLatestReleaseJson(cachedJson)
                }
                if (resp.code == 404) return@use null
                if (!resp.isSuccessful) {
                    throw IllegalStateException("GitHub API 返回 HTTP ${resp.code}")
                }
                val bodyStr = resp.body?.string().orEmpty()
                val etag = resp.header("ETag").orEmpty()
                metaPrefs.edit()
                    .putLong(KEY_LAST_CHECK_MS, now)
                    .putString(KEY_ETAG, etag)
                    .putString(KEY_CACHED_JSON, bodyStr)
                    .apply()
                AppUpdateParser.parseLatestReleaseJson(bodyStr)
            }
        }
    }

    suspend fun downloadReleaseApk(
        release: GitHubReleaseInfo,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit
    ): Result<File> = withContext(Dispatchers.IO) {
        if (!AppUpdateParser.isTrustedDownloadUrl(release.apkDownloadUrl)) {
            return@withContext Result.failure(SecurityException("不受信任的更新下载地址"))
        }
        val safeTag = release.tagName.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "latest" }
        val safeName = release.apkName.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "OneTV-update.apk" }
        val versionedName = if (safeName.contains(safeTag, ignoreCase = true)) safeName else "${safeTag}_$safeName"
        val finalFile = File(updatesDir, versionedName)
        val partFile = File(updatesDir, "$versionedName.part")

        runCatching {
            if (finalFile.exists() && isValidSelfUpdateApk(finalFile, release.apkSizeBytes)) {
                val len = finalFile.length()
                onProgress(len, len)
                return@runCatching finalFile
            }
            if (partFile.exists()) partFile.delete()

            val requiredFreeBytes = (release.apkSizeBytes.coerceAtLeast(15L * 1024 * 1024)) + 32L * 1024 * 1024
            if (updatesDir.usableSpace < requiredFreeBytes) {
                throw IllegalStateException("设备剩余存储空间不足，无法下载安装包")
            }

            val req = Request.Builder()
                .url(release.apkDownloadUrl)
                .header("Accept", "application/octet-stream")
                .header("User-Agent", "OneTV/${BuildConfig.VERSION_NAME} (AndroidTV)")
                .get()
                .build()

            downloadClient.executeCancellable(req).use { resp ->
                if (!resp.isSuccessful) {
                    throw IllegalStateException("下载失败（HTTP ${resp.code}）")
                }
                val body = resp.body ?: throw IllegalStateException("安装包响应为空")
                val expectedTotal = body.contentLength().takeIf { it > 0L } ?: release.apkSizeBytes

                var downloaded = 0L
                var lastReportMs = 0L
                val buf = ByteArray(64 * 1024)

                body.byteStream().use { input ->
                    FileOutputStream(partFile).use { output ->
                        while (true) {
                            coroutineContext.ensureActive()
                            val read = input.read(buf)
                            if (read < 0) break
                            output.write(buf, 0, read)
                            downloaded += read
                            val now = System.currentTimeMillis()
                            if (now - lastReportMs >= 120L || (expectedTotal > 0L && downloaded >= expectedTotal)) {
                                lastReportMs = now
                                onProgress(downloaded, expectedTotal)
                            }
                        }
                        output.flush()
                    }
                }
            }

            if (!isValidSelfUpdateApk(partFile, release.apkSizeBytes)) {
                partFile.delete()
                throw IllegalStateException("安装包校验失败（签名不匹配、版本异常或文件损坏）")
            }

            if (finalFile.exists()) finalFile.delete()
            if (!partFile.renameTo(finalFile)) {
                partFile.copyTo(finalFile, overwrite = true)
                partFile.delete()
            }
            val finalSize = finalFile.length()
            onProgress(finalSize, finalSize)
            finalFile
        }.onFailure {
            runCatching { partFile.delete() }
        }
    }

    @Suppress("DEPRECATION")
    private fun extractCertSha256Set(pkgInfo: PackageInfo?): Set<String> {
        if (pkgInfo == null) return emptySet()
        val modernSigs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            pkgInfo.signingInfo?.apkContentsSigners?.takeIf { it.isNotEmpty() }
                ?: pkgInfo.signingInfo?.signingCertificateHistory?.takeIf { it.isNotEmpty() }
        } else {
            null
        }
        // Fallback to legacy signatures array when Android 9/10 getPackageArchiveInfo leaves signingInfo null (AOSP #123980005)
        val sigs = modernSigs ?: pkgInfo.signatures?.takeIf { it.isNotEmpty() } ?: return emptySet()
        val md = MessageDigest.getInstance("SHA-256")
        return sigs.map { sig ->
            md.digest(sig.toByteArray()).joinToString("") { "%02x".format(it) }
        }.toSet()
    }

    @Suppress("DEPRECATION")
    private fun isValidSelfUpdateApk(file: File, expectedSizeBytes: Long): Boolean {
        if (!file.exists() || file.length() < 1024L * 1024L) return false
        if (expectedSizeBytes > 0L && file.length() != expectedSizeBytes) return false
        return runCatching {
            val sigFlag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                // Include GET_SIGNATURES alongside GET_SIGNING_CERTIFICATES for Android 9/10 compatibility
                PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES
            } else {
                PackageManager.GET_SIGNATURES
            }
            val archiveInfo = context.packageManager.getPackageArchiveInfo(file.absolutePath, sigFlag)
                ?: return false
            if (archiveInfo.packageName != context.packageName) return false

            val archiveVersionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                archiveInfo.longVersionCode
            } else {
                archiveInfo.versionCode.toLong()
            }
            if (archiveVersionCode <= BuildConfig.VERSION_CODE.toLong()) return false

            val installedInfo = context.packageManager.getPackageInfo(context.packageName, sigFlag)
            val installedCerts = extractCertSha256Set(installedInfo)
            val archiveCerts = extractCertSha256Set(archiveInfo)
            if (installedCerts.isEmpty() || archiveCerts.isEmpty()) return false
            installedCerts == archiveCerts
        }.getOrDefault(false)
    }

    fun launchApkInstaller(apkFile: File): InstallLaunchResult {
        if (!apkFile.exists()) return InstallLaunchResult.FAILED

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !context.packageManager.canRequestPackageInstalls()) {
            val permIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (permIntent.resolveActivity(context.packageManager) != null) {
                val opened = runCatching {
                    context.startActivity(permIntent)
                    true
                }.getOrDefault(false)
                if (opened) {
                    return InstallLaunchResult.NEEDS_UNKNOWN_SOURCE_PERMISSION
                }
            }
        }

        return runCatching {
            val apkUri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apkFile
            )
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(apkUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(installIntent)
            InstallLaunchResult.LAUNCHED
        }.getOrDefault(InstallLaunchResult.FAILED)
    }

    companion object {
        private const val KEY_LAST_CHECK_MS = "last_check_ms"
        private const val KEY_ETAG = "last_etag"
        private const val KEY_CACHED_JSON = "cached_release_json"
        private const val SILENT_CHECK_COOLDOWN_MS = 6L * 3600_000L
    }
}
