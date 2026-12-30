package dev.feiniumusicgo.data

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class CoverRepository(private val api: FeiniuApi) {
    private data class Image(val bitmap: Bitmap, val loadedAt: Long)
    private val cache = object : LruCache<String, Image>(12 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Image) = value.bitmap.byteCount
    }
    @Volatile private var generation = 0L

    suspend fun load(id: String, pixels: Int = 1024): Bitmap? = withContext(Dispatchers.IO) {
        if (id.isEmpty()) return@withContext null
        val policy = api.cache.policy
        val type = CacheType.METADATA
        val limit = when {
            pixels <= 96 -> 96
            pixels <= 192 -> 192
            pixels <= 384 -> 384
            else -> 1024
        }
        val key = "$id/$limit"
        if (policy.enabled(type)) cache.get(key)?.let {
            if (System.currentTimeMillis() - it.loadedAt < policy.ttl(type)) return@withContext it.bitmap
        }
        val current = generation
        val bytes = api.cover(id)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val sample = BitmapFactory.Options().apply {
            inSampleSize = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / (inSampleSize * 2) >= limit) inSampleSize *= 2
        }
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, sample)
        synchronized(cache) {
            if (current == generation && bitmap != null && policy.enabled(type)) cache.put(key, Image(bitmap, System.currentTimeMillis()))
            if (current == generation) bitmap else null
        }
    }

    fun clear() { synchronized(cache) { generation++; cache.evictAll() } }
}
