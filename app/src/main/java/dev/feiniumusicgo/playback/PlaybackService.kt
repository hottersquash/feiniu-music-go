@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.feiniumusicgo.playback

import android.app.PendingIntent
import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.app.NotificationManager
import android.app.SearchManager
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.SessionError
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import dev.feiniumusicgo.MainActivity
import dev.feiniumusicgo.MusicApp
import dev.feiniumusicgo.voice.VOICE_SEARCH_COMMAND
import dev.feiniumusicgo.voice.VoicePlaybackFailure
import dev.feiniumusicgo.voice.VoicePlaybackHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlin.coroutines.coroutineContext

class PlaybackService : MediaLibraryService() {
    private lateinit var player: ExoPlayer
    private var session: MediaLibrarySession? = null
    private lateinit var reporter: PlaybackReporter
    private lateinit var queue: QueueEngine
    private lateinit var voice: VoicePlaybackHandler
    private var stopping = false
    private var queueExtras = Bundle()
    private var playbackFailure: String? = null
    private var nextTrackPrefetch: Job? = null
    private var nextTrackPrefetchKey: String? = null
    private var attemptedTrackPrefetchKey: String? = null
    private var nextTrackPrefetchAttempts = 0
    private var prefetchedTrackKey: String? = null
    private var nextTrackPrefetchProgressMs = 0L
    private var lastObservedMediaItemId: String? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val app get() = application as MusicApp

