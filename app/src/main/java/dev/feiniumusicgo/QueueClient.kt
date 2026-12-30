@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.feiniumusicgo

import android.content.Context
import android.os.Bundle
import android.widget.Toast
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import dev.feiniumusicgo.data.Song
import dev.feiniumusicgo.data.QueueCursor
import dev.feiniumusicgo.playback.QUEUE_COMMAND
import dev.feiniumusicgo.playback.ShufflePlanner
import kotlinx.coroutines.*
import org.json.JSONArray

// Shared by song rows, the current song, favorites, playlists and the queue.
class QueueClient(private val context: Context, private val app: MusicApp, private val scope: CoroutineScope,
                  private val controller: () -> MediaController?,
                  private val awaitController: suspend (SessionCommand) -> MediaController?,
                  private val onPlaybackStarted: () -> Unit) {
    private var preparation: Job? = null
    private var sequence = 0L
    fun send(op: String, args: Bundle = Bundle()) {
        sequence++; preparation?.cancel(); preparation = null
        val command = SessionCommand(QUEUE_COMMAND, Bundle.EMPTY)
        val generation = app.vault.generation
        val commandId = sequence
        val payload = Bundle(args).apply {
            putString("op", op); putString("account", app.vault.load()?.accountId); putLong("generation", generation)
        }
        preparation = scope.launch {
            val player = awaitController(command)
            if (generation != app.vault.generation || commandId != sequence) return@launch
            if (player == null) {
                toast("暂时无法连接播放服务，请稍后重试")
                return@launch
            }
            dispatch(player, command, payload, op, generation, commandId)
        }
    }

    private fun dispatch(player: MediaController, command: SessionCommand, payload: Bundle,
                         op: String, generation: Long, commandId: Long) {
        val future = player.sendCustomCommand(command, payload)
        future.addListener({
            if (scope.isActive && generation == app.vault.generation && commandId == sequence) runCatching { future.get() }.onSuccess {
                if (it.resultCode == SessionResult.RESULT_SUCCESS) {
                    // Switching tracks in the drawer keeps the current screen and scroll position.
                    if (op == "jump") return@onSuccess
                    if (op == "replace" || op == "library") {
                        onPlaybackStarted()
                        return@onSuccess
                    }
                }
                toast(it.extras.getString("message") ?: if (it.resultCode == SessionResult.RESULT_SUCCESS) "已更新队列" else "操作未完成")
            }.onFailure { toast("队列操作未完成，请重试") }
        }, context.mainExecutor)
    }

    fun playLibrary(loaded: List<Song>, index: Int, sort: String, total: Int) {
        val selected = loaded.getOrNull(index)?.takeIf { it.available } ?: return
        val count = maxOf(total, loaded.size)
        val shuffle = controller()?.sessionExtras?.getBoolean("queue_shuffle") ?: app.settings.shuffle()
        val source = "音乐库 · 共 $count 首"
        val size = QueueCursor.PAGE_SIZE
        val limit = ShufflePlanner.MAX_QUEUE
        if (shuffle && (count > loaded.size || count > limit)) {
            // Start immediately, then shuffle across pages, excluding the selected song once.
            replace(listOf(selected), 0, source, true, QueueCursor(sort, count, 1, skipId = selected.id))
            return
        }
        val start = if (index < limit) 0 else (index / size - 1) * size
        val end = minOf(loaded.size, start + limit)
        val slice = loaded.subList(start, end)
        val playable = slice.filter { it.available && it.id.isNotBlank() }
        val position = playable.indexOfFirst { it.id == selected.id }
        val next = if (end < count) end / size + 1 else 0
        val cursor = if (next != 0 || start > 0) QueueCursor(sort, count, next, trimmed = start > 0) else null
        replace(playable, position, source, shuffle, cursor)
    }

    fun replace(songs: List<Song>, selected: Int, source: String, shuffle: Boolean? = null, cursor: QueueCursor? = null) {
        if (songs.isEmpty()) return
        preparation?.cancel()
        val request = ++sequence
        val generation = app.vault.generation
        // null follows the service's current random switch, exactly as the service resolves it.
        val sequential = !(shuffle ?: controller()?.sessionExtras?.getBoolean("queue_shuffle") ?: app.settings.shuffle())
        // Read live annotations on the main dispatcher before CPU work; do not invent favorite facts.
        val annotated = songs.map { song -> app.library.song(song.id)?.let {
            song.copy(starred = it.starred == true, favoriteKnown = it.starred != null)
        } ?: song }
        preparation = scope.launch {
            val args = withContext(Dispatchers.Default) {
                // A large already-loaded context is fully represented before sampling.
                // Keep the selected occurrence when starting from an individual row.
                val chosen = selected.takeIf { it in annotated.indices }
                val indices = when {
                    annotated.size <= ShufflePlanner.MAX_QUEUE -> annotated.indices.toList()
                    // Sequential play keeps the rows that follow the chosen one, so "next" is the next row.
                    sequential -> {
                        val start = (chosen ?: 0).coerceAtMost(annotated.size - ShufflePlanner.MAX_QUEUE)
                        (start until start + ShufflePlanner.MAX_QUEUE).toList()
                    }
                    else -> {
                        val candidates = annotated.indices.filter { it != chosen }.shuffled().take(ShufflePlanner.MAX_QUEUE - if (chosen != null) 1 else 0)
                        (candidates + listOfNotNull(chosen)).sorted()
                    }
                }
                Bundle().apply {
                    putString("songs", JSONArray().apply { indices.forEach { put(annotated[it].toJson()) } }.toString())
                    putInt("index", chosen?.let { indices.indexOf(it) } ?: -1)
                    if (cursor != null) putString("cursor", cursor.toJson().toString())
                    putString("scope", if (cursor != null) source else "$source · 来源 ${songs.size} 条 → 入队 ${indices.size} 条" + when {
                        songs.size <= indices.size -> ""
                        sequential -> "（顺序播放：从第 ${indices.first() + 1} 条起连续截取）"
                        else -> "（完整当前范围中均匀抽样，保留所点条目）"
                    })
                    shuffle?.let { putBoolean("shuffle", it) }
                }
            }
            if (generation == app.vault.generation && request == sequence) {
                preparation = null; send("replace", args)
            }
        }
    }

    fun add(song: Song, next: Boolean) = addSongs(listOf(song), next)

    // The service supersedes any in-flight command. Send a selection in one operation.
    fun addSongs(songs: List<Song>, next: Boolean = false) {
        if (songs.isEmpty()) return
        if (songs.size > ShufflePlanner.MAX_QUEUE) {
            toast("队列最多容纳 ${ShufflePlanner.MAX_QUEUE} 首歌曲，请减少选择")
            return
        }
        val json = JSONArray().apply { songs.forEach { put(it.toJson()) } }.toString()
        if (json.length > 500000) {
            toast("歌曲信息过多，请减少选择")
            return
        }
        send(if (next) "next" else "append", Bundle().apply { putString("songs", json) })
    }

    private fun toast(text: String) = Toast.makeText(context, text, Toast.LENGTH_LONG).show()
}
