package com.shorts.rustplayer.ui

import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Restore
import androidx.compose.material.icons.rounded.Shuffle
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.VideoLibrary
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.shorts.rustplayer.FilterSettings
import com.shorts.rustplayer.LibrarySection
import com.shorts.rustplayer.SortMode
import com.shorts.rustplayer.ThumbnailCache
import com.shorts.rustplayer.UiState
import com.shorts.rustplayer.VideoItem
import kotlin.math.abs

private val LibBg = Color(0xFF0B0B0F)
private val CardBg = Color(0xFF15151C)
private val CardBorder = Color(0xFF242430)
private val PillActive = Color(0xFFFF4D79)
private val PillInactive = Color(0xFF1D1D26)
private val MutedText = Color(0xFF9A9AA8)

@Composable
fun LibraryScreen(
    uiState: UiState,
    isStandaloneHub: Boolean,
    gridStates: Map<LibrarySection, LazyGridState>,
    onSelectSection: (LibrarySection) -> Unit,
    onOpenVideo: (LibrarySection, String) -> Unit,
    onUnhideVideo: (String) -> Unit
) {
    val rootModifier = if (isStandaloneHub) {
        Modifier
            .fillMaxSize()
            .background(LibBg)
            .statusBarsPadding()
    } else {
        Modifier
            .fillMaxSize()
            .background(LibBg)
            .statusBarsPadding()
            .padding(top = 56.dp)
            .navigationBarsPadding()
    }

    Column(modifier = rootModifier) {
        if (isStandaloneHub) {
            Text(
                text = "Library",
                color = Color.White,
                fontSize = 26.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(start = 18.dp, end = 18.dp, top = 14.dp, bottom = 6.dp)
            )
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            LibrarySection.entries.forEach { sec ->
                val selected = (sec == uiState.librarySection)
                val countSuffix = when (sec) {
                    LibrarySection.HISTORY -> if (uiState.libraryHistory.isNotEmpty()) " ${uiState.libraryHistory.size}" else ""
                    LibrarySection.LIKES -> if (uiState.libraryLikes.isNotEmpty()) " ${uiState.libraryLikes.size}" else ""
                    LibrarySection.FAVORITES -> if (uiState.libraryFavorites.isNotEmpty()) " ${uiState.libraryFavorites.size}" else ""
                    LibrarySection.HIDDEN -> if (uiState.libraryHidden.isNotEmpty()) " ${uiState.libraryHidden.size}" else ""
                }
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .background(if (selected) Color.White.copy(alpha = 0.16f) else PillInactive)
                        .border(
                            width = 1.dp,
                            color = if (selected) Color.White.copy(alpha = 0.3f) else CardBorder,
                            shape = RoundedCornerShape(50)
                        )
                        .clickable { onSelectSection(sec) }
                        .padding(horizontal = 14.dp, vertical = 8.dp)
                ) {
                    Text(
                        text = "${sec.label}$countSuffix",
                        color = if (selected) Color.White else MutedText,
                        fontSize = 13.sp,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium
                    )
                }
            }
        }

        when (uiState.librarySection) {
            LibrarySection.HISTORY -> VideoThumbnailGrid(
                videos = uiState.libraryHistory,
                gridState = gridStates.getValue(LibrarySection.HISTORY),
                emptyMessage = "Videos you watch will show up here.",
                isHiddenGrid = false,
                onClickVideo = { onOpenVideo(LibrarySection.HISTORY, it.filePath) }
            )
            LibrarySection.LIKES -> VideoThumbnailGrid(
                videos = uiState.libraryLikes,
                gridState = gridStates.getValue(LibrarySection.LIKES),
                emptyMessage = "No liked shorts yet. Double-tap any video to love it.",
                isHiddenGrid = false,
                onClickVideo = { onOpenVideo(LibrarySection.LIKES, it.filePath) }
            )
            LibrarySection.FAVORITES -> VideoThumbnailGrid(
                videos = uiState.libraryFavorites,
                gridState = gridStates.getValue(LibrarySection.FAVORITES),
                emptyMessage = "No favorites yet. Tap the star icon to save shorts.",
                isHiddenGrid = false,
                onClickVideo = { onOpenVideo(LibrarySection.FAVORITES, it.filePath) }
            )
            LibrarySection.HIDDEN -> VideoThumbnailGrid(
                videos = uiState.libraryHidden,
                gridState = gridStates.getValue(LibrarySection.HIDDEN),
                emptyMessage = "No blocked videos.",
                isHiddenGrid = true,
                onClickVideo = { onUnhideVideo(it.filePath) }
            )
        }
    }
}

