@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.feiniumusicgo.voice

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.Log
import androidx.media3.session.MediaButtonReceiver
import androidx.media3.session.SessionError
import dev.feiniumusicgo.MusicApp

// Media3 1.8.0 starts a foreground service only for play-capable media key downs.
// Suppress an impossible cold resume before starting that service: it could never enter playback.
class PlaybackResumptionReceiver : MediaButtonReceiver() {
    override fun shouldStartForegroundService(context: Context, intent: Intent): Boolean {
        val app = context.applicationContext as MusicApp
        val account = app.vault.load()
        val code: Int
        val message: String
        if (account == null) {
            code = SessionError.ERROR_SESSION_AUTHENTICATION_EXPIRED
            message = "请先打开飞牛音乐Go 并登录音乐账号"
        } else if (app.queueStore.load(account.accountId) == null) {
            code = SessionError.ERROR_INVALID_STATE
            message = "当前账号没有可恢复的队列，请先选歌播放"
        } else return true
        if (isOrderedBroadcast) {
            resultCode = Activity.RESULT_CANCELED
            setResultExtras(Bundle().apply { putInt("error_code", code); putString("message", message) })
        }
        Log.w("PlaybackResumption", message)
        return false
    }
}
