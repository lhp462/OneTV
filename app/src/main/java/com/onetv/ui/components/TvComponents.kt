package com.onetv.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.onetv.model.AudioStreamSpec
import com.onetv.model.DynamicRangeType
import com.onetv.model.MediaItemModel
import com.onetv.model.MediaLibraryView
import com.onetv.model.VideoStreamSpec
import com.onetv.ui.common.AppIcons
import com.onetv.ui.theme.OneTvColors
import com.onetv.ui.theme.LocalBrowsingStyle
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

@Composable
fun TvFocusableBox(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    focusRequester: FocusRequester? = null,
    onFocused: (() -> Unit)? = null,
    onFocusStateChanged: ((Boolean) -> Unit)? = null,
    shape: Shape = RoundedCornerShape(12.dp),
    focusScale: Float = 1.05f,
    backgroundColor: Color = OneTvColors.GlassSurface,
    focusedBackgroundColor: Color = Color(0xFF222227),
    unfocusedBorderColor: Color = OneTvColors.GlassBorder,
    unfocusedBorderWidth: Dp = 1.dp,
    focusedBorderColor: Color = OneTvColors.FocusRing,
    focusedBorderWidth: Dp = 2.dp,
    contentPadding: PaddingValues = PaddingValues(0.dp),
    content: @Composable (isFocused: Boolean) -> Unit
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    var armedByKeyDown by remember { mutableStateOf(false) }

    // Read animated scale & background color ONLY inside graphicsLayer / drawBehind -> ZERO recompositions per animation frame!
    val scaleState = animateFloatAsState(
        targetValue = if (isFocused) focusScale else 1f,
        animationSpec = spring(
            dampingRatio = 0.82f,
            stiffness = Spring.StiffnessMedium
        ),
        label = "tvSpringScale"
    )

    val animatedBgState = animateColorAsState(
        targetValue = if (isFocused) focusedBackgroundColor else backgroundColor,
        animationSpec = tween(durationMillis = 120),
        label = "tvBgColor"
    )

    var lastReportedFocus by remember { mutableStateOf(false) }

    val borderStroke = when {
        isFocused -> if (focusedBorderWidth > 0.dp) BorderStroke(focusedBorderWidth, focusedBorderColor) else null
        unfocusedBorderColor.alpha > 0f && unfocusedBorderWidth > 0.dp -> BorderStroke(unfocusedBorderWidth, unfocusedBorderColor)
        else -> null
    }

    val focusReqModifier = if (focusRequester != null) {
        Modifier.focusRequester(focusRequester)
    } else {
        Modifier
    }

    val borderModifier = if (borderStroke != null) {
        Modifier.border(borderStroke, shape)
    } else {
        Modifier
    }

    Box(
        modifier = modifier
            .zIndex(if (isFocused) 4f else 0f)
            .graphicsLayer {
                val s = scaleState.value
                scaleX = s
                scaleY = s
            }
            .clip(shape)
            .drawBehind { drawRect(animatedBgState.value) }
            .then(borderModifier)
            .then(focusReqModifier)
            .onFocusChanged { state ->
                val nowFocused = state.isFocused
                if (nowFocused != lastReportedFocus) {
                    lastReportedFocus = nowFocused
                    onFocusStateChanged?.invoke(nowFocused)
                    if (nowFocused) {
                        onFocused?.invoke()
                    } else {
                        armedByKeyDown = false
                    }
                }
            }
            .onKeyEvent { event ->
                val isConfirmKey = event.key == Key.DirectionCenter ||
                    event.key == Key.Enter ||
                    event.key == Key.NumPadEnter ||
                    event.key == Key.ButtonA
                if (!isConfirmKey) return@onKeyEvent false

                when (event.type) {
                    KeyEventType.KeyDown -> {
                        armedByKeyDown = true
                        true
                    }
                    KeyEventType.KeyUp -> {
                        if (armedByKeyDown) {
                            armedByKeyDown = false
                            onClick()
                            true
                        } else {
                            false
                        }
                    }
                    else -> false
                }
            }
            // Single FocusTargetNode via clickable (handles D-Pad focus, TalkBack Role.Button, and pointer taps)
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                role = Role.Button,
                onClick = onClick
            )
            .padding(contentPadding)
    ) {
        content(isFocused)
    }
}

