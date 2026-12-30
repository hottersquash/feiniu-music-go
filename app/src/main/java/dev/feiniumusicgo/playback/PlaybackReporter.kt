package dev.feiniumusicgo.playback

import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import dev.feiniumusicgo.MusicApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 播放达到阈值后向飞牛音乐上报一次 track_play。
 * 飞牛接口只有事件模型；失败不重试，避免重复写入历史。
 */
class PlaybackReporter(private val app: MusicApp, private val player: Player) : Player.Listener {
    private data class Instance(
        val id: String,
        val startedAt: Long,
        var durationMs: Long,
        val generation: Long,
        var listenedMs: Long = 0,
        var submitted: Boolean = false,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val ticker: Job
    private val settingsListener: () -> Unit = {
        if (!app.settings.reporting()) {
            instance = null
            app.reportingStatus.value = "播放上报已关闭"
        } else {
            app.reportingStatus.value = "等待播放事件"
        }
    }
    private var instance: Instance? = null
    private var epoch = 0L
    private var clock = SystemClock.elapsedRealtime()
    private var wasPlaying = false
    private var blocked = false

    init {
        player.addListener(this)
        app.settings.addListener(settingsListener)
        app.reportingStatus.value = if (app.settings.reporting()) "等待播放事件" else "播放上报已关闭"
        ticker = scope.launch {
            while (isActive) {
                delay(1000)
                update()
            }
        }
    }

    private fun enabled(): Boolean = app.settings.reporting() && !blocked && app.vault.load() != null

    private fun ownedCurrent(): Boolean {
        val account = app.vault.load() ?: return false
        return player.currentMediaItem?.mediaMetadata?.extras?.getString("account_id") == account.accountId
    }

    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
        finish()
        update()
    }

    override fun onPositionDiscontinuity(old: Player.PositionInfo, new: Player.PositionInfo, reason: Int) {
        sample()
    }

    override fun onEvents(player: Player, events: Player.Events) {
        update()
    }

    private fun sample() {
        val now = SystemClock.elapsedRealtime()
        if (wasPlaying && enabled()) {
            instance?.takeIf { it.generation == app.vault.generation }?.let {
                it.listenedMs += (now - clock).coerceAtLeast(0)
            }
        }
        clock = now
        wasPlaying = player.isPlaying
    }

    private fun update() {
        sample()
        if (!enabled()) {
            instance = null
            wasPlaying = false
            return
        }
        if (instance?.generation?.let { it != app.vault.generation } == true) instance = null
        if (player.playbackState == Player.STATE_IDLE || player.playbackState == Player.STATE_ENDED || player.playerError != null) {
            finish()
            return
        }
        if (instance == null && player.playWhenReady && ownedCurrent()) {
            val item = player.currentMediaItem ?: return
            val duration = player.duration.takeIf { it > 0 && it != C.TIME_UNSET }
                ?: (item.mediaMetadata.extras?.getLong("duration_ms") ?: 0L)
            instance = Instance(item.mediaId, System.currentTimeMillis(), duration, app.vault.generation)
            app.reportingStatus.value = "正在收听 · 达到阈值后上报"
        }
        val play = instance ?: return
        if (play.durationMs <= 0 && player.duration > 0 && player.duration != C.TIME_UNSET) {
            play.durationMs = player.duration
        }
        val threshold = if (play.durationMs > 0) {
            minOf(play.durationMs / 2 + play.durationMs % 2, 240_000L)
        } else 240_000L
        if (!play.submitted && play.listenedMs >= threshold && play.generation == app.vault.generation) {
            play.submitted = true
            submit(play, epoch)
        }
    }

    private fun submit(play: Instance, currentEpoch: Long) {
        val generation = play.generation
        scope.launch(Dispatchers.IO) {
            if (currentEpoch != epoch || generation != app.vault.generation || !enabled()) return@launch
            try {
                app.api.reportTrackPlayed(play.id, play.startedAt)
                if (currentEpoch == epoch && generation == app.vault.generation) {
                    app.reportingStatus.value = "已上报播放历史"
                }
            } catch (_: Exception) {
                if (currentEpoch == epoch && generation == app.vault.generation) {
                    app.reportingStatus.value = "本次播放上报未确认，不自动重试"
                }
            }
        }
    }

    private fun finish() {
        instance = null
        wasPlaying = false
    }

    suspend fun stopAndDrain() {
        sample()
        finish()
    }

    fun reset() {
        epoch++
        instance = null
        wasPlaying = false
        blocked = false
        clock = SystemClock.elapsedRealtime()
        app.reportingStatus.value = if (app.settings.reporting()) "等待播放事件" else "播放上报已关闭"
    }

    fun release() {
        ticker.cancel()
        player.removeListener(this)
        app.settings.removeListener(settingsListener)
        scope.cancel()
    }
}
