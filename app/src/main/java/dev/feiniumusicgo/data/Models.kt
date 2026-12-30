@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.feiniumusicgo.data

import android.net.Uri
import android.os.Bundle
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import org.json.JSONObject

data class MusicFolder(val path: String, val name: String, val available: Boolean)

data class MusicDirectory(val folders: List<MusicFolder>, val songs: List<Song>, val nextPage: Int? = null) {
    fun append(page: MusicDirectory): MusicDirectory {
        val combinedFolders = (folders + page.folders).distinctBy { it.path }
        val combinedSongs = (songs + page.songs).distinctBy { it.id }
        // Older servers can return the same complete folder for every page.
        val changed = combinedFolders.size > folders.size || combinedSongs.size > songs.size
        return MusicDirectory(combinedFolders, combinedSongs, page.nextPage.takeIf { changed })
    }
}

data class Song(
    val id: String,
    val title: String,
    val artist: String,
    val album: String,
    val cover: String,
    val durationSeconds: Long,
    val albumId: String = "",
    val starred: Boolean = false,
    val rating: Int = 0,
    val quality: String = "RAW",
    val durationMs: Long = durationSeconds * 1000,
    val playCount: Long? = null,
    val artistId: String = "",
    val favoriteKnown: Boolean = true,
    val available: Boolean = true,
    val unavailableReason: String = "",
    val sizeBytes: Long = 0L,
    val audioFormat: String = "",
) {
    fun toJson(): JSONObject = JSONObject().put("id", id).put("title", title)
        .put("artist", artist).put("album", album).put("cover", cover)
        .put("duration", durationSeconds).put("albumId", albumId).put("starred", if (starred) "saved" else "")
        .put("userRating", rating).put("quality", quality).put("duration_ms", durationMs)
        .put("playCount", playCount ?: JSONObject.NULL).put("artistId", artistId).put("favorite_known", favoriteKnown)
        .put("available", available).put("unavailable_reason", unavailableReason)
        .put("size_bytes", sizeBytes).put("audio_format", audioFormat)

    fun mediaItem(accountId: String? = null, streamQuality: StreamQuality = StreamQuality.fromKey(quality),
                  entryKey: String = java.util.UUID.randomUUID().toString()): MediaItem {
        val extras = Bundle().apply {
            putString("cover", cover)
            putLong("duration", durationSeconds)
            putLong("duration_ms", durationMs)
            putString("album_id", albumId)
            putString("quality", streamQuality.name)
            putString("entry_key", entryKey)
            putString("artist_id", artistId)
            putBoolean("starred", starred)
            putBoolean("favorite_known", favoriteKnown)
            putBoolean("available", available)
            putString("unavailable_reason", unavailableReason)
            putLong("size_bytes", sizeBytes)
            putString("audio_format", audioFormat)
            putInt("rating", rating)
            playCount?.let { putLong("play_count", it) }
            if (accountId != null) putString("account_id", accountId)
        }
        val streamUri = Uri.Builder().scheme("feiniu").authority("song").appendPath(id)
            .appendQueryParameter("quality", streamQuality.name).appendQueryParameter("account", accountId).build()
        return MediaItem.Builder().setMediaId(id)
            .setUri(streamUri)
            .setCustomCacheKey(streamUri.toString())
            .setMediaMetadata(MediaMetadata.Builder().setTitle(title).setArtist(artist)
                .setAlbumTitle(album).setExtras(extras)
                .setArtworkUri(cover.takeIf { it.isNotEmpty() }?.let {
                    Uri.Builder().scheme("feiniu").authority("cover").appendPath(it).build()
                }).build()).build()
    }

    companion object {
        fun fromJson(j: JSONObject) = Song(j.getString("id"), j.optString("title", "未命名歌曲"),
            j.optString("artist", "未知艺术家"), j.optString("album"), j.optString("coverArt", j.optString("cover")),
            j.optLong("duration"), j.optString("albumId"), j.optString("starred").isNotEmpty(),
            j.optInt("userRating").coerceIn(0, 5), j.optString("quality", "RAW"),
            if (j.has("duration_ms")) j.optLong("duration_ms").coerceAtLeast(0) else j.optDouble("duration", 0.0).let {
                if (it.isFinite() && it > 0) (it * 1000).coerceIn(1.0, Long.MAX_VALUE.toDouble()).toLong() else 0L
            }, j.opt("playCount")?.toString()?.toLongOrNull()?.takeIf { it >= 0 },
            j.optJSONArray("artists")?.optJSONObject(0)?.optString("id")?.takeIf { it.isNotBlank() }
                ?: j.optString("artistId"), j.optBoolean("favorite_known", true),
            j.optBoolean("available", true), j.optString("unavailable_reason"),
            j.optLong("size_bytes").coerceAtLeast(0), j.optString("audio_format"))

        fun fromMediaItem(item: MediaItem): Song = item.mediaMetadata.let {
            Song(item.mediaId, it.title?.toString() ?: "未命名歌曲", it.artist?.toString() ?: "未知艺术家",
                it.albumTitle?.toString().orEmpty(), it.extras?.getString("cover").orEmpty(),
                it.extras?.getLong("duration") ?: 0L, it.extras?.getString("album_id").orEmpty(),
                starred = it.extras?.getBoolean("starred") ?: false,
                rating = it.extras?.getInt("rating") ?: 0,
                quality = it.extras?.getString("quality") ?: "RAW",
                durationMs = it.extras?.let { extras ->
                    if (extras.containsKey("duration_ms")) extras.getLong("duration_ms") else extras.getLong("duration") * 1000
                } ?: 0L,
                playCount = it.extras?.let { extras -> if (extras.containsKey("play_count")) extras.getLong("play_count").takeIf { n -> n >= 0 } else null },
                artistId = it.extras?.getString("artist_id").orEmpty(),
                favoriteKnown = it.extras?.getBoolean("favorite_known", true) ?: false,
                available = it.extras?.getBoolean("available", true) ?: true,
                unavailableReason = it.extras?.getString("unavailable_reason").orEmpty(),
                sizeBytes = it.extras?.getLong("size_bytes") ?: 0L,
                audioFormat = it.extras?.getString("audio_format").orEmpty())
        }
    }
}

