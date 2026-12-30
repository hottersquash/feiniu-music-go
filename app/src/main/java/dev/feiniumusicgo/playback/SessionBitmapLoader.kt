@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.feiniumusicgo.playback

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.media3.common.util.BitmapLoader
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import dev.feiniumusicgo.data.ApiException
import dev.feiniumusicgo.data.CoverRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class SessionBitmapLoader(private val covers: CoverRepository, private val scope: CoroutineScope) : BitmapLoader {
    override fun supportsMimeType(mimeType: String) = mimeType.startsWith("image/")

    override fun decodeBitmap(data: ByteArray): ListenableFuture<Bitmap> = submit {
        BitmapFactory.decodeByteArray(data, 0, data.size) ?: throw ApiException("封面格式不支持")
    }

    override fun loadBitmap(uri: Uri): ListenableFuture<Bitmap> = submit {
        if (uri.scheme != "feiniu" || uri.authority != "cover") throw ApiException("无效的封面")
        covers.load(uri.lastPathSegment.orEmpty()) ?: throw ApiException("没有可用封面")
    }

    private fun submit(block: suspend () -> Bitmap): ListenableFuture<Bitmap> {
        val future = SettableFuture.create<Bitmap>()
        val job = scope.launch(Dispatchers.IO) {
            try { future.set(block()) }
            catch (_: Exception) { future.setException(ApiException("封面暂不可用")) }
        }
        future.addListener({ if (future.isCancelled) job.cancel() }, { it.run() })
        return future
    }
}
