@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.feiniumusicgo.playback

import android.content.Context
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheEvictor
import androidx.media3.datasource.cache.CacheSpan
import androidx.media3.datasource.cache.ContentMetadataMutations
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.database.StandaloneDatabaseProvider
import dev.feiniumusicgo.MusicApp
import dev.feiniumusicgo.data.CachePolicy
import dev.feiniumusicgo.data.CacheType.AUDIO
import java.io.File

object PlaybackAudioCache {
    private const val CREATED = "custom_created_ms"
    @Volatile private var instance: SimpleCache? = null

    private fun get(app: MusicApp): SimpleCache = instance ?: synchronized(this) {
        instance ?: SimpleCache(
            File(app.cacheDir, "playback-audio"),
            AudioEvictor(app.cachePolicy),
            StandaloneDatabaseProvider(app),
        ).also { instance = it }
    }

    fun factory(app: MusicApp) = DataSource.Factory {
        val source = DataSource.Factory { FeiniuDataSource(app.api) { app.ensureSession() } }
        if (!app.cachePolicy.enabled(AUDIO)) source.createDataSource()
        else cached(app, source)
    }

    fun cached(context: Context, upstream: DataSource.Factory): CacheDataSource {
        val app = context.applicationContext as MusicApp
        val cache = get(app)
        return CacheDataSource.Factory()
            .setCache(cache)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
            .setCacheKeyFactory { spec ->
                // The item's key already contains account, track ID and audio quality.
                val key = spec.key ?: spec.uri.toString()
                synchronized(cache) {
                    val now = System.currentTimeMillis()
                    val created = cache.getContentMetadata(key).get(CREATED, 0L)
                    if (now - created !in 0 until app.cachePolicy.ttl(AUDIO)) {
                        cache.removeResource(key)
                        cache.applyContentMetadataMutations(key, ContentMetadataMutations().set(CREATED, now))
                    }
                }
                key
            }
            .setUpstreamDataSourceFactory(upstream)
            .createDataSource()
    }

    // Called on an IO dispatcher. Never release the cache while the player is using it.
    fun maintain(app: MusicApp, clear: Boolean): Long {
        val cache = get(app)
        synchronized(cache) {
            val now = System.currentTimeMillis()
            for (key in cache.keys.toList()) {
                val created = cache.getContentMetadata(key).get(CREATED, 0L)
                if (clear || now - created !in 0 until app.cachePolicy.ttl(AUDIO)) cache.removeResource(key)
            }
            trim(cache, app.cachePolicy.limit(AUDIO))
            return cache.cacheSpace
        }
    }

    private fun trim(cache: Cache, limit: Long) {
        if (cache.cacheSpace <= limit) return
        val spans = cache.keys.flatMap { cache.getCachedSpans(it) }.sortedBy { it.lastTouchTimestamp }
        for (span in spans) {
            if (cache.cacheSpace <= limit) break
            cache.removeSpan(span)
        }
    }

    private class AudioEvictor(private val policy: CachePolicy) : CacheEvictor {
        override fun requiresCacheSpanTouches() = true
        override fun onCacheInitialized() = Unit
        override fun onStartFile(cache: Cache, key: String, position: Long, length: Long) = Unit
        override fun onSpanAdded(cache: Cache, span: CacheSpan) = trim(cache, policy.limit(AUDIO))
        override fun onSpanRemoved(cache: Cache, span: CacheSpan) = Unit
        override fun onSpanTouched(cache: Cache, oldSpan: CacheSpan, newSpan: CacheSpan) = Unit
    }
}