@Composable
private fun VideoThumbnailGrid(
    videos: List<VideoItem>,
    gridState: LazyGridState,
    emptyMessage: String,
    isHiddenGrid: Boolean,
    onClickVideo: (VideoItem) -> Unit
) {
    if (videos.isEmpty()) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(32.dp),
            contentAlignment = Alignment.Center
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(
                    imageVector = Icons.Rounded.VideoLibrary,
                    contentDescription = null,
                    tint = MutedText.copy(alpha = 0.5f),
                    modifier = Modifier.size(44.dp)
                )
                Spacer(modifier = Modifier.height(12.dp))
                Text(
                    text = emptyMessage,
                    color = MutedText,
                    fontSize = 14.sp
                )
            }
        }
        return
    }

    LazyVerticalGrid(
        state = gridState,
        columns = GridCells.Fixed(3),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxSize()
    ) {
        items(videos, key = { it.filePath }) { item ->
            ThumbnailCard(
                video = item,
                isHiddenCard = isHiddenGrid,
                onClick = { onClickVideo(item) }
            )
        }
    }
}

@Composable
private fun ThumbnailCard(
    video: VideoItem,
    isHiddenCard: Boolean,
    onClick: () -> Unit
) {
    val context = LocalContext.current
    var bmp by remember(video.filePath) {
        mutableStateOf<Bitmap?>(ThumbnailCache.getCached(video.filePath))
    }

    LaunchedEffect(video.filePath) {
        if (bmp == null) {
            bmp = ThumbnailCache.load(context, video.filePath, video.uri)
        }
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(9f / 16f)
            .clip(RoundedCornerShape(12.dp))
            .background(CardBg)
            .border(0.8.dp, CardBorder, RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
    ) {
        bmp?.let { bitmap ->
            Image(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = video.displayName,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        }

        Box(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .height(54.dp)
                .background(
                    Brush.verticalGradient(
                        listOf(Color.Transparent, Color(0xCC000000))
                    )
                )
        )

        Row(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(6.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            if (video.liked) {
                Box(
                    modifier = Modifier
                        .size(20.dp)
                        .clip(CircleShape)
                        .background(Color(0x99000000)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Favorite,
                        contentDescription = null,
                        tint = PillActive,
                        modifier = Modifier.size(12.dp)
                    )
                }
            }
            if (video.favorited) {
                Box(
                    modifier = Modifier
                        .size(20.dp)
                        .clip(CircleShape)
                        .background(Color(0x99000000)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Star,
                        contentDescription = null,
                        tint = Color(0xFFFFD166),
                        modifier = Modifier.size(12.dp)
                    )
                }
            }
        }

        if (isHiddenCard) {
            Box(
                modifier = Modifier
                    .align(Alignment.Center)
                    .clip(RoundedCornerShape(50))
                    .background(Color(0xAA101016))
                    .border(0.8.dp, Color.White.copy(alpha = 0.25f), RoundedCornerShape(50))
                    .padding(horizontal = 10.dp, vertical = 5.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Rounded.Restore,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(14.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Restore", color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Medium)
                }
            }
        }

        Row(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .fillMaxWidth()
                .padding(horizontal = 7.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = video.displayName,
                color = Color.White.copy(alpha = 0.9f),
                fontSize = 10.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Spacer(modifier = Modifier.width(4.dp))
            Text(
                text = video.durationLabel,
                color = Color.White,
                fontSize = 10.sp,
                fontWeight = FontWeight.SemiBold
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    uiState: UiState,
    onRescan: () -> Unit,
    onReshuffle: () -> Unit,
    onExportBackup: (android.net.Uri) -> Unit,
    onImportBackup: (android.net.Uri) -> Unit,
    onUpdateSettings: ((FilterSettings) -> FilterSettings, Boolean) -> Unit
) {
    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) onExportBackup(uri)
    }
    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) onImportBackup(uri)
    }
    val s = uiState.settings
    val st = uiState.stats

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(LibBg)
            .statusBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Text(
            text = "Settings",
            color = Color.White,
            fontSize = 26.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(start = 2.dp, top = 4.dp, bottom = 2.dp)
        )
        SettingsCard(title = "Library") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text(
                        text = "${st.portraitShorts} portrait shorts",
                        color = Color.White,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "${st.totalVideos} total · ${st.likedCount} loved · ${st.watchedCount} watched",
                        color = MutedText,
                        fontSize = 12.sp
                    )
                }
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .background(Color.White.copy(alpha = 0.12f))
                        .clickable(enabled = !uiState.isScanning, onClick = onRescan)
                        .padding(horizontal = 14.dp, vertical = 8.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (uiState.isScanning) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(14.dp),
                                strokeWidth = 2.dp,
                                color = Color.White
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Rounded.Refresh,
                                contentDescription = "Rescan",
                                tint = Color.White,
                                modifier = Modifier.size(15.dp)
                            )
                        }
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = if (uiState.isScanning) "Scanning" else "Rescan",
                            color = Color.White,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }
            }
        }

        SettingsCard(title = "Shorts Filter") {
            SettingToggleRow(
                title = "Portrait videos only",
                subtitle = "Hide landscape videos from For You",
                checked = s.portraitOnly,
                onCheckedChange = { checked ->
                    onUpdateSettings({ it.copy(portraitOnly = checked) }, true)
                }
            )
            Spacer(modifier = Modifier.height(10.dp))
            Text("Max length", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Medium)
            Spacer(modifier = Modifier.height(8.dp))
            val durationOptions = listOf(
                60_000L to "1 min",
                180_000L to "3 min",
                300_000L to "5 min",
                600_000L to "10 min",
                0L to "Unlimited"
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                durationOptions.forEach { (ms, label) ->
                    SelectChip(
                        label = label,
                        selected = s.maxDurationMs == ms,
                        onClick = { onUpdateSettings({ it.copy(maxDurationMs = ms) }, true) }
                    )
                }
            }
            Spacer(modifier = Modifier.height(12.dp))
            SettingToggleRow(
                title = "Unwatched only",
                subtitle = "Only show shorts you haven't watched yet",
                checked = s.unwatchedOnly,
                onCheckedChange = { checked ->
                    onUpdateSettings({ it.copy(unwatchedOnly = checked) }, true)
                }
            )
        }

        SettingsCard(title = "Feed Order") {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                SortMode.entries.forEach { mode ->
                    SelectChip(
                        label = mode.label,
                        selected = s.sortMode == mode,
                        onClick = { onUpdateSettings({ it.copy(sortMode = mode) }, true) }
                    )
                }
            }
            Spacer(modifier = Modifier.height(12.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(PillActive.copy(alpha = 0.2f))
                    .border(1.dp, PillActive.copy(alpha = 0.45f), RoundedCornerShape(12.dp))
                    .clickable(onClick = onReshuffle)
                    .padding(vertical = 10.dp),
                contentAlignment = Alignment.Center
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Rounded.Shuffle,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "Reshuffle",
                        color = Color.White,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }

        if (uiState.folders.isNotEmpty()) {
            val folderTitle = if (s.selectedFolders.isEmpty()) "Folders" else "Folders (${s.selectedFolders.size} selected)"
            SettingsCard(title = folderTitle) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    SelectChip(
                        label = "All folders",
                        selected = s.selectedFolders.isEmpty(),
                        onClick = { onUpdateSettings({ it.copy(selectedFolders = emptySet()) }, true) }
                    )
                    uiState.folders.forEach { folder ->
                        val isSelected = folder.name in s.selectedFolders
                        SelectChip(
                            label = "${folder.name} (${folder.count})",
                            selected = isSelected,
                            onClick = {
                                onUpdateSettings({ cur ->
                                    val next = if (folder.name in cur.selectedFolders) {
                                        cur.selectedFolders - folder.name
                                    } else {
                                        cur.selectedFolders + folder.name
                                    }
                                    cur.copy(selectedFolders = next)
                                }, true)
                            }
                        )
                    }
                }
            }
        }

        SettingsCard(title = "Playback & View") {
            Text("Playback speed", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Medium)
            Spacer(modifier = Modifier.height(8.dp))
            val speeds = listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                speeds.forEach { spd ->
                    SelectChip(
                        label = "${spd}x",
                        selected = abs(s.playbackSpeed - spd) < 0.05f,
                        onClick = { onUpdateSettings({ it.copy(playbackSpeed = spd) }, false) }
                    )
                }
            }
            Spacer(modifier = Modifier.height(12.dp))
            SettingToggleRow(
                title = "Fill screen (crop to edges)",
                subtitle = "Off = Fit full frame · On = Fill entire display",
                checked = s.fillScreen,
                onCheckedChange = { checked ->
                    onUpdateSettings({ it.copy(fillScreen = checked) }, false)
                }
            )
            Spacer(modifier = Modifier.height(8.dp))
            SettingToggleRow(
                title = "Performance HUD",
                subtitle = "Show refresh rate, dropped frames & thermal pill",
                checked = s.showDebugHud,
                onCheckedChange = { checked ->
                    onUpdateSettings({ it.copy(showDebugHud = checked) }, false)
                }
            )
        }

        SettingsCard(title = "Backup") {
            Text(
                text = "Save likes, favorites, history & blocked list to a JSON file for moving devices or keeping an extra copy.",
                color = MutedText,
                fontSize = 12.sp
            )
            Spacer(modifier = Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color.White.copy(alpha = 0.12f))
                        .border(1.dp, CardBorder, RoundedCornerShape(12.dp))
                        .clickable { exportLauncher.launch("rustshorts-backup.json") }
                        .padding(vertical = 10.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text("Export JSON", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(12.dp))
                        .background(PillActive.copy(alpha = 0.2f))
                        .border(1.dp, PillActive.copy(alpha = 0.45f), RoundedCornerShape(12.dp))
                        .clickable { importLauncher.launch(arrayOf("application/json", "*/*")) }
                        .padding(vertical = 10.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text("Import JSON", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }

        Spacer(modifier = Modifier.height(16.dp))
    }
}

@Composable
private fun SettingsCard(
    title: String,
    content: @Composable () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(CardBg)
            .border(1.dp, CardBorder, RoundedCornerShape(18.dp))
            .padding(16.dp)
    ) {
        Text(
            text = title,
            color = MutedText,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 0.6.sp
        )
        Spacer(modifier = Modifier.height(10.dp))
        content()
    }
}

@Composable
private fun SettingToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(text = title, color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Medium)
            Text(text = subtitle, color = MutedText, fontSize = 12.sp)
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Color.White,
                checkedTrackColor = PillActive,
                uncheckedThumbColor = Color(0xFFB0B0BE),
                uncheckedTrackColor = Color(0xFF282834)
            )
        )
    }
}

@Composable
fun SelectChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(if (selected) Color.White.copy(alpha = 0.18f) else PillInactive)
            .border(
                width = 1.dp,
                color = if (selected) PillActive else CardBorder,
                shape = RoundedCornerShape(50)
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 7.dp)
    ) {
        Text(
            text = label,
            color = if (selected) Color.White else MutedText,
            fontSize = 12.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium
        )
    }
}
