package dev.feiniumusicgo.voice

import android.app.SearchManager
import android.os.Bundle
import android.provider.MediaStore
import dev.feiniumusicgo.data.FeiniuApi
import dev.feiniumusicgo.data.Song
import dev.feiniumusicgo.playback.ShufflePlanner
import java.util.Locale

const val VOICE_SEARCH_COMMAND = "dev.feiniumusicgo.VOICE_SEARCH"

data class VoiceSearchRequest(val query: String, val focus: String, val artist: String,
                              val album: String, val title: String) {
    val isEmpty get() = query.isEmpty() && artist.isEmpty() && album.isEmpty() && title.isEmpty()

    companion object {
        fun from(extras: Bundle, query: String? = null): VoiceSearchRequest {
            fun text(key: String) = extras.getString(key).orEmpty().trim().take(1024)
            return VoiceSearchRequest((query ?: text(SearchManager.QUERY)).trim().take(1024),
                text(MediaStore.EXTRA_MEDIA_FOCUS), text(MediaStore.EXTRA_MEDIA_ARTIST),
                text(MediaStore.EXTRA_MEDIA_ALBUM), text(MediaStore.EXTRA_MEDIA_TITLE))
        }
    }
}

data class VoiceSelection(val songs: List<Song>, val description: String, val index: Int = 0)

// Resolve metadata first. QueueEngine alone commits the resulting bounded queue.
class VoiceSearchResolver(private val api: FeiniuApi) {
    suspend fun resolve(request: VoiceSearchRequest): VoiceSelection {
        val kind = when {
            request.focus == MediaStore.Audio.Artists.ENTRY_CONTENT_TYPE -> "artist"
            request.focus == MediaStore.Audio.Albums.ENTRY_CONTENT_TYPE -> "album"
            request.focus == MediaStore.Audio.Media.ENTRY_CONTENT_TYPE -> "title"
            request.title.isNotEmpty() -> "title"
            request.album.isNotEmpty() -> "album"
            request.artist.isNotEmpty() -> "artist"
            else -> "any"
        }
        val term = when (kind) {
            "artist" -> request.artist.ifEmpty { request.query }
            "album" -> request.album.ifEmpty { request.query }
            "title" -> request.title.ifEmpty { request.query }
            else -> request.query
        }
        if (term.isBlank()) throw VoicePlaybackFailure.noMatch()
        val page = api.search(term, 0, 0, 100, ShufflePlanner.MAX_QUEUE)
        val songs = page.songs.filter { song ->
            (request.artist.isEmpty() || matches(song.artist, request.artist)) &&
                (request.album.isEmpty() || matches(song.album, request.album))
        }
        val albums = page.albums.filter { request.artist.isEmpty() || matches(it.artist, request.artist) }
        fun songSelection(song: Song) = VoiceSelection(
            (listOf(song) + songs.filter { it.id != song.id }).distinctBy { it.id }.take(ShufflePlanner.MAX_QUEUE),
            "语音点歌：${song.title}")
        suspend fun albumSelection(id: String, name: String): VoiceSelection =
            checked(api.album(id), "语音专辑：$name")
        suspend fun artistSelection(hit: Pair<String, String>): VoiceSelection {
            val selected = LinkedHashMap<String, Song>()
            for (album in api.artistAlbums(hit.first)) {
                for (song in api.album(album.id)) {
                    if ((song.artistId == hit.first || matches(song.artist, hit.second)) && song.id.isNotBlank())
                        selected.putIfAbsent(song.id, song)
                    if (selected.size >= ShufflePlanner.MAX_QUEUE) break
                }
                if (selected.size >= ShufflePlanner.MAX_QUEUE) break
            }
            return checked(selected.values.toList(), "语音歌手：${hit.second}")
        }
        if (kind == "title") {
            val song = songs.firstOrNull { same(it.title, term) }
                ?: songs.firstOrNull { matches(it.title, term) } ?: throw VoicePlaybackFailure.noMatch()
            return songSelection(song)
        }
        if (kind == "album") {
            val album = albums.firstOrNull { same(it.name, term) }
                ?: albums.firstOrNull { matches(it.name, term) } ?: throw VoicePlaybackFailure.noMatch()
            return albumSelection(album.id, album.name)
        }
        if (kind == "artist") {
            val artists = api.searchArtists(term)
            val artist = artists.firstOrNull { same(it.second, term) }
                ?: artists.firstOrNull { matches(it.second, term) } ?: throw VoicePlaybackFailure.noMatch()
            return artistSelection(artist)
        }
        // Exact entity names take precedence over broad cross-field search matches.
        songs.firstOrNull { same(it.title, term) }?.let { return songSelection(it) }
        val artists = api.searchArtists(term)
        artists.firstOrNull { same(it.second, term) }?.let { return artistSelection(it) }
        albums.firstOrNull { same(it.name, term) }?.let { return albumSelection(it.id, it.name) }
        songs.firstOrNull { matches(it.title, term) }?.let { return songSelection(it) }
        artists.firstOrNull { matches(it.second, term) }?.let { return artistSelection(it) }
        albums.firstOrNull { matches(it.name, term) }?.let { return albumSelection(it.id, it.name) }
        // Feiniu search can match an unstructured combination such as "artist title" across fields.
        songs.firstOrNull()?.let { return songSelection(it) }
        throw VoicePlaybackFailure.noMatch()
    }

    private fun checked(songs: List<Song>, description: String): VoiceSelection {
        val valid = songs.filter { it.id.isNotBlank() }.distinctBy { it.id }.take(ShufflePlanner.MAX_QUEUE)
        if (valid.isEmpty()) throw VoicePlaybackFailure.noMatch()
        return VoiceSelection(valid, description)
    }

    private fun normalized(text: String) = text.filterNot { it.isWhitespace() }.lowercase(Locale.ROOT)
    private fun same(value: String, term: String) = normalized(value) == normalized(term)
    private fun matches(value: String, term: String) = normalized(term).isNotEmpty() && normalized(value).contains(normalized(term))
}
