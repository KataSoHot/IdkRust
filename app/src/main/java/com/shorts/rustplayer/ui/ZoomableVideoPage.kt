package com.shorts.rustplayer.ui

import android.graphics.Bitmap
import android.os.SystemClock
import android.view.TextureView
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Block
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.StarBorder
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.shorts.rustplayer.PlayerPool
import com.shorts.rustplayer.ThumbnailCache
import com.shorts.rustplayer.VideoItem
import com.shorts.rustplayer.formatDurationMs
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

private val AccentRose = Color(0xFFFF4D79)
private val AccentGold = Color(0xFFFFD166)
private val ScrubberAccent = Color(0xFFEB8A6B)

// Translucent frosted glass palette matching reference circular buttons & chips
private val FrostedCircleBase = Color(0x2A000000)
private val FrostedCircleSheen = Brush.verticalGradient(
    colors = listOf(Color(0x22FFFFFF), Color(0x08FFFFFF))
)
private val FrostedCircleBorder = Color(0x42FFFFFF)
private val FrostedChipFill = Color(0x30000000)
private val FrostedChipBorder = Color(0x38FFFFFF)
private val SoftTextShadow = Shadow(
    color = Color(0xB3000000),
    offset = Offset(0f, 1.5f),
    blurRadius = 4f
)