@OptIn(ExperimentalFoundationApi::class)
fun Modifier.bringCardIntoViewOnFocus(
    cardFocused: Boolean,
    extraTopDp: Dp = 10.dp,
    extraBottomDp: Dp = 16.dp,
    extraHorizontalDp: Dp = 34.dp
): Modifier = composed {
    val bringIntoViewRequester = remember { BringIntoViewRequester() }
    var cardSize by remember { mutableStateOf(IntSize.Zero) }
    val density = LocalDensity.current
    val extraTopPx = with(density) { extraTopDp.toPx() }
    val extraBottomPx = with(density) { extraBottomDp.toPx() }
    val extraHorizontalPx = with(density) { extraHorizontalDp.toPx() }

    LaunchedEffect(cardFocused) {
        if (cardFocused) {
            withFrameNanos { }
            val rect = if (cardSize.width > 0 && cardSize.height > 0) {
                Rect(
                    left = -extraHorizontalPx,
                    top = -extraTopPx,
                    right = cardSize.width.toFloat() + extraHorizontalPx,
                    bottom = cardSize.height.toFloat() + extraBottomPx
                )
            } else null
            runCatching { bringIntoViewRequester.bringIntoView(rect) }
        }
    }

    this
        .onSizeChanged { cardSize = it }
        .bringIntoViewRequester(bringIntoViewRequester)
}

/**
 * Smoothly fades the start/end edges of a horizontal LazyRow ONLY when more items exist
 * in that direction, eliminating hard clip cuts while keeping focused edge items 100% crisp.
 */
fun Modifier.tvHorizontalScrollEdgeFade(
    listState: LazyListState,
    fadeWidth: Dp = 22.dp
): Modifier = composed {
    if (LocalBrowsingStyle.current.smooth) return@composed this
    val showStartFade by remember(listState) {
        derivedStateOf { listState.canScrollBackward }
    }
    val showEndFade by remember(listState) {
        derivedStateOf { listState.canScrollForward }
    }
    val startAlphaState = animateFloatAsState(
        targetValue = if (showStartFade) 1f else 0f,
        animationSpec = tween(durationMillis = 160),
        label = "tv_h_edge_fade_start"
    )
    val endAlphaState = animateFloatAsState(
        targetValue = if (showEndFade) 1f else 0f,
        animationSpec = tween(durationMillis = 160),
        label = "tv_h_edge_fade_end"
    )

    this
        .graphicsLayer {
            compositingStrategy = if (startAlphaState.value > 0.005f || endAlphaState.value > 0.005f) {
                CompositingStrategy.Offscreen
            } else {
                CompositingStrategy.Auto
            }
        }
        .drawWithContent {
            drawContent()
            val startAlpha = startAlphaState.value
            val endAlpha = endAlphaState.value
            val fadePx = fadeWidth.toPx().coerceAtMost(size.width * 0.2f)
            if (fadePx > 1f) {
                if (startAlpha > 0.005f) {
                    drawRect(
                        brush = Brush.horizontalGradient(
                            colors = listOf(
                                Color.Black.copy(alpha = 1f - startAlpha),
                                Color.Black
                            ),
                            startX = 0f,
                            endX = fadePx
                        ),
                        topLeft = Offset.Zero,
                        size = Size(fadePx, size.height),
                        blendMode = BlendMode.DstIn
                    )
                }
                if (endAlpha > 0.005f) {
                    drawRect(
                        brush = Brush.horizontalGradient(
                            colors = listOf(
                                Color.Black,
                                Color.Black.copy(alpha = 1f - endAlpha)
                            ),
                            startX = size.width - fadePx,
                            endX = size.width
                        ),
                        topLeft = Offset(size.width - fadePx, 0f),
                        size = Size(fadePx, size.height),
                        blendMode = BlendMode.DstIn
                    )
                }
            }
        }
}

/**
 * Smoothly fades the top edge of a vertical LazyColumn beneath the floating top nav bar
 * once scrolled downward, preventing section titles and cards from being sliced harshly.
 */