    override fun onCreate() {
        super.onCreate()
        val audioDataSourceFactory = PlaybackAudioCache.factory(app)
        val factory = DefaultMediaSourceFactory(audioDataSourceFactory, StreamExtractorsFactory())
            .setLoadErrorHandlingPolicy(object : DefaultLoadErrorHandlingPolicy(6) {
                // Retry only transient network failures. Invalid credentials and server responses remain immediate.
                override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
                    var cause: Throwable? = loadErrorInfo.exception
                    while (cause != null) {
                        if (cause is dev.feiniumusicgo.data.ApiException) {
                            if (!cause.retryableNetwork) return C.TIME_UNSET
                            return when (loadErrorInfo.errorCount) {
                                1 -> 1_000L
                                2 -> 3_000L
                                3 -> 5_000L
                                4, 5, 6 -> 10_000L
                                else -> C.TIME_UNSET
                            }
                        }
                        cause = cause.cause
                    }
                    return C.TIME_UNSET
                }
            })
        player = ExoPlayer.Builder(this).setMediaSourceFactory(factory).build().apply {
            setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), true)
            setHandleAudioBecomingNoisy(true)
            setWakeMode(C.WAKE_MODE_NETWORK)
        }
        queue = QueueEngine(app, player, scope) { queueExtras = it; publishExtras() }
        voice = VoicePlaybackHandler(app, player, queue, scope, ::publishSessionError)
        setListener(object : MediaSessionService.Listener {
            override fun onForegroundServiceStartNotAllowedException() {
                publishSessionError(SessionError.ERROR_INVALID_STATE, "系统限制后台播放，请打开飞牛音乐Go 后重试")
                stopPlaybackService()
            }
        })
        val intent = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val sessionPlayer = object : ForwardingPlayer(player) {
            override fun pause() { voice.cancelPending(); super.pause() }
            override fun setPlayWhenReady(playWhenReady: Boolean) {
                if (!playWhenReady) voice.cancelPending()
                super.setPlayWhenReady(playWhenReady)
            }
        }
        val catalog = object : CarMediaLibrary(app, scope) {
                override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): MediaSession.ConnectionResult {
                    if (stopping) return MediaSession.ConnectionResult.reject()
                    // Queue edits stay private. Trusted browsers may select catalog items or search.
                    if (controller.packageName != packageName && !controller.isTrusted)
                        return MediaSession.ConnectionResult.reject()
                    val commands = MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS.buildUpon()
                    commands.remove(Player.COMMAND_CHANGE_MEDIA_ITEMS)
                    commands.add(Player.COMMAND_SET_MEDIA_ITEM)
                    commands.remove(Player.COMMAND_SET_SHUFFLE_MODE)
                    val sessionCommands = MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS.buildUpon()
                    if (controller.packageName == packageName) {
                        sessionCommands.add(SessionCommand(QUEUE_COMMAND, Bundle.EMPTY))
                        sessionCommands.add(SessionCommand(VOICE_SEARCH_COMMAND, Bundle.EMPTY))
                    }
                    return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                        .setAvailablePlayerCommands(commands.build()).setAvailableSessionCommands(sessionCommands.build()).build()
                }

                override fun onCustomCommand(session: MediaSession, controller: MediaSession.ControllerInfo,
                                             customCommand: SessionCommand, args: Bundle): ListenableFuture<SessionResult> {
                    if (controller.packageName != packageName)
                        return Futures.immediateFuture(SessionResult(androidx.media3.session.SessionError.ERROR_NOT_SUPPORTED))
                    if (customCommand.customAction == VOICE_SEARCH_COMMAND) {
                        val result = SettableFuture.create<SessionResult>()
                        val request = voice.search(args, startPlayback = true)
                        request.addListener({
                            try {
                                request.get()
                                result.set(SessionResult(SessionResult.RESULT_SUCCESS))
                            } catch (failure: Exception) {
                                val cause = failure.cause as? VoicePlaybackFailure
                                val message = cause?.message ?: "语音点歌已取消"
                                result.set(SessionResult(SessionError(cause?.code ?: SessionError.ERROR_UNKNOWN, message),
                                    Bundle().apply { putString("message", message) }))
                            }
                        }, mainExecutor)
                        return result
                    }
                    if (customCommand.customAction != QUEUE_COMMAND)
                        return Futures.immediateFuture(SessionResult(SessionError.ERROR_NOT_SUPPORTED))
                    voice.cancelPending()
                    return queue.command(args)
                }

                override fun onSetMediaItems(session: MediaSession, controller: MediaSession.ControllerInfo,
                                             mediaItems: List<MediaItem>, startIndex: Int,
                                             startPositionMs: Long): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
                    val item = mediaItems.singleOrNull()
                    if (item == null || item.localConfiguration != null || item.requestMetadata.mediaUri != null) {
                        publishSessionError(SessionError.ERROR_NOT_SUPPORTED, "请选择曲库歌曲或通过搜索点歌")
                        return Futures.immediateFailedFuture(VoicePlaybackFailure(SessionError.ERROR_NOT_SUPPORTED, "不支持直接替换媒体"))
                    }
                    if (item.requestMetadata.searchQuery == null && item.mediaId.isNotEmpty()) {
                        return voice.select(startPlayback = false) { selection(item.mediaId) }
                    }
                    val args = Bundle(item.requestMetadata.extras ?: Bundle.EMPTY).apply {
                        putString(SearchManager.QUERY, item.requestMetadata.searchQuery ?: getString(SearchManager.QUERY).orEmpty())
                    }
                    return voice.search(args, startPlayback = false)
                }

                override fun onPlaybackResumption(session: MediaSession, controller: MediaSession.ControllerInfo): ListenableFuture<MediaSession.MediaItemsWithStartPosition> =
                    try { Futures.immediateFuture(voice.resumption()) } catch (failure: VoicePlaybackFailure) {
                        publishSessionError(failure.code, failure.message.orEmpty())
                        // A receiver/account-change race must not leave an empty foreground start pending.
                        mainExecutor.execute { if (!stopping && player.mediaItemCount == 0) stopPlaybackService() }
                        Futures.immediateFailedFuture(failure)
                    }

                @Suppress("DEPRECATION")
                override fun onPlayerCommandRequest(session: MediaSession, controller: MediaSession.ControllerInfo, playerCommand: Int): Int {
                    // prepare/play may already be queued behind an async search by one controller.
                    // Actual pause is intercepted by sessionPlayer, where play and pause are distinct.
                    if (playerCommand != Player.COMMAND_SET_MEDIA_ITEM && playerCommand != Player.COMMAND_PREPARE &&
                        playerCommand != Player.COMMAND_PLAY_PAUSE) voice.cancelPending()
                    if (playerCommand == Player.COMMAND_PLAY_PAUSE && !player.playWhenReady && app.vault.load() == null) {
                        publishSessionError(SessionError.ERROR_SESSION_AUTHENTICATION_EXPIRED, VoicePlaybackFailure.login().message.orEmpty())
                        mainExecutor.execute { if (!stopping && player.mediaItemCount == 0) stopPlaybackService() }
                        return SessionError.ERROR_SESSION_AUTHENTICATION_EXPIRED
                    }
                    queue.beforeTransport(playerCommand)
                    return SessionResult.RESULT_SUCCESS
                }

                override fun onPlayerInteractionFinished(session: MediaSession, controller: MediaSession.ControllerInfo,
                                                         playerCommands: Player.Commands) {
                    if (playerCommands.contains(Player.COMMAND_STOP)) stopPlaybackService()
                    else if (playerCommands.contains(Player.COMMAND_PLAY_PAUSE)) queue.persist()
                }
            }
        session = MediaLibrarySession.Builder(this, sessionPlayer, catalog)
            .setSessionActivity(intent)
            .setBitmapLoader(SessionBitmapLoader(app.covers, scope))
            .build()
        queue.state()
        reporter = PlaybackReporter(app, player)
        player.addListener(object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                nextTrackPrefetch?.cancel()
                nextTrackPrefetch = null
                nextTrackPrefetchKey = null
                attemptedTrackPrefetchKey = null
            }

            override fun onEvents(player: Player, events: Player.Events) {
                if (events.contains(Player.EVENT_IS_PLAYING_CHANGED) ||
                    events.contains(Player.EVENT_POSITION_DISCONTINUITY) ||
                    events.contains(Player.EVENT_TIMELINE_CHANGED) ||
                    events.contains(Player.EVENT_MEDIA_ITEM_TRANSITION)) {
                    scheduleNextTrackPrefetch()
                }
            }
        })
        app.beforeAccountChange = {
            voice.cancelPending()
            queue.accountChanging()
            player.pause()
            reporter.stopAndDrain()
            player.stop()
        }
        app.afterAccountChange = { queue.accountChanged(); reporter.reset(); catalog.accountChanged(session) }
        player.addListener(object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) {
                if (player.isPlaying && player.playerError == null && playbackFailure != null &&
                    (events.contains(Player.EVENT_IS_PLAYING_CHANGED) || events.contains(Player.EVENT_MEDIA_ITEM_TRANSITION))) {
                    playbackFailure = null; publishExtras()
                }
            }
            override fun onPlayerError(error: PlaybackException) {
                // Pass only a sanitized message across the controller boundary, never transport exceptions.
                val failure = generateSequence<Throwable>(error) { it.cause }.take(8)
                    .filterIsInstance<dev.feiniumusicgo.data.ApiException>().firstOrNull()
                if (failure?.retryableNetwork == true) {
                    Log.w("FeiniuNetwork", "stream failed: ${failure.cause?.javaClass?.simpleName ?: "early EOF"}")
                }
                playbackFailure = safePlaybackMessage(error); publishExtras()
                player.pause()
                queue.persist()
            }
        })
        scope.launch {
            while (true) {
                delay(5000)
                if (player.isPlaying) queue.persist()
                scheduleNextTrackPrefetch()
            }
        }
    }

    private fun scheduleNextTrackPrefetch() {
        val currentMediaId = player.currentMediaItem?.mediaId
        if (currentMediaId != lastObservedMediaItemId) {
            lastObservedMediaItemId = currentMediaId
            nextTrackPrefetch?.cancel()
            nextTrackPrefetch = null
            nextTrackPrefetchKey = null
            attemptedTrackPrefetchKey = null
            nextTrackPrefetchAttempts = 0
            prefetchedTrackKey = null
        }
        if (!app.cachePolicy.enabled(dev.feiniumusicgo.data.CacheType.AUDIO) || stopping || player.playbackState == Player.STATE_IDLE || player.mediaItemCount == 0) {
            nextTrackPrefetch?.cancel()
            nextTrackPrefetch = null
            nextTrackPrefetchKey = null
            attemptedTrackPrefetchKey = null
            nextTrackPrefetchAttempts = 0
            prefetchedTrackKey = null
            return
        }

        val currentIndex = player.currentMediaItemIndex
        val nextIndex = when {
            player.repeatMode == Player.REPEAT_MODE_ONE -> currentIndex
            currentIndex in 0 until player.mediaItemCount - 1 -> currentIndex + 1
            player.repeatMode == Player.REPEAT_MODE_ALL && player.mediaItemCount > 1 -> 0
            else -> {
                nextTrackPrefetch?.cancel()
                nextTrackPrefetch = null
                nextTrackPrefetchKey = null
                attemptedTrackPrefetchKey = null
                nextTrackPrefetchAttempts = 0
                prefetchedTrackKey = null
                return
            }
        }
        val currentDuration = player.duration.takeIf { it > 0 && it != C.TIME_UNSET }
            ?: player.currentMediaItem?.mediaMetadata?.extras?.getLong("duration_ms")?.takeIf { it > 0L }
            ?: 0L
        val nextTrack = player.getMediaItemAt(nextIndex)
        val startThreshold = 60_000L

        if (!player.isPlaying || currentDuration <= 0L || player.currentPosition < currentDuration - startThreshold) {
            nextTrackPrefetch?.cancel()
            nextTrackPrefetch = null
            nextTrackPrefetchKey = null
            attemptedTrackPrefetchKey = null
            nextTrackPrefetchAttempts = 0
            prefetchedTrackKey = null
            return
        }

        val nextTrackKey = nextTrack.localConfiguration?.customCacheKey
            ?: nextTrack.localConfiguration?.uri?.toString()
            ?: nextTrack.mediaId
        if (nextTrackPrefetchKey != nextTrackKey) {
            nextTrackPrefetch?.cancel()
            nextTrackPrefetch = null
            nextTrackPrefetchKey = nextTrackKey
            attemptedTrackPrefetchKey = null
            nextTrackPrefetchAttempts = 0
            prefetchedTrackKey = null
        }
        if (prefetchedTrackKey != null && prefetchedTrackKey != nextTrackKey) {
            prefetchedTrackKey = null
        }
        if (player.isPlaying && player.currentPosition != nextTrackPrefetchProgressMs) {
            nextTrackPrefetchProgressMs = player.currentPosition
            if (nextTrackPrefetchAttempts >= 3 && prefetchedTrackKey != nextTrackKey) {
                nextTrackPrefetchAttempts = 0
                attemptedTrackPrefetchKey = null
            }
        }
        if (nextTrackPrefetch?.isActive == true || prefetchedTrackKey == nextTrackKey ||
            nextTrackPrefetchAttempts >= 3 ||
            attemptedTrackPrefetchKey == nextTrackKey && nextTrackPrefetchAttempts == 0) return
        attemptedTrackPrefetchKey = nextTrackKey
        nextTrackPrefetchAttempts++
        nextTrackPrefetch = scope.launch {
            val prefetchJob = coroutineContext[Job]
            var retryPrefetch = false
            var succeeded = false
            try {
                when (FeiniuDataSource(app.api).prefetchNext(this@PlaybackService, nextTrack)) {
                    PrefetchResult.COMPLETE -> succeeded = true
                    PrefetchResult.RETRYABLE_FAILURE -> retryPrefetch = true
                    PrefetchResult.PERMANENT_FAILURE -> Unit
                }
            } finally {
                if (nextTrackPrefetch === prefetchJob) nextTrackPrefetch = null
                if (succeeded && nextTrackPrefetchKey == nextTrackKey) prefetchedTrackKey = nextTrackKey
                if (retryPrefetch && !stopping && nextTrackPrefetchKey == nextTrackKey &&
                    nextTrackPrefetchAttempts < 3) {
                    scope.launch {
                        delay(2_000L * nextTrackPrefetchAttempts)
                        if (nextTrackPrefetchKey == nextTrackKey) scheduleNextTrackPrefetch()
                    }
                }
            }
        }
    }

    private fun publishExtras() {
        session?.setSessionExtras(Bundle(queueExtras).apply { playbackFailure?.let { putString(PLAYBACK_ERROR, it) } })
    }

    private fun publishSessionError(code: Int, message: String) {
        playbackFailure = message
        publishExtras()
        // Broadcast also updates the platform PlaybackState error for legacy voice controllers.
        session?.sendError(SessionError(code, message))
    }

    private fun stopPlaybackService() {
        if (stopping) return
        stopping = true
        voice.cancelPending()
        queue.accountChanging()
        player.pause(); player.stop()
        queue.persist()
        pauseAllPlayersAndStopSelf()
        // Bound external controllers must be disconnected as documented by Media3 1.8.0.
        session?.release(); session = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        getSystemService(NotificationManager::class.java).cancel(DefaultMediaNotificationProvider.DEFAULT_NOTIFICATION_ID)
        stopSelf()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        queue.persist()
        if (!isPlaybackOngoing || !player.isPlaying) stopPlaybackService()
        else super.onTaskRemoved(rootIntent)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? = session

    override fun onDestroy() {
        stopping = true
        if (::voice.isInitialized) voice.cancelPending()
        if (::queue.isInitialized) { queue.accountChanging(); queue.persist() }
        app.beforeAccountChange = null; app.afterAccountChange = null
        if (::reporter.isInitialized) reporter.release()
        scope.cancel()
        clearListener()
        session?.release()
        session = null
        if (::player.isInitialized) player.release()
        super.onDestroy()
    }
}
