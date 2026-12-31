package com.shorts.rustplayer

import android.content.ContentUris
import android.content.Context
import android.media.MediaScannerConnection
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

object MediaScanner {

    private val VIDEO_EXTS = setOf("mp4", "mkv", "webm", "mov", "m4v", "3gp", "ts")

    /**
     * Finds video files on disk that MediaStore hasn't indexed yet (e.g. written by ffmpeg/Termux)
     * and asks Android's MediaScannerConnection to index them before querying MediaStore.
     */
    fun triggerMediaScanForNewFiles(context: Context, extraFolders: Set<String> = emptySet()) {
        val indexedPaths = HashSet<String>(4096)
        val indexedParents = HashSet<File>()
        try {
            context.contentResolver.query(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.Video.Media.DATA),
                null,
                null,
                null
            )?.use { cursor ->
                val dataCol = cursor.getColumnIndex(MediaStore.Video.Media.DATA)
                if (dataCol >= 0) {
                    while (cursor.moveToNext()) {
                        val p = cursor.getString(dataCol)?.trim()?.replace(Regex("/+"), "/")
                        if (!p.isNullOrEmpty()) {
                            indexedPaths.add(p)
                            File(p).parentFile?.let { indexedParents.add(it) }
                        }
                    }
                }
            }
        } catch (_: Exception) {}

        val roots = LinkedHashSet<File>()
        listOf(
            Environment.DIRECTORY_DOWNLOADS,
            Environment.DIRECTORY_MOVIES,
            Environment.DIRECTORY_DCIM
        ).forEach { dirType ->
            @Suppress("DEPRECATION")
            val dir = Environment.getExternalStoragePublicDirectory(dirType)
            if (dir != null && dir.exists() && dir.isDirectory) roots.add(dir)
        }
        for (p in indexedParents) {
            if (p.exists() && p.isDirectory) roots.add(p)
        }

        val toScan = LinkedHashSet<String>()
        val visited = HashSet<String>()

        fun walk(dir: File, depth: Int) {
            if (depth > 3 || toScan.size >= 500) return
            val canonical = try { dir.canonicalPath } catch (_: Exception) { dir.absolutePath }
            if (!visited.add(canonical)) return
            val children = try { dir.listFiles() } catch (_: Exception) { null } ?: return
            if (children.any { it.name == ".nomedia" }) return
            for (f in children) {
                if (f.isDirectory) {
                    if (!f.name.startsWith(".")) walk(f, depth + 1)
                } else if (f.isFile && f.length() > 0L) {
                    val lower = f.name.lowercase()
                    if (lower.startsWith(".trashed") || lower.endsWith(".tmp") || lower.endsWith(".part")) continue
                    val ext = f.extension.lowercase()
                    if (ext in VIDEO_EXTS) {
                        val norm = f.absolutePath.replace(Regex("/+"), "/")
                        if (norm !in indexedPaths) {
                            toScan.add(norm)
                        }
                    }
                }
            }
        }

        for (r in roots) {
            if (extraFolders.isNotEmpty()) {
                val match = extraFolders.any { r.name.equals(it, ignoreCase = true) }
                if (match || r.parentFile == null || r.name in setOf("Download", "Movies", "DCIM")) {
                    walk(r, 0)
                }
            } else {
                walk(r, 0)
            }
        }

