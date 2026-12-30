@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.feiniumusicgo.playback

import android.os.Bundle
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.SessionResult
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import dev.feiniumusicgo.MusicApp
import dev.feiniumusicgo.data.PlaybackSnapshot
import dev.feiniumusicgo.data.QueueCursor
import dev.feiniumusicgo.data.Song
import dev.feiniumusicgo.data.StreamQuality
import java.util.UUID
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject

const val QUEUE_COMMAND = "dev.feiniumusicgo.QUEUE"

// The service owns one queue. Its physical Media3 timeline IS the audible order.
// ExoPlayer's second shuffle permutation is disabled deliberately: system transport,
// notification buttons, controller indices and the queue preview all follow this timeline.
class QueueEngine(private val app: MusicApp, private val player: ExoPlayer,
                  private val scope: CoroutineScope, private val publish: (Bundle) -> Unit) : Player.Listener {
    private var shuffle = app.settings.shuffle()
    private var strategy = app.settings.strategy()
    private val base = mutableListOf<String>()
    private val pins = mutableListOf<String>()
    private var source = "当前队列"
    private var note = "均匀洗牌为默认策略"
    private var busy = false
    private var operation: Job? = null
    private var cursor: QueueCursor? = null
    private var pageJob: Job? = null
    private var pageFailures = 0
    private var epoch = 0L
    private var round = 1
    private var heardKey: String? = null
    private var suppress = false
    private var accountTransition = false
    private var roundJob: Job? = null
    private var nextRound: List<QueueEntry>? = null
    private var nextRoundPrepared = false
    private var heldPrevious = false
    private var previousRound = emptyList<QueueEntry>()
    private var previousBase = emptyList<String>()
    private var newToOld = emptyMap<String, String>()
    private var roundTicket = 0L
    private var fallbackRound = false

    init {
        app.vault.load()?.let { account ->
            app.queueStore.load(account.accountId)?.let { saved ->
                cursor = saved.cursor
                shuffle = saved.shuffle; strategy = ShuffleStrategy.fromKey(saved.strategy)
                source = saved.scope; base.addAll(saved.baseKeys); pins.addAll(saved.pinnedKeys)
                nextRoundPrepared = saved.nextRoundPrepared; round = saved.round
                previousRound = saved.previousSongs.mapIndexed { i, song -> QueueEntry(saved.previousKeys[i], song) }
                previousBase = saved.previousBase
                if (nextRoundPrepared) newToOld = saved.baseKeys.zip(previousBase).toMap()
                val position = if (StreamQuality.fromKey(saved.songs[saved.index].quality) == StreamQuality.RAW) saved.positionMs else 0L
                player.setMediaItems(saved.songs.mapIndexed { i, song -> song.mediaItem(account.accountId, entryKey = saved.entryKeys[i]) }, saved.index, position)
                player.repeatMode = saved.repeat
                note = "已恢复保存的实际顺序与进度；点击播放继续"
            } ?: run { player.repeatMode = app.settings.repeat() }
        }
        player.shuffleModeEnabled = false
        player.playWhenReady = false
        player.addListener(this)
        state()
    }

    private fun key(item: MediaItem?) = item?.mediaMetadata?.extras?.getString("entry_key")
    private fun entries(): List<QueueEntry> = (0 until player.mediaItemCount).map {
        val item = player.getMediaItemAt(it)
        QueueEntry(key(item) ?: "legacy:$it", Song.fromMediaItem(item))
    }
    private fun owned() = app.vault.load()?.accountId?.let { account ->
        player.mediaItemCount == 0 || player.getMediaItemAt(0).mediaMetadata.extras?.getString("account_id") == account
    } == true

    private fun fresh(entries: List<QueueEntry>): List<QueueEntry> = entries.map { entry ->
        app.library.song(entry.song.id)?.let { status ->
            entry.copy(song = entry.song.copy(starred = status.starred == true, favoriteKnown = status.starred != null))
        } ?: entry
    }

    fun command(args: Bundle): ListenableFuture<SessionResult> {
        val future = SettableFuture.create<SessionResult>()
        val generation = app.vault.generation
        if (accountTransition || app.vault.load() == null || args.getString("account") != app.vault.load()?.accountId ||
            args.getLong("generation", -1) != generation) {
            future.set(result("账号已变化，请重新操作", false)); return future
        }
        operation?.cancel()
        pageJob?.cancel(); pageJob = null
        pageFailures = 0
        roundJob?.cancel(); roundJob = null; nextRound = null
        fallbackRound = false
        val token = ++epoch
        busy = true; state()
        operation = scope.launch {
            try {
                execute(args, generation)
                if (generation != app.vault.generation || token != epoch) throw CancellationException()
                persist(); state()
                future.set(result(if (args.getString("op") in listOf("replace", "library")) "$source\n$note" else note, true))
            } catch (error: CancellationException) {
                if (token == epoch && generation == app.vault.generation) note = "操作已取消，当前有效队列保留"
                future.set(result("操作已取消，保留当前有效队列", false))
            } catch (error: Exception) {
                val message = if (error is dev.feiniumusicgo.data.ApiException) error.message.orEmpty() else "队列操作未完成，请重试"
                if (token == epoch && generation == app.vault.generation) note = "$message；当前有效队列保留"
                future.set(result(message, false))
            } finally {
                if (token == epoch) {
                    busy = false; state()
                    if (fallbackRound && !accountTransition) regenerateAfterFastBoundary() else scheduleRound()
                }
            }
        }
        return future
    }

    // Voice requests can be cancelled by a later transport command before committing a queue.
    fun cancelPendingCommand() { operation?.cancel() }

    private suspend fun readSongs(args: Bundle): List<Song> = withContext(Dispatchers.Default) {
        val json = requireNotNull(args.getString("songs"))
        require(json.length <= 500000)
        val array = JSONArray(json)
        require(array.length() in 1..ShufflePlanner.MAX_QUEUE)
        (0 until array.length()).map { index ->
            Song.fromJson(array.getJSONObject(index)).also { require(it.id.isNotBlank()) }
        }
    }

    private suspend fun execute(args: Bundle, generation: Long) {
        when (args.getString("op")) {
            "replace", "library" -> {
                val account = app.vault.load() ?: return
                val library = args.getString("op") == "library"
                val sourceSongs: List<Song>
                val sourceText: String
                if (library) {
                    val sample = app.api.librarySample(ShufflePlanner.MAX_QUEUE) { count ->
                        withContext(Dispatchers.Main.immediate) {
                            if (generation == app.vault.generation) { note = "正在遍历曲库，已覆盖 $count 首；完成前保留原队列"; state() }
                        }
                    }
                    sourceSongs = sample.first
                    sourceText = "全库 ${sample.second} 首（按本次分页结果去重）→ 均匀抽样入队 ${sample.first.size} 首"
                } else {
                    sourceSongs = readSongs(args)
                    sourceText = args.getString("scope", "当前列表").orEmpty().take(180)
                }
                if (sourceSongs.isEmpty()) { note = "来源没有歌曲，保留原队列"; return }
                val canonical = fresh(sourceSongs.map { QueueEntry(UUID.randomUUID().toString(), it.copy(quality = app.settings.quality().name)) })
                val continuation = args.getString("cursor")?.let { QueueCursor.fromJson(JSONObject(it)) }
                val useShuffle = library || args.getBoolean("shuffle", shuffle)
                val requested = if (library) -1 else args.getInt("index", 0)
                val selected = canonical.getOrNull(requested)
                val recent = app.settings.recent()
                val planned = if (useShuffle) withContext(Dispatchers.Default) {
                    val future = canonical.filter { it.key != selected?.key }
                    val order = ShufflePlanner.order(future, strategy, recent, selected?.song)
                    PlannedOrder(listOfNotNull(selected) + order.entries, order.note)
                } else PlannedOrder(canonical, "顺序播放；范围内的原始条目顺序")
                currentCoroutineContext().ensureActive()
                check(generation == app.vault.generation)
                suppress = true
                try {
                    cursor = continuation
                    shuffle = useShuffle; source = sourceText; note = planned.note; round = 1
                    forgetPreviousRound()
                    base.clear(); base.addAll(canonical.map { it.key }); pins.clear()
                    if (!args.getBoolean("startPlayback", true)) player.pause()
                    player.setMediaItems(planned.entries.map { it.song.mediaItem(account.accountId, entryKey = it.key) },
                        if (useShuffle) 0 else requested.coerceIn(canonical.indices), 0L)
                    if (args.getBoolean("startPlayback", true)) { player.prepare(); player.play() }
                } finally { suppress = false }
            }
            "options" -> {
                rollbackPreparedRound()
                val newStrategy = ShuffleStrategy.fromKey(args.getString("strategy", strategy.name))
                val enabled = args.getBoolean("shuffle", shuffle)
                reorder(enabled, newStrategy, generation)
            }
            "append", "next" -> {
                val songs = readSongs(args)
                if (generation != app.vault.generation) throw CancellationException()
                require(owned())
                rollbackPreparedRound()
                if (base.size + songs.size > ShufflePlanner.MAX_QUEUE) {
                    val remaining = (ShufflePlanner.MAX_QUEUE - base.size).coerceAtLeast(0)
                    throw dev.feiniumusicgo.data.ApiException("本轮队列还可添加 $remaining 首，请减少选择或移除部分条目")
                }
                val quality = app.settings.quality().name
                val additions = fresh(songs.map { QueueEntry(UUID.randomUUID().toString(), it.copy(quality = quality)) })
                val insertNext = args.getString("op") == "next"
                val current = player.currentMediaItemIndex.coerceAtLeast(0)
                val futureKeys = entries().drop(current + 1).map { it.key }.toSet()
                pins.retainAll(futureKeys)
                val position = if (insertNext && player.mediaItemCount > 0) (current + 1 + pins.size).coerceAtMost(player.mediaItemCount) else player.mediaItemCount
                val basePosition = (base.indexOf(key(player.currentMediaItem)) + 1 + pins.size).coerceIn(0, base.size)
                val accountId = app.vault.load()?.accountId
                player.addMediaItems(position, additions.map { it.song.mediaItem(accountId, entryKey = it.key) })
                val keys = additions.map { it.key }
                if (insertNext) {
                    base.addAll(basePosition, keys)
                    pins.addAll(keys)
                    note = "已固定在当前曲之后；多个下一首按添加顺序播放，随机重排也保留优先级"
                } else {
                    base.addAll(keys)
                    note = "已将 ${keys.size} 首歌曲加入队尾"
                }
            }
            "remove" -> {
                val requestedKey = args.getString("key")
                val resolvedKey = if (nextRoundPrepared) requestedKey?.let { newToOld[it] } ?: requestedKey else requestedKey
                rollbackPreparedRound()
                require(owned())
                val index = entries().indexOfFirst { it.key == resolvedKey }
                require(index >= 0)
                val removed = key(player.getMediaItemAt(index))
                removed?.let { base.remove(it); pins.remove(it) }
                if (player.mediaItemCount == 1) clear() else player.removeMediaItem(index)
                note = "已移除选定的这一次条目；移除当前曲时转到后继条目"
            }
            "move" -> {
                val requestedKey = args.getString("key")
                val resolvedKey = if (nextRoundPrepared) requestedKey?.let { newToOld[it] } ?: requestedKey else requestedKey
                rollbackPreparedRound()
                require(owned())
                val queue = entries()
                val from = queue.indexOfFirst { it.key == resolvedKey }
                val delta = args.getInt("delta")
                require(from >= 0 && delta in listOf(-1, 1))
                val to = (from + delta).coerceIn(queue.indices)
                if (from != to) player.moveMediaItem(from, to)
                val canonical = base.toSet()
                base.clear(); base.addAll(entries().map { it.key }.filter { it in canonical })
                note = "已手动移动这一次条目；后续随机重排仍保留下一首插播优先级"
            }
            "clear" -> { clear(); note = "队列已清空，播放已停止" }
            "jump" -> {
                val index = entries().indexOfFirst { it.key == args.getString("key") }
                require(owned() && index >= 0)
                player.seekToDefaultPosition(index)
                if (player.playbackState == Player.STATE_IDLE) player.prepare()
                player.play()
                note = "已跳到选定队列条目"
            }
            else -> error("Unknown queue operation")
        }
        if (generation == app.vault.generation) app.settings.setPlayback(strategy, shuffle, player.repeatMode)
    }

    private suspend fun reorder(enabled: Boolean, newStrategy: ShuffleStrategy, generation: Long) {
        require(owned())
        val snapshot = fresh(entries())
        if (snapshot.size > ShufflePlanner.MAX_QUEUE + 1) throw dev.feiniumusicgo.data.ApiException("旧队列超过 300 条，请从歌曲列表重新开始后使用随机策略；当前队列保持原样")
        val currentKey = key(player.currentMediaItem)
        val current = player.currentMediaItemIndex
        val prefix = if (current >= 0) snapshot.take(current + 1) else emptyList()
        val remaining = snapshot.drop(prefix.size)
        val remainingByKey = remaining.associateBy { it.key }
        val pinned = pins.mapNotNull { remainingByKey[it] }
        val pinnedSet = pinned.map { it.key }.toSet()
        val candidates = remaining.filter { it.key !in pinnedSet }
        val baseRank = base.withIndex().associate { it.value to it.index }
        val recent = app.settings.recent()
        val planned = withContext(Dispatchers.Default) {
            if (enabled) ShufflePlanner.order(candidates, newStrategy, recent, (pinned.lastOrNull() ?: prefix.lastOrNull())?.song)
            else PlannedOrder(candidates.sortedBy { baseRank[it.key] ?: Int.MAX_VALUE }, "恢复剩余条目的原始顺序，保留已播前缀和下一首插播")
        }
        currentCoroutineContext().ensureActive()
        require(generation == app.vault.generation && key(player.currentMediaItem) == currentKey && entries().map { it.key } == snapshot.map { it.key })
        val target = prefix + pinned + planned.entries
        // moveMediaItem preserves the current MediaSource and progress. No set/prepare/seek.
        // Queues are bounded to 300 new entries, so timeline moves stay bounded too.
        suppress = true
        try {
            val actual = snapshot.map { it.key }.toMutableList()
            target.forEachIndexed { index, entry ->
                val old = actual.indexOf(entry.key)
                if (old != index) { player.moveMediaItem(old, index); actual.add(index, actual.removeAt(old)) }
            }
            shuffle = enabled; strategy = newStrategy; note = planned.note
            pins.retainAll(pinnedSet)
        } finally { suppress = false }
    }

    private fun clear() {
        cursor = null
        pageJob?.cancel(); pageJob = null
        player.pause(); player.stop(); player.clearMediaItems()
        base.clear(); pins.clear(); heardKey = null; round = 1
        roundJob?.cancel(); roundJob = null; nextRound = null; nextRoundPrepared = false
        forgetPreviousRound()
        fallbackRound = false
        app.queueStore.clear()
    }

    fun accountChanging() {
        persist(); accountTransition = true
        pageJob?.cancel(); pageJob = null
        fallbackRound = false
        epoch++; operation?.cancel(); roundJob?.cancel(); roundJob = null; nextRound = null; busy = false
    }
    fun accountChanged() {
        accountChanging()
        if (!owned()) clear()
        shuffle = app.settings.shuffle(); strategy = app.settings.strategy(); player.repeatMode = app.settings.repeat()
        heardKey = null; accountTransition = false; state()
    }

    fun beforeTransport(command: Int) {
        // The prepared next round temporarily follows the protected old last entry.
        // Restore its old prefix before any controller's previous command, so previous
        // remains an understandable history operation at this boundary as well.
        if (command == Player.COMMAND_SEEK_TO_PREVIOUS || command == Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM) {
            roundJob?.cancel(); roundJob = null; nextRound = null
            heldPrevious = true
            rollbackPreparedRound()
        }
    }

    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) { heardKey = null }

    override fun onPositionDiscontinuity(old: Player.PositionInfo, new: Player.PositionInfo, reason: Int) {
        heldPrevious = reason == Player.DISCONTINUITY_REASON_SEEK && old.mediaItemIndex == 0 && new.mediaItemIndex == player.mediaItemCount - 1
        if (!suppress && nextRoundPrepared && key(player.currentMediaItem) != previousRound.lastOrNull()?.key) {
            round++
            nextRoundPrepared = false; nextRound = null
            roundJob?.cancel(); roundJob = null
        } else if (!suppress && cursor == null && !nextRoundPrepared && player.repeatMode == Player.REPEAT_MODE_ALL && player.mediaItemCount > 1 &&
            reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION && old.mediaItemIndex == player.mediaItemCount - 1 && new.mediaItemIndex == 0) {
            // Very short audio may cross the boundary before Default planning returns.
            // Protect the first item that has actually started and replan only its future.
            round++; fallbackRound = true
            roundJob?.cancel(); roundJob = null; nextRound = null; roundTicket++
        }
    }

    override fun onEvents(player: Player, events: Player.Events) {
        if (suppress || accountTransition || !owned()) return
        val currentKey = key(player.currentMediaItem)
        if (player.isPlaying && currentKey != null && heardKey != currentKey) {
            player.currentMediaItem?.let { app.settings.recordPlayed(it.mediaId) }
            heardKey = currentKey
        }
        val valid = entries().map { it.key }.toSet()
        base.retainAll(valid); pins.retainAll(valid)
        if (events.contains(Player.EVENT_REPEAT_MODE_CHANGED)) {
            roundJob?.cancel(); roundJob = null; nextRound = null
            if (player.repeatMode != Player.REPEAT_MODE_ALL) rollbackPreparedRound()
            app.settings.setPlayback(strategy, shuffle, player.repeatMode)
        }
        if (!nextRoundPrepared && previousRound.isNotEmpty()) {
            val retired = previousRound.last().key
            val retiredIndex = entries().indexOfFirst { it.key == retired }
            // Keep the old tail while the first new item plays, so previous returns
            // to the actual preceding song at the round boundary.
            if (currentKey != retired && (retiredIndex < 0 || player.currentMediaItemIndex > retiredIndex + 1)) {
                suppress = true
                try {
                    if (retiredIndex >= 0) player.removeMediaItem(retiredIndex)
                    forgetPreviousRound()
                } finally { suppress = false }
            }
        }
        persist(); state()
        if (fallbackRound && !busy) regenerateAfterFastBoundary() else scheduleRound()
    }

    private fun regenerateAfterFastBoundary() {
        fallbackRound = false
        val generation = app.vault.generation
        val token = epoch
        val ticket = ++roundTicket
        roundJob = scope.launch {
            try {
                reorder(shuffle, strategy, generation)
                if (token == epoch && ticket == roundTicket) { persist(); state() }
            } catch (error: CancellationException) { throw error } catch (_: Exception) {
                if (token == epoch && generation == app.vault.generation) { note = "切歌期间队列已变化，保留当前有效顺序"; state() }
            } finally { if (token == epoch && ticket == roundTicket) roundJob = null }
        }
    }

    private fun fillQueue() {
        val saved = cursor ?: return
        if (busy || suppress || accountTransition || pageJob != null || !owned() ||
            !app.api.isAuthenticated() || player.mediaItemCount == 0 || !player.playWhenReady) return
        val wrapping = saved.nextPage == 0
        if (wrapping && (player.repeatMode != Player.REPEAT_MODE_ALL ||
                player.mediaItemCount - player.currentMediaItemIndex > QueueCursor.PAGE_SIZE)) return
        val request = if (wrapping) saved.copy(nextPage = 1, skipId = "") else saved
        val capacity = QueuePager.capacity(player.mediaItemCount, player.currentMediaItemIndex)
        if (capacity < QueuePager.required(request, request.nextPage)) return
        val account = app.vault.load() ?: return
        val generation = app.vault.generation
        val token = epoch
        val job = scope.launch(start = CoroutineStart.LAZY) {
            var continueLoading = false
            try {
                val existing = if (wrapping) emptySet() else entries().map { it.song.id }.toSet()
                val batch = withContext(Dispatchers.IO) {
                    QueuePager.read(request, capacity, existing, shuffle) { page ->
                        val path = request.folderPath
                        if (path == null) {
                            val result = app.api.tracks(page, QueueCursor.PAGE_SIZE, request.sort)
                            val more = result.items.isNotEmpty() &&
                                page.toLong() * QueueCursor.PAGE_SIZE < minOf(request.total, result.total)
                            QueueBatch(result.items, if (more) page + 1 else 0)
                        } else {
                            val directory = app.api.musicDirectory(path, page, QueueCursor.PAGE_SIZE)
                            // Directories are listed before tracks. A page without tracks cannot
                            // extend a playback queue that has already reached the track section.
                            QueueBatch(directory.songs, if (directory.songs.isEmpty()) 0 else directory.nextPage ?: 0)
                        }
                    }
                }
                val canonical = fresh(batch.songs.map { QueueEntry(UUID.randomUUID().toString(), it) })
                val preceding = player.getMediaItemAt(player.mediaItemCount - 1).let(Song::fromMediaItem)
                val recent = app.settings.recent()
                val ordered = if (shuffle) withContext(Dispatchers.Default) {
                    ShufflePlanner.order(canonical, strategy, recent, preceding).entries
                } else canonical
                ensureActive()
                if (generation != app.vault.generation || token != epoch || cursor != saved ||
                    (wrapping && player.repeatMode != Player.REPEAT_MODE_ALL)) return@launch
                val remove = (player.mediaItemCount + ordered.size - ShufflePlanner.MAX_QUEUE).coerceAtLeast(0)
                // A previous/seek action can move the protected boundary while the page is loading.
                if (remove > player.currentMediaItemIndex) return@launch
                val ended = player.playbackState == Player.STATE_ENDED && player.playWhenReady
                val firstNew = player.mediaItemCount - remove
                suppress = true
                try {
                    if (remove > 0) {
                        val retired = entries().take(remove).map { it.key }.toSet()
                        base.removeAll(retired); pins.removeAll(retired)
                        player.removeMediaItems(0, remove)
                    }
                    if (ordered.isNotEmpty()) {
                        base.addAll(canonical.map { it.key })
                        player.addMediaItems(ordered.map { it.song.mediaItem(account.accountId, entryKey = it.key) })
                        if (ended) player.seekToDefaultPosition(firstNew)
                    }
                    val trimmed = request.trimmed || remove > 0
                    cursor = if (batch.nextPage == 0 && (!trimmed || (wrapping && ordered.isEmpty()))) null
                        else request.copy(nextPage = batch.nextPage, trimmed = trimmed)
                    if (wrapping) round++
                    if (pageFailures > 0) note = "已恢复队列续载"
                    pageFailures = 0
                } finally { suppress = false }
                persist(); state()
                continueLoading = true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (token != epoch || generation != app.vault.generation) return@launch
                note = "后续歌曲加载失败，保留当前队列"
                state()
                if (++pageFailures <= 3) {
                    delay(2_000L * pageFailures)
                    continueLoading = true
                }
            } finally {
                if (pageJob === coroutineContext.job) {
                    pageJob = null
                    if (continueLoading) scheduleRound()
                }
            }
        }
        pageJob = job
        job.start()
    }

    private fun scheduleRound() {
        if (cursor != null) {
            fillQueue()
            return
        }
        if (busy || suppress || accountTransition || !owned() || !player.isPlaying || player.repeatMode != Player.REPEAT_MODE_ALL || player.mediaItemCount < 2 || player.mediaItemCount > ShufflePlanner.MAX_QUEUE || nextRoundPrepared ||
            player.currentMediaItemIndex < player.mediaItemCount - 2 || heldPrevious) return
        if (nextRound != null) { applyNextRound(); return }
        if (roundJob != null) return
        val snapshot = fresh(entries())
        val last = snapshot.last()
        val generation = app.vault.generation
        val token = epoch
        val ticket = ++roundTicket
        val recent = app.settings.recent()
        val selectedStrategy = strategy
        val randomEnabled = shuffle
        val baseSnapshot = base.toList()
        roundJob = scope.launch {
            try {
                val planned = withContext(Dispatchers.Default) {
                    val candidates = (if (randomEnabled) ShufflePlanner.order(snapshot, selectedStrategy, recent, last.song).entries else {
                        val byKey = snapshot.associateBy { it.key }; baseSnapshot.mapNotNull { byKey[it] }
                    }).toMutableList()
                    // Avoid a song-ID repeat over the boundary when another song exists,
                    // while retaining duplicate occurrences inside the round.
                    if (randomEnabled && candidates.firstOrNull()?.song?.id == last.song.id) {
                        val different = candidates.indexOfFirst { it.song.id != last.song.id }
                        if (different > 0) { val old = candidates[0]; candidates[0] = candidates[different]; candidates[different] = old }
                    }
                    candidates.map { it.copy(key = UUID.randomUUID().toString()) }
                }
                if (generation == app.vault.generation && token == epoch && ticket == roundTicket && !accountTransition && player.isPlaying && player.repeatMode == Player.REPEAT_MODE_ALL &&
                    entries().map { it.key } == snapshot.map { it.key } && player.currentMediaItemIndex >= player.mediaItemCount - 2) {
                    // Map the next round's new occurrence keys back to this round's canonical
                    // occurrence keys. Song IDs cannot distinguish playlist duplicates.
                    val remainingOld = snapshot.toMutableList()
                    val mapping = planned.associate { entry ->
                        val index = remainingOld.indexOfFirst { it.song === entry.song }
                        // copy(key=...) preserves the exact Song reference, including duplicates.
                        entry.key to remainingOld.removeAt(index).key
                    }
                    newToOld = mapping
                    nextRound = planned
                    applyNextRound()
                }
            } catch (error: CancellationException) { throw error } catch (_: Exception) {
                if (token == epoch && generation == app.vault.generation) { note = "下一轮预排未完成，暂沿用有效顺序"; state() }
            } finally { if (token == epoch && ticket == roundTicket) roundJob = null }
        }
    }

    private fun applyNextRound() {
        val target = nextRound ?: return
        if (busy || heldPrevious || accountTransition || !player.isPlaying || player.currentMediaItemIndex != player.mediaItemCount - 1 ||
            player.repeatMode != Player.REPEAT_MODE_ALL) return
        // Keep only the protected old last occurrence, then append a complete fresh round.
        // Every next-round candidate has a new occurrence key, so the former last song can
        // appear anywhere in that round instead of being permanently fixed at the tail.
        suppress = true
        try {
            previousRound = entries(); previousBase = base.toList()
            val inverse = newToOld.entries.associate { it.value to it.key }
            player.removeMediaItems(0, player.currentMediaItemIndex)
            player.addMediaItems(target.map { it.song.mediaItem(app.vault.load()?.accountId, entryKey = it.key) })
            base.clear(); base.addAll(previousBase.mapNotNull { inverse[it] }); pins.clear()
            nextRoundPrepared = true; nextRound = null
            note = "下一轮已预排（当前为上轮末条目）；当前曲与进度不变，轮首尽量避免同曲"
        } finally { suppress = false }
        persist(); state()
    }

    private fun forgetPreviousRound() {
        previousRound = emptyList(); previousBase = emptyList(); newToOld = emptyMap(); nextRoundPrepared = false
    }

    private fun rollbackPreparedRound() {
        if (!nextRoundPrepared || previousRound.isEmpty() || key(player.currentMediaItem) != previousRound.last().key) return
        suppress = true
        try {
            player.removeMediaItems(player.currentMediaItemIndex + 1, player.mediaItemCount)
            player.addMediaItems(0, previousRound.dropLast(1).map { it.song.mediaItem(app.vault.load()?.accountId, entryKey = it.key) })
            base.clear(); base.addAll(previousBase)
            forgetPreviousRound()
        } finally { suppress = false }
    }

    fun persist() {
        if (!owned()) return
        val account = app.vault.load() ?: return
        val queue = entries()
        if (queue.isEmpty()) { app.queueStore.clear(); return }
        app.queueStore.save(PlaybackSnapshot(queue.map { it.song }, player.currentMediaItemIndex.coerceAtLeast(0),
            player.currentPosition.coerceAtLeast(0), shuffle, player.repeatMode, queue.map { it.key }, base.toList(), pins.toList(), strategy.name, source,
            nextRoundPrepared, round, previousRound.map { it.song }, previousRound.map { it.key }, previousBase, cursor), account.accountId)
    }

    fun state() = publish(Bundle().apply {
        putBoolean("queue_shuffle", shuffle); putString("queue_strategy", strategy.name)
        val scopeText = if (cursor == null) source else "$source · 当前队列 ${player.mediaItemCount} 首，按需续载"
        putString("queue_scope", scopeText); putString("queue_note", note); putBoolean("queue_busy", busy)
        putInt("queue_round", round)
    })

    private fun result(message: String, success: Boolean) = SessionResult(
        if (success) SessionResult.RESULT_SUCCESS else androidx.media3.session.SessionError.ERROR_BAD_VALUE,
        Bundle().apply { putString("message", message) })
}