fun Modifier.tvTopScrollEdgeFade(
    listState: LazyListState,
    fadeHeight: Dp = 28.dp
): Modifier = composed {
    if (LocalBrowsingStyle.current.smooth) return@composed this
    val showTopFade by remember(listState) {
        derivedStateOf { listState.canScrollBackward }
    }
    val topAlphaState = animateFloatAsState(
        targetValue = if (showTopFade) 1f else 0f,
        animationSpec = tween(durationMillis = 160),
        label = "tv_v_edge_fade_top"
    )

    this
        .graphicsLayer {
            compositingStrategy = if (topAlphaState.value > 0.005f) {
                CompositingStrategy.Offscreen
            } else {
                CompositingStrategy.Auto
            }
        }
        .drawWithContent {
            drawContent()
            val topAlpha = topAlphaState.value
            val fadePx = fadeHeight.toPx().coerceAtMost(size.height * 0.15f)
            if (topAlpha > 0.005f && fadePx > 1f) {
                drawRect(
                    brush = Brush.verticalGradient(
                        colors = listOf(
                            Color.Black.copy(alpha = 1f - topAlpha),
                            Color.Black
                        ),
                        startY = 0f,
                        endY = fadePx
                    ),
                    topLeft = Offset.Zero,
                    size = Size(size.width, fadePx),
                    blendMode = BlendMode.DstIn
                )
            }
        }
}

/**
 * Apple tvOS / Infuse style action pill:
 * - Focused: Crisp Solid White (#F4F4F5) fill with Deep Ink (#09090B) text (EXCLUSIVE to actual focus!).
 * - Primary (unfocused): Warm cinema-amber frosted glass pill with subtle gold rim so primary CTA
 *   stands out clearly without EVER mimicking the solid-white focused state.
 * - Selected (unfocused): Frosted charcoal pill with subtle ring.
 * - Idle: Quiet smoked glass pill.
 */
@Composable
fun TvActionButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    focusRequester: FocusRequester? = null,
    icon: ImageVector? = null,
    isPrimary: Boolean = false,
    isSelected: Boolean = false,
    compact: Boolean = false
) {
    val bg = when {
        isPrimary -> Color(0x28F59E0B)
        isSelected -> Color(0x2EFFFFFF)
        else -> Color(0x16FFFFFF)
    }
    val unfocusedBorder = when {
        isPrimary -> Color(0x8CF59E0B)
        isSelected -> Color(0x52FFFFFF)
        else -> Color(0x14FFFFFF)
    }

    var btnFocused by remember { mutableStateOf(false) }

    TvFocusableBox(
        onClick = onClick,
        modifier = modifier.bringCardIntoViewOnFocus(
            cardFocused = btnFocused,
            extraTopDp = 4.dp,
            extraBottomDp = 4.dp,
            extraHorizontalDp = 18.dp
        ),
        focusRequester = focusRequester,
        onFocusStateChanged = { btnFocused = it },
        shape = RoundedCornerShape(50),
        focusScale = 1.04f,
        backgroundColor = bg,
        focusedBackgroundColor = OneTvColors.FocusFill,
        unfocusedBorderColor = unfocusedBorder,
        unfocusedBorderWidth = if (isPrimary) 1.2.dp else 1.dp,
        focusedBorderColor = Color.White,
        focusedBorderWidth = 0.dp,
        contentPadding = if (compact) {
            PaddingValues(horizontal = 14.dp, vertical = 7.dp)
        } else {
            PaddingValues(horizontal = 20.dp, vertical = 10.dp)
        }
    ) { isFocused ->
        val contentTint = when {
            isFocused -> OneTvColors.FocusInk
            isPrimary -> Color(0xFFFEF3C7)
            isSelected -> Color.White
            else -> Color(0xFFE4E4E7)
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp)
        ) {
            if (icon != null || isSelected) {
                Icon(
                    imageVector = if (isSelected) Icons.Default.Check else requireNotNull(icon),
                    contentDescription = null,
                    tint = contentTint,
                    modifier = Modifier.size(if (compact) 15.dp else 17.dp)
                )
            }
            Text(
                text = text,
                color = contentTint,
                fontSize = if (compact) 12.sp else 14.sp,
                fontWeight = if (isFocused || isPrimary || isSelected) FontWeight.SemiBold else FontWeight.Medium,
                maxLines = 1
            )
        }
    }
}

@Composable
fun SpecBadgePill(
    text: String,
    accentColor: Color = Color(0xFFE4E4E7),
    filled: Boolean = false
) {
    if (text.isBlank()) return
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(5.dp))
            .background(if (filled) Color(0x22FFFFFF) else Color(0x16FFFFFF))
            .border(0.8.dp, Color(0x24FFFFFF), RoundedCornerShape(5.dp))
            .padding(horizontal = 7.dp, vertical = 2.dp)
    ) {
        Text(
            text = text,
            color = accentColor,
            fontSize = 10.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 0.3.sp
        )
    }
}

