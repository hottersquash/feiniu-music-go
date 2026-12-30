@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.feiniumusicgo.playback

import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.cache.CacheWriter
import dev.feiniumusicgo.data.ApiException
import dev.feiniumusicgo.data.FeiniuApi
import dev.feiniumusicgo.data.StreamQuality
import okhttp3.Call
import okhttp3.Response
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext

enum class PrefetchResult { COMPLETE, RETRYABLE_FAILURE, PERMANENT_FAILURE }

// 播放器只看到 feiniu://song/<guid>；会话 Cookie 与 authx 只存在于网络层。
class FeiniuDataSource(
    private val api: FeiniuApi,
    private val restoreForPlayback: (suspend () -> Unit)? = null,
) : BaseDataSource(true) {

    private var response: Response? = null
    private var input: InputStream? = null
    private var uri: Uri? = null
    @Volatile private var activeCall: Call? = null
    private var remaining = C.LENGTH_UNSET.toLong()
    private var opened = false

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        val id = dataSpec.uri.pathSegments.singleOrNull()
        if (dataSpec.uri.scheme != "feiniu" || dataSpec.uri.authority != "song" || id.isNullOrEmpty()) {
            throw ApiException("无效的播放条目，请重新选择歌曲")
        }
        uri = dataSpec.uri
        val quality = StreamQuality.fromKey(dataSpec.uri.getQueryParameter("quality").orEmpty())
        val accountId = dataSpec.uri.getQueryParameter("account")?.takeIf { it.isNotEmpty() }
            ?: throw ApiException("播放条目缺少账号归属，请重新选择歌曲")
        try {
            // ExoPlayer opens the upstream on its loader thread. AAOS may prepare a saved
            // queue before it asks for any folders, without ever starting MainActivity.
            if (!api.isAuthenticated() && restoreForPlayback != null) {
                runBlocking { restoreForPlayback.invoke() }
            }
            val result = api.stream(id, dataSpec.position, dataSpec.length, quality, accountId) { call -> activeCall = call }
            response = result
            val body = result.body ?: throw ApiException("音频流为空")
            input = body.byteStream()
            if (result.header("Accept-Ranges")?.equals("none", true) == true) {
                throw ApiException("服务器未提供音频字节定位，请检查飞牛音乐版本")
            }
            var skip = if (result.code == 200) dataSpec.position else 0L
            if (result.code == 206) {
                val rangeStart = result.header("Content-Range")?.substringAfter("bytes ")?.substringBefore('-')?.toLongOrNull()
                if (rangeStart != dataSpec.position) throw ApiException("服务器返回的音频范围无效")
            }
            // 某些代理忽略 Range；按字节精确跳过，不把字节偏移误当成时间。
            val buffer = ByteArray(16 * 1024)
            while (skip > 0) {
                if (Thread.currentThread().isInterrupted) throw ApiException("播放请求已取消")
                val count = input!!.read(buffer, 0, minOf(buffer.size.toLong(), skip).toInt())
                if (count == -1) throw EOFException()
                skip -= count
            }
            val available = body.contentLength().let {
                if (it < 0) C.LENGTH_UNSET.toLong() else (it - if (result.code == 200) dataSpec.position else 0).coerceAtLeast(0)
            }
            remaining = if (dataSpec.length != C.LENGTH_UNSET.toLong() && available != C.LENGTH_UNSET.toLong()) {
                minOf(dataSpec.length, available)
            } else if (dataSpec.length != C.LENGTH_UNSET.toLong()) {
                dataSpec.length
            } else {
                available
            }
            opened = true
            transferStarted(dataSpec)
            return remaining
        } catch (error: IOException) {
            close()
            val cause = (error as? DataSourceException)?.cause as? IOException ?: error
            throw FeiniuApi.safeNetworkError(cause)
        } catch (_: Exception) {
            close()
            throw ApiException("无法打开音频流，请重新选择歌曲")
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining == 0L) return C.RESULT_END_OF_INPUT
        try {
            val count = input?.read(
                buffer,
                offset,
                if (remaining == C.LENGTH_UNSET.toLong()) length else minOf(length.toLong(), remaining).toInt(),
            ) ?: return C.RESULT_END_OF_INPUT
            if (count == -1) {
                // Let Media3 reopen the stream at the last consumed byte.
                if (remaining > 0) throw ApiException("音频流提前中断，请重试", retryableNetwork = true)
                return C.RESULT_END_OF_INPUT
            }
            if (remaining != C.LENGTH_UNSET.toLong()) remaining -= count
            bytesTransferred(count)
            return count
        } catch (error: IOException) {
            val cause = (error as? DataSourceException)?.cause as? IOException ?: error
            throw FeiniuApi.safeNetworkError(cause)
        }
    }

    override fun getUri(): Uri? = uri
    override fun getResponseHeaders(): Map<String, List<String>> = response?.headers?.toMultimap() ?: emptyMap()

    override fun close() {
        activeCall?.cancel()
        activeCall = null
        try { input?.close() } catch (_: IOException) { /* Do not print transport details. */ }
        response?.close()
        input = null
        response = null
        uri = null
        if (opened) {
            opened = false
            transferEnded()
        }
    }

    @OptIn(InternalCoroutinesApi::class)
    suspend fun prefetchNext(context: Context, mediaItem: androidx.media3.common.MediaItem): PrefetchResult {
        val itemUri = mediaItem.localConfiguration?.uri ?: return PrefetchResult.PERMANENT_FAILURE
        if (itemUri.scheme != "feiniu" || itemUri.authority != "song") return PrefetchResult.PERMANENT_FAILURE

        val dataSpec = DataSpec.Builder()
            .setUri(itemUri)
            .setKey(mediaItem.localConfiguration?.customCacheKey ?: itemUri.toString())
            .setPosition(0)
            .setLength(PREFETCH_BYTES)
            .setFlags(DataSpec.FLAG_ALLOW_CACHE_FRAGMENTATION)
            .build()

        return withContext(Dispatchers.IO) {
            val upstream = FeiniuDataSource(api)
            val cacheSource = PlaybackAudioCache.cached(context, DataSource.Factory { upstream })
            val cacheWriter = CacheWriter(cacheSource, dataSpec, ByteArray(64 * 1024), null)
            try {
                withTimeout(PREFETCH_NETWORK_TIMEOUT_MS.toLong()) {
                    val cancellation = currentCoroutineContext().job.invokeOnCompletion(
                        onCancelling = true,
                        invokeImmediately = false,
                    ) { cause ->
                        if (cause is CancellationException) {
                            cacheWriter.cancel()
                            upstream.cancel()
                        }
                    }
                    try {
                        cacheWriter.cache()
                        PrefetchResult.COMPLETE
                    } finally {
                        cancellation.dispose()
                    }
                }
            } catch (cancelled: CancellationException) {
                cacheWriter.cancel()
                upstream.cancel()
                throw cancelled
            } catch (_: TimeoutCancellationException) {
                cacheWriter.cancel()
                upstream.cancel()
                PrefetchResult.RETRYABLE_FAILURE
            } catch (_: Exception) {
                // Preparing the next track is best-effort and never fails the active track.
                PrefetchResult.RETRYABLE_FAILURE
            } finally {
                upstream.close()
            }
        }
    }

    fun cancel() {
        activeCall?.cancel()
    }

    companion object {
        private const val PREFETCH_BYTES = 512L * 1024L
        private const val PREFETCH_NETWORK_TIMEOUT_MS = 15_000
    }
}
