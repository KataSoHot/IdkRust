package com.shorts.rustplayer

import org.json.JSONArray
import org.json.JSONObject

/**
 * JNI bridge to the Rust SQLite + OsRng shuffle core.
 * Videos are uniquely identified by their normalized `filePath` so moving or hiding
 * folders and returning them to the same path restores likes, favorites, and history.
 */
object RustBridge {
    init {
        System.loadLibrary("rustshorts_core")
    }

    private external fun nativeInitDb(dbPath: String): Boolean
    private external fun nativeSyncVideos(videosJson: String): Int
    private external fun nativeQueryFeed(queryJson: String): String
    private external fun nativeSetLiked(filePath: String, liked: Boolean): Boolean
    private external fun nativeSetFavorited(filePath: String, favorited: Boolean): Boolean
    private external fun nativeSetHidden(filePath: String, hidden: Boolean): Boolean
    private external fun nativeDeleteVideo(filePath: String): Boolean
    private external fun nativeMarkWatched(filePath: String, timestampMs: Long): Boolean
    private external fun nativeSavePosition(filePath: String, positionMs: Long): Boolean
    private external fun nativeGetFolders(portraitOnly: Boolean, maxDurationMs: Long): String
    private external fun nativeGetStats(maxDurationMs: Long): String
    private external fun nativeExportBackup(): String
    private external fun nativeImportBackup(backupJson: String): Int

    fun initDb(dbPath: String): Boolean = nativeInitDb(dbPath)

    fun syncVideos(items: List<ScannedVideo>): Int {
        val arr = JSONArray()
        for (v in items) {
            val obj = JSONObject()
            obj.put("file_path", v.filePath)
            obj.put("media_id", v.mediaId)
            obj.put("uri", v.uri)
            obj.put("display_name", v.displayName)
            obj.put("folder", v.folder)
            obj.put("duration_ms", v.durationMs)
            obj.put("size_bytes", v.sizeBytes)
            obj.put("width", v.width)
            obj.put("height", v.height)
            obj.put("date_added", v.dateAdded)
            obj.put("date_modified", v.dateModified)
            arr.put(obj)
        }
        return nativeSyncVideos(arr.toString())
    }

    fun queryFeed(
        feedType: String,
        folders: Set<String> = emptySet(),
        sortMode: SortMode = SortMode.RANDOM,
        unwatchedOnly: Boolean = false,
        portraitOnly: Boolean = true,
        maxDurationMs: Long = 180_000L
    ): List<VideoItem> {
        val q = JSONObject().apply {
            put("feed_type", feedType)
            put("folder", JSONObject.NULL)
            put("folders", JSONArray(folders.toList()))
            put("sort_mode", sortMode.key)
            put("unwatched_only", unwatchedOnly)
            put("portrait_only", portraitOnly)
            put("max_duration_ms", maxDurationMs)
        }
        val raw = nativeQueryFeed(q.toString())
        return parseVideoList(raw)
    }

    fun setLiked(filePath: String, liked: Boolean): Boolean = nativeSetLiked(filePath, liked)
    fun setFavorited(filePath: String, favorited: Boolean): Boolean = nativeSetFavorited(filePath, favorited)
    fun setHidden(filePath: String, hidden: Boolean): Boolean = nativeSetHidden(filePath, hidden)
    fun deleteVideo(filePath: String): Boolean = nativeDeleteVideo(filePath)
    fun markWatched(filePath: String, timestampMs: Long): Boolean = nativeMarkWatched(filePath, timestampMs)
    fun savePosition(filePath: String, positionMs: Long): Boolean = nativeSavePosition(filePath, positionMs)
    fun exportBackup(): String = nativeExportBackup()
    fun importBackup(backupJson: String): Int = nativeImportBackup(backupJson)

    fun getFolders(portraitOnly: Boolean, maxDurationMs: Long): List<FolderInfo> {
        val raw = nativeGetFolders(portraitOnly, maxDurationMs)
        return try {
            val arr = JSONArray(raw)
            buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    add(FolderInfo(o.optString("name", "Videos"), o.optLong("count", 0L)))
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun getStats(maxDurationMs: Long): LibraryStats {
        val raw = nativeGetStats(maxDurationMs)
        return try {
            val o = JSONObject(raw)
            LibraryStats(
                totalVideos = o.optLong("total_videos", 0L),
                portraitShorts = o.optLong("portrait_shorts", 0L),
                likedCount = o.optLong("liked_count", 0L),
                favoritedCount = o.optLong("favorited_count", 0L),
                watchedCount = o.optLong("watched_count", 0L),
                hiddenCount = o.optLong("hidden_count", 0L)
            )
        } catch (_: Exception) {
            LibraryStats()
        }
    }

    private fun parseVideoList(raw: String): List<VideoItem> {
        return try {
            val arr = JSONArray(raw)
            buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    add(
                        VideoItem(
                            filePath = o.getString("file_path"),
                            mediaId = o.optLong("media_id", 0L),
                            uri = o.getString("uri"),
                            displayName = o.optString("display_name", "Untitled"),
                            folder = o.optString("folder", "Videos"),
                            durationMs = o.optLong("duration_ms", 0L),
                            sizeBytes = o.optLong("size_bytes", 0L),
                            width = o.optInt("width", 0),
                            height = o.optInt("height", 0),
                            dateAdded = o.optLong("date_added", 0L),
                            dateModified = o.optLong("date_modified", 0L),
                            liked = o.optBoolean("liked", false),
                            favorited = o.optBoolean("favorited", false),
                            watched = o.optBoolean("watched", false),
                            watchCount = o.optLong("watch_count", 0L),
                            lastWatchedAt = o.optLong("last_watched_at", 0L),
                            lastPositionMs = o.optLong("last_position_ms", 0L),
                            isHidden = o.optBoolean("is_hidden", false)
                        )
                    )
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }
}
