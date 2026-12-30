package dev.feiniumusicgo.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

data class Annotation(val starred: Boolean?)

/** 收藏与歌单写操作。飞牛音乐不支持专辑收藏和歌曲评分。 */
class LibraryRepository(private val api: FeiniuApi, private val vault: CredentialVault) {
    private val annotations = mutableMapOf<String, Annotation>()
    private val busy = mutableSetOf<String>()
    private val lastMutation = mutableMapOf<String, Long>()
    private val changes = MutableStateFlow(0L)
    val updates = changes.asStateFlow()
    val version get() = changes.value

    fun song(id: String) = annotations["song:$id"]
    fun favorite(song: Song): Boolean? {
        val annotation = this.song(song.id) ?: return song.starred.takeIf { song.favoriteKnown }
        return annotation.starred
    }
    fun busy(key: String) = key in busy
    private fun changed() { changes.value++ }

    fun clear() {
        annotations.clear()
        busy.clear()
        lastMutation.clear()
        changed()
    }

    fun seed(songs: List<Song>, readVersion: Long) {
        songs.forEach {
            if (!it.favoriteKnown) return@forEach
            val key = "song:${it.id}"
            if (key !in busy && (lastMutation[key] ?: -1) <= readVersion) {
                annotations[key] = Annotation(it.starred)
            }
        }
        changed()
    }

    suspend fun refreshSong(id: String) {
        if ("song:$id" in busy) return
        val generation = vault.generation
        val revision = version
        val song = api.song(id)
        current(generation)
        if ("song:$id" !in busy && (lastMutation["song:$id"] ?: -1) <= revision) {
            annotations["song:$id"] = Annotation(song.starred)
            changed()
        }
    }

    suspend fun starSong(id: String, value: Boolean) =
        annotationWrite("song:$id", { api.setFavorite(id, value) }) {
            api.song(id).let { Annotation(it.starred) }
        }

    private suspend fun annotationWrite(key: String, write: suspend () -> Unit, read: suspend () -> Annotation) {
        if (!busy.add(key)) throw ApiException("该条目正在更新，请稍候")
        val generation = vault.generation
        lastMutation[key] = version + 1
        changed()
        var submitted = false
        try {
            write()
            submitted = true
            current(generation)
            val result = read()
            current(generation)
            annotations[key] = result
        } catch (error: CancellationException) {
            if (generation == vault.generation) annotations[key] = Annotation(null)
            throw error
        } catch (error: Exception) {
            if (submitted && generation == vault.generation) {
                annotations[key] = Annotation(null)
                throw ApiException("操作已提交，读取最新状态失败，请刷新确认；不要重复提交")
            }
            throw error
        } finally {
            if (generation == vault.generation) {
                busy.remove(key)
                lastMutation[key] = version + 1
                changed()
            }
        }
    }

    suspend fun createPlaylist(name: String): PlaylistDetail = guarded("playlist:new") { generation ->
        if (name.isBlank()) throw ApiException("歌单名称不能为空")
        api.createPlaylist(name.trim()).also { current(generation) }
    }

    suspend fun renamePlaylist(id: String, name: String): PlaylistDetail = playlistWrite(id) { generation ->
        if (name.isBlank()) throw ApiException("歌单名称不能为空")
        api.renamePlaylist(id, name.trim()).also { current(generation) }
    }

    suspend fun addToPlaylist(id: String, songIds: List<String>): PlaylistDetail = playlistWrite(id) { generation ->
        api.addPlaylistTracks(id, songIds)
        current(generation)
        api.playlistDetails(id).also { current(generation) }
    }

    suspend fun removePlaylistEntries(expected: PlaylistDetail, songIds: Set<String>) = guarded("playlist:${expected.info.id}") { generation ->
        if (songIds.isEmpty() || !expected.songs.mapTo(hashSetOf()) { it.id }.containsAll(songIds)) {
            throw ApiException("歌单条目已变化，请刷新后重试")
        }
        api.removePlaylistTracks(expected.info.id, songIds.toList())
        current(generation)
    }

    suspend fun deletePlaylist(id: String) = guarded("playlist:$id") { generation ->
        api.deletePlaylist(id)
        current(generation)
    }

    private suspend fun playlistWrite(id: String, write: suspend (Long) -> PlaylistDetail): PlaylistDetail =
        guarded("playlist:$id") { generation ->
            write(generation)
        }

    private suspend fun <T> guarded(key: String, action: suspend (Long) -> T): T {
        if (!busy.add(key)) throw ApiException("操作进行中，请勿重复点击")
        val generation = vault.generation
        changed()
        try {
            return action(generation)
        } finally {
            if (generation == vault.generation) {
                busy.remove(key)
                changed()
            }
        }
    }

    private fun current(generation: Long) {
        if (vault.generation != generation) throw CancellationException("Account changed")
    }
}
