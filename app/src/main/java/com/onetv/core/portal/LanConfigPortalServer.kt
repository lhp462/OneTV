package com.onetv.core.portal

import android.graphics.Bitmap
import android.graphics.Color
import com.onetv.data.emby.EmbyJellyfinClient
import com.onetv.data.store.SettingsStore
import com.onetv.model.MediaServerConfig
import com.onetv.model.SERVER_SCOPE_ALL
import com.onetv.model.ServerType
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.PartData
import io.ktor.http.content.forEachPart
import io.ktor.http.content.streamProvider
import io.ktor.server.application.call
import io.ktor.server.cio.CIO
import io.ktor.server.engine.ApplicationEngine
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.receiveMultipart
import io.ktor.server.request.receiveParameters
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.UUID

class LanConfigPortalServer(
    private val settingsStore: SettingsStore,
    private val embyClient: EmbyJellyfinClient,
    private val onRemotePlayUrlPushed: (title: String, url: String) -> Unit,
    private val onRemoteSubtitleAirdropped: (bytes: ByteArray, fileName: String) -> Unit,
    private val onServersModified: () -> Unit
) {
    private var engine: ApplicationEngine? = null
    var activePort: Int = 18688
        private set

    fun startIfNeeded(): String {
        if (engine == null) {
            for (port in 18688..18698) {
                val started = runCatching {
                    embeddedServer(CIO, host = "0.0.0.0", port = port) {
                        routing {
                            get("/") {
                                call.respondText(PORTAL_HTML, ContentType.Text.Html)
                            }

                            post("/api/emby") {
                                val params = call.receiveParameters()
                                val typeStr = params["type"] ?: "EMBY"
                                val srvType = if (typeStr == "JELLYFIN") ServerType.JELLYFIN else ServerType.EMBY
                                val name = params["name"].orEmpty().trim()
                                val url = params["url"].orEmpty().trim()
                                val user = params["username"].orEmpty().trim()
                                val pass = params["password"].orEmpty()

                                val authRes = embyClient.authenticate(url, user, pass, srvType)
                                authRes.fold(
                                    onSuccess = { auth ->
                                        val cfg = MediaServerConfig(
                                            id = UUID.randomUUID().toString(),
                                            name = name.ifBlank { auth.serverName },
                                            type = srvType,
                                            baseUrl = auth.resolvedBaseUrl,
                                            username = user,
                                            password = pass,
                                            accessToken = auth.accessToken,
                                            userId = auth.userId,
                                            isDefaultHome = settingsStore.servers.value.isEmpty()
                                        )
                                        settingsStore.upsertServer(cfg)
                                        if (settingsStore.servers.value.size > 1) {
                                            settingsStore.updateSettings { it.copy(selectedServerScope = SERVER_SCOPE_ALL) }
                                        }
                                        onServersModified()
                                        call.respondText("已添加并同步到电视：${cfg.name}（可继续添加更多 Emby 服）", ContentType.Text.Plain)
                                    },
                                    onFailure = { err ->
                                        call.respondText(
                                            "登录失败：${err.message}",
                                            ContentType.Text.Plain,
                                            HttpStatusCode.BadRequest
                                        )
                                    }
                                )
                            }

                            post("/api/webdav") {
                                val params = call.receiveParameters()
                                val name = params["name"].orEmpty().ifBlank { "WebDAV" }
                                val url = params["url"].orEmpty().trim()
                                val rootPath = params["rootPath"].orEmpty().ifBlank { "/" }
                                val user = params["username"].orEmpty().trim()
                                val pass = params["password"].orEmpty()
                                val tmdbKey = params["tmdbKey"].orEmpty().trim()

                                if (url.isBlank()) {
                                    call.respondText("请填写 WebDAV 地址", status = HttpStatusCode.BadRequest)
                                    return@post
                                }
                                if (tmdbKey.isNotBlank()) {
                                    settingsStore.updateSettings { it.copy(tmdbApiKey = tmdbKey) }
                                }
                                settingsStore.upsertServer(
                                    MediaServerConfig(
                                        id = UUID.randomUUID().toString(),
                                        name = name,
                                        type = ServerType.WEBDAV,
                                        baseUrl = url,
                                        username = user,
                                        password = pass,
                                        rootPath = rootPath
                                    )
                                )
                                onServersModified()
                                call.respondText("WebDAV 源已同步至电视", ContentType.Text.Plain)
                            }

                            post("/api/push-url") {
                                val params = call.receiveParameters()
                                val url = params["url"].orEmpty().trim()
                                val title = params["title"].orEmpty().ifBlank { "手机投送视频" }
                                if (url.isBlank()) {
                                    call.respondText("视频直链不能为空", status = HttpStatusCode.BadRequest)
                                    return@post
                                }
                                onRemotePlayUrlPushed(title, url)
                                call.respondText("已在电视端开始播放", ContentType.Text.Plain)
                            }

                            post("/api/upload-sub") {
                                val multipart = call.receiveMultipart()
                                var subName = "remote.srt"
                                var subBytes: ByteArray? = null
                                var tooLarge = false
                                multipart.forEachPart { part ->
                                    if (part is PartData.FileItem) {
                                        subName = part.originalFileName ?: "remote.srt"
                                        val readResult = readStreamBounded(part.streamProvider(), MAX_SUBTITLE_UPLOAD_BYTES)
                                        if (readResult == null) {
                                            tooLarge = true
                                        } else {
                                            subBytes = readResult
                                        }
                                    }
                                    part.dispose()
                                }
                                if (tooLarge) {
                                    call.respondText(
                                        "字幕文件过大（上限 20 MB）",
                                        status = HttpStatusCode.PayloadTooLarge
                                    )
                                    return@post
                                }
                                val bytes = subBytes
                                if (bytes != null && bytes.isNotEmpty()) {
                                    onRemoteSubtitleAirdropped(bytes, subName)
                                    call.respondText("字幕 [$subName] 已加载到当前播放画面", ContentType.Text.Plain)
                                } else {
                                    call.respondText("未检测到字幕文件", status = HttpStatusCode.BadRequest)
                                }
                            }
                        }
                    }.start(wait = false)
                }.getOrNull()
                if (started != null) {
                    engine = started
                    activePort = port
                    break
                }
            }
        }
        return "http://${detectLanIp()}:$activePort"
    }

    fun stop() {
        runCatching { engine?.stop(300, 500) }
        engine = null
    }

    companion object {
        private const val MAX_SUBTITLE_UPLOAD_BYTES = 20 * 1024 * 1024

        private fun readStreamBounded(input: java.io.InputStream, maxBytes: Int): ByteArray? {
            return input.use { stream ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(16 * 1024)
                var total = 0
                while (true) {
                    val n = stream.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > maxBytes) return null
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            }
        }

        private fun isRfc1918Ipv4(ip: String): Boolean {
            if (ip.startsWith("192.168.") || ip.startsWith("10.")) return true
            if (ip.startsWith("172.")) {
                val secondOctet = ip.removePrefix("172.").substringBefore('.').toIntOrNull()
                if (secondOctet != null && secondOctet in 16..31) return true
            }
            return false
        }

        fun detectLanIp(): String {
            runCatching {
                val interfaces = NetworkInterface.getNetworkInterfaces()
                while (interfaces.hasMoreElements()) {
                    val nif = interfaces.nextElement()
                    if (!nif.isUp || nif.isLoopback) continue
                    val addrs = nif.inetAddresses
                    while (addrs.hasMoreElements()) {
                        val addr = addrs.nextElement()
                        if (addr is Inet4Address && !addr.isLoopbackAddress) {
                            val ip = addr.hostAddress.orEmpty()
                            if (isRfc1918Ipv4(ip)) {
                                return ip
                            }
                        }
                    }
                }
            }
            return "127.0.0.1"
        }

        fun generateQrBitmap(content: String, sizePx: Int = 420): Bitmap? = runCatching {
            val hints = mapOf(
                EncodeHintType.CHARACTER_SET to "UTF-8",
                EncodeHintType.MARGIN to 1
            )
            val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx, hints)
            val pixels = IntArray(sizePx * sizePx)
            for (y in 0 until sizePx) {
                val row = y * sizePx
                for (x in 0 until sizePx) {
                    pixels[row + x] = if (matrix.get(x, y)) Color.BLACK else Color.WHITE
                }
            }
            Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888).apply {
                setPixels(pixels, 0, sizePx, 0, 0, sizePx, sizePx)
            }
        }.getOrNull()

        private const val PORTAL_HTML = """<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="UTF-8"/>
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1"/>
<title>OneTV 远程配置</title>
<style>
  body { background:#09090b; color:#fafafa; font-family:-apple-system,BlinkMacSystemFont,"Segoe UI",Roboto,sans-serif; margin:0; padding:20px; }
  h2 { margin:4px 0 6px; font-size:22px; font-weight:700; letter-spacing:-0.3px; }
  p.sub { margin:0 0 20px; font-size:13px; color:#a1a1aa; }
  .card { background:#121216; border:1px solid rgba(255,255,255,0.09); border-radius:16px; padding:18px; margin-bottom:16px; }
  .card h3 { margin:0 0 12px; font-size:15px; font-weight:600; color:#f4f4f5; }
  label { display:block; font-size:12px; color:#a1a1aa; margin:10px 0 5px; }
  input, select { width:100%; box-sizing:border-box; padding:11px 12px; border-radius:10px; border:1px solid #27272a; background:#18181b; color:#fff; font-size:14px; outline:none; }
  input:focus { border-color:#f4f4f5; }
  button { width:100%; margin-top:14px; padding:12px; border:none; border-radius:999px; background:#f4f4f5; color:#09090b; font-weight:600; font-size:14px; cursor:pointer; }
  #toast { position:fixed; bottom:20px; left:20px; right:20px; padding:12px 16px; border-radius:999px; background:#27272a; color:#fff; display:none; text-align:center; font-size:13px; box-shadow:0 8px 24px rgba(0,0,0,0.5); }
</style>
</head>
<body>
<h2>OneTV</h2>
<p class="sub">支持连续添加多个 Emby / Jellyfin 服务器，电视端将自动聚合媒体库与播放记录</p>

<div class="card">
  <h3>添加 Emby / Jellyfin 服务器</h3>
  <form onsubmit="submitForm(event, '/api/emby', true)">
    <label>服务类型</label>
    <select name="type"><option value="EMBY">Emby</option><option value="JELLYFIN">Jellyfin</option></select>
    <label>服务器地址 (含端口)</label>
    <input name="url" placeholder="https://emby.example.com:8096" required/>
    <label>用户名</label>
    <input name="username" placeholder="输入用户名" required/>
    <label>密码 (无密码可留空)</label>
    <input name="password" type="password"/>
    <label>备注名 (多服区分，可选)</label>
    <input name="name" placeholder="留空则自动读取服务器名称"/>
    <button type="submit">验证并添加至电视</button>
  </form>
</div>

<div class="card">
  <h3>添加 WebDAV / Alist</h3>
  <form onsubmit="submitForm(event, '/api/webdav', false)">
    <label>WebDAV 地址</label>
    <input name="url" placeholder="http://192.168.1.10:5244/dav" required/>
    <label>路径</label>
    <input name="rootPath" value="/"/>
    <label>账号与密码</label>
    <input name="username" placeholder="用户名"/>
    <input name="password" type="password" placeholder="密码" style="margin-top:8px;"/>
    <label>TMDB API Key (可选)</label>
    <input name="tmdbKey" placeholder="用于自动刮削海报"/>
    <button type="submit">保存 WebDAV</button>
  </form>
</div>

<div class="card">
  <h3>推送视频直链播放</h3>
  <form onsubmit="submitForm(event, '/api/push-url', false)">
    <label>标题</label>
    <input name="title" placeholder="视频名称"/>
    <label>HTTP / HTTPS 直链</label>
    <input name="url" placeholder="http://.../movie.mkv" required/>
    <button type="submit">在电视上播放</button>
  </form>
</div>

<div class="card">
  <h3>空投本地字幕 (.srt / .ass)</h3>
  <form onsubmit="uploadSub(event)">
    <input type="file" id="subFile" accept=".srt,.ass,.ssa,.vtt,.sup" required/>
    <button type="submit">发送字幕到当前画面</button>
  </form>
</div>

<div id="toast"></div>
<script>
function showMsg(txt) {
  const el = document.getElementById('toast');
  el.textContent = txt; el.style.display = 'block';
  setTimeout(() => el.style.display = 'none', 4000);
}
async function submitForm(e, endpoint, resetOnOk) {
  e.preventDefault();
  const form = e.target;
  const data = new URLSearchParams(new FormData(form));
  const res = await fetch(endpoint, { method:'POST', body:data });
  const txt = await res.text();
  showMsg(txt);
  if (res.ok && resetOnOk) form.reset();
}
async function uploadSub(e) {
  e.preventDefault();
  const fd = new FormData();
  fd.append('file', document.getElementById('subFile').files[0]);
  const res = await fetch('/api/upload-sub', { method:'POST', body:fd });
  showMsg(await res.text());
}
</script>
</body>
</html>"""
    }
}
