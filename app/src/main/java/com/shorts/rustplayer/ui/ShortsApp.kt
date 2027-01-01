package com.shorts.rustplayer.ui

import android.app.Activity
import android.app.RecoverableSecurityException
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.widget.Toast
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.platform.LocalContext
import java.io.File
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.pager.VerticalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.PlayCircle
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.VideoLibrary
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.shorts.rustplayer.AppTab
import com.shorts.rustplayer.HubTab
import com.shorts.rustplayer.LibrarySection
import com.shorts.rustplayer.PlayerPool
import com.shorts.rustplayer.ShortsViewModel
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

private val AppDarkColors = darkColorScheme(
    primary = Color(0xFFFF4D79),
    background = Color.Black,
    surface = Color(0xFF14141B),
    onBackground = Color.White,
    onSurface = Color.White
)

@Composable
fun ShortsApp(
    viewModel: ShortsViewModel,
    onRequestPermission: () -> Unit
) {
    MaterialTheme(colorScheme = AppDarkColors) {
        val uiState by viewModel.uiState.collectAsState()

        val historyGridState = rememberSaveable(saver = LazyGridState.Saver) { LazyGridState() }
        val likesGridState = rememberSaveable(saver = LazyGridState.Saver) { LazyGridState() }
        val favoritesGridState = rememberSaveable(saver = LazyGridState.Saver) { LazyGridState() }
        val hiddenGridState = rememberSaveable(saver = LazyGridState.Saver) { LazyGridState() }
        val libraryGridStates = remember(historyGridState, likesGridState, favoritesGridState, hiddenGridState) {
            mapOf(
                LibrarySection.HISTORY to historyGridState,
                LibrarySection.LIKES to likesGridState,
                LibrarySection.FAVORITES to favoritesGridState,
                LibrarySection.HIDDEN to hiddenGridState
            )
        }

        var showMoreSheet by remember { mutableStateOf(false) }
        var isCurrentPageZoomed by remember { mutableStateOf(false) }
        val context = LocalContext.current
        val deleteScope = rememberCoroutineScope()
        var pendingDeletePath by rememberSaveable { mutableStateOf<String?>(null) }
        var pendingDeleteUri by rememberSaveable { mutableStateOf<String?>(null) }
        var pendingDeleteWasPaused by rememberSaveable { mutableStateOf(false) }
        val deleteLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { res ->
            val path = pendingDeletePath
            val uriStr = pendingDeleteUri
            val wasPaused = pendingDeleteWasPaused
            pendingDeletePath = null
            pendingDeleteUri = null
            pendingDeleteWasPaused = false
            if (res.resultCode == Activity.RESULT_OK && path != null) {
                if (uriStr != null) {
                    try {
                        if (context.contentResolver.delete(Uri.parse(uriStr), null, null) > 0) viewModel.onVideoDeleted(path)
                        else { if (!wasPaused) viewModel.setPaused(false); Toast.makeText(context, "Delete failed", Toast.LENGTH_SHORT).show() }
                    } catch (_: Exception) {
                        if (!wasPaused) viewModel.setPaused(false)
                        Toast.makeText(context, "Delete failed", Toast.LENGTH_SHORT).show()
                    }
                } else viewModel.onVideoDeleted(path)
            } else if (path != null && !wasPaused) viewModel.setPaused(false)
        }

        LaunchedEffect(uiState.snackbar?.id) {
            if (uiState.snackbar != null) {
                delay(3500L)
                viewModel.dismissSnackbar()
            }
        }

        val hideChrome = uiState.isUiHidden && uiState.activeTab != AppTab.LIBRARY

        // Lock inside Shorts mode until user swipes/presses Back
        BackHandler(enabled = uiState.hasPermission && uiState.isInShortsMode && !showMoreSheet) {
            viewModel.exitShortsMode()
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black)
        ) {
            if (!uiState.hasPermission) {
                PermissionGateScreen(onRequestPermission = onRequestPermission)
            } else if (!uiState.isInShortsMode) {
                // Hub Shell: Library tab, Shorts launcher button, Settings tab
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color(0xFF0B0B0F))
                ) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                    ) {
                        when (uiState.hubTab) {
                            HubTab.LIBRARY -> {
                                LibraryScreen(
                                    uiState = uiState,
                                    isStandaloneHub = true,
                                    gridStates = libraryGridStates,
                                    onSelectSection = { viewModel.selectLibrarySection(it) },
                                    onOpenVideo = { sec, filePath -> viewModel.openVideoFromLibrary(sec, filePath) },
                                    onUnhideVideo = { viewModel.unhideVideo(it) }
                                )
                            }
                            HubTab.SETTINGS -> {
                                SettingsScreen(
                                    uiState = uiState,
                                    onRescan = { viewModel.initializeAndScan(forceRescan = true) },
                                    onReshuffle = { viewModel.reshuffleForYou() },
                                    onExportBackup = { viewModel.exportBackupToUri(it) },
                                    onImportBackup = { viewModel.importBackupFromUri(it) },
                                    onUpdateSettings = { transform, reload ->
                                        viewModel.updateSettings(transform, reload)
                                    }
                                )
                            }
                        }
                    }

                    HubBottomNavBar(
                        activeHubTab = uiState.hubTab,
                        onSelectLibrary = { viewModel.selectHubTab(HubTab.LIBRARY) },
                        onOpenShorts = { viewModel.enterShortsMode() },
                        onSelectSettings = { viewModel.selectHubTab(HubTab.SETTINGS) }
                    )
                }
            } else {
                // Full-screen Locked Shorts Mode (Swipe Back to return to Hub)
                when (uiState.activeTab) {
                    AppTab.LIBRARY -> {
                        LibraryScreen(
                            uiState = uiState,
                            isStandaloneHub = false,
                            gridStates = libraryGridStates,
                            onSelectSection = { viewModel.selectLibrarySection(it) },
                            onOpenVideo = { sec, filePath -> viewModel.openVideoFromLibrary(sec, filePath) },
                            onUnhideVideo = { viewModel.unhideVideo(it) }
                        )
                    }

                    AppTab.FOR_YOU, AppTab.LIKES, AppTab.FAVORITES -> {
                        val tab = uiState.activeTab
                        val feed = uiState.activeFeed

                        if (uiState.isScanning && !feed.isLoaded) {
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                    CircularProgressIndicator(color = Color(0xFFFF4D79))
                                    Spacer(Modifier.height(12.dp))
                                    Text("Scanning your shorts...", color = Color(0xFFB0B0BE), fontSize = 14.sp)
                                }
                            }
                        } else if (feed.videos.isEmpty()) {
                            val hasExtraFilters = tab == AppTab.FOR_YOU &&
                                (uiState.settings.selectedFolders.isNotEmpty() || uiState.settings.unwatchedOnly)
                            EmptyFeedScreen(
                                tab = tab,
                                portraitOnly = uiState.settings.portraitOnly,
                                hasExtraFilters = hasExtraFilters,
                                onClearFilters = { viewModel.clearActiveFilters() },
                                onRescan = { viewModel.initializeAndScan(forceRescan = true) },
                                onOpenSettings = { viewModel.openSettingsFromShorts() }
                            )
                        } else {
                            key(tab, feed.generation) {
                                val pagerState = rememberPagerState(
                                    initialPage = feed.currentIndex.coerceIn(0, feed.videos.lastIndex),
                                    pageCount = { feed.videos.size }
                                )

                                LaunchedEffect(pagerState, tab) {
                                    snapshotFlow { pagerState.currentPage }
                                        .distinctUntilChanged()
                                        .collect { page ->
                                            isCurrentPageZoomed = false
                                            viewModel.onPageSettled(tab, page)
                                        }
                                }

                                VerticalPager(
                                    state = pagerState,
                                    beyondViewportPageCount = 1,
                                    userScrollEnabled = !isCurrentPageZoomed,
                                    key = { idx -> feed.videos.getOrNull(idx)?.filePath ?: idx.toString() },
                                    modifier = Modifier.fillMaxSize()
                                ) { pageIndex ->
                                    val video = feed.videos.getOrNull(pageIndex) ?: return@VerticalPager
                                    val isActive = (pageIndex == pagerState.currentPage)
                                    ZoomableVideoPage(
                                        video = video,
                                        isActivePage = isActive,
                                        isPaused = if (isActive) feed.userPaused else true,
                                        isUiHidden = uiState.isUiHidden,
                                        fillScreen = uiState.settings.fillScreen,
                                        playbackSpeed = uiState.settings.playbackSpeed,
                                        playerPool = viewModel.playerPool,
                                        onSetPaused = { paused -> viewModel.setPaused(paused) },
                                        onToggleLike = { forceLike -> viewModel.toggleLike(video.filePath, forceLike) },
                                        onToggleFavorite = { forceFav -> viewModel.toggleFavorite(video.filePath, forceFav) },
                                        onBlockVideo = { viewModel.hideVideo(video.filePath) },
                                        onToggleUiHidden = { viewModel.toggleUiHidden() },
                                        onOpenMore = { showMoreSheet = true },
                                        onSeek = { ms -> viewModel.seekActiveVideo(ms) },
                                        onZoomStateChanged = { zoomed ->
                                            if (isActive) isCurrentPageZoomed = zoomed
                                        }
                                    )
                                }
                            }
                        }
                    }
                }

                // Clean Minimalist Floating Top Pill Tab Bar (fades out cleanly in Hide UI mode)
                AnimatedVisibility(
                    visible = !hideChrome,
                    enter = fadeIn(tween(160)),
                    exit = fadeOut(tween(160)),
                    modifier = Modifier.align(Alignment.TopCenter)
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(
                                Brush.verticalGradient(
                                    listOf(Color(0x99000000), Color.Transparent)
                                )
                            )
                            .statusBarsPadding()
                            .padding(top = 8.dp, bottom = 12.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            AppTab.entries.forEach { tab ->
                                val selected = (tab == uiState.activeTab)
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(50))
                                        .background(
                                            if (selected) Color(0x47FFFFFF) else Color.Transparent
                                        )
                                        .border(
                                            width = if (selected) 0.8.dp else 0.dp,
                                            color = if (selected) Color(0x38FFFFFF) else Color.Transparent,
                                            shape = RoundedCornerShape(50)
                                        )
                                        .clickable(
                                            interactionSource = remember { MutableInteractionSource() },
                                            indication = null,
                                            onClick = { viewModel.selectTab(tab) }
                                        )
                                        .padding(horizontal = 15.dp, vertical = 7.dp)
                                ) {
                                    Text(
                                        text = tab.label,
                                        color = if (selected) Color.White else Color.White.copy(alpha = 0.72f),
                                        fontSize = 14.sp,
                                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium
                                    )
                                }
                            }
                        }
                    }
                }

                // Isolated Debug HUD (only collects telemetry when actually enabled!)
                if (uiState.settings.showDebugHud && !hideChrome && uiState.activeTab != AppTab.LIBRARY) {
                    DebugHudPill(
                        playerPool = viewModel.playerPool,
                        refreshRateHz = uiState.refreshRateHz,
                        thermalStatusLabel = uiState.thermalStatusLabel,
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .statusBarsPadding()
                            .padding(start = 12.dp, top = 52.dp)
                    )
                }

                if (showMoreSheet) {
                    val activeVideo = uiState.activeFeed.currentVideo
                    if (activeVideo != null) {
                        MoreOptionsSheet(
                            video = activeVideo,
                            fillScreen = uiState.settings.fillScreen,
                            selectedFolders = uiState.settings.selectedFolders,
                            folders = uiState.folders,
                            onToggleCrop = { viewModel.updateSettings({ it.copy(fillScreen = !it.fillScreen) }, false) },
                            onToggleFolder = { folder -> viewModel.toggleFolder(folder) },
                            onReshuffle = { viewModel.reshuffleActiveTab() },
                            onOpenSettings = {
                                showMoreSheet = false
                                viewModel.openSettingsFromShorts()
                            },
                            onDeleteVideo = {
                                val t = activeVideo
                                val u = Uri.parse(t.uri)
                                val wasPaused = uiState.feeds[uiState.activeTab]?.userPaused == true
                                deleteScope.launch {
                                    val exists = withContext(Dispatchers.IO) {
                                        try {
                                            context.contentResolver.query(u, arrayOf(MediaStore.Video.Media._ID), null, null, null)?.use { it.moveToFirst() } == true
                                        } catch (_: Exception) {
                                            File(t.filePath).exists()
                                        }
                                    }
                                    if (!exists) viewModel.onVideoDeleted(t.filePath)
                                    else {
                                        viewModel.setPaused(true)
                                        try {
                                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                                                pendingDeletePath = t.filePath
                                                pendingDeleteUri = null
                                                pendingDeleteWasPaused = wasPaused
                                                val pi = MediaStore.createDeleteRequest(context.contentResolver, listOf(u))
                                                deleteLauncher.launch(IntentSenderRequest.Builder(pi.intentSender).build())
                                            } else if (withContext(Dispatchers.IO) { context.contentResolver.delete(u, null, null) } > 0) viewModel.onVideoDeleted(t.filePath)
                                            else if (!wasPaused) viewModel.setPaused(false)
                                        } catch (e: SecurityException) {
                                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && e is RecoverableSecurityException) {
                                                pendingDeletePath = t.filePath
                                                pendingDeleteUri = t.uri
                                                pendingDeleteWasPaused = wasPaused
                                                deleteLauncher.launch(IntentSenderRequest.Builder(e.userAction.actionIntent.intentSender).build())
                                            } else {
                                                pendingDeletePath = null
                                                pendingDeleteUri = null
                                                pendingDeleteWasPaused = false
                                                if (!wasPaused) viewModel.setPaused(false)
                                                Toast.makeText(context, "Delete blocked", Toast.LENGTH_SHORT).show()
                                            }
                                        } catch (_: Exception) {
                                            pendingDeletePath = null
                                            pendingDeleteUri = null
                                            pendingDeleteWasPaused = false
                                            if (!wasPaused) viewModel.setPaused(false)
                                            Toast.makeText(context, "Delete failed", Toast.LENGTH_SHORT).show()
                                        }
                                    }
                                }
                            },
                            onDismiss = { showMoreSheet = false }
                        )
                    }
                }
            }

            if (uiState.hasPermission) {
                // Minimal Undo / Status Snackbar
                uiState.snackbar?.let { sb ->
                    Row(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .navigationBarsPadding()
                            .padding(horizontal = 20.dp, vertical = 84.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(Color(0xCC181822))
                            .border(0.9.dp, Color(0x38FFFFFF), RoundedCornerShape(14.dp))
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        Text(
                            text = sb.message,
                            color = Color.White,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium
                        )
                        sb.undoHideFilePath?.let { hiddenPath ->
                            Text(
                                text = "UNDO",
                                color = Color(0xFFFF4D79),
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.clickable {
                                    viewModel.dismissSnackbar()
                                    viewModel.unhideVideo(hiddenPath)
                                }
                            )
                        }
                    }
                }

            }
        }
    }
}