        if (toScan.isEmpty()) return
        val paths = toScan.toTypedArray()
        val latch = CountDownLatch(paths.size)
        try {
            MediaScannerConnection.scanFile(context, paths, null) { _, _ ->
                latch.countDown()
            }
            latch.await(5, TimeUnit.SECONDS)
        } catch (_: Exception) {}
    }

    @Suppress("DEPRECATION")
    fun scanDeviceVideos(context: Context): List<ScannedVideo> {
        val results = ArrayList<ScannedVideo>(256)
        val collection = MediaStore.Video.Media.EXTERNAL_CONTENT_URI

        val projection = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DATA,
            MediaStore.Video.Media.RELATIVE_PATH,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.BUCKET_DISPLAY_NAME,
            MediaStore.Video.Media.DURATION,
            MediaStore.Video.Media.SIZE,
            MediaStore.Video.Media.WIDTH,
            MediaStore.Video.Media.HEIGHT,
            MediaStore.Video.Media.ORIENTATION,
            MediaStore.Video.Media.DATE_ADDED,
            MediaStore.Video.Media.DATE_MODIFIED,
            MediaStore.Video.Media.MIME_TYPE
        )

        val selection = "${MediaStore.Video.Media.SIZE} > 0"
        val sortOrder = "${MediaStore.Video.Media.DATE_ADDED} DESC"

        try {
            context.contentResolver.query(
                collection,
                projection,
                selection,
                null,
                sortOrder
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
                val dataCol = cursor.getColumnIndex(MediaStore.Video.Media.DATA)
                val relPathCol = cursor.getColumnIndex(MediaStore.Video.Media.RELATIVE_PATH)
                val nameCol = cursor.getColumnIndex(MediaStore.Video.Media.DISPLAY_NAME)
                val bucketCol = cursor.getColumnIndex(MediaStore.Video.Media.BUCKET_DISPLAY_NAME)
                val durCol = cursor.getColumnIndex(MediaStore.Video.Media.DURATION)
                val sizeCol = cursor.getColumnIndex(MediaStore.Video.Media.SIZE)
                val widthCol = cursor.getColumnIndex(MediaStore.Video.Media.WIDTH)
                val heightCol = cursor.getColumnIndex(MediaStore.Video.Media.HEIGHT)
                val orientCol = cursor.getColumnIndex(MediaStore.Video.Media.ORIENTATION)
                val addedCol = cursor.getColumnIndex(MediaStore.Video.Media.DATE_ADDED)
                val modCol = cursor.getColumnIndex(MediaStore.Video.Media.DATE_MODIFIED)
                val mimeCol = cursor.getColumnIndex(MediaStore.Video.Media.MIME_TYPE)

                while (cursor.moveToNext()) {
                    val id = cursor.getLong(idCol)
                    val displayName = if (nameCol >= 0) cursor.getString(nameCol) ?: "video_$id.mp4" else "video_$id.mp4"
                    val lowerName = displayName.lowercase()
                    if (lowerName.endsWith(".tmp") || lowerName.endsWith(".part") || lowerName.startsWith(".trashed")) {
                        continue
                    }

                    val mime = if (mimeCol >= 0) cursor.getString(mimeCol) ?: "" else ""
                    if (mime.isNotEmpty() && !mime.startsWith("video/")) {
                        continue
                    }

                    val sizeBytes = if (sizeCol >= 0) cursor.getLong(sizeCol) else 0L
                    if (sizeBytes <= 0L) continue

                    val rawData = if (dataCol >= 0) cursor.getString(dataCol) else null
                    val rawRelPath = if (relPathCol >= 0) cursor.getString(relPathCol) else null
                    val folder = (if (bucketCol >= 0) cursor.getString(bucketCol) else null)
                        ?.takeIf { it.isNotBlank() }
                        ?: "Videos"

                    val filePath = buildCanonicalPath(rawData, rawRelPath, folder, displayName)

                    val durationMs = if (durCol >= 0) cursor.getLong(durCol) else 0L
                    val rawW = if (widthCol >= 0) cursor.getInt(widthCol) else 0
                    val rawH = if (heightCol >= 0) cursor.getInt(heightCol) else 0
                    val orientation = if (orientCol >= 0) cursor.getInt(orientCol) else 0

                    val (effW, effH) = if (orientation == 90 || orientation == 270) {
                        rawH to rawW
                    } else {
                        rawW to rawH
                    }

                    val dateAdded = if (addedCol >= 0) cursor.getLong(addedCol) else 0L
                    val dateModified = if (modCol >= 0) cursor.getLong(modCol) else 0L
                    val contentUri = ContentUris.withAppendedId(collection, id).toString()

                    results.add(
                        ScannedVideo(
                            filePath = filePath,
                            mediaId = id,
                            uri = contentUri,
                            displayName = displayName,
                            folder = folder,
                            durationMs = durationMs,
                            sizeBytes = sizeBytes,
                            width = effW,
                            height = effH,
                            dateAdded = dateAdded,
                            dateModified = dateModified
                        )
                    )
                }
            }
        } catch (_: SecurityException) {
            return emptyList()
        } catch (_: Exception) {
            return emptyList()
        }

        return results
    }

    private fun buildCanonicalPath(
        data: String?,
        relativePath: String?,
        folder: String,
        displayName: String
    ): String {
        val cleanedData = data?.trim()
        if (!cleanedData.isNullOrEmpty()) {
            return cleanedData.replace(Regex("/+"), "/")
        }
        val cleanedRel = relativePath?.trim()?.trim('/')
        return if (!cleanedRel.isNullOrEmpty()) {
            "/$cleanedRel/$displayName".replace(Regex("/+"), "/")
        } else {
            "/$folder/$displayName".replace(Regex("/+"), "/")
        }
    }
}
