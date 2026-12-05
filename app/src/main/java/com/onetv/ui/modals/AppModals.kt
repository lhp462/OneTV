package com.onetv.ui.modals

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.onetv.model.MediaServerConfig
import com.onetv.model.SERVER_SCOPE_ALL
import com.onetv.ui.MainViewModel
import com.onetv.ui.common.AppIcons
import com.onetv.ui.components.SpecBadgePill
import com.onetv.ui.components.TvActionButton
import com.onetv.ui.components.TvFocusableBox
import com.onetv.ui.theme.OneTvColors
import kotlinx.coroutines.delay

@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun ServerSwitcherModal(
    servers: List<MediaServerConfig>,
    selectedScope: String,
    latenciesMs: Map<String, Long?>,
    onSelectScope: (String) -> Unit,
    onManageServers: () -> Unit,
    onDismiss: () -> Unit
) {
    val firstFocus = remember { FocusRequester() }
    val manageFocus = remember { FocusRequester() }
    BackHandler(onBack = onDismiss)
    LaunchedEffect(servers.isEmpty()) {
        delay(60L)
        if (servers.isEmpty()) {
            runCatching { manageFocus.requestFocus() }
        } else {
            runCatching { firstFocus.requestFocus() }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xB8000000))
            .onPreviewKeyEvent { event ->
                if (event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
                    onDismiss()
                    true
                } else false
            }
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onDismiss
            ),
        contentAlignment = Alignment.Center
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 520.dp)
                .fillMaxWidth(0.92f)
                .focusProperties { exit = { FocusRequester.Cancel } }
                .clip(RoundedCornerShape(20.dp))
                .background(Color(0xF5141418))
                .border(1.dp, Color(0x24FFFFFF), RoundedCornerShape(20.dp))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {}
                )
                .padding(26.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "切换媒体服务器",
                        color = Color.White,
                        fontSize = 19.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "支持多 Emby 聚合浏览或单独进入指定服务器",
                        color = OneTvColors.TextMuted,
                        fontSize = 12.sp
                    )
                }
                TvActionButton(
                    text = "管理 / 添加",
                    icon = Icons.Default.Add,
                    focusRequester = manageFocus,
                    compact = true,
                    onClick = onManageServers
                )
            }

            if (servers.isEmpty()) {
                Text(
                    text = "尚未添加任何媒体服务器，请点击右上角「管理 / 添加」或使用手机扫码添加。",
                    color = OneTvColors.TextSecondary,
                    fontSize = 13.sp,
                    modifier = Modifier.padding(vertical = 12.dp)
                )
            } else {
                LazyColumn(
                    modifier = Modifier.heightIn(max = 360.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (servers.size > 1) {
                        item(key = SERVER_SCOPE_ALL, contentType = "server_scope") {
                            val isAllSelected = selectedScope == SERVER_SCOPE_ALL
                            ServerChoiceRow(
                                title = "全部服务器聚合 (${servers.size})",
                                subtitle = "合并展示所有 Emby / 媒体源的播放记录与最新入库",
                                badge = "聚合",
                                latencyMs = null,
                                isSelected = isAllSelected,
                                focusRequester = firstFocus,
                                onClick = { onSelectScope(SERVER_SCOPE_ALL) }
                            )
                        }
                    }

                    items(servers, key = { it.id }, contentType = { "server_row" }) { srv ->
                        val selected = selectedScope == srv.id
                        val hostInfo = remember(srv.baseUrl, srv.username) {
                            val host = srv.baseUrl.removePrefix("http://").removePrefix("https://")
                            if (srv.username.isNotBlank()) "$host · ${srv.username}" else host
                        }
                        ServerChoiceRow(
                            title = srv.name,
                            subtitle = hostInfo,
                            badge = srv.type.displayLabel,
                            latencyMs = latenciesMs[srv.id],
                            isSelected = selected,
                            focusRequester = if (servers.size == 1) firstFocus else null,
                            onClick = { onSelectScope(srv.id) }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ServerChoiceRow(
    title: String,
    subtitle: String,
    badge: String,
    latencyMs: Long?,
    isSelected: Boolean,
    focusRequester: FocusRequester?,
    onClick: () -> Unit
) {
    TvFocusableBox(
        onClick = onClick,
        focusRequester = focusRequester,
        shape = RoundedCornerShape(12.dp),
        focusScale = 1.02f,
        backgroundColor = if (isSelected) Color(0x24FFFFFF) else Color(0x10FFFFFF),
        focusedBackgroundColor = OneTvColors.FocusFill,
        unfocusedBorderColor = if (isSelected) Color(0x40FFFFFF) else Color(0x12FFFFFF),
        focusedBorderWidth = 0.dp,
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        modifier = Modifier.fillMaxWidth()
    ) { isFocused ->
        val primaryColor = if (isFocused) OneTvColors.FocusInk else Color.White
        val subColor = if (isFocused) Color(0xFF52525B) else OneTvColors.TextMuted

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.weight(1f)
            ) {
                Icon(
                    imageVector = AppIcons.Dns,
                    contentDescription = null,
                    tint = primaryColor,
                    modifier = Modifier.size(18.dp)
                )
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = title,
                            color = primaryColor,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (!isFocused) {
                            SpecBadgePill(badge, OneTvColors.TextSecondary)
                        }
                    }
                    Text(
                        text = subtitle,
                        color = subColor,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (latencyMs != null) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(6.dp)
                                .clip(CircleShape)
                                .background(
                                    if (latencyMs < 250L) OneTvColors.StatusOnline else OneTvColors.AccentGold
                                )
                        )
                        Text(
                            text = "${latencyMs}ms",
                            color = subColor,
                            fontSize = 11.sp
                        )
                    }
                }
                if (isSelected) {
                    Icon(
                        imageVector = Icons.Default.Check,
                        contentDescription = null,
                        tint = primaryColor,
                        modifier = Modifier.size(17.dp)
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun QrQuickConnectModal(
    viewModel: MainViewModel,
    onDismiss: () -> Unit
) {
    val portalUrl by viewModel.portalUrl.collectAsState()
    val qrBitmap by viewModel.portalQrBitmap.collectAsState()
    val closeFocus = remember { FocusRequester() }

    LaunchedEffect(Unit) {
        delay(60L)
        runCatching { closeFocus.requestFocus() }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xB8000000))
            .onPreviewKeyEvent { event ->
                if (event.type == KeyEventType.KeyDown) {
                    when (event.key) {
                        Key.Escape -> {
                            onDismiss()
                            return@onPreviewKeyEvent true
                        }
                        Key.DirectionUp, Key.DirectionDown, Key.DirectionLeft, Key.DirectionRight -> {
                            // Keep focus locked on the modal's Close button so D-Pad never leaks to background screen
                            runCatching { closeFocus.requestFocus() }
                            return@onPreviewKeyEvent true
                        }
                    }
                }
                false
            }
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onDismiss
            ),
        contentAlignment = Alignment.Center
    ) {
        Row(
            modifier = Modifier
                .widthIn(max = 660.dp)
                .fillMaxWidth(0.92f)
                .focusProperties { exit = { FocusRequester.Cancel } }
                .clip(RoundedCornerShape(22.dp))
                .background(Color(0xF5141418))
                .border(1.dp, Color(0x24FFFFFF), RoundedCornerShape(22.dp))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {}
                )
                .padding(28.dp),
            horizontalArrangement = Arrangement.spacedBy(28.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(196.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color.White)
                    .padding(10.dp),
                contentAlignment = Alignment.Center
            ) {
                val qrImg = remember(qrBitmap) { qrBitmap?.asImageBitmap() }
                if (qrImg != null) {
                    Image(
                        bitmap = qrImg,
                        contentDescription = "扫码快配",
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "手机扫码快配与空投",
                    color = Color.White,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = portalUrl.ifBlank { "正在获取局域网地址..." },
                    color = OneTvColors.AccentGold,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = "手机连接同一 Wi-Fi 后扫码，可在网页端快速录入多个 Emby / Jellyfin / WebDAV 账号、推送 4K 视频直链或上传外挂字幕。",
                    color = OneTvColors.TextSecondary,
                    fontSize = 13.sp,
                    lineHeight = 20.sp
                )
                Spacer(Modifier.height(4.dp))
                TvActionButton(
                    text = "关闭",
                    focusRequester = closeFocus,
                    compact = true,
                    onClick = onDismiss
                )
            }
        }
    }
}
