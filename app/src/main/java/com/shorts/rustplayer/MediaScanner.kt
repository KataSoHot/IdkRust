package com.shorts.rustplayer

import android.content.ContentUris
import android.content.Context
import android.provider.MediaStore

object MediaScanner {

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

                    // Canonical path identity: prefer absolute filesystem path from MediaStore.DATA,
                    // falling back to normalized RELATIVE_PATH + DISPLAY_NAME.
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