@Composable
fun MediaSpecBadgesRow(
    videoSpec: VideoStreamSpec,
    audioSpec: AudioStreamSpec?,
    serverName: String = "",
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (serverName.isNotBlank()) {
            SpecBadgePill(serverName, Color(0xFFF4F4F5), filled = true)
        }
        if (videoSpec.resolutionBadge.isNotBlank()) {
            SpecBadgePill(videoSpec.resolutionBadge, Color(0xFFF4F4F5), filled = true)
        }
        when (videoSpec.dynamicRange) {
            DynamicRangeType.DOLBY_VISION_P5,
            DynamicRangeType.DOLBY_VISION_P7,
            DynamicRangeType.DOLBY_VISION_P8,
            DynamicRangeType.DOLBY_VISION -> {
                SpecBadgePill(videoSpec.dynamicRange.badge, OneTvColors.AccentGold, filled = true)
            }
            DynamicRangeType.HDR10_PLUS,
            DynamicRangeType.HDR10,
            DynamicRangeType.HLG -> {
                SpecBadgePill(videoSpec.dynamicRange.badge, Color(0xFFE4E4E7), filled = true)
            }
            DynamicRangeType.SDR -> Unit
        }
        if (videoSpec.codecBadge.isNotBlank()) {
            SpecBadgePill(videoSpec.codecBadge, OneTvColors.TextSecondary)
        }
        if (audioSpec != null && audioSpec.displayBadge.isNotBlank()) {
            SpecBadgePill(audioSpec.displayBadge, OneTvColors.TextSecondary)
        }
        if (videoSpec.bitrateBps >= 1_000_000L) {
            SpecBadgePill(
                String.format("%.1f Mbps", videoSpec.bitrateBps / 1_000_000.0),
                OneTvColors.TextMuted
            )
        }
    }
}

@Composable
fun TvPosterCard(
    item: MediaItemModel,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    focusRequester: FocusRequester? = null,
    onFocused: (() -> Unit)? = null,
    showServerTag: Boolean = false,
    width: Dp = 152.dp
) {
    var cardFocused by remember { mutableStateOf(false) }
    val density = LocalDensity.current
    val decodeW = with(density) { width.toPx().roundToInt().coerceIn(220, 480) }
    val decodeH = (decodeW * 3 / 2).coerceIn(330, 720)
    val a11yLabel = remember(item.title, item.productionYear, item.videoSpec.dynamicRange) {
        buildString {
            append(item.title)
            item.productionYear?.let { append("，").append(it).append("年") }
            if (item.videoSpec.dynamicRange != DynamicRangeType.SDR) {
                append("，").append(item.videoSpec.dynamicRange.badge)
            }
        }
    }

    Column(
        modifier = modifier
            .width(width)
            .bringCardIntoViewOnFocus(
                cardFocused = cardFocused,
                extraTopDp = 12.dp,
                extraBottomDp = 20.dp,
                extraHorizontalDp = 34.dp
            )
            .padding(vertical = 6.dp)
    ) {
        TvFocusableBox(
            onClick = onClick,
            focusRequester = focusRequester,
            onFocused = { onFocused?.invoke() },
            onFocusStateChanged = { cardFocused = it },
            shape = RoundedCornerShape(12.dp),
            focusScale = 1.06f,
            backgroundColor = Color(0xFF16161A),
            focusedBackgroundColor = Color(0xFF1E1E24),
            unfocusedBorderColor = Color(0x10FFFFFF),
            focusedBorderColor = Color.White,
            focusedBorderWidth = 2.dp,
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(2f / 3f)
                .semantics { contentDescription = a11yLabel }
        ) { _ ->
            Box(modifier = Modifier.fillMaxSize()) {
                if (!item.posterUrl.isNullOrBlank()) {
                    val appCtx = LocalContext.current.applicationContext
                    val posterRequest = remember(item.posterUrl, decodeW, decodeH) {
                        ImageRequest.Builder(appCtx)
                            .data(item.posterUrl)
                            .size(decodeW, decodeH)
                            .allowRgb565(true)
                            .build()
                    }
                    AsyncImage(
                        model = posterRequest,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(Color(0xFF18181C)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = AppIcons.Movie,
                            contentDescription = null,
                            tint = OneTvColors.TextMuted,
                            modifier = Modifier.size(36.dp)
                        )
                    }
                }

                // Restrained top micro-tags (only Server tag when multi-Emby + HDR/DoVi badge)
                val range = item.videoSpec.dynamicRange
                val hasServerTag = showServerTag && item.serverName.isNotBlank()
                if (hasServerTag || range != DynamicRangeType.SDR || item.isPlayed) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(7.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (hasServerTag) {
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(4.dp))
                                    .background(Color(0xBF09090B))
                                    .padding(horizontal = 5.dp, vertical = 2.dp)
                            ) {
                                Text(
                                    text = item.serverName.take(8),
                                    color = Color(0xFFE4E4E7),
                                    fontSize = 9.sp,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1
                                )
                            }
                        } else {
                            Spacer(Modifier.width(1.dp))
                        }

                        if (range != DynamicRangeType.SDR) {
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(4.dp))
                                    .background(Color(0xCC09090B))
                                    .padding(horizontal = 5.dp, vertical = 2.dp)
                            ) {
                                Text(
                                    text = range.badge,
                                    color = if (range.name.startsWith("DOLBY")) OneTvColors.AccentGold else Color(0xFFE4E4E7),
                                    fontSize = 9.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        } else if (item.isPlayed) {
                            Box(
                                modifier = Modifier
                                    .size(18.dp)
                                    .clip(CircleShape)
                                    .background(Color(0xCC09090B)),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Check,
                                    contentDescription = null,
                                    tint = Color.White,
                                    modifier = Modifier.size(11.dp)
                                )
                            }
                        }
                    }
                }

                if (item.playedPercentage > 1f && item.playedPercentage < 98f) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .height(3.dp)
                            .background(Color(0x88000000))
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth((item.playedPercentage / 100f).coerceIn(0.05f, 1f))
                                .height(3.dp)
                                .background(OneTvColors.AccentGold)
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(8.dp))
        Text(
            text = item.title,
            color = if (cardFocused) Color.White else Color(0xFFE4E4E7),
            fontSize = 13.sp,
            fontWeight = if (cardFocused) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            val yearOrSub = item.productionYear?.toString()
                ?: item.seriesName
                ?: item.videoSpec.resolutionBadge
            if (yearOrSub.isNotBlank()) {
                Text(
                    text = yearOrSub,
                    color = OneTvColors.TextMuted,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (item.communityRating != null && item.communityRating > 0f) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Default.Star,
                        contentDescription = null,
                        tint = OneTvColors.AccentGold,
                        modifier = Modifier.size(10.dp)
                    )
                    Spacer(Modifier.width(2.dp))
                    Text(
                        text = String.format("%.1f", item.communityRating),
                        color = OneTvColors.TextSecondary,
                        fontSize = 11.sp
                    )
                }
            }
        }
    }
}

