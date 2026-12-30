package com.shorts.rustplayer

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.util.LruCache
import android.util.Size
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

object ThumbnailCache {
    private val maxKb = ((Runtime.getRuntime().maxMemory() / 1024L) / 10L)
        .toInt()
        .coerceIn(16_384, 48_000)

    private val cache = object : LruCache<String, Bitmap>(maxKb) {
        override fun sizeOf(key: String, value: Bitmap): Int = (value.byteCount / 1024).coerceAtLeast(1)
    }

    fun getCached(filePath: String): Bitmap? = cache.get(filePath)

    suspend fun load(context: Context, filePath: String, uriString: String): Bitmap? {
        cache.get(filePath)?.let { return it }
        return withContext(Dispatchers.IO) {
            cache.get(filePath)?.let { return@withContext it }
            try {
                val bmp = context.contentResolver.loadThumbnail(
                    Uri.parse(uriString),
                    Size(360, 640),
                    null
                )
                cache.put(filePath, bmp)
                bmp
            } catch (_: Exception) {
                null
            }
        }
    }
}