data class Album(val id: String, val name: String, val artist: String, val cover: String, val count: Int,
                 val starred: Boolean = false) {
    companion object {
        fun fromJson(j: JSONObject) = Album(j.getString("id"), j.optString("name", "未命名专辑"),
            j.optString("artist", "未知艺术家"), j.optString("coverArt"), j.optInt("songCount"),
            j.optString("starred").isNotEmpty())
    }
}

data class ServerPlaylist(val id: String, val name: String, val cover: String, val count: Int,
                          val owner: String = "", val readonly: Boolean? = null, val changed: String = "",
                          val public: Boolean? = null) {
    fun deniedFor(username: String): Boolean = readonly == true || (owner.isNotEmpty() && owner != username)
    fun permissionLabel(username: String): String = when {
        deniedFor(username) -> "只读 / 共享或智能歌单"
        owner == username && readonly == false -> "本人歌单 · 服务器最终校验权限"
        else -> "权限未确认 · 操作时由服务器校验"
    }
    companion object {
        fun fromJson(j: JSONObject) = ServerPlaylist(j.getString("id"), j.optString("name", "未命名歌单"),
            j.optString("coverArt"), j.optInt("songCount"), j.optString("owner"),
            if (j.has("readonly")) j.optBoolean("readonly") else null, j.optString("changed"),
            if (j.has("public")) j.optBoolean("public") else null)
    }
}
data class Artist(val id: String, val name: String, val cover: String = "", val trackCount: Int = 0, val albumCount: Int = 0)
data class PlaylistDetail(val info: ServerPlaylist, val songs: List<Song>)
data class AlbumDetail(val info: Album, val songs: List<Song>)
data class ArtistDetail(val info: Artist, val albums: List<Album>, val songs: List<Song>)
data class SearchPage(val albums: List<Album>, val songs: List<Song>)
data class PlaybackSnapshot(
    val songs: List<Song>, val index: Int, val positionMs: Long, val shuffle: Boolean, val repeat: Int,
    val entryKeys: List<String> = emptyList(), val baseKeys: List<String> = emptyList(),
    val pinnedKeys: List<String> = emptyList(), val strategy: String = "UNIFORM", val scope: String = "恢复的队列",
    val nextRoundPrepared: Boolean = false, val round: Int = 1,
    val previousSongs: List<Song> = emptyList(), val previousKeys: List<String> = emptyList(),
    val previousBase: List<String> = emptyList(),
    val cursor: QueueCursor? = null,
)