@Composable
private fun DebugHudPill(
    playerPool: PlayerPool,
    refreshRateHz: Float,
    thermalStatusLabel: String,
    modifier: Modifier = Modifier
) {
    val telemetry by playerPool.telemetry.collectAsState()
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .background(Color(0x66000000))
            .border(0.8.dp, Color(0x33FFFFFF), RoundedCornerShape(8.dp))
            .padding(horizontal = 8.dp, vertical = 4.dp)
    ) {
        Text(
            text = "${refreshRateHz.roundToInt()}Hz · ${telemetry.droppedFrames} drops · $thermalStatusLabel",
            color = Color(0xFF9EF0D5),
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium
        )
    }
}

@Composable
private fun PermissionGateScreen(onRequestPermission: () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0B0B0F))
            .padding(32.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(
                imageVector = Icons.Rounded.VideoLibrary,
                contentDescription = null,
                tint = Color(0xFFFF4D79),
                modifier = Modifier.size(56.dp)
            )
            Spacer(modifier = Modifier.height(16.dp))
            Text(
                text = "Allow Video Access",
                color = Color.White,
                fontSize = 20.sp,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "RustShorts plays your local portrait videos completely offline — no data ever leaves your phone.",
                color = Color(0xFF9A9AA8),
                fontSize = 14.sp,
                textAlign = TextAlign.Center
            )
            Spacer(modifier = Modifier.height(22.dp))
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .background(Color(0xFFFF4D79))
                    .clickable(onClick = onRequestPermission)
                    .padding(horizontal = 26.dp, vertical = 12.dp)
            ) {
                Text("Grant Access", color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
private fun EmptyFeedScreen(
    tab: AppTab,
    portraitOnly: Boolean,
    hasExtraFilters: Boolean,
    onClearFilters: () -> Unit,
    onRescan: () -> Unit,
    onOpenSettings: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0B0B0F))
            .padding(32.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(
                imageVector = Icons.Rounded.VideoLibrary,
                contentDescription = null,
                tint = Color(0xFF666677),
                modifier = Modifier.size(48.dp)
            )
            Spacer(modifier = Modifier.height(12.dp))
            val msg = when (tab) {
                AppTab.LIKES -> "No loved shorts yet. Double-tap a video to add it here."
                AppTab.FAVORITES -> "No favorites yet. Tap the star icon to save videos here."
                else -> if (portraitOnly) {
                    "No portrait shorts matched your current filters."
                } else {
                    "No videos matched your current filters."
                }
            }
            Text(
                text = msg,
                color = Color(0xFF9A9AA8),
                fontSize = 14.sp,
                textAlign = TextAlign.Center
            )
            Spacer(modifier = Modifier.height(18.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (hasExtraFilters) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(50))
                            .background(Color(0xFF1F1F2B))
                            .border(1.dp, Color(0xFF2D2D3D), RoundedCornerShape(50))
                            .clickable(onClick = onClearFilters)
                            .padding(horizontal = 16.dp, vertical = 10.dp)
                    ) {
                        Text("Clear Filters", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    }
                } else {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(50))
                            .background(Color(0xFF1F1F2B))
                            .border(1.dp, Color(0xFF2D2D3D), RoundedCornerShape(50))
                            .clickable(onClick = onRescan)
                            .padding(horizontal = 18.dp, vertical = 10.dp)
                    ) {
                        Text("Rescan", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    }
                }
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .background(Color(0xFFFF4D79))
                        .clickable(onClick = onOpenSettings)
                        .padding(horizontal = 18.dp, vertical = 10.dp)
                ) {
                    Text("Settings", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}


@Composable
private fun HubBottomNavBar(
    activeHubTab: HubTab,
    onSelectLibrary: () -> Unit,
    onOpenShorts: () -> Unit,
    onSelectSettings: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(Color(0xFF12121A))
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(0.8.dp)
                .background(Color(0xFF232330))
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically
        ) {
            HubNavItem(
                icon = Icons.Rounded.VideoLibrary,
                label = "Library",
                selected = activeHubTab == HubTab.LIBRARY,
                accent = false,
                onClick = onSelectLibrary,
                modifier = Modifier.weight(1f)
            )
            HubNavItem(
                icon = Icons.Rounded.PlayCircle,
                label = "Shorts",
                selected = false,
                accent = true,
                onClick = onOpenShorts,
                modifier = Modifier.weight(1f)
            )
            HubNavItem(
                icon = Icons.Rounded.Settings,
                label = "Settings",
                selected = activeHubTab == HubTab.SETTINGS,
                accent = false,
                onClick = onSelectSettings,
                modifier = Modifier.weight(1f)
            )
        }
    }
}

@Composable
private fun HubNavItem(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    selected: Boolean,
    accent: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val tint = when {
        selected -> Color.White
        accent -> Color(0xFFFF4D79)
        else -> Color(0xFF8E8E9E)
    }
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick
            )
            .padding(vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(50))
                .background(
                    when {
                        selected -> Color.White.copy(alpha = 0.14f)
                        accent -> Color(0x26FF4D79)
                        else -> Color.Transparent
                    }
                )
                .padding(horizontal = 18.dp, vertical = 4.dp),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = tint,
                modifier = Modifier.size(22.dp)
            )
        }
        Text(
            text = label,
            color = tint,
            fontSize = 11.sp,
            fontWeight = if (selected || accent) FontWeight.SemiBold else FontWeight.Medium
        )
    }
}
