@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.feiniumusicgo.playback

import android.util.LruCache
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession.ControllerInfo
import androidx.media3.session.SessionError
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import com.google.common.util.concurrent.SettableFuture
import dev.feiniumusicgo.MusicApp
import dev.feiniumusicgo.data.ApiException
import dev.feiniumusicgo.data.PageResult
import dev.feiniumusicgo.data.Song
import dev.feiniumusicgo.voice.VoicePlaybackFailure
import dev.feiniumusicgo.voice.VoiceSelection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.util.UUID

/** Only expose browse metadata. Playback URLs and the actual queue stay in the service. */
internal open class CarMediaLibrary(
    private val app: MusicApp,
    private val scope: CoroutineScope,
) : MediaLibrarySession.Callback {
    private val api get() = app.api
    private val folders = LruCache<String, MediaItem>(512)
    private val pages = LruCache<String, List<Song>>(16)
    private val searches = LruCache<String, List<MediaItem>>(4)
    private val owner get() = app.vault.load()?.accountId?.take(24) ?: throw VoicePlaybackFailure.login()
    private val root = folder("root", "飞牛音乐Go")

    fun accountChanged(session: MediaLibrarySession?) {
        folders.evictAll()
        pages.evictAll()
        searches.evictAll()
        session?.notifyChildrenChanged(root.mediaId, 4, null)
        session?.notifyChildrenChanged("mine", if (app.vault.load() == null) 1 else 3, null)
    }

    private fun folder(id: String, title: String, subtitle: String? = null): MediaItem =
        MediaItem.Builder().setMediaId(id).setMediaMetadata(
            MediaMetadata.Builder().setTitle(title).setSubtitle(subtitle)
                .setIsBrowsable(true).setIsPlayable(false)
                .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED).build()
        ).build()

    private fun songItem(id: String, song: Song) = MediaItem.Builder().setMediaId(id).setMediaMetadata(
        MediaMetadata.Builder().setTitle(song.title).setArtist(song.artist).setAlbumTitle(song.album)
            .setSubtitle(song.artist).setDurationMs(song.durationMs.coerceAtLeast(0))
            .setIsBrowsable(false).setIsPlayable(true).setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC).build()
    ).build()

    // Legacy car hosts expect the root synchronously. Never do a network login here.
    override fun onGetLibraryRoot(session: MediaLibrarySession, browser: ControllerInfo, params: LibraryParams?) =
        Futures.immediateFuture(LibraryResult.ofItem(root, params))

    private fun <T : Any> request(block: suspend () -> LibraryResult<T>): ListenableFuture<LibraryResult<T>> {
        val future = SettableFuture.create<LibraryResult<T>>()
        val job = scope.launch {
            try {
                future.set(block())
            } catch (e: CancellationException) {
                future.cancel(false)
                throw e
            } catch (e: Exception) {
                val error = when {
                    e is VoicePlaybackFailure -> SessionError(e.code, e.message.orEmpty())
                    e is ApiException && e.authentication -> SessionError(
                        SessionError.ERROR_SESSION_AUTHENTICATION_EXPIRED, "请打开飞牛音乐Go 重新登录")
                    e is IllegalArgumentException -> SessionError(SessionError.ERROR_BAD_VALUE, "无效的曲库条目")
                    else -> SessionError(SessionError.ERROR_IO, "无法加载飞牛音乐曲库，请稍后重试")
                }
                future.set(LibraryResult.ofError<T>(error))
            }
        }
        future.addListener({ if (future.isCancelled) job.cancel() }, MoreExecutors.directExecutor())
        job.invokeOnCompletion { if (!future.isDone) future.cancel(false) }
        return future
    }

    private suspend fun <T> read(fetch: suspend () -> T): T {
        val account = owner
        if (app.ensureSession() == null || owner != account) throw VoicePlaybackFailure.login()
        val generation = app.vault.generation
        val result = fetch()
        if (generation != app.vault.generation || account != owner) throw VoicePlaybackFailure.login()
        return result
    }

    override fun onGetChildren(session: MediaLibrarySession, browser: ControllerInfo, parentId: String,
                               page: Int, pageSize: Int, params: LibraryParams?) = request {
        val items = when (parentId) {
            "root" -> listOf(folder("mine", "我的音乐"), folder("playlists", "歌单"),
                folder("artists", "歌手"), folder("albums", "专辑"))
            "mine" -> if (app.vault.load() == null) listOf(folder("login", "请在飞牛音乐Go 设置中登录"))
                else listOf(folder("favorites", "我的收藏"), folder("history", "最近播放"), folder("tracks", "全部歌曲"))
            "login" -> throw VoicePlaybackFailure.login()
            else -> browse(parentId)
        }
        items.filter { it.mediaMetadata.isBrowsable == true }.forEach { folders.put(it.mediaId, it) }
        LibraryResult.ofItemList(items.browserPage(page, pageSize), params)
    }

    private suspend fun browse(id: String): List<MediaItem> {
        val node = when (id) {
            "favorites", "history", "tracks", "playlists", "artists", "albums" -> CarFolder(id)
            else -> CarFolder.parse(id, owner)
        }
        val page = node.page
        val size = CarFolder.SIZE
        val group = node.id(owner)
        fun <T> entries(result: PageResult<T>, convert: (List<T>) -> List<MediaItem>): List<MediaItem> {
            val items = convert(result.items.take(size))
            return if (result.items.isNotEmpty() && page * size < result.total)
                items + folder(node.copy(page = page + 1).id(owner), "下一页") else items
        }
        return when (node.kind) {
            "playlists" -> {
                val all = read { api.playlists() }
                entries(PageResult(all.browserPage(page - 1, size), all.size)) { rows ->
                    rows.map { folder(CarFolder("playlist", guid = it.id).id(owner), it.name) }
                }
            }
            "artists" -> entries(read { api.artists(page, size) }) { rows ->
                rows.map { folder(CarFolder("artist", guid = it.id).id(owner), it.name) }
            }
            "albums" -> entries(read { api.albums(page, size) }) { rows ->
                rows.map { folder(CarFolder("album", guid = it.id).id(owner), it.name, it.artist) }
            }
            else -> entries(read {
                when (node.kind) {
                    "favorites" -> api.favorites(page, size)
                    "history" -> api.history(page, size)
                    "tracks" -> api.tracks(page, size)
                    "playlist" -> api.playlistTracks(node.guid, page, size)
                    "artist" -> api.artistTracks(node.guid, page, size)
                    "album" -> api.albumTracks(node.guid, page, size)
                    else -> throw IllegalArgumentException()
                }
            }) { tracks(group, it) }
        }
    }

    private fun tracks(group: String, rows: List<Song>): List<MediaItem> {
        val songs = rows.filter { it.available && it.id.isNotBlank() }.distinctBy { it.id }
        pages.put(group, songs)
        return songs.map { songItem(CarFolder.trackId(group, it.id), it) }
    }

    // The same song can occur in different playlists. Preserve the selected page and index.
    suspend fun selection(id: String): VoiceSelection {
        val (group, guid) = CarFolder.parseTrack(id, owner)
        val songs = pages.get(group).orEmpty()
        val index = songs.indexOfFirst { it.id == guid }
        if (index >= 0) return VoiceSelection(songs, "车载曲库", index)
        // A host can retain an item after the service or its bounded page cache was evicted.
        val song = read { api.song(guid) }
        if (!song.available || song.id != guid) throw VoicePlaybackFailure.noMatch()
        return VoiceSelection(listOf(song), "车载曲库")
    }

    override fun onGetItem(session: MediaLibrarySession, browser: ControllerInfo, mediaId: String) = request {
        val item = if (mediaId == root.mediaId) root else folders.get(mediaId) ?: run {
            val selection = selection(mediaId)
            songItem(mediaId, selection.songs[selection.index])
        }
        LibraryResult.ofItem(item, null)
    }

    private suspend fun search(query: String): List<MediaItem> {
        require(query.isNotBlank() && query.length <= 1024)
        val results = read { api.searchTracks(query.trim(), 1, CarFolder.SIZE) }
        // Hosts issue concurrent incremental queries. Keep each result set's queue independent.
        return tracks("$owner/search/${UUID.randomUUID()}", results.items.take(CarFolder.SIZE))
            .also { searches.put(query, it) }
    }

    override fun onSearch(session: MediaLibrarySession, browser: ControllerInfo, query: String,
                          params: LibraryParams?) = request {
        val results = search(query)
        session.notifySearchResultChanged(browser, query, results.size, params)
        LibraryResult.ofVoid()
    }

    override fun onGetSearchResult(session: MediaLibrarySession, browser: ControllerInfo, query: String,
                                   page: Int, pageSize: Int, params: LibraryParams?) = request {
        val results = searches.get(query) ?: search(query)
        LibraryResult.ofItemList(results.browserPage(page, pageSize), params)
    }
}
