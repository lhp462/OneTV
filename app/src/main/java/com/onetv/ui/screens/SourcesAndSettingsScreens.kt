package com.onetv.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.QrCode2
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import com.onetv.core.update.UpdateStatus
import com.onetv.model.AudioPassthroughMode
import com.onetv.model.DvColorMode
import com.onetv.model.MediaServerConfig
import com.onetv.model.ServerType
import com.onetv.ui.MainViewModel
import com.onetv.ui.NavTab
import com.onetv.ui.components.SpecBadgePill
import com.onetv.ui.components.TvActionButton
import com.onetv.ui.components.TvFocusableBox
import com.onetv.ui.theme.OneTvColors
import java.util.UUID

/**
 * Master-Detail Multi-Emby & Media Source Hub:
 * - Left pane: All mounted Emby / Jellyfin / WebDAV / SMB / Local servers with latency ping, reorder, & quick switch.
 * - Right pane: Add new server OR Edit existing server (switch Emby line URL / remark / credentials in place) + Direct URL play + QR scan.
 */
@Composable
fun SourcesManagementScreen(
    viewModel: MainViewModel,
    topNavFocusRequester: FocusRequester? = null,
    contentEntryFocusRequester: FocusRequester? = null
) {
    val focusManager = LocalFocusManager.current
    val servers by viewModel.settingsStore.servers.collectAsState()
    val latencies by viewModel.serverLatenciesMs.collectAsState()
    val portalUrl by viewModel.portalUrl.collectAsState()
    val qrBitmap by viewModel.portalQrBitmap.collectAsState()
    val localEntryFocus = remember { FocusRequester() }
    val entryFocus = contentEntryFocusRequester ?: localEntryFocus
    val firstRightEditorFocus = remember { FocusRequester() }
    val addBtnFocus = remember { FocusRequester() }

    // null = Adding new server; non-null = Editing existing server
    var editingServerId by remember { mutableStateOf<String?>(null) }

    var selectedType by remember { mutableStateOf(ServerType.EMBY) }
    var serverName by remember { mutableStateOf("") }
    var serverUrl by remember { mutableStateOf("") }
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var shareOrRoot by remember { mutableStateOf("/") }
    var statusText by remember { mutableStateOf<String?>(null) }

    var directPlayUrl by remember { mutableStateOf("") }

    fun loadFormForServer(srv: MediaServerConfig?) {
        statusText = null
        if (srv == null) {
            editingServerId = null
            selectedType = ServerType.EMBY
            serverName = ""
            serverUrl = ""
            username = ""
            password = ""
            shareOrRoot = "/"
        } else {
            editingServerId = srv.id
            selectedType = srv.type
            serverName = srv.name
            serverUrl = srv.baseUrl
            username = srv.username
            password = srv.password
            shareOrRoot = if (srv.type == ServerType.SMB) srv.shareName else srv.rootPath
        }
    }

    Row(
        modifier = Modifier
            .fillMaxSize()
            .background(OneTvColors.BackgroundDeep)
            .padding(top = 84.dp, start = 48.dp, end = 48.dp, bottom = 28.dp)
            .escapeUpToTopNav(focusManager, topNavFocusRequester),
        horizontalArrangement = Arrangement.spacedBy(28.dp)
    ) {
        // Left Column: Mounted Servers List + Phone QR Card
        Column(
            modifier = Modifier
                .width(340.dp)
                .fillMaxHeight()
                .onKeyEvent { event ->
                    if (event.type == KeyEventType.KeyDown && event.key == Key.DirectionRight) {
                        if (!focusManager.moveFocus(FocusDirection.Right)) {
                            requestFocusSafely(firstRightEditorFocus)
                        }
                        true
                    } else false
                },
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "媒体服务器 (${servers.size})",
                    color = Color.White,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (servers.isNotEmpty()) {
                        TvActionButton(
                            text = "测速",
                            icon = Icons.Default.Speed,
                            compact = true,
                            onClick = { viewModel.pingAllServers() }
                        )
                    }
                    TvActionButton(
                        text = "新增",
                        icon = Icons.Default.Add,
                        focusRequester = if (servers.isEmpty()) entryFocus else addBtnFocus,
                        isPrimary = editingServerId == null,
                        compact = true,
                        onClick = { loadFormForServer(null) }
                    )
                }
            }

            LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (servers.isEmpty()) {
                    item {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(Color(0x12FFFFFF))
                                .padding(18.dp)
                        ) {
                            Text(
                                text = "暂未添加服务器。\n支持同时添加多个 Emby / Jellyfin 服并自动聚合观看记录。",
                                color = OneTvColors.TextMuted,
                                fontSize = 12.sp,
                                lineHeight = 19.sp
                            )
                        }
                    }
                } else {
                    itemsIndexed(servers, key = { _, it -> it.id }) { idx, srv ->
                        val isEditingThis = editingServerId == srv.id
                        val ping = latencies[srv.id]
                        TvFocusableBox(
                            onClick = { loadFormForServer(srv) },
                            focusRequester = if (idx == 0) entryFocus else null,
                            shape = RoundedCornerShape(12.dp),
                            focusScale = 1.02f,
                            backgroundColor = if (isEditingThis) Color(0x26FFFFFF) else Color(0x12FFFFFF),
                            focusedBackgroundColor = OneTvColors.FocusFill,
                            unfocusedBorderColor = if (isEditingThis) Color(0x44FFFFFF) else Color(0x14FFFFFF),
                            focusedBorderWidth = 0.dp,
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) { isFocused ->
                            val fg = if (isFocused) OneTvColors.FocusInk else Color.White
                            val sub = if (isFocused) Color(0xFF52525B) else OneTvColors.TextMuted
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Text(
                                            text = srv.name,
                                            color = fg,
                                            fontSize = 14.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        if (!isFocused) {
                                            SpecBadgePill(srv.type.displayLabel, OneTvColors.TextSecondary)
                                        }
                                    }
                                    Text(
                                        text = srv.baseUrl.removePrefix("http://").removePrefix("https://"),
                                        color = sub,
                                        fontSize = 11.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }

                                if (ping != null) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(6.dp)
                                                .clip(CircleShape)
                                                .background(
                                                    if (isFocused) OneTvColors.FocusInk else OneTvColors.StatusOnline
                                                )
                                        )
                                        Text(
                                            text = "${ping}ms",
                                            color = sub,
                                            fontSize = 11.sp
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Compact Phone Scan Card at bottom-left
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color(0xFF121216))
                    .border(1.dp, OneTvColors.GlassBorder, RoundedCornerShape(14.dp))
                    .padding(12.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (qrBitmap != null) {
                    Box(
                        modifier = Modifier
                            .size(66.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color.White)
                            .padding(4.dp)
                    ) {
                        Image(
                            bitmap = qrBitmap!!.asImageBitmap(),
                            contentDescription = "扫码快配",
                            modifier = Modifier.fillMaxSize()
                        )
                    }
                }
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text("手机扫码录入多服", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    Text(
                        text = portalUrl.ifBlank { "局域网快配就绪" },
                        color = OneTvColors.AccentGold,
                        fontSize = 11.sp,
                        maxLines = 1
                    )
                    TvActionButton(
                        text = "放大二维码",
                        icon = Icons.Default.QrCode2,
                        compact = true,
                        onClick = { viewModel.setQrModalVisible(true) }
                    )
                }
            }
        }

        // Right Column: Server Editor / Creator + Direct Stream Launcher
        LazyColumn(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .onKeyEvent { event ->
                    if (event.type == KeyEventType.KeyDown && event.key == Key.DirectionLeft) {
                        if (!focusManager.moveFocus(FocusDirection.Left)) {
                            if (!requestFocusSafely(entryFocus)) {
                                requestFocusSafely(addBtnFocus)
                            }
                        }
                        true
                    } else false
                },
            contentPadding = PaddingValues(bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp)
        ) {
            item {
                val editingSrv = editingServerId?.let { id -> servers.firstOrNull { it.id == id } }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(18.dp))
                        .background(Color(0xFF121216))
                        .border(1.dp, OneTvColors.GlassBorder, RoundedCornerShape(18.dp))
                        .padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = if (editingSrv != null) "编辑服务器 · ${editingSrv.name}" else "添加新媒体服务器",
                            color = Color.White,
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Bold
                        )

                        if (editingSrv != null) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                TvActionButton(
                                    text = "进入此服",
                                    compact = true,
                                    onClick = {
                                        viewModel.selectServerScope(editingSrv.id)
                                        viewModel.switchMainTab(NavTab.HOME)
                                    }
                                )
                                TvActionButton(
                                    text = "上移",
                                    icon = Icons.Default.ArrowUpward,
                                    compact = true,
                                    onClick = { viewModel.moveServerOrder(editingSrv.id, -1) }
                                )
                                TvActionButton(
                                    text = "下移",
                                    icon = Icons.Default.ArrowDownward,
                                    compact = true,
                                    onClick = { viewModel.moveServerOrder(editingSrv.id, 1) }
                                )
                                TvActionButton(
                                    text = "删除",
                                    icon = Icons.Default.Delete,
                                    compact = true,
                                    onClick = {
                                        viewModel.removeServer(editingSrv.id)
                                        loadFormForServer(null)
                                    }
                                )
                            }
                        }
                    }

                    // Server Protocol Pills
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ServerType.entries.forEachIndexed { idx, t ->
                            TvActionButton(
                                text = t.displayLabel,
                                focusRequester = if (idx == 0) firstRightEditorFocus else null,
                                compact = true,
                                isSelected = selectedType == t,
                                onClick = { selectedType = t }
                            )
                        }
                    }

                    if (selectedType == ServerType.LOCAL) {
                        Text(
                            text = "挂载电视盒子内部存储与外接 USB 移动硬盘中的 4K 原盘与视频文件。",
                            color = OneTvColors.TextSecondary,
                            fontSize = 13.sp
                        )
                        TvActionButton(
                            text = "挂载本地与 USB 存储",
                            isPrimary = true,
                            onClick = {
                                viewModel.saveWebDavOrSmbOrLocalServer(
                                    MediaServerConfig(
                                        id = editingServerId ?: "local_usb_storage",
                                        name = serverName.ifBlank { "本地与 USB 存储" },
                                        type = ServerType.LOCAL,
                                        baseUrl = "local://"
                                    )
                                )
                            }
                        )
                    } else {
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            TvField(
                                value = serverUrl,
                                onValueChange = { serverUrl = it },
                                label = when (selectedType) {
                                    ServerType.EMBY, ServerType.JELLYFIN -> "服务器地址与端口 (如 https://emby.example.com:8096)"
                                    ServerType.WEBDAV -> "WebDAV 地址 (如 http://192.168.1.10:5244/dav)"
                                    ServerType.SMB -> "SMB 主机 IP (如 192.168.1.10)"
                                    else -> "地址"
                                },
                                modifier = Modifier.weight(1.45f)
                            )
                            TvField(
                                value = serverName,
                                onValueChange = { serverName = it },
                                label = "服务器备注名 (多服区分)",
                                modifier = Modifier.weight(0.95f)
                            )
                        }

                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            TvField(
                                value = username,
                                onValueChange = { username = it },
                                label = "账号 / 用户名",
                                modifier = Modifier.weight(1f)
                            )
                            TvField(
                                value = password,
                                onValueChange = { password = it },
                                label = "密码 (无密码可留空)",
                                modifier = Modifier.weight(1f)
                            )
                            if (selectedType == ServerType.WEBDAV || selectedType == ServerType.SMB) {
                                TvField(
                                    value = shareOrRoot,
                                    onValueChange = { shareOrRoot = it },
                                    label = if (selectedType == ServerType.SMB) "共享目录名" else "路径",
                                    modifier = Modifier.weight(0.9f)
                                )
                            }
                        }

                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(14.dp)
                        ) {
                            TvActionButton(
                                text = if (editingSrv != null) "重新验证并保存修改" else "连接并添加服务器",
                                isPrimary = true,
                                onClick = {
                                    if (serverUrl.isBlank()) {
                                        statusText = "请填写服务器地址"
                                        return@TvActionButton
                                    }
                                    if (selectedType == ServerType.EMBY || selectedType == ServerType.JELLYFIN) {
                                        statusText = "正在连接验证..."
                                        viewModel.saveEmbyOrJellyfinServer(
                                            existingId = editingServerId,
                                            type = selectedType,
                                            remarkName = serverName.trim(),
                                            url = serverUrl.trim(),
                                            username = username.trim(),
                                            password = password
                                        ) { res ->
                                            statusText = res.fold(
                                                onSuccess = { srv ->
                                                    editingServerId = srv.id
                                                    "已成功保存：${srv.name}"
                                                },
                                                onFailure = { "连接失败：${it.message}" }
                                            )
                                        }
                                    } else {
                                        val id = editingServerId ?: UUID.randomUUID().toString()
                                        viewModel.saveWebDavOrSmbOrLocalServer(
                                            MediaServerConfig(
                                                id = id,
                                                name = serverName.ifBlank { selectedType.displayLabel },
                                                type = selectedType,
                                                baseUrl = serverUrl.trim(),
                                                username = username.trim(),
                                                password = password,
                                                shareName = if (selectedType == ServerType.SMB) shareOrRoot.trim('/') else "",
                                                rootPath = if (selectedType == ServerType.WEBDAV) shareOrRoot else "/"
                                            )
                                        )
                                        editingServerId = id
                                        statusText = "已保存 ${selectedType.displayLabel}"
                                    }
                                }
                            )

                            if (editingSrv != null) {
                                TvActionButton(
                                    text = "取消编辑",
                                    onClick = { loadFormForServer(null) }
                                )
                            }

                            if (statusText != null) {
                                Text(
                                    text = statusText!!,
                                    color = OneTvColors.AccentGold,
                                    fontSize = 13.sp
                                )
                            }
                        }
                    }
                }
            }

            // Direct Stream URL Box
            item {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(18.dp))
                        .background(Color(0xFF121216))
                        .border(1.dp, OneTvColors.GlassBorder, RoundedCornerShape(18.dp))
                        .padding(22.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text("网络直链播放", color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        TvField(
                            value = directPlayUrl,
                            onValueChange = { directPlayUrl = it },
                            label = "输入 HTTP / HTTPS / WebDAV 视频地址直接播放",
                            modifier = Modifier.weight(1f)
                        )
                        TvActionButton(
                            text = "播放",
                            icon = Icons.Default.PlayArrow,
                            isPrimary = true,
                            onClick = {
                                if (directPlayUrl.isNotBlank()) {
                                    viewModel.playDirectUrl("直链视频", directPlayUrl.trim())
                                }
                            }
                        )
                    }
                }
            }
        }
    }
}

