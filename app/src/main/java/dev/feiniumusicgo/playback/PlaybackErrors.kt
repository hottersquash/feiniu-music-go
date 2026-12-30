package dev.feiniumusicgo.playback

import androidx.media3.common.PlaybackException
import dev.feiniumusicgo.data.ApiException

const val PLAYBACK_ERROR = "playback_error"

fun safePlaybackMessage(error: PlaybackException): String {
    var cause: Throwable? = error
    repeat(8) {
        val current = cause
        if (current is ApiException) return current.message ?: "网络不可用，请重试"
        cause = current?.cause
    }
    return when (error.errorCode) {
        PlaybackException.ERROR_CODE_DECODING_FAILED, PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED -> "车机无法解码该音频格式，请尝试其他歌曲"
        else -> "播放失败，请检查网络、账号或音频格式后重试"
    }
}