@Composable
fun TvLandscapeCard(
    item: MediaItemModel,
    onClick: () -> Unit,
    focusRequester: FocusRequester? = null,
    onFocused: (() -> Unit)? = null,
    showServerTag: Boolean = true,
    width: Dp = 256.dp,
    titleOverride: String? = null,
    subtitleOverride: String? = null,
    episodeCodeOverride: String? = null,
    highlightBadgeText: String? = null,
    isHighlighted: Boolean = false
) {
    var cardFocused by remember { mutableStateOf(false) }
    val density = LocalDensity.current
    val decodeW = with(density) { width.toPx().roundToInt().coerceIn(360, 720) }
    val decodeH = (decodeW * 9 / 16).coerceIn(202, 405)

    Column(
        modifier = Modifier
            .width(width)
            .bringCardIntoViewOnFocus(
                cardFocused = cardFocused,
                extraTopDp = 10.dp,
                extraBottomDp = 18.dp,
                extraHorizontalDp = 34.dp
            )
            .padding(vertical = 6.dp)
    ) {
        TvFocusableBox(
            onClick = onClick,
            focusRequester = focusRequester,
            onFocused = onFocused,
            onFocusStateChanged = { cardFocused = it },
            shape = RoundedCornerShape(12.dp),
            focusScale = 1.05f,
            backgroundColor = Color(0xFF16161A),
            focusedBackgroundColor = Color(0xFF1E1E24),
            unfocusedBorderColor = if (isHighlighted) OneTvColors.AccentGold else Color(0x14FFFFFF),
            unfocusedBorderWidth = if (isHighlighted) 2.5.dp else 1.dp,
            focusedBorderColor = Color.White,
            focusedBorderWidth = 2.5.dp,
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(16f / 9f)
                .semantics { contentDescription = titleOverride ?: item.title }
        ) { isFocused ->
            Box(modifier = Modifier.fillMaxSize()) {
                val img = item.thumbUrl ?: item.backdropUrl ?: item.posterUrl
                if (!img.isNullOrBlank()) {
                    val appCtx = LocalContext.current.applicationContext
                    val thumbRequest = remember(img, decodeW, decodeH) {
                        ImageRequest.Builder(appCtx)
                            .data(img)
                            .size(decodeW, decodeH)
                            .allowRgb565(true)
                            .build()
                    }
                    AsyncImage(
                        model = thumbRequest,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(Color(0xFF18181C)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = AppIcons.Movie,
                            contentDescription = null,
                            tint = OneTvColors.TextMuted,
                            modifier = Modifier.size(30.dp)
                        )
                    }
                }

                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            Brush.verticalGradient(
                                0.0f to Color(0x28000000),
                                0.52f to Color.Transparent,
                                1.0f to Color(0xD809090B)
                            )
                        )
                )

                // Top row: Active Episode / Episode Code / Server tag on left; Watched + DoVi/HDR tag on right
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val epCodeTag = episodeCodeOverride ?: when {
                        item.indexNumber != null && item.parentIndexNumber != null ->
                            "S${item.parentIndexNumber}E${String.format("%02d", item.indexNumber)}"
                        item.indexNumber != null ->
                            "第${item.indexNumber}集"
                        else -> ""
                    }
                    val leftTag = when {
                        isHighlighted -> {
                            val badgeSuffix = highlightBadgeText ?: "当前在看"
                            if (epCodeTag.isNotBlank()) "▶ $epCodeTag · $badgeSuffix" else "▶ $badgeSuffix"
                        }
                        showServerTag && item.serverName.isNotBlank() && epCodeTag.isNotBlank() ->
                            "${item.serverName.take(6)} · $epCodeTag"
                        showServerTag && item.serverName.isNotBlank() -> item.serverName.take(10)
                        else -> epCodeTag
                    }
                    if (leftTag.isNotBlank()) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(5.dp))
                                .background(if (isHighlighted) OneTvColors.AccentGold else Color(0xD409090B))
                                .padding(horizontal = if (isHighlighted) 8.dp else 6.dp, vertical = 3.dp)
                        ) {
                            Text(
                                text = leftTag,
                                color = if (isHighlighted) OneTvColors.FocusInk else Color.White,
                                fontSize = if (isHighlighted) 11.sp else 10.sp,
                                fontWeight = if (isHighlighted) FontWeight.Bold else FontWeight.SemiBold,
                                maxLines = 1
                            )
                        }
                    } else {
                        Spacer(Modifier.width(1.dp))
                    }

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (item.isPlayed && !isHighlighted) {
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(4.dp))
                                    .background(Color(0xD4142E1E))
                                    .border(0.6.dp, OneTvColors.StatusOnline.copy(alpha = 0.65f), RoundedCornerShape(4.dp))
                                    .padding(horizontal = 5.dp, vertical = 2.dp)
                            ) {
                                Text(
                                    text = "✓ 已看",
                                    color = OneTvColors.StatusOnline,
                                    fontSize = 9.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                        if (item.videoSpec.dynamicRange != DynamicRangeType.SDR) {
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(4.dp))
                                    .background(Color(0xCC09090B))
                                    .padding(horizontal = 5.dp, vertical = 2.dp)
                            ) {
                                Text(
                                    text = item.videoSpec.dynamicRange.badge,
                                    color = OneTvColors.AccentGold,
                                    fontSize = 9.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                    }
                }

                // Subtle play indicator on focus
                if (isFocused) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .size(38.dp)
                            .clip(CircleShape)
                            .background(Color(0xE8F4F4F5)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.PlayArrow,
                            contentDescription = null,
                            tint = OneTvColors.FocusInk,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                }

                // Bottom-left remaining/watched time tag
                val bottomTimeLabel = when {
                    item.isPlayed -> "已看完"
                    item.resumePositionMs > 5_000L && item.durationMs > item.resumePositionMs -> {
                        val remainMin = ((item.durationMs - item.resumePositionMs) / 60_000L).coerceAtLeast(1L)
                        if (isHighlighted) {
                            "已看 ${formatDurationMs(item.resumePositionMs)} · 剩 ${remainMin} 分钟"
                        } else {
                            "剩余 ${remainMin} 分钟"
                        }
                    }
                    item.resumePositionMs > 5_000L -> "已看至 ${formatDurationMs(item.resumePositionMs)}"
                    item.runtimeMinutes > 0 -> "${item.runtimeMinutes} 分钟"
                    else -> ""
                }
                if (bottomTimeLabel.isNotBlank()) {
                    Text(
                        text = bottomTimeLabel,
                        color = if (isHighlighted) OneTvColors.AccentGold else Color(0xFFE4E4E7),
                        fontSize = if (isHighlighted) 11.sp else 10.sp,
                        fontWeight = if (isHighlighted) FontWeight.SemiBold else FontWeight.Normal,
                        modifier = Modifier
                            .align(Alignment.BottomStart)
                            .padding(start = 9.dp, bottom = 10.dp)
                    )
                }

                val progressFraction = when {
                    item.playedPercentage > 0f -> (item.playedPercentage / 100f).coerceIn(0f, 1f)
                    item.durationMs > 0L && item.resumePositionMs > 0L ->
                        (item.resumePositionMs.toFloat() / item.durationMs.toFloat()).coerceIn(0f, 1f)
                    item.isPlayed -> 1f
                    else -> 0f
                }
                if (progressFraction > 0.01f) {
                    val barH = if (isHighlighted) 4.dp else 3.dp
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .height(barH)
                            .background(Color(0x55FFFFFF))
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(progressFraction)
                                .height(barH)
                                .background(if (isHighlighted) OneTvColors.AccentGold else Color(0xFFD4AF37))
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(7.dp))
        val primaryTitle = titleOverride ?: if (item.seriesName != null && item.indexNumber != null) {
            val sTag = item.parentIndexNumber?.let { "S${it}E${item.indexNumber}" } ?: "第${item.indexNumber}集"
            "${item.seriesName} · $sTag"
        } else {
            item.title
        }
        val titleColor = when {
            cardFocused -> Color.White
            isHighlighted -> OneTvColors.AccentGold
            item.isPlayed -> Color(0xFFA1A1AA)
            else -> Color(0xFFE4E4E7)
        }
        Text(
            text = primaryTitle,
            color = titleColor,
            fontSize = 13.sp,
            fontWeight = if (cardFocused || isHighlighted) FontWeight.Bold else FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        val secondary = subtitleOverride ?: when {
            item.seriesName != null && item.title.isNotBlank() -> item.title
            item.resumePositionMs > 0L -> "观看至 ${formatDurationMs(item.resumePositionMs)}"
            else -> item.overview
        }
        if (secondary.isNotBlank()) {
            Text(
                text = secondary,
                color = if (isHighlighted) Color(0xFFD4D4D8) else OneTvColors.TextSecondary,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

/**
 * 16:9 Emby / Infuse style Media Library cover card with real server cover artwork.
 */
@Composable
fun TvLibraryCoverCard(
    library: MediaLibraryView,
    onClick: () -> Unit,
    focusRequester: FocusRequester? = null,
    showServerBadge: Boolean = false,
    width: Dp = 236.dp
) {
    var focused by remember { mutableStateOf(false) }

    Box(
        modifier = Modifier
            .bringCardIntoViewOnFocus(
                cardFocused = focused,
                extraTopDp = 10.dp,
                extraBottomDp = 12.dp,
                extraHorizontalDp = 34.dp
            )
            .padding(vertical = 4.dp)
    ) {
        TvFocusableBox(
            onClick = onClick,
            focusRequester = focusRequester,
            onFocusStateChanged = { focused = it },
            shape = RoundedCornerShape(14.dp),
            focusScale = 1.05f,
            backgroundColor = Color(0xFF16161A),
            focusedBackgroundColor = Color(0xFF202026),
            unfocusedBorderColor = Color(0x16FFFFFF),
            focusedBorderColor = Color.White,
            focusedBorderWidth = 2.dp,
            modifier = Modifier
                .width(width)
                .aspectRatio(16f / 9f)
        ) { _ ->
        Box(modifier = Modifier.fillMaxSize()) {
            val cover = library.imageUrl ?: library.backdropUrl
            if (!cover.isNullOrBlank()) {
                val appCtx = LocalContext.current.applicationContext
                val density = LocalDensity.current
                val decodeW = with(density) { width.toPx().roundToInt().coerceIn(320, 640) }
                val decodeH = (decodeW * 9 / 16).coerceIn(180, 360)
                val req = remember(cover, decodeW, decodeH) {
                    ImageRequest.Builder(appCtx)
                        .data(cover)
                        .size(decodeW, decodeH)
                        .allowRgb565(true)
                        .build()
                }
                AsyncImage(
                    model = req,
                    contentDescription = library.name,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
            } else {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            Brush.linearGradient(
                                listOf(Color(0xFF1F1F25), Color(0xFF121216))
                            )
                        )
                )
            }

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            0.0f to Color(0x2809090B),
                            0.45f to Color(0x5509090B),
                            1.0f to Color(0xE009090B)
                        )
                    )
            )

            if (showServerBadge && library.serverName.isNotBlank()) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(10.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(Color(0xBF09090B))
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                ) {
                    Text(
                        text = library.serverName,
                        color = Color(0xFFD4D4D8),
                        fontSize = 10.sp
                    )
                }
            }

            if (cover.isNullOrBlank()) {
                Icon(
                    imageVector = AppIcons.Folder,
                    contentDescription = null,
                    tint = Color(0x40FFFFFF),
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(12.dp)
                        .size(24.dp)
                )
            }

            Column(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(horizontal = 14.dp, vertical = 12.dp)
            ) {
                Text(
                    text = library.name,
                    color = Color.White,
                    fontSize = 16.sp,
                    fontWeight = if (focused) FontWeight.Bold else FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                val sub = if (library.itemCount > 0) {
                    "${library.itemCount} 项内容"
                } else {
                    library.serverType.displayLabel
                }
                Text(
                    text = sub,
                    color = OneTvColors.TextSecondary,
                    fontSize = 11.sp,
                    maxLines = 1
                )
            }
        }
    }
    }
}

