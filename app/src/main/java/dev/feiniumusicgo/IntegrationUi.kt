@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.feiniumusicgo

import android.app.Activity
import android.widget.Toast
import dev.feiniumusicgo.data.ApiException
import dev.feiniumusicgo.data.PlaylistDetail
import dev.feiniumusicgo.data.ServerPlaylist
import dev.feiniumusicgo.data.Song
import dev.feiniumusicgo.ui.ActionItem
import dev.feiniumusicgo.ui.UiColors
import dev.feiniumusicgo.ui.UiKit
import dev.feiniumusicgo.ui.UiThemeLoader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class IntegrationUi(
    private val activity: Activity,
    private val app: MusicApp,
    private val scope: CoroutineScope,
    private val queue: QueueClient,
) {
    private var job: Job? = null

    private fun colors(): UiColors = UiThemeLoader.load(activity).colors

    fun songActions(
        song: Song,
        removeEntry: (() -> Unit)? = null,
        playInContext: (() -> Unit)? = null,
        extraActions: List<ActionItem> = emptyList(),
        onChanged: () -> Unit = {},
    ) {
        if (app.library.busy("song:${song.id}")) {
            toast("歌曲状态正在更新")
            return
        }
        val star = app.library.favorite(song)
        val actions = mutableListOf(
            ActionItem(R.drawable.ic_play_arrow, "立即播放") {
                if (playInContext != null) playInContext() else queue.replace(listOf(song), 0, "单曲播放")
            },
            ActionItem(R.drawable.ic_skip_next, "下一首播放") { queue.add(song, true) },
            ActionItem(R.drawable.ic_queue_music, "加入队列") { queue.add(song, false) },
            ActionItem(
                if (star == true) R.drawable.ic_nav_favorites else R.drawable.ic_favorite_border,
                when (star) {
                    true -> "取消收藏"
                    false -> "收藏歌曲"
                    null -> "刷新收藏状态"
                },
            ) {
                if (star == null) {
                    runTask(onSuccess = { onChanged() }) { app.library.refreshSong(song.id) }
                } else {
                    runTask(onSuccess = { onChanged() }) { app.library.starSong(song.id, !star) }
                }
            },
            ActionItem(R.drawable.ic_playlist_add, "添加到歌单") { choosePlaylist(song) },
        )
        actions.addAll(0, extraActions)
        if (removeEntry != null) {
            actions += ActionItem(R.drawable.ic_delete, "从当前歌单移除") { removeEntry() }
        }
        UiKit.showActionSheet(
            activity,
            colors(),
            song.title,
            listOf(song.artist, song.album).filter { it.isNotBlank() }.joinToString(" · "),
            actions,
        )
    }

    fun toggleFavorite(song: Song, onDone: () -> Unit) {
        if (app.library.busy("song:${song.id}")) {
            toast("收藏状态正在更新")
            return
        }
        val current = app.library.favorite(song)
        if (current == null) {
            runTask(onSuccess = { onDone() }) { app.library.refreshSong(song.id) }
            return
        }
        runTask(
            onSuccess = {
                toast(if (!current) "已收藏" else "已取消收藏")
                onDone()
            },
        ) { app.library.starSong(song.id, !current) }
    }

    fun choosePlaylist(song: Song) {
        val generation = app.vault.generation
        scope.launch {
            try {
                val playlists = app.api.playlists()
                if (generation != app.vault.generation) return@launch
                if (playlists.isEmpty()) {
                    promptNewPlaylist { created ->
                        runTask(onSuccess = { toast("已加入歌单「${created.info.name}」") }) {
                            app.library.addToPlaylist(created.info.id, listOf(song.id))
                        }
                    }
                    return@launch
                }
                val actions = mutableListOf(
                    ActionItem(R.drawable.ic_add, "新建歌单…") {
                        promptNewPlaylist { created ->
                            runTask(onSuccess = { toast("已加入歌单「${created.info.name}」") }) {
                                app.library.addToPlaylist(created.info.id, listOf(song.id))
                            }
                        }
                    },
                )
                actions += playlists.map { playlist ->
                    ActionItem(R.drawable.ic_nav_playlists, "${playlist.name} · ${playlist.count} 首") {
                        runTask(onSuccess = { toast("已加入歌单「${playlist.name}」") }) {
                            app.library.addToPlaylist(playlist.id, listOf(song.id))
                        }
                    }
                }
                UiKit.showActionSheet(activity, colors(), "添加到歌单", song.title, actions)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (generation == app.vault.generation) failure(error)
            }
        }
    }

    fun newPlaylist(onCreated: (PlaylistDetail) -> Unit) {
        promptNewPlaylist(onCreated)
    }

    private fun promptNewPlaylist(onCreated: (PlaylistDetail) -> Unit) {
        UiKit.showInputDialog(
            activity,
            colors(),
            "新建歌单",
            "",
            "歌单名称",
            "创建",
        ) { name ->
            runTask(
                onSuccess = {
                    toast("已创建歌单「${it.info.name}」")
                    onCreated(it)
                },
            ) { app.library.createPlaylist(name) }
        }
    }

    fun playlistActions(
        info: ServerPlaylist,
        onRenamed: (PlaylistDetail) -> Unit,
        onDeleted: () -> Unit,
        extraActions: List<ActionItem> = emptyList(),
    ) {
        UiKit.showActionSheet(
            activity,
            colors(),
            info.name,
            "${info.count} 首歌曲",
            extraActions + listOf(
                ActionItem(R.drawable.ic_nav_playlists, "重命名歌单") {
                    UiKit.showInputDialog(
                        activity,
                        colors(),
                        "重命名歌单",
                        info.name,
                        "歌单名称",
                        "保存",
                    ) { name ->
                        runTask(onSuccess = { onRenamed(it) }) {
                            app.library.renamePlaylist(info.id, name)
                        }
                    }
                },
                ActionItem(R.drawable.ic_delete, "删除歌单", tint = colors().error) {
                    UiKit.showConfirmDialog(
                        activity,
                        colors(),
                        "删除「${info.name}」？",
                        "这会删除飞牛音乐服务器上的整个歌单，无法在本机撤销。",
                        "删除",
                    ) {
                        runTask(
                            onSuccess = {
                                toast("已删除歌单")
                                onDeleted()
                            },
                        ) { app.library.deletePlaylist(info.id) }
                    }
                },
            ),
        )
    }

    fun removePlaylistEntries(detail: PlaylistDetail, songs: List<Song>, onRemoved: () -> Unit) {
        if (songs.isEmpty()) return
        val target = songs.singleOrNull()?.let { "「${it.title}」" } ?: "${songs.size} 首歌曲"
        UiKit.showConfirmDialog(
            activity,
            colors(),
            "从歌单移除$target？",
            "仅从「${detail.info.name}」中移除所选歌曲，不会删除音频文件或取消收藏。",
            "移除",
        ) {
            runTask(onSuccess = { onRemoved() }) {
                app.library.removePlaylistEntries(detail, songs.mapTo(linkedSetOf()) { it.id })
            }
        }
    }

    fun accountChanged() {
        job?.cancel()
        job = null
    }

    private fun <T> runTask(
        onSuccess: (T) -> Unit = {},
        action: suspend () -> T,
    ) {
        val generation = app.vault.generation
        job?.cancel()
        job = scope.launch {
            try {
                val result = action()
                if (generation == app.vault.generation) onSuccess(result)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (generation == app.vault.generation) {
                    failure(error)
                }
            }
        }
    }

    private fun failure(error: Exception) {
        toast(
            when (error) {
                is ApiException -> error.message ?: "操作失败"
                else -> "操作未完成，请检查网络后重试"
            },
        )
    }

    private fun toast(message: String) {
        Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
    }
}