@Composable
fun ZoomableVideoPage(
    video: VideoItem,
    isActivePage: Boolean,
    isPaused: Boolean,
    isUiHidden: Boolean,
    fillScreen: Boolean,
    playbackSpeed: Float,
    playerPool: PlayerPool,
    onSetPaused: (Boolean) -> Unit,
    onToggleLike: (Boolean) -> Unit,
    onToggleFavorite: (Boolean) -> Unit,
    onBlockVideo: () -> Unit,
    onToggleUiHidden: () -> Unit,
    onOpenMore: () -> Unit,
    onSeek: (Long) -> Unit,
    onZoomStateChanged: (Boolean) -> Unit
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()

    val firstFrames by playerPool.firstFramePaths.collectAsState()
    val videoSizes by playerPool.videoSizes.collectAsState()

    val hasFirstFrame = video.filePath in firstFrames

    var thumbnail by remember(video.filePath) {
        mutableStateOf<Bitmap?>(ThumbnailCache.getCached(video.filePath))
    }
    LaunchedEffect(video.filePath) {
        if (thumbnail == null) {
            thumbnail = ThumbnailCache.load(context, video.filePath, video.uri)
        }
    }

    // Draw-phase zoom & pan state (zero recomposition during 120Hz gestures)
    var scale by remember(video.filePath) { mutableFloatStateOf(1f) }
    var offsetX by remember(video.filePath) { mutableFloatStateOf(0f) }
    var offsetY by remember(video.filePath) { mutableFloatStateOf(0f) }

    val isZoomed = scale > 1.02f
    LaunchedEffect(isZoomed, isActivePage) {
        if (isActivePage) {
            onZoomStateChanged(isZoomed)
        }
    }

    // Reset zoom when swiping away
    LaunchedEffect(isActivePage) {
        if (!isActivePage && scale != 1f) {
            scale = 1f
            offsetX = 0f
            offsetY = 0f
        }
    }

    // Double-tap heart burst animation state
    var heartBurstOffset by remember { mutableStateOf<Offset?>(null) }
    val heartScale = remember { Animatable(0f) }
    val heartAlpha = remember { Animatable(0f) }

    fun triggerHeartBurst(pos: Offset) {
        heartBurstOffset = pos
        scope.launch {
            heartScale.snapTo(0.45f)
            heartAlpha.snapTo(1f)
            launch {
                heartScale.animateTo(1.35f, tween(200, easing = FastOutSlowInEasing))
                heartScale.animateTo(1.1f, tween(130))
            }
            delay(260L)
            heartAlpha.animateTo(0f, tween(220))
            heartBurstOffset = null
        }
    }

    // Long-press star burst animation state
    var starBurstOffset by remember { mutableStateOf<Offset?>(null) }
    val starScale = remember { Animatable(0f) }
    val starAlpha = remember { Animatable(0f) }

    fun triggerStarBurst(pos: Offset) {
        starBurstOffset = pos
        scope.launch {
            starScale.snapTo(0.45f)
            starAlpha.snapTo(1f)
            launch {
                starScale.animateTo(1.35f, tween(200, easing = FastOutSlowInEasing))
                starScale.animateTo(1.1f, tween(130))
            }
            delay(260L)
            starAlpha.animateTo(0f, tween(220))
            starBurstOffset = null
        }
    }

    val latestIsActivePage by rememberUpdatedState(isActivePage)
    val latestPaused by rememberUpdatedState(isPaused)
    val latestOnSetPaused by rememberUpdatedState(onSetPaused)
    val latestOnToggleLike by rememberUpdatedState(onToggleLike)
    val latestOnToggleFavorite by rememberUpdatedState(onToggleFavorite)
    val latestOnZoomChanged by rememberUpdatedState(onZoomStateChanged)
    val latestHaptic by rememberUpdatedState(haptic)

    var pendingSingleTapJob by remember(video.filePath) { mutableStateOf<Job?>(null) }

    LaunchedEffect(isActivePage) {
        if (!isActivePage) {
            pendingSingleTapJob?.cancel()
            pendingSingleTapJob = null
        }
    }
    var lastTapTimeMs by remember(video.filePath) { mutableLongStateOf(0L) }
    var lastDoubleTapTimeMs by remember(video.filePath) { mutableLongStateOf(0L) }

    val textureViewRef = remember(video.filePath) { mutableStateOf<TextureView?>(null) }

    DisposableEffect(video.filePath) {
        onDispose {
            pendingSingleTapJob?.cancel()
            textureViewRef.value?.let { tv ->
                playerPool.unbindSurface(video.filePath, tv)
            }
        }
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        val containerW = constraints.maxWidth.toFloat().coerceAtLeast(1f)
        val containerH = constraints.maxHeight.toFloat().coerceAtLeast(1f)

        val liveSize = videoSizes[video.filePath]
        val vidW = (liveSize?.first ?: video.width).takeIf { it > 0 } ?: 1080
        val vidH = (liveSize?.second ?: video.height).takeIf { it > 0 } ?: 1920
        val videoAspect = vidW.toFloat() / vidH.toFloat()
        val screenAspect = containerW / containerH

        val (targetW, targetH) = if (fillScreen) {
            if (videoAspect > screenAspect) {
                (containerH * videoAspect) to containerH
            } else {
                containerW to (containerW / videoAspect)
            }
        } else {
            if (videoAspect > screenAspect) {
                containerW to (containerW / videoAspect)
            } else {
                (containerH * videoAspect) to containerH
            }
        }

        val latestTargetW by rememberUpdatedState(targetW)
        val latestTargetH by rememberUpdatedState(targetH)

        LaunchedEffect(targetW, targetH, containerW, containerH) {
            val maxX = ((targetW * scale - containerW) / 2f).coerceAtLeast(0f)
            val maxY = ((targetH * scale - containerH) / 2f).coerceAtLeast(0f)
            offsetX = offsetX.coerceIn(-maxX, maxX)
            offsetY = offsetY.coerceIn(-maxY, maxY)
        }

        val targetWDp = with(density) { targetW.toDp() }
        val targetHDp = with(density) { targetH.toDp() }

        // Video surface + thumbnail backdrop with exact-bounds zoom/pan & TikTok-style double-tap
        Box(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(video.filePath, containerW, containerH) {
                    val touchSlop = viewConfiguration.touchSlop
                    awaitEachGesture {
                        val firstDown = awaitFirstDown(requireUnconsumed = false)
                        val downPos = firstDown.position
                        val downTimeMs = SystemClock.uptimeMillis()
                        val hadPendingSingleTap = pendingSingleTapJob != null && (downTimeMs - lastTapTimeMs) <= 230L
                        pendingSingleTapJob?.cancel()
                        pendingSingleTapJob = null
                        var movedBeyondSlop = false
                        var wasMultiTouch = false
                        var longPressTriggered = false
                        var prevPressedCount = 1
                        var lastPos = downPos

                        val longPressJob = scope.launch {
                            delay(750L)
                            if (latestIsActivePage) {
                                longPressTriggered = true
                                pendingSingleTapJob?.cancel()
                                pendingSingleTapJob = null
                                lastTapTimeMs = 0L
                                latestHaptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                latestOnToggleFavorite(true)
                                triggerStarBurst(downPos)
                            }
                        }

                        try {
                        do {
                            val event = awaitPointerEvent()
                            val pressedChanges = event.changes.filter { it.pressed }
                            val pressedCount = pressedChanges.size

                            if (pressedCount >= 2) {
                                longPressJob.cancel()
                                pendingSingleTapJob?.cancel()
                                pendingSingleTapJob = null
                                wasMultiTouch = true
                                movedBeyondSlop = true

                                val zoomFactor = event.calculateZoom()
                                val panDelta = event.calculatePan()
                                val centroid = event.calculateCentroid(useCurrent = true)

                                val oldScale = scale
                                val newScale = (oldScale * zoomFactor).coerceIn(1f, 10f)
                                if (newScale <= 1.02f) {
                                    scale = 1f
                                    offsetX = 0f
                                    offsetY = 0f
                                    latestOnZoomChanged(false)
                                } else {
                                    val tW = latestTargetW
                                    val tH = latestTargetH
                                    val maxX = ((tW * newScale - containerW) / 2f).coerceAtLeast(0f)
                                    val maxY = ((tH * newScale - containerH) / 2f).coerceAtLeast(0f)

                                    val scaleRatio = newScale / oldScale
                                    val focusX = centroid.x - containerW / 2f
                                    val focusY = centroid.y - containerH / 2f

                                    val nextX = (offsetX - focusX) * scaleRatio + focusX + panDelta.x
                                    val nextY = (offsetY - focusY) * scaleRatio + focusY + panDelta.y

                                    scale = newScale
                                    offsetX = nextX.coerceIn(-maxX, maxX)
                                    offsetY = nextY.coerceIn(-maxY, maxY)
                                    latestOnZoomChanged(true)
                                }
                                event.changes.forEach { if (it.positionChanged()) it.consume() }
                            } else if (pressedCount == 1) {
                                val change = pressedChanges.first()
                                // Reset anchor when dropping from 2 fingers -> 1 finger so video never jumps!
                                if (prevPressedCount >= 2) {
                                    lastPos = change.position
                                }
                                val delta = change.position - lastPos
                                lastPos = change.position

                                if (change.isConsumed) longPressJob.cancel()
                                val totalDist = (change.position - downPos).getDistance()
                                if (totalDist > touchSlop) {
                                    longPressJob.cancel()
                                    movedBeyondSlop = true
                                }
                                if (scale > 1.02f && movedBeyondSlop) {
                                    val tW = latestTargetW
                                    val tH = latestTargetH
                                    val maxX = ((tW * scale - containerW) / 2f).coerceAtLeast(0f)
                                    val maxY = ((tH * scale - containerH) / 2f).coerceAtLeast(0f)
                                    offsetX = (offsetX + delta.x).coerceIn(-maxX, maxX)
                                    offsetY = (offsetY + delta.y).coerceIn(-maxY, maxY)
                                    change.consume()
                                }
                            }
                            prevPressedCount = pressedCount
                        } while (pressedCount > 0)
                        } finally {
                            longPressJob.cancel()
                        }

                        if (scale in 1.001f..1.05f) {
                            scale = 1f
                            offsetX = 0f
                            offsetY = 0f
                            latestOnZoomChanged(false)
                        }

                        // Clean TikTok-style gesture: double-tap NEVER pauses first!
                        val pressDurationMs = SystemClock.uptimeMillis() - downTimeMs
                        if (!wasMultiTouch && !movedBeyondSlop && !longPressTriggered && pressDurationMs < 400L) {
                            val now = SystemClock.uptimeMillis()
                            val isSecondTap = hadPendingSingleTap
                            val isHeartSpam = (now - lastDoubleTapTimeMs) <= 280L

                            if (isSecondTap || isHeartSpam) {
                                pendingSingleTapJob?.cancel()
                                pendingSingleTapJob = null
                                lastTapTimeMs = 0L
                                if (scale > 1.02f) {
                                    scale = 1f
                                    offsetX = 0f
                                    offsetY = 0f
                                    latestOnZoomChanged(false)
                                    lastDoubleTapTimeMs = 0L
                                } else {
                                    lastDoubleTapTimeMs = now
                                    latestOnToggleLike(true)
                                    triggerHeartBurst(downPos)
                                }
                            } else {
                                lastTapTimeMs = now
                                pendingSingleTapJob?.cancel()
                                pendingSingleTapJob = scope.launch {
                                    delay(230L)
                                    pendingSingleTapJob = null
                                    if (latestIsActivePage) {
                                        latestOnSetPaused(!latestPaused)
                                    }
                                }
                            }
                        }
                    }
                },
            contentAlignment = Alignment.Center
        ) {
            Box(
                modifier = Modifier
                    .size(targetWDp, targetHDp)
                    .graphicsLayer {
                        scaleX = scale
                        scaleY = scale
                        translationX = offsetX
                        translationY = offsetY
                    }
            ) {
                AndroidView(
                    factory = { ctx ->
                        TextureView(ctx).apply {
                            isOpaque = false
                            textureViewRef.value = this
                            playerPool.bindSurface(video.filePath, this)
                        }
                    },
                    update = { tv ->
                        textureViewRef.value = tv
                        playerPool.bindSurface(video.filePath, tv)
                    },
                    modifier = Modifier.fillMaxSize()
                )

                AnimatedVisibility(
                    visible = !hasFirstFrame && thumbnail != null,
                    enter = fadeIn(tween(60)),
                    exit = fadeOut(tween(120)),
                    modifier = Modifier.fillMaxSize()
                ) {
                    thumbnail?.let { bmp ->
                        Image(
                            bitmap = bmp.asImageBitmap(),
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize()
                        )
                    }
                }
            }
        }

        // Translucent circular center Play indicator when paused
        AnimatedVisibility(
            visible = isActivePage && isPaused,
            enter = fadeIn(tween(120)),
            exit = fadeOut(tween(120)),
            modifier = Modifier.align(Alignment.Center)
        ) {
            Box(
                modifier = Modifier
                    .size(64.dp)
                    .clip(CircleShape)
                    .background(Color(0x36000000))
                    .background(FrostedCircleSheen)
                    .border(1.dp, FrostedCircleBorder, CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Rounded.PlayArrow,
                    contentDescription = "Play",
                    tint = Color.White,
                    modifier = Modifier.size(36.dp)
                )
            }
        }

        // Floating heart burst on double-tap
        heartBurstOffset?.let { pos ->
            Icon(
                imageVector = Icons.Rounded.Favorite,
                contentDescription = null,
                tint = AccentRose,
                modifier = Modifier
                    .offset {
                        IntOffset(
                            (pos.x - 44.dp.toPx()).roundToInt(),
                            (pos.y - 44.dp.toPx()).roundToInt()
                        )
                    }
                    .size(88.dp)
                    .graphicsLayer {
                        scaleX = heartScale.value
                        scaleY = heartScale.value
                        alpha = heartAlpha.value
                    }
            )
        }

        // Floating star burst on 0.75s hold-to-favorite
        starBurstOffset?.let { pos ->
            Icon(
                imageVector = Icons.Rounded.Star,
                contentDescription = null,
                tint = AccentGold,
                modifier = Modifier
                    .offset {
                        IntOffset(
                            (pos.x - 44.dp.toPx()).roundToInt(),
                            (pos.y - 44.dp.toPx()).roundToInt()
                        )
                    }
                    .size(88.dp)
                    .graphicsLayer {
                        scaleX = starScale.value
                        scaleY = starScale.value
                        alpha = starAlpha.value
                    }
            )
        }

        // Full UI Overlays (fades out cleanly when Hide UI is active)
        AnimatedVisibility(
            visible = !isUiHidden,
            enter = fadeIn(tween(160)),
            exit = fadeOut(tween(160)),
            modifier = Modifier.fillMaxSize()
        ) {
            Box(modifier = Modifier.fillMaxSize()) {
                // Soft bottom gradient scrim for clean text contrast without darkening the video
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .height(190.dp)
                        .background(
                            Brush.verticalGradient(
                                colors = listOf(
                                    Color.Transparent,
                                    Color(0x40000000),
                                    Color(0xA6000000)
                                )
                            )
                        )
                )

                // Translucent Frosted Circular Right-Side Action Rail
                Column(
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .navigationBarsPadding()
                        .padding(end = 12.dp, bottom = 54.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    RailButton(
                        icon = if (video.liked) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
                        label = "Love",
                        tint = if (video.liked) AccentRose else Color.White,
                        onClick = { onToggleLike(false) }
                    )
                    RailButton(
                        icon = if (video.favorited) Icons.Rounded.Star else Icons.Rounded.StarBorder,
                        label = "Favorite",
                        tint = if (video.favorited) AccentGold else Color.White,
                        onClick = { onToggleFavorite(false) }
                    )
                    RailButton(
                        icon = Icons.Rounded.Block,
                        label = "Block",
                        tint = Color.White,
                        onClick = onBlockVideo
                    )
                    RailButton(
                        icon = Icons.Rounded.VisibilityOff,
                        label = "Hide UI",
                        tint = Color.White,
                        onClick = onToggleUiHidden
                    )
                    RailButton(
                        icon = Icons.Rounded.MoreVert,
                        label = "More",
                        tint = Color.White,
                        onClick = onOpenMore
                    )
                }

                // Bottom-left Info + Translucent Chips + Ultra-Thin Scrubber
                Column(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .padding(start = 16.dp, end = 16.dp, bottom = 26.dp)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(end = 70.dp)
                    ) {
                        Text(
                            text = video.displayName,
                            color = Color.White,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            lineHeight = 20.sp,
                            style = TextStyle(shadow = SoftTextShadow)
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            MetaChip(video.resolutionLabel)
                            MetaChip(video.sizeLabel)
                            if (abs(playbackSpeed - 1.0f) > 0.05f) {
                                MetaChip("${playbackSpeed}x", highlight = true)
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(4.dp))

                    LiveScrubberHost(
                        isActivePage = isActivePage,
                        fallbackDurationMs = video.durationMs.coerceAtLeast(1L),
                        playerPool = playerPool,
                        onSeek = onSeek
                    )
                }
            }
        }

        // Subtle translucent circular Show UI button when UI is hidden
        AnimatedVisibility(
            visible = isUiHidden,
            enter = fadeIn(tween(180)),
            exit = fadeOut(tween(140)),
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .navigationBarsPadding()
                .padding(end = 14.dp, bottom = 22.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(42.dp)
                    .clip(CircleShape)
                    .background(FrostedCircleBase)
                    .background(FrostedCircleSheen)
                    .border(0.9.dp, FrostedCircleBorder, CircleShape)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = onToggleUiHidden
                    ),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Rounded.Visibility,
                    contentDescription = "Show UI",
                    tint = Color.White.copy(alpha = 0.82f),
                    modifier = Modifier.size(20.dp)
                )
            }
        }
    }
}