private val SHIMMER_COLORS = listOf(
    Color(0xFF131316),
    Color(0xFF1F1F24),
    Color(0xFF131316)
)

@Composable
fun TvShimmerBlock(
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(12.dp)
) {
    if (LocalBrowsingStyle.current.smooth) {
        Box(modifier.clip(shape).background(OneTvColors.GlassSurfaceLight))
        return
    }
    val transition = rememberInfiniteTransition(label = "shimmer")
    // Read animation state ONLY inside drawBehind -> ZERO Compose recompositions per frame!
    val translateState = transition.animateFloat(
        initialValue = -400f,
        targetValue = 1200f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1300, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "shimmerTranslate"
    )

    Box(
        modifier = modifier
            .clip(shape)
            .drawBehind {
                val x = translateState.value
                drawRect(
                    brush = Brush.linearGradient(
                        colors = SHIMMER_COLORS,
                        start = Offset(x, 0f),
                        end = Offset(x + 360f, 180f)
                    )
                )
            }
    )
}

@Composable
fun LiveWallClockText(
    remainingDurationMs: Long = 0L,
    color: Color = Color(0xFFE4E4E7),
    fontSizeSp: Int = 14
) {
    var nowMillis by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            nowMillis = System.currentTimeMillis()
            delay(15_000L)
        }
    }
    val formatter = remember { SimpleDateFormat("HH:mm", Locale.getDefault()) }
    val timeStr = formatter.format(Date(nowMillis))
    val fullText = if (remainingDurationMs > 60_000L) {
        val endStr = formatter.format(Date(nowMillis + remainingDurationMs))
        "$timeStr  ·  $endStr 结束"
    } else {
        timeStr
    }
    Text(
        text = fullText,
        color = color,
        fontSize = fontSizeSp.sp,
        fontWeight = FontWeight.Medium
    )
}

fun formatDurationMs(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(0L)
    val h = totalSec / 3600L
    val m = (totalSec % 3600L) / 60L
    val s = totalSec % 60L
    return if (h > 0) {
        String.format("%d:%02d:%02d", h, m, s)
    } else {
        String.format("%02d:%02d", m, s)
    }
}

@Composable
fun TvConfirmDialog(title: String, message: String, action: String, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    androidx.compose.ui.window.Dialog(onDismissRequest = onDismiss) {
        val cancel = remember { FocusRequester() }
        Column(
            modifier = Modifier.width(420.dp).background(Color(0xFF18181D), RoundedCornerShape(18.dp)).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Text(title, color = Color.White, fontSize = 19.sp, fontWeight = FontWeight.SemiBold)
            Text(message, color = OneTvColors.TextSecondary, fontSize = 14.sp, lineHeight = 21.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                TvActionButton("取消", onClick = onDismiss, focusRequester = cancel, isPrimary = true)
                TvActionButton(action, onClick = { onDismiss(); onConfirm() })
            }
        }
        LaunchedEffect(Unit) { cancel.requestFocus() }
    }
}
