@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.feiniumusicgo.voice

import android.os.Bundle
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import com.google.common.util.concurrent.SettableFuture
import dev.feiniumusicgo.MusicApp
import dev.feiniumusicgo.data.ApiException
import dev.feiniumusicgo.playback.QueueEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONArray
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class VoicePlaybackFailure(val code: Int, message: String) : Exception(message) {
    companion object {
        fun noMatch() = VoicePlaybackFailure(SessionError.ERROR_BAD_VALUE, "没有找到匹配的歌曲、歌手或专辑，当前队列保留")
        fun login() = VoicePlaybackFailure(SessionError.ERROR_SESSION_AUTHENTICATION_EXPIRED, "请先打开飞牛音乐Go 并登录音乐账号")
    }
}

class VoicePlaybackHandler(private val app: MusicApp, private val player: ExoPlayer,
                           private val queue: QueueEngine, private val scope: CoroutineScope,
                           private val error: (Int, String) -> Unit) {
    private var pending: Job? = null
    private var queueCommand: ListenableFuture<SessionResult>? = null
    private var ticket = 0L

    fun cancelPending() {
        ticket++
        pending?.cancel(); pending = null
        if (queueCommand?.isDone == false) queue.cancelPendingCommand()
        queueCommand = null
    }

    // QueueEngine's constructor has already restored QueueStore's actual order, keys and cursor.
    // Never reconstruct a shuffled queue from a search/library request for a plain play command.
    fun resumption(): MediaSession.MediaItemsWithStartPosition {
        val account = app.vault.load() ?: throw VoicePlaybackFailure.login()
        if (player.mediaItemCount == 0) throw VoicePlaybackFailure(SessionError.ERROR_INVALID_STATE, "当前账号没有可恢复的队列，请先选歌播放")
        val items = (0 until player.mediaItemCount).map { player.getMediaItemAt(it) }
        if (items.any { it.mediaMetadata.extras?.getString("account_id") != account.accountId })
            throw VoicePlaybackFailure(SessionError.ERROR_INVALID_STATE, "账号已变化，请重新选歌")
        return MediaSession.MediaItemsWithStartPosition(items, player.currentMediaItemIndex.coerceAtLeast(0), player.currentPosition.coerceAtLeast(0))
    }

    fun search(extras: Bundle, startPlayback: Boolean): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
        val request = VoiceSearchRequest.from(extras)
        if (request.isEmpty) return select(startPlayback, null)
        return select(startPlayback) { VoiceSearchResolver(app.api).resolve(request) }
    }

    // Browsing and voice share cancellation, account checks and the QueueEngine commit.
    fun select(startPlayback: Boolean, resolve: (suspend () -> VoiceSelection)?): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
        cancelPending()
        val requestTicket = ticket
        val future = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
        val job = scope.launch {
            try {
                if (app.ensureSession() == null) throw VoicePlaybackFailure.login()
                val account = app.vault.load() ?: throw VoicePlaybackFailure.login()
                val generation = app.vault.generation
                if (resolve == null && player.mediaItemCount > 0) {
                    resumption()
                    if (startPlayback) { player.prepare(); player.play() }
                    queue.persist()
                } else {
                    val args = Bundle().apply {
                        putString("account", account.accountId); putLong("generation", generation)
                        putBoolean("startPlayback", startPlayback)
                        if (resolve == null) putString("op", "library") else {
                            val selection = resolve()
                            val encoded = JSONArray().apply { selection.songs.forEach { put(it.toJson()) } }.toString()
                            if (encoded.length > 500000) throw VoicePlaybackFailure(SessionError.ERROR_BAD_VALUE, "搜索结果过大，请缩小点歌范围")
                            putString("op", "replace"); putString("songs", encoded)
                            putString("scope", selection.description); putInt("index", selection.index)
                            putBoolean("shuffle", app.settings.shuffle())
                        }
                    }
                    if (generation != app.vault.generation) throw VoicePlaybackFailure(SessionError.ERROR_INVALID_STATE, "账号已变化，请重新点歌")
                    val command = queue.command(args)
                    queueCommand = command
                    val result = command.awaitResult()
                    if (result.resultCode != SessionResult.RESULT_SUCCESS)
                        throw VoicePlaybackFailure(result.resultCode, result.extras.getString("message") ?: "队列操作失败，当前队列保留")
                }
                if (generation != app.vault.generation) throw VoicePlaybackFailure(SessionError.ERROR_INVALID_STATE, "账号已变化，请重新点歌")
                future.set(resumption())
            } catch (cancelled: CancellationException) {
                future.setException(VoicePlaybackFailure(SessionError.ERROR_INVALID_STATE, "点歌已取消，当前队列保留"))
            } catch (failure: Exception) {
                val safe = when (failure) {
                    is VoicePlaybackFailure -> failure
                    is IllegalArgumentException -> VoicePlaybackFailure(SessionError.ERROR_BAD_VALUE, "无效的曲库条目，请重新选择")
                    is ApiException -> VoicePlaybackFailure(if (failure.authentication) SessionError.ERROR_SESSION_AUTHENTICATION_EXPIRED else SessionError.ERROR_IO,
                        failure.message ?: "网络请求失败，当前队列保留")
                    else -> VoicePlaybackFailure(SessionError.ERROR_UNKNOWN, "点歌未完成，请检查网络后重试；当前队列保留")
                }
                error(safe.code, safe.message.orEmpty())
                future.setException(safe)
            } finally {
                if (requestTicket == ticket) { pending = null; queueCommand = null }
            }
        }
        pending = job.takeUnless { it.isCompleted }
        job.invokeOnCompletion {
            if (!future.isDone) future.setException(VoicePlaybackFailure(SessionError.ERROR_SESSION_DISCONNECTED, "播放服务已关闭"))
        }
        future.addListener({ if (future.isCancelled) job.cancel() }, MoreExecutors.directExecutor())
        return future
    }

    private suspend fun ListenableFuture<SessionResult>.awaitResult(): SessionResult = suspendCancellableCoroutine { continuation ->
        addListener({
            try { if (continuation.isActive) continuation.resume(get()) }
            catch (failure: Exception) { if (continuation.isActive) continuation.resumeWithException(failure) }
        }, MoreExecutors.directExecutor())
    }
}