private enum class SettingsSection(val title: String, val subtitle: String) {
    PLAYBACK_AV("画质与音频", "杜比模式、音频输出与安全区"),
    GENERAL("观影偏好", "跳过片头、连播与刮削"),
    APP_UPDATE("应用更新", "GitHub Release 在线升级"),
    ABOUT_DEVICE("设备信息", "硬件解码与自动保护状态")
}

/**
 * Clean Two-Pane Apple TV / Infuse style Settings Screen:
 * Only meaningful everyday TV choices are shown; low-level decoder, buffer, sampling,
 * refresh rate, HDR subtitle dimming, and error fallback are 100% automated.
 */
@Composable
fun DecoderSettingsScreen(
    viewModel: MainViewModel,
    topNavFocusRequester: FocusRequester? = null,
    contentEntryFocusRequester: FocusRequester? = null
) {
    val focusManager = LocalFocusManager.current
    val settings by viewModel.settingsStore.settings.collectAsState()
    val updateState by viewModel.updateState.collectAsState()
    val hwCaps = viewModel.playerController.hardwareCaps
    var selectedSection by remember {
        mutableStateOf(
            if (viewModel.updateState.value.hasUpdate) SettingsSection.APP_UPDATE else SettingsSection.PLAYBACK_AV
        )
    }
    var tmdbKeyDraft by remember(settings.tmdbApiKey) { mutableStateOf(settings.tmdbApiKey) }
    val localActiveCatFocus = remember { FocusRequester() }
    val activeCategoryFocus = contentEntryFocusRequester ?: localActiveCatFocus
    val firstRightSettingFocus = remember { FocusRequester() }

    Row(
        modifier = Modifier
            .fillMaxSize()
            .background(OneTvColors.BackgroundDeep)
            .padding(top = 84.dp, start = 48.dp, end = 48.dp, bottom = 28.dp)
            .escapeUpToTopNav(focusManager, topNavFocusRequester),
        horizontalArrangement = Arrangement.spacedBy(28.dp)
    ) {
        // Left Category Rail
        Column(
            modifier = Modifier
                .width(248.dp)
                .fillMaxHeight()
                .onKeyEvent { event ->
                    if (event.type == KeyEventType.KeyDown && event.key == Key.DirectionRight) {
                        if (!focusManager.moveFocus(FocusDirection.Right)) {
                            requestFocusSafely(firstRightSettingFocus)
                        }
                        true
                    } else false
                },
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = "设置",
                color = Color.White,
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(bottom = 6.dp)
            )
            SettingsSection.entries.forEach { sec ->
                val active = selectedSection == sec
                TvFocusableBox(
                    onClick = { selectedSection = sec },
                    focusRequester = if (active) activeCategoryFocus else null,
                    shape = RoundedCornerShape(12.dp),
                    focusScale = 1.02f,
                    backgroundColor = if (active) Color(0x26FFFFFF) else Color.Transparent,
                    focusedBackgroundColor = OneTvColors.FocusFill,
                    unfocusedBorderColor = if (active) Color(0x38FFFFFF) else Color.Transparent,
                    focusedBorderWidth = 0.dp,
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                    modifier = Modifier.fillMaxWidth()
                ) { isFocused ->
                    Column {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = sec.title,
                                color = if (isFocused) OneTvColors.FocusInk else Color.White,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            if (sec == SettingsSection.APP_UPDATE && updateState.hasUpdate) {
                                SpecBadgePill(
                                    text = "新版本",
                                    accentColor = if (isFocused) OneTvColors.FocusInk else OneTvColors.AccentGold,
                                    filled = !isFocused
                                )
                            }
                        }
                        Text(
                            text = sec.subtitle,
                            color = if (isFocused) Color(0xFF52525B) else OneTvColors.TextMuted,
                            fontSize = 11.sp
                        )
                    }
                }
            }
        }

        // Right Structured Settings List
        LazyColumn(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .clip(RoundedCornerShape(18.dp))
                .background(Color(0xFF121216))
                .border(1.dp, OneTvColors.GlassBorder, RoundedCornerShape(18.dp))
                .padding(26.dp)
                .onKeyEvent { event ->
                    if (event.type == KeyEventType.KeyDown && event.key == Key.DirectionLeft) {
                        if (!focusManager.moveFocus(FocusDirection.Left)) {
                            requestFocusSafely(activeCategoryFocus)
                        }
                        true
                    } else false
                },
            verticalArrangement = Arrangement.spacedBy(20.dp)
        ) {
            when (selectedSection) {
                SettingsSection.PLAYBACK_AV -> {
                    item {
                        val coreDvModes = listOf(
                            DvColorMode.AUTO_ADAPTIVE to "自动适配（推荐）",
                            DvColorMode.FORCE_SDR_TONEMAP to "SDR 柔和映射",
                            DvColorMode.FORCE_BASE_HEVC to "仅解基础层 HDR10"
                        )
                        SettingGroupBlock(
                            title = "杜比视界与 HDR 模式",
                            description = "推荐「自动适配」：按芯片与电视能力自动选择原生杜比、P7→P8.1、HDR10 直通或 GPU 3D-LUT 重塑，解码异常时自动逐级兜底"
                        ) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                coreDvModes.forEachIndexed { idx, (mode, label) ->
                                    val isSelected = settings.dvColorMode == mode ||
                                        (mode == DvColorMode.AUTO_ADAPTIVE && settings.dvColorMode !in listOf(DvColorMode.FORCE_SDR_TONEMAP, DvColorMode.FORCE_BASE_HEVC))
                                    TvActionButton(
                                        text = label,
                                        focusRequester = if (idx == 0) firstRightSettingFocus else null,
                                        compact = true,
                                        isSelected = isSelected,
                                        onClick = {
                                            viewModel.updatePlayerSettings(restartIfNeeded = true) {
                                                it.copy(dvColorMode = mode)
                                            }
                                        }
                                    )
                                }
                            }
                        }
                    }

                    item {
                        SettingGroupBlock(
                            title = "GPU 映射画面曝光",
                            description = "仅在使用 SDR 映射或无杜比授权盒子播放 P5 时生效；原生直通画质由电视原厂校准"
                        ) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                listOf(
                                    0.88f to "柔和暗房 (88%)",
                                    1.00f to "标准自然 (100%)",
                                    1.15f to "客厅提亮 (115%)"
                                ).forEach { (gain, label) ->
                                    TvActionButton(
                                        text = label,
                                        compact = true,
                                        isSelected = kotlin.math.abs(settings.toneExposureGain - gain) < 0.05f,
                                        onClick = {
                                            viewModel.updatePlayerSettings { it.copy(toneExposureGain = gain) }
                                        }
                                    )
                                }
                            }
                        }
                    }

                    item {
                        val coreAudioModes = listOf(
                            AudioPassthroughMode.PCM_DECODE,
                            AudioPassthroughMode.AUTO_HDMI,
                            AudioPassthroughMode.PCM_MULTICHANNEL
                        )
                        SettingGroupBlock(
                            title = "音频输出",
                            description = "默认「电视扬声器」全电视通用防静音；连回音壁/功放选源码直通，连接蓝牙耳机或异常时自动安全回落立体声"
                        ) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                coreAudioModes.forEach { mode ->
                                    val selected = settings.audioOutputMode == mode ||
                                        (mode == AudioPassthroughMode.AUTO_HDMI && settings.audioOutputMode == AudioPassthroughMode.FORCE_PASSTHROUGH)
                                    TvActionButton(
                                        text = mode.label,
                                        compact = true,
                                        isSelected = selected,
                                        onClick = {
                                            viewModel.updatePlayerSettings(restartIfNeeded = true) {
                                                it.copy(audioOutputMode = mode)
                                            }
                                        }
                                    )
                                }
                            }
                        }
                    }

                    item {
                        SettingGroupBlock(
                            title = "画面边缘安全区（防电视过扫描裁切）",
                            description = "若电视右上角时间或边缘文字被屏幕边框裁切，调至 2%–4% 即可完整收入可视区（不影响视频全屏）"
                        ) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                listOf(0 to "0% 关闭", 2 to "2% 轻微", 4 to "4% 标准", 6 to "6% 宽边距").forEach { (pct, label) ->
                                    TvActionButton(
                                        text = label,
                                        compact = true,
                                        isSelected = settings.overscanMarginPercent == pct,
                                        onClick = {
                                            viewModel.updatePlayerSettings { it.copy(overscanMarginPercent = pct) }
                                        }
                                    )
                                }
                            }
                        }
                    }
                }

                SettingsSection.GENERAL -> {
                    item {
                        SettingToggleRow(
                            title = "自动跳过剧集片头",
                            subtitle = "根据 Emby 章节标记或自定义片头时长自动跳过",
                            valueText = if (settings.autoSkipIntro) "开启" else "关闭",
                            focusRequester = firstRightSettingFocus,
                            onClick = {
                                viewModel.updatePlayerSettings { it.copy(autoSkipIntro = !it.autoSkipIntro) }
                            }
                        )
                    }

                    item {
                        SettingToggleRow(
                            title = "剧集自动连播下一集",
                            subtitle = "当前集播放完毕后无缝切换下一集",
                            valueText = if (settings.autoPlayNextEpisode) "开启" else "关闭",
                            onClick = {
                                viewModel.updatePlayerSettings { it.copy(autoPlayNextEpisode = !it.autoPlayNextEpisode) }
                            }
                        )
                    }

                    item {
                        SettingGroupBlock(
                            title = "TMDB API 密钥 (仅 WebDAV / SMB 需要)",
                            description = "Emby 与 Jellyfin 自带服务端海报与元数据，无需填写此项"
                        ) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                TvField(
                                    value = tmdbKeyDraft,
                                    onValueChange = { tmdbKeyDraft = it },
                                    label = "TMDB v3 API Key",
                                    modifier = Modifier.weight(1f)
                                )
                                TvActionButton(
                                    text = "保存",
                                    isPrimary = true,
                                    compact = true,
                                    onClick = {
                                        viewModel.updatePlayerSettings { it.copy(tmdbApiKey = tmdbKeyDraft.trim()) }
                                        viewModel.showToast("已保存 TMDB 密钥")
                                    }
                                )
                            }
                        }
                    }
                }

                SettingsSection.APP_UPDATE -> {
                    item {
                        val rel = updateState.latestRelease
                        val statusBadgeText = when (updateState.status) {
                            UpdateStatus.IDLE -> "尚未检查"
                            UpdateStatus.CHECKING -> "正在检查..."
                            UpdateStatus.UP_TO_DATE -> "已是最新"
                            UpdateStatus.AVAILABLE -> "发现新版本 ${rel?.tagName.orEmpty()}"
                            UpdateStatus.DOWNLOADING -> "下载中 ${(updateState.downloadProgress * 100f).toInt()}%"
                            UpdateStatus.READY_TO_INSTALL -> "安装包就绪"
                            UpdateStatus.ERROR -> "检查或下载异常"
                        }
                        val statusBadgeColor = when (updateState.status) {
                            UpdateStatus.UP_TO_DATE -> OneTvColors.StatusOnline
                            UpdateStatus.AVAILABLE, UpdateStatus.DOWNLOADING, UpdateStatus.READY_TO_INSTALL -> OneTvColors.AccentGold
                            UpdateStatus.ERROR -> OneTvColors.Danger
                            else -> OneTvColors.TextSecondary
                        }

                        SettingGroupBlock(
                            title = "OneTV 在线更新（GitHub Release）",
                            description = "每次启动自动静默检测 GitHub 正式版，随时可在此查看更新日志并一键覆盖升级"
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Text(
                                    text = "当前版本：v${updateState.currentVersionName} (Build ${updateState.currentVersionCode})",
                                    color = Color.White,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Medium
                                )
                                SpecBadgePill(
                                    text = statusBadgeText,
                                    accentColor = statusBadgeColor,
                                    filled = updateState.hasUpdate
                                )
                            }

                            if (rel != null) {
                                val sizeMb = if (rel.apkSizeBytes > 0L) {
                                    String.format("%.2f MB", rel.apkSizeBytes / (1024.0 * 1024.0))
                                } else "未知大小"
                                val dateStr = rel.publishedAt.take(10).ifBlank { "-" }
                                InfoLine("最新正式版", "${rel.title} (${rel.tagName})")
                                InfoLine("安装包信息", "${rel.apkName} · $sizeMb · 发布于 $dateStr")
                            }

                            if (updateState.status == UpdateStatus.DOWNLOADING) {
                                val dlMb = updateState.downloadedBytes / (1024.0 * 1024.0)
                                val totMb = updateState.totalBytes / (1024.0 * 1024.0)
                                val pct = (updateState.downloadProgress * 100f).toInt().coerceIn(0, 100)
                                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(
                                        text = if (totMb > 0.0) {
                                            String.format("正在下载安装包：%.2f MB / %.2f MB (%d%%)", dlMb, totMb, pct)
                                        } else {
                                            String.format("正在下载安装包：%.2f MB", dlMb)
                                        },
                                        color = OneTvColors.AccentGold,
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Medium
                                    )
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(6.dp)
                                            .clip(RoundedCornerShape(3.dp))
                                            .background(Color(0x28FFFFFF))
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth(updateState.downloadProgress.coerceIn(0.02f, 1f))
                                                .fillMaxHeight()
                                                .background(OneTvColors.AccentGold)
                                        )
                                    }
                                }
                            }

                            if (!updateState.errorMessage.isNullOrBlank()) {
                                Text(
                                    text = updateState.errorMessage!!,
                                    color = OneTvColors.Danger,
                                    fontSize = 13.sp
                                )
                            }

                            Row(
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                when (updateState.status) {
                                    UpdateStatus.AVAILABLE -> {
                                        TvActionButton(
                                            text = "立即下载并更新 (${rel?.tagName.orEmpty()})",
                                            icon = Icons.Default.SystemUpdate,
                                            isPrimary = true,
                                            focusRequester = firstRightSettingFocus,
                                            onClick = { viewModel.startDownloadOrInstallUpdate() }
                                        )
                                        TvActionButton(
                                            text = "重新检查",
                                            icon = Icons.Default.Refresh,
                                            onClick = { viewModel.checkForUpdates(userInitiated = true) }
                                        )
                                    }
                                    UpdateStatus.READY_TO_INSTALL -> {
                                        TvActionButton(
                                            text = "立即安装 (${rel?.tagName.orEmpty()})",
                                            icon = Icons.Default.SystemUpdate,
                                            isPrimary = true,
                                            focusRequester = firstRightSettingFocus,
                                            onClick = { viewModel.startDownloadOrInstallUpdate() }
                                        )
                                        TvActionButton(
                                            text = "重新检查",
                                            icon = Icons.Default.Refresh,
                                            onClick = { viewModel.checkForUpdates(userInitiated = true) }
                                        )
                                    }
                                    UpdateStatus.DOWNLOADING -> {
                                        TvActionButton(
                                            text = "取消下载",
                                            focusRequester = firstRightSettingFocus,
                                            onClick = { viewModel.cancelDownloadUpdate() }
                                        )
                                    }
                                    else -> {
                                        TvActionButton(
                                            text = if (updateState.status == UpdateStatus.CHECKING) "检查中..." else "检查更新",
                                            icon = Icons.Default.Refresh,
                                            isPrimary = true,
                                            focusRequester = firstRightSettingFocus,
                                            onClick = { viewModel.checkForUpdates(userInitiated = true) }
                                        )
                                        if (rel != null && updateState.status == UpdateStatus.ERROR) {
                                            TvActionButton(
                                                text = "重试下载",
                                                icon = Icons.Default.SystemUpdate,
                                                onClick = { viewModel.startDownloadOrInstallUpdate() }
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    val notes = updateState.latestRelease?.releaseNotes.orEmpty()
                    if (notes.isNotBlank()) {
                        item {
                            SettingGroupBlock(
                                title = "版本更新说明 (${updateState.latestRelease?.tagName.orEmpty()})",
                                description = "来源：github.com/lhp462/OneTV/releases"
                            ) {
                                Text(
                                    text = notes.take(1800),
                                    color = OneTvColors.TextSecondary,
                                    fontSize = 13.sp,
                                    lineHeight = 20.sp
                                )
                            }
                        }
                    }
                }

                SettingsSection.ABOUT_DEVICE -> {
                    item {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text("本机音视频硬件能力", color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                            InfoLine("设备型号", hwCaps.deviceModelTag)
                            InfoLine("显示输出支持", hwCaps.summaryText.substringAfter("·").trim())
                            InfoLine(
                                "OpenGL 图形能力",
                                if (hwCaps.supportsOpenGlEs3) "OpenGL ES 3.0+ (支持 GPU 3D-LUT 动态映射)" else "OpenGL ES 2.0 (自动启用硬解直通防闪退)"
                            )
                            InfoLine("HEVC 硬件解码器", hwCaps.hevcHardwareDecoderNames.joinToString().ifBlank { "系统默认" })
                            InfoLine(
                                "杜比视界策略",
                                if (hwCaps.isS905x3OrUncertifiedAmlogic) {
                                    "已识别无授权 Amlogic 芯片并自动拦截伪杜比解码器 (${hwCaps.ignoredFakeDvDecoders.joinToString().ifBlank { "保护已激活" }})"
                                } else {
                                    hwCaps.dvHardwareDecoderNames.joinToString().ifBlank { "自适应 GPU RPU 重塑" }
                                }
                            )
                            InfoLine(
                                "全自动兼容护航",
                                buildList {
                                    add("视频/杜比异常自动降级")
                                    add("蓝牙热切换防静音")
                                    add("HDR 字幕护眼柔光")
                                    add("OLED 暂停自动防烧屏")
                                    if (hwCaps.supportsSeamlessFrameRate) add("无缝帧率匹配 (AFR)")
                                    add("局域网自签 HTTPS & 弱网自动重连")
                                }.joinToString(" · ")
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingGroupBlock(
    title: String,
    description: String,
    content: @Composable () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(Color(0x10FFFFFF))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            Text(description, color = OneTvColors.TextMuted, fontSize = 12.sp)
        }
        content()
    }
}

@Composable
private fun SettingToggleRow(
    title: String,
    subtitle: String,
    valueText: String,
    focusRequester: FocusRequester? = null,
    onClick: () -> Unit
) {
    TvFocusableBox(
        onClick = onClick,
        focusRequester = focusRequester,
        shape = RoundedCornerShape(12.dp),
        focusScale = 1.015f,
        backgroundColor = Color(0x10FFFFFF),
        focusedBackgroundColor = OneTvColors.FocusFill,
        unfocusedBorderColor = Color.Transparent,
        focusedBorderWidth = 0.dp,
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
        modifier = Modifier.fillMaxWidth()
    ) { isFocused ->
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    color = if (isFocused) OneTvColors.FocusInk else Color.White,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = subtitle,
                    color = if (isFocused) Color(0xFF52525B) else OneTvColors.TextMuted,
                    fontSize = 12.sp
                )
            }
            Text(
                text = valueText,
                color = if (isFocused) OneTvColors.FocusInk else OneTvColors.AccentGold,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold
            )
        }
    }
}

@Composable
private fun InfoLine(label: String, value: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(Color(0x10FFFFFF))
            .padding(horizontal = 14.dp, vertical = 11.dp),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(label, color = OneTvColors.TextMuted, fontSize = 13.sp, modifier = Modifier.width(150.dp))
        Text(value, color = Color(0xFFE4E4E7), fontSize = 13.sp, modifier = Modifier.weight(1f))
    }
}

/**
 * TV D-Pad Safe Input Box:
 * - While navigating with D-Pad arrows, behaves like a crisp TvFocusableBox (zero accidental keyboard pop-ups, zero cursor traps!).
 * - Pressing OK / Enter activates inline text editing and opens the system keyboard; Back or Done exits editing back to D-Pad navigation.
 */
@Composable
private fun TvField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier
) {
    var isEditing by remember { mutableStateOf(false) }
    var hadEdited by remember { mutableStateOf(false) }
    val boxFocusRequester = remember { FocusRequester() }
    val editFocusRequester = remember { FocusRequester() }
    val keyboardController = LocalSoftwareKeyboardController.current

    BackHandler(enabled = isEditing) {
        isEditing = false
        keyboardController?.hide()
    }

    LaunchedEffect(isEditing) {
        delay(50L)
        if (isEditing) {
            hadEdited = true
            requestFocusSafely(editFocusRequester)
            keyboardController?.show()
        } else if (hadEdited) {
            requestFocusSafely(boxFocusRequester)
        }
    }

    if (isEditing) {
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            label = { Text(label, fontSize = 12.sp) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(
                onDone = {
                    isEditing = false
                    keyboardController?.hide()
                }
            ),
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = Color.White,
                unfocusedBorderColor = OneTvColors.GlassBorder,
                focusedTextColor = Color.White,
                unfocusedTextColor = Color.White,
                focusedLabelColor = Color.White,
                unfocusedLabelColor = OneTvColors.TextMuted
            ),
            modifier = modifier.focusRequester(editFocusRequester)
        )
    } else {
        TvFocusableBox(
            onClick = { isEditing = true },
            focusRequester = boxFocusRequester,
            shape = RoundedCornerShape(10.dp),
            focusScale = 1.015f,
            backgroundColor = Color(0x16FFFFFF),
            focusedBackgroundColor = Color(0x28FFFFFF),
            unfocusedBorderColor = OneTvColors.GlassBorder,
            focusedBorderColor = Color.White,
            focusedBorderWidth = 1.5.dp,
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
            modifier = modifier
        ) { isFocused ->
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = label,
                        color = if (isFocused) Color.White else OneTvColors.TextMuted,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    if (isFocused) {
                        Text(
                            text = "确定键编辑",
                            color = OneTvColors.AccentGold,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }
                Text(
                    text = value.ifBlank { "未填写" },
                    color = if (value.isBlank()) OneTvColors.TextMuted else Color.White,
                    fontSize = 13.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}