@Composable
private fun LiveScrubberHost(
    isActivePage: Boolean,
    fallbackDurationMs: Long,
    playerPool: PlayerPool,
    onSeek: (Long) -> Unit
) {
    val telemetry by playerPool.telemetry.collectAsState()
    val durationMs = if (isActivePage && telemetry.activeDurationMs > 0L) {
        telemetry.activeDurationMs
    } else {
        fallbackDurationMs
    }
    val currentPosMs = if (isActivePage) telemetry.activePositionMs else 0L
    ThinVideoScrubber(
        positionMs = currentPosMs,
        durationMs = durationMs,
        onSeek = onSeek
    )
}

@Composable
private fun RailButton(
    icon: ImageVector,
    label: String,
    tint: Color,
    onClick: () -> Unit
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.clickable(
            interactionSource = remember { MutableInteractionSource() },
            indication = null,
            onClick = onClick
        )
    ) {
        Box(
            modifier = Modifier
                .size(48.dp)
                .clip(CircleShape)
                .background(FrostedCircleBase)
                .background(FrostedCircleSheen)
                .border(1.dp, FrostedCircleBorder, CircleShape),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = tint,
                modifier = Modifier.size(22.dp)
            )
        }
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = label,
            color = Color.White,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            style = TextStyle(shadow = SoftTextShadow)
        )
    }
}

