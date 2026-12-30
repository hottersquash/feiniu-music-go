@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.feiniumusicgo.voice

import android.app.Activity
import android.app.SearchManager
import android.content.ComponentName
import android.content.Context
import android.os.Bundle
import android.provider.MediaStore
import android.util.Log
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionToken
import dev.feiniumusicgo.playback.PlaybackService

// No layout or retained Activity: connection/request futures own the short-lived controller.
class VoiceSearchActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent?.action == MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH) {
            val args = Bundle().apply {
                for (key in listOf(SearchManager.QUERY, MediaStore.EXTRA_MEDIA_FOCUS, MediaStore.EXTRA_MEDIA_ARTIST,
                    MediaStore.EXTRA_MEDIA_ALBUM, MediaStore.EXTRA_MEDIA_TITLE))
                    putString(key, intent.getStringExtra(key).orEmpty().take(1024))
            }
            VoiceSearchDispatch.send(applicationContext, args)
        }
        finish()
    }
}

private object VoiceSearchDispatch {
    fun send(context: Context, args: Bundle) {
        val connection = MediaController.Builder(context, SessionToken(context,
            ComponentName(context, PlaybackService::class.java))).buildAsync()
        connection.addListener({
            val controller = try { connection.get() } catch (_: Exception) {
                Log.w("VoiceSearch", "无法连接音乐服务，请打开应用后重试")
                return@addListener
            }
            try {
                val result = controller.sendCustomCommand(SessionCommand(VOICE_SEARCH_COMMAND, Bundle.EMPTY), args)
                result.addListener({ controller.release() }, context.mainExecutor)
            } catch (_: Exception) {
                controller.release()
                Log.w("VoiceSearch", "无法提交点歌请求，请打开应用后重试")
            }
        }, context.mainExecutor)
    }
}
