package com.shorts.rustplayer

import java.util.Locale

data class VideoItem(
    val filePath: String,
    val mediaId: Long,
    val uri: String,
    val displayName: String,
    val folder: String,
    val durationMs: Long,
    val sizeBytes: Long,
    val width: Int,
    val height: Int,
    val dateAdded: Long,
    val dateModified: Long,
    val liked: Boolean,
    val favorited: Boolean,
    val watched: Boolean,
    val watchCount: Long,
    val lastWatchedAt: Long,
    val lastPositionMs: Long,
    val isHidden: Boolean
) {
    val resolutionLabel: String
        get() {
            val shortSide = minOf(width, height)
            return when {
                shortSide >= 2160 -> "4K"
                shortSide >= 1440 -> "1440p"
                shortSide >= 1080 -> "1080p"
                shortSide >= 720 -> "720p"
                shortSide >= 480 -> "480p"
                shortSide > 0 -> "${shortSide}p"
                else -> "HD"
            }
        }

    val sizeLabel: String
        get() = when {
            sizeBytes >= 1024L * 1024L * 1024L ->
                String.format(Locale.US, "%.2f GB", sizeBytes / (1024.0 * 1024.0 * 1024.0))
            sizeBytes >= 1024L * 1024L ->
                String.format(Locale.US, "%.1f MB", sizeBytes / (1024.0 * 1024.0))
            sizeBytes >= 1024L ->
                String.format(Locale.US, "%d KB", sizeBytes / 1024L)
            else -> "$sizeBytes B"
        }

    val durationLabel: String
        get() = formatDurationMs(durationMs)
}

fun formatDurationMs(ms: Long): String {
    val totalSec = (ms.coerceAtLeast(0L) / 1000L)
    val mins = totalSec / 60L
    val secs = totalSec % 60L
    return String.format(Locale.US, "%d:%02d", mins, secs)
}

data class ScannedVideo(
    val filePath: String,
    val mediaId: Long,
    val uri: String,
    val displayName: String,
    val folder: String,
    val durationMs: Long,
    val sizeBytes: Long,
    val width: Int,
    val height: Int,
    val dateAdded: Long,
    val dateModified: Long
)

data class FolderInfo(
    val name: String,
    val count: Long
)

data class LibraryStats(
    val totalVideos: Long = 0L,
    val portraitShorts: Long = 0L,
    val likedCount: Long = 0L,
    val favoritedCount: Long = 0L,
    val watchedCount: Long = 0L,
    val hiddenCount: Long = 0L
)

enum class AppTab(val label: String, val feedKey: String) {
    FOR_YOU("For You", "for_you"),
    LIKES("Likes", "likes"),
    FAVORITES("Favorites", "favorites"),
    LIBRARY("Library", "library")
}

enum class HubTab(val label: String) {
    LIBRARY("Library"),
    SETTINGS("Settings")
}

enum class LibrarySection(val label: String) {
    HISTORY("History"),
    LIKES("Likes"),
    FAVORITES("Favorites"),
    HIDDEN("Blocked")
}

enum class SortMode(val key: String, val label: String) {
    RANDOM("random", "Random"),
    NEWEST("newest", "Newest"),
    OLDEST("oldest", "Oldest"),
    SHORTEST("shortest", "Shortest"),
    LONGEST("longest", "Longest");

    companion object {
        fun fromKey(key: String?): SortMode =
            entries.firstOrNull { it.key == key } ?: RANDOM
    }
}

data class FilterSettings(
    val portraitOnly: Boolean = true,
    val maxDurationMs: Long = 180_000L, // Default: 3 minutes
    val unwatchedOnly: Boolean = false,
    val selectedFolders: Set<String> = emptySet(),
    val sortMode: SortMode = SortMode.RANDOM,
    val playbackSpeed: Float = 1.0f,
    val fillScreen: Boolean = false,
    val showDebugHud: Boolean = false
)

data class TabFeedState(
    val videos: List<VideoItem> = emptyList(),
    val currentIndex: Int = 0,
    val savedPositionMs: Long = 0L,
    val userPaused: Boolean = false,
    val isLoaded: Boolean = false,
    val generation: Int = 0
) {
    val currentVideo: VideoItem?
        get() = videos.getOrNull(currentIndex)
}

data class SnackbarEvent(
    val id: Long,
    val message: String,
    val undoHideFilePath: String? = null
)