@Composable
private fun MetaChip(text: String, highlight: Boolean = false) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(if (highlight) AccentRose.copy(alpha = 0.28f) else FrostedChipFill)
            .background(if (highlight) Brush.verticalGradient(listOf(Color.Transparent, Color.Transparent)) else FrostedCircleSheen)
            .border(
                width = 0.9.dp,
                color = if (highlight) AccentRose.copy(alpha = 0.65f) else FrostedChipBorder,
                shape = RoundedCornerShape(8.dp)
            )
            .padding(horizontal = 10.dp, vertical = 4.dp)
    ) {
        Text(
            text = text,
            color = Color.White.copy(alpha = 0.95f),
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            style = TextStyle(shadow = SoftTextShadow)
        )
    }
}

@Composable
private fun ThinVideoScrubber(
    positionMs: Long,
    durationMs: Long,
    onSeek: (Long) -> Unit
) {
    var isScrubbing by remember { mutableStateOf(false) }
    var scrubFraction by remember { mutableFloatStateOf(0f) }

    val safeDuration = durationMs.coerceAtLeast(1L)
    val displayFraction = if (isScrubbing) {
        scrubFraction
    } else {
        (positionMs.toFloat() / safeDuration.toFloat()).coerceIn(0f, 1f)
    }

    val latestDuration by rememberUpdatedState(safeDuration)
    val latestOnSeek by rememberUpdatedState(onSeek)

    Column(modifier = Modifier.fillMaxWidth()) {
        if (isScrubbing) {
            val previewMs = (scrubFraction * safeDuration).toLong()
            Box(
                modifier = Modifier
                    .align(Alignment.CenterHorizontally)
                    .padding(bottom = 6.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color(0x99101016))
                    .border(0.8.dp, FrostedChipBorder, RoundedCornerShape(10.dp))
                    .padding(horizontal = 10.dp, vertical = 4.dp)
            ) {
                Text(
                    text = "${formatDurationMs(previewMs)} / ${formatDurationMs(safeDuration)}",
                    color = Color.White,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }

        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                .height(42.dp)
                .pointerInput(Unit) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val w = size.width.toFloat().coerceAtLeast(1f)
                        isScrubbing = true
                        scrubFraction = (down.position.x / w).coerceIn(0f, 1f)
                        down.consume()
                        var lastSeekAt = SystemClock.uptimeMillis()
                        latestOnSeek((scrubFraction * latestDuration).toLong())
                        do {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull() ?: break
                            scrubFraction = (change.position.x / w).coerceIn(0f, 1f)
                            change.consume()
                            val now = SystemClock.uptimeMillis()
                            if (now - lastSeekAt >= 60L) {
                                lastSeekAt = now
                                latestOnSeek((scrubFraction * latestDuration).toLong())
                            }
                        } while (event.changes.any { it.pressed })
                        isScrubbing = false
                        latestOnSeek((scrubFraction * latestDuration).toLong())
                    }
                },
            contentAlignment = Alignment.CenterStart
        ) {
            val trackH = if (isScrubbing) 7.dp else 4.dp
            val thumbSize = if (isScrubbing) 16.dp else 10.dp
            val maxW = constraints.maxWidth.toFloat().coerceAtLeast(1f)
            Box(Modifier.fillMaxWidth().height(trackH).clip(RoundedCornerShape(50)).background(Color.White.copy(alpha = 0.28f)))
            Box(Modifier.fillMaxWidth(displayFraction.coerceIn(0.001f, 1f)).height(trackH).clip(RoundedCornerShape(50)).background(ScrubberAccent))
            Box(
                Modifier
                    .offset {
                        val x = (displayFraction * maxW - thumbSize.toPx() / 2f).coerceIn(0f, (maxW - thumbSize.toPx()).coerceAtLeast(0f))
                        IntOffset(x.roundToInt(), 0)
                    }
                    .size(thumbSize)
                    .clip(CircleShape)
                    .background(Color.White)
            )
        }
    }
}
