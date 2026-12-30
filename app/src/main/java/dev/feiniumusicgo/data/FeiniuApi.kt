package dev.feiniumusicgo.data

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.Dispatcher
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URLDecoder
import java.net.URLEncoder
import java.net.UnknownHostException
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import kotlin.coroutines.coroutineContext
import kotlin.random.Random

class ApiException(
    message: String,
    val authentication: Boolean = false,
    val code: Int? = null,
    val unsupported: Boolean = false,
    val permission: Boolean = false,
    val retryAfterSeconds: Long? = null,
    val retryableNetwork: Boolean = false,
) : IOException(message)

// One short, jittered retry for an interrupted read. Don't double a long timeout.
internal suspend fun <T> withNetworkRecovery(
    method: String, isCurrent: () -> Boolean, request: () -> T,
): T {
    val start = System.nanoTime()
    var retried = false
    while (true) {
        coroutineContext.ensureActive()
        if (!isCurrent()) throw CancellationException("会话已切换")
        try {
            return request()
        } catch (error: IOException) {
            coroutineContext.ensureActive()
            val failure = FeiniuApi.safeNetworkError(error)
            if (method != "GET" || retried || !failure.retryableNetwork ||
                System.nanoTime() - start >= TimeUnit.SECONDS.toNanos(5)) throw failure
            retried = true
            delay(Random.nextLong(300, 600))
        }
    }
}

data class FeiniuSession(
    val baseUrl: String,
    val serverName: String,
    val serverVersion: String,
    val username: String,
    val fnConnect: Boolean,
)

/**
 * 飞牛音乐（fnOS Music）客户端。
 * 兼容直接域名与 FN Connect 中继；所有 API 请求携带 authx 签名与 music-token Cookie。
 * 这是当前 Web 客户端协议的非官方兼容实现，服务端升级后可能需要更新路径或签名常量。
 */
class FeiniuApi(private val vault: CredentialVault, internal val cache: LibraryCache) {
    private val cookieJar = MemoryCookieJar()
    private val unsignedClient = OkHttpClient.Builder()
        .cookieJar(cookieJar)
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .callTimeout(35, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()
    // Recover stale pooled sockets on reads only. A failed POST may already have committed.
    private val readClient = unsignedClient.newBuilder().retryOnConnectionFailure(true).build()
    private val streamClient = readClient.newBuilder()
        .callTimeout(0, TimeUnit.SECONDS)
        .build()
    private val coverClient = readClient.newBuilder().dispatcher(Dispatcher()).build()

    @Volatile private var baseUrl: HttpUrl? = null
    @Volatile private var authenticated = false
    @Volatile private var blockedGeneration: Long? = null
    private val sessionLock = Mutex()
    private val cooldowns = ConcurrentHashMap<String, Long>()
    private val fnConnectResolver = FnConnectResolver(readClient, cookieJar)

    suspend fun connectDirect(
        address: String,
        username: String,
        password: String,
    ): FeiniuSession = connect(
        endpointKind = ENDPOINT_DIRECT,
        fnId = "",
        base = validateAndNormalizeDirect(address),
        username = username,
        password = password,
    )

    suspend fun connectFnConnect(fnId: String, username: String, password: String): FeiniuSession {
        val normalized = fnId.trim()
        if (normalized.length < 6) throw ApiException("FN ID 至少需要 6 个字符")
        val relay = fnConnectResolver.resolveAndActivate(normalized)
        return connect(
            endpointKind = ENDPOINT_FN_CONNECT,
            fnId = normalized,
            base = relay,
            username = username,
            password = password,
        )
    }

    private suspend fun connect(
        endpointKind: String,
        fnId: String,
        base: HttpUrl,
        username: String,
        password: String,
    ): FeiniuSession = sessionLock.withLock {
        if (username.isBlank() || password.isBlank()) throw ApiException("请输入飞牛音乐用户名和密码")
        cookieJar.clear()
        baseUrl = base
        authenticated = false
        blockedGeneration = null
        val passwordHash = password.sha256()
        val deviceId = vault.deviceId()
        val login = passwordLogin(base, username.trim(), passwordHash, deviceId)
        val token = login.first
        cookieJar.setMusicToken(base, token)
        val config = systemConfig()
        val user = currentUser()
        val credentials = Credentials(
            baseUrl = base.toString(),
            username = username.trim(),
            passwordHash = passwordHash,
            deviceId = deviceId,
            token = token,
            endpointKind = endpointKind,
            fnId = fnId,
        )
        vault.save(credentials)
        authenticated = true
        FeiniuSession(
            baseUrl = base.toString(),
            serverName = config.optString("serverName").ifBlank { "飞牛音乐" },
            serverVersion = config.optString("serverVersion"),
            username = user.optString("name").ifBlank { username.trim() },
            fnConnect = endpointKind == ENDPOINT_FN_CONNECT,
        )
    }

    /** 启动时恢复会话；优先复用 token，失效后再用保存的密码摘要重新登录。 */
    suspend fun restoreSession(): FeiniuSession? = sessionLock.withLock {
        val saved = vault.load() ?: return@withLock null
        cookieJar.clear()
        authenticated = false
        blockedGeneration = null
        try {
            val base = when {
                saved.endpointKind == ENDPOINT_FN_CONNECT && saved.fnId.isNotBlank() ->
                    fnConnectResolver.resolveAndActivate(saved.fnId)
                else -> validateAndNormalizeDirect(saved.baseUrl)
            }
            baseUrl = base
            var token = saved.token
            var config: JSONObject? = null
            var user: JSONObject? = null
            if (token.isNotBlank()) {
                cookieJar.setMusicToken(base, token)
                try {
                    config = systemConfig()
                    user = currentUser()
                } catch (error: ApiException) {
                    // A connectivity failure says nothing about the validity of the saved token.
                    if (!error.authentication) throw error
                }
            }
            if (config == null || user == null) {
                val login = passwordLogin(base, saved.username, saved.passwordHash, saved.deviceId)
                token = login.first
                cookieJar.setMusicToken(base, token)
                blockedGeneration = null
                config = systemConfig()
                user = currentUser()
            }
            val updated = Credentials(
                baseUrl = base.toString(),
                username = saved.username,
                passwordHash = saved.passwordHash,
                deviceId = saved.deviceId,
                token = token,
                endpointKind = saved.endpointKind,
                fnId = saved.fnId,
            )
            vault.save(updated)
            authenticated = true
            FeiniuSession(
                baseUrl = base.toString(),
                serverName = config.optString("serverName").ifBlank { "飞牛音乐" },
                serverVersion = config.optString("serverVersion"),
                username = user.optString("name").ifBlank { saved.username },
                fnConnect = saved.endpointKind == ENDPOINT_FN_CONNECT,
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            authenticated = false
            throw if (error is ApiException) error else ApiException("恢复飞牛音乐会话失败，请重新连接", authentication = true)
        }
    }

    fun logout() {
        cancelRequests()
        cookieJar.clear()
        authenticated = false
        blockedGeneration = null
        baseUrl = null
        vault.clear()
    }

    fun isAuthenticated(): Boolean = authenticated && baseUrl != null

    suspend fun ping(credentials: Credentials) {
        val base = validateAndNormalizeDirect(credentials.baseUrl)
        val previousBase = baseUrl
        val previousAuthenticated = authenticated
        try {
            cookieJar.clear()
            baseUrl = base
            authenticated = false
            val login = passwordLogin(base, credentials.username, credentials.passwordHash, credentials.deviceId)
            cookieJar.setMusicToken(base, login.first)
            systemConfig()
            authenticated = true
        } catch (error: Exception) {
            baseUrl = previousBase
            authenticated = previousAuthenticated
            throw error
        }
    }

    suspend fun tracks(page: Int, size: Int, sort: String? = null): PageResult<Song> =
        parseTrackPage(requestData("GET", "api/v1/track/list", listOfNotNull(
            "page" to page.toString(),
            "size" to size.toString(),
            sort?.takeIf { it.isNotBlank() }?.let { "sort" to it },
        )))

    suspend fun albums(page: Int, size: Int, sort: String? = null): PageResult<Album> =
        parseAlbumPage(requestData("GET", "api/v1/album/list", listOfNotNull(
            "page" to page.toString(),
            "size" to size.toString(),
            sort?.takeIf { it.isNotBlank() }?.let { "sort" to it },
        )))

    suspend fun artists(page: Int, size: Int, sort: String = "trackCount,desc"): PageResult<Artist> =
        parseArtistPage(requestData("GET", "api/v1/artist/list", listOf(
            "page" to page.toString(), "size" to size.toString(), "sort" to sort,
        )))

    suspend fun albumDetails(id: String): AlbumDetail {
        val album = parseAlbum(requestData("GET", "api/v1/album/detail", listOf("guid" to id)))
        val songs = loadAllTracks("api/v1/track/album-detail/list", listOf("albumGUID" to id))
        return AlbumDetail(album, songs)
    }

    suspend fun album(id: String): List<Song> = albumDetails(id).songs

    suspend fun albumTracks(id: String, page: Int, size: Int): PageResult<Song> =
        parseTrackPage(requestData("GET", "api/v1/track/album-detail/list", listOf(
            "albumGUID" to id, "page" to page.toString(), "size" to size.toString(),
        )))

    suspend fun artistDetails(id: String): Artist =
        parseArtist(requestData("GET", "api/v1/artist/detail", listOf("guid" to id)))

    suspend fun artistAlbums(id: String): List<Album> =
        loadAllAlbums("api/v1/album/artist-detail/list", listOf("artistGUID" to id))

    suspend fun artistTracks(id: String, page: Int, size: Int): PageResult<Song> =
        parseTrackPage(requestData("GET", "api/v1/track/artist-detail/list", listOf(
            "artistGUID" to id, "page" to page.toString(), "size" to size.toString(),
        )))

    suspend fun allArtistTracks(id: String): List<Song> =
        loadAllTracks("api/v1/track/artist-detail/list", listOf("artistGUID" to id))

    suspend fun genres(): List<Genre> {
        val genres = linkedMapOf<String, Genre>()
        var page = 1
        do {
            val data = requestData("GET", "api/v1/genre/list", listOf("page" to (page++).toString(), "size" to "200"))
            val array = data.optJSONArray("list") ?: break
            val before = genres.size
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val id = item.optString("guid").takeIf { it.isNotBlank() } ?: continue
                genres[id] = Genre(id, item.optString("name"), item.optInt("trackCount"))
            }
        } while (genres.size > before && genres.size < data.optInt("total"))
        return genres.values.toList()
    }

    suspend fun genreTracks(id: String, page: Int, size: Int) = parseTrackPage(
        requestData("GET", "api/v1/track/genre-detail/list", listOf(
            "page" to page.toString(), "size" to size.toString(), "genreGUID" to id,
        )),
    )

    suspend fun musicDirectory(path: String?, page: Int, size: Int): MusicDirectory = withContext(Dispatchers.IO) {
        val endpoint = if (path == null) "api/v1/shared-library/list" else "api/v1/folder-view/list"
        val query = if (path == null) emptyList() else listOf("parentPath" to path, "sort" to "title,asc")
        var paged = true
        val data = try {
            requestData("GET", endpoint, query + listOf("page" to page.toString(), "size" to size.toString()))
        } catch (error: ApiException) {
            if (page != 1 || error.code !in listOf(400, 422)) throw error
            paged = false
            requestData("GET", endpoint, query)
        }
        val folder = if (path == null) data else data.optJSONObject("folder")
            ?: throw ApiException("飞牛音乐未返回目录内容")
        val children = folder.optJSONArray(if (path == null) "list" else "folders")
        val tracks = folder.optJSONArray("tracks") ?: JSONArray()
        val count = (children?.length() ?: 0) + tracks.length()
        val total = data.optInt("total", folder.optInt("total", -1))
        val more = paged && count > 0 && when {
            total > 0 -> page.toLong() * size < total && (count < total || tracks.length() == size)
            else -> count == size
        }
        MusicDirectory(parseFolders(children), (0 until tracks.length()).mapNotNull { index ->
            tracks.optJSONObject(index)?.let { parseSong(it) }?.takeIf { it.id.isNotBlank() }
        }, if (more) page + 1 else null)
    }

    private fun parseFolders(array: JSONArray?): List<MusicFolder> {
        if (array == null) return emptyList()
        return (0 until array.length()).mapNotNull { index ->
            val entry = array.optJSONObject(index) ?: return@mapNotNull null
            val path = entry.optString("path", "").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            MusicFolder(
                path = path,
                name = entry.optString("name", "").ifBlank { path.trimEnd('/').substringAfterLast('/').ifBlank { path } },
                available = entry.optInt("accessStatus", 0) == 0 && !entry.optBoolean("isAdminDeleted"),
            )
        }
    }

    suspend fun playlists(limit: Int = Int.MAX_VALUE): List<ServerPlaylist> {
        val data = requestData("GET", "api/v1/playlist/list")
        val array = data.optJSONArray("list") ?: JSONArray()
        val summaries = (0 until minOf(array.length(), limit)).mapNotNull { index ->
            val item = array.optJSONObject(index) ?: return@mapNotNull null
            parsePlaylist(item) to (item.has("trackCount") && !item.isNull("trackCount"))
        }
        return coroutineScope {
            val detailLimit = Semaphore(4)
            summaries.map { (summary, hasCount) ->
                async {
                    if (hasCount || summary.id.isBlank()) summary
                    else detailLimit.withPermit {
                        try {
                            parsePlaylist(requestData("GET", "api/v1/playlist/detail", listOf("guid" to summary.id)))
                        } catch (error: CancellationException) {
                            throw error
                        } catch (_: Exception) {
                            summary
                        }
                    }
                }
            }.awaitAll()
        }
    }

    suspend fun playlistTrackCover(playlist: ServerPlaylist): String {
        if (playlist.count <= 0 || playlist.id.isBlank()) return playlist.cover
        // Read the tail in the server's original order, independent of the detail screen's sort.
        suspend fun trackAt(position: Int) = requestData(
            "GET", "api/v1/track/playlist-detail/list",
            listOf("playlistGUID" to playlist.id, "page" to position.toString(), "size" to "1"),
        )
        val page = trackAt(playlist.count)
        val total = page.optInt("total", playlist.count)
        val last = parseTrackPage(if (total > 0 && total != playlist.count) trackAt(total) else page)
        last.items.lastOrNull()?.cover?.takeIf { it.isNotBlank() && it != "null" }?.let { return it }
        if (playlist.cover.isNotBlank() || total <= 1) return playlist.cover
        // A track without artwork at the tail shouldn't leave the whole playlist blank.
        val first = requestData("GET", "api/v1/track/playlist-detail/list",
            listOf("playlistGUID" to playlist.id, "page" to "1", "size" to "10"))
        return parseTrackPage(first).items.firstOrNull { it.cover.isNotBlank() && it.cover != "null" }?.cover.orEmpty()
    }

    suspend fun playlistDetails(id: String): PlaylistDetail {
        val info = parsePlaylist(requestData("GET", "api/v1/playlist/detail", listOf("guid" to id)))
        val songs = loadAllTracks("api/v1/track/playlist-detail/list", listOf("playlistGUID" to id))
        return PlaylistDetail(info.copy(count = songs.size), songs)
    }

    suspend fun playlist(id: String): List<Song> = playlistDetails(id).songs

    suspend fun playlistTracks(id: String, page: Int, size: Int): PageResult<Song> =
        parseTrackPage(requestData("GET", "api/v1/track/playlist-detail/list", listOf(
            "playlistGUID" to id, "page" to page.toString(), "size" to size.toString(),
        )))

    suspend fun createPlaylist(name: String): PlaylistDetail {
        val normalized = name.trim()
        if (normalized.isEmpty()) throw ApiException("歌单名称不能为空")
        val body = JSONObject().put("name", normalized).toString()
        val data = requestData("POST", "api/v1/playlist/create", body = body)
        val guid = data.optString("guid").ifBlank {
            playlists().firstOrNull { it.name == normalized }?.id.orEmpty()
        }
        if (guid.isBlank()) throw ApiException("歌单创建成功，但未能定位新歌单，请刷新后检查")
        return playlistDetails(guid)
    }

    suspend fun renamePlaylist(id: String, name: String): PlaylistDetail {
        val normalized = name.trim()
        if (normalized.isEmpty()) throw ApiException("歌单名称不能为空")
        val body = JSONObject().put("guid", id).put("name", normalized).toString()
        requestSuccess("POST", "api/v1/playlist/edit", body = body)
        return playlistDetails(id)
    }

    suspend fun addPlaylistTracks(id: String, trackGuids: List<String>) {
        if (trackGuids.isEmpty()) return
        val body = JSONObject().put("guid", id).put("trackGUIDs", JSONArray(trackGuids)).toString()
        requestSuccess("POST", "api/v1/playlist/add-track", body = body)
    }

    suspend fun removePlaylistTracks(id: String, trackGuids: List<String>) {
        if (trackGuids.isEmpty()) return
        val body = JSONObject().put("guid", id).put("trackGUIDs", JSONArray(trackGuids)).toString()
        requestSuccess("POST", "api/v1/playlist/remove-track", body = body)
    }

    suspend fun deletePlaylist(id: String) {
        val body = JSONObject().put("guid", id).toString()
        requestSuccess("POST", "api/v1/playlist/delete", body = body)
    }

    suspend fun favorites(page: Int, size: Int, sort: String = "favoriteAt,desc"): PageResult<Song> =
        parseTrackPage(requestData("GET", "api/v1/favorite-track/list", listOfNotNull(
            "page" to page.toString(), "size" to size.toString(), sort.takeIf { it.isNotBlank() }?.let { "sort" to it },
        )), forceFavorite = true)

    suspend fun history(page: Int, size: Int): PageResult<Song> =
        parseTrackPage(requestData("GET", "api/v1/play-history/list", listOf(
            "page" to page.toString(), "size" to size.toString(),
        )))

    suspend fun setFavorite(id: String, favorite: Boolean) {
        val body = JSONObject().put("trackGUID", id).toString()
        requestSuccess("POST", if (favorite) "api/v1/favorite-track/create" else "api/v1/favorite-track/delete", body = body)
    }

    suspend fun purgeFavorite(id: String) {
        val body = JSONObject().put("trackGUID", id).toString()
        requestSuccess("POST", "api/v1/favorite-track/purge-track", body = body)
    }

    suspend fun deleteHistory(trackGuids: List<String>) {
        if (trackGuids.isEmpty()) return
        val body = JSONObject().put("trackGUIDs", JSONArray(trackGuids)).toString()
        requestSuccess("POST", "api/v1/play-history/delete", body = body)
    }

    suspend fun song(id: String): Song {
        val data = requestData("GET", "api/v1/track/metadata", listOf("guid" to id))
        val track = data.optJSONObject("track") ?: throw ApiException("歌曲不存在或已被移除")
        return parseSong(track, data.optJSONObject("audioSpec"))
    }

    suspend fun starred(): SearchPage {
        val songs = loadAllTracks("api/v1/favorite-track/list", emptyList(), forceFavorite = true)
        return SearchPage(emptyList(), songs)
    }

    suspend fun setStar(id: String, album: Boolean, value: Boolean) {
        if (album) throw ApiException("飞牛音乐暂不支持专辑收藏", unsupported = true)
        setFavorite(id, value)
    }

    suspend fun setRating(id: String, rating: Int) {
        throw ApiException("飞牛音乐暂不支持歌曲评分", unsupported = true)
    }

    suspend fun search(query: String, albumOffset: Int, songOffset: Int, albumCount: Int, songCount: Int): SearchPage {
        val q = query.trim()
        if (q.isEmpty()) return SearchPage(emptyList(), emptyList())
        val albumPage = if (albumCount > 0) {
            val page = albumOffset.coerceAtLeast(0) / albumCount.coerceAtLeast(1) + 1
            searchAlbums(q, page, albumCount.coerceAtLeast(1))
        } else PageResult(emptyList(), 0)
        val songPage = if (songCount > 0) {
            val page = songOffset.coerceAtLeast(0) / songCount.coerceAtLeast(1) + 1
            searchTracks(q, page, songCount.coerceAtLeast(1))
        } else PageResult(emptyList(), 0)
        return SearchPage(albumPage.items, songPage.items)
    }

    suspend fun searchArtists(query: String): List<Pair<String, String>> =
        searchArtists(query, 1, 100).items.map { it.id to it.name }

    suspend fun searchTracks(query: String, page: Int, size: Int): PageResult<Song> =
        parseTrackPage(requestData("GET", "api/v1/search/track", listOf(
            "q" to query, "page" to page.toString(), "size" to size.toString(),
        )))

    suspend fun searchAlbums(query: String, page: Int, size: Int): PageResult<Album> =
        parseAlbumPage(requestData("GET", "api/v1/search/album", listOf(
            "q" to query, "page" to page.toString(), "size" to size.toString(),
        )))

    suspend fun searchArtists(query: String, page: Int, size: Int): PageResult<Artist> =
        parseArtistPage(requestData("GET", "api/v1/search/artist", listOf(
            "q" to query, "page" to page.toString(), "size" to size.toString(),
        )))

    suspend fun searchPlaylists(query: String, page: Int, size: Int): PageResult<ServerPlaylist> {
        val data = requestData("GET", "api/v1/search/playlist", listOf(
            "q" to query, "page" to page.toString(), "size" to size.toString(),
        ))
        val array = data.optJSONArray("list") ?: JSONArray()
        return PageResult((0 until array.length()).mapNotNull { array.optJSONObject(it)?.let(::parsePlaylist) },
            data.optInt("total", array.length()))
    }

    suspend fun lyrics(id: String, refresh: Boolean = false): JSONObject =
        requestData("GET", "api/v1/lyric/list", listOf("trackGUID" to id), fresh = refresh)

    /** 全库分页遍历后做蓄水池抽样；用于“全库随机”入口，不伪造全库统计。 */
    suspend fun librarySample(limit: Int, progress: suspend (Int) -> Unit): Pair<List<Song>, Int> =
        withContext(Dispatchers.Default) {
            val generation = vault.generation
            val seen = HashSet<String>()
            val sample = ArrayList<Song>(limit)
            var page = 1
            val size = 200
            while (true) {
                coroutineContext.ensureActive()
                if (generation != vault.generation) throw ApiException("账号已切换，请重试")
                val result = tracks(page, size)
                if (result.items.isEmpty()) break
                for (song in result.items) {
                    if (song.id.isBlank() || !seen.add(song.id)) continue
                    if (sample.size < limit) sample.add(song) else {
                        val position = Random.nextInt(seen.size)
                        if (position < limit) sample[position] = song
                    }
                }
                progress(seen.size)
                if (result.items.isEmpty() || seen.size >= result.total) break
                page++
            }
            sample to seen.size
        }

    suspend fun reportTrackPlayed(id: String, occurredAt: Long) {
        val body = JSONObject().put("events", JSONArray().put(JSONObject()
            .put("eventType", "track_play")
            .put("occurredAt", occurredAt)
            .put("payload", JSONObject().put("trackGUID", id)))).toString()
        requestSuccess("POST", "api/v1/event/report", body = body)
    }

    suspend fun cover(id: String): ByteArray {
        val account = vault.load()?.accountId ?: throw ApiException("请先连接飞牛音乐账号")
        return cache.load(CacheType.METADATA, "cover", "$account/$id") { fetchCover(id) }
    }

    private suspend fun fetchCover(id: String): ByteArray {
        val url = endpointUrl("api/v1/static/cover", listOf("coverId" to id, "size" to "640"))
        return requestBuffered("GET", url, null, coverClient) {
            checkHttp(it)
            val body = it.body ?: throw ApiException("封面内容为空")
            val source = body.source()
            if (source.request(8L * 1024 * 1024 + 1)) throw ApiException("封面文件过大")
            source.readByteArray()
        }
    }

    fun stream(
        id: String,
        position: Long,
        length: Long,
        quality: StreamQuality,
        accountId: String,
        onCall: ((Call) -> Unit)? = null,
    ): Response {
        if (quality != StreamQuality.RAW) throw ApiException("飞牛音乐当前仅使用原始音质流")
        val account = vault.load() ?: throw ApiException("请先连接飞牛音乐账号", authentication = true)
        if (account.accountId != accountId) throw ApiException("账号已切换，请重新选择歌曲")
        if (!isAuthenticated()) throw ApiException("登录状态已失效，请重新连接飞牛音乐", authentication = true)
        val url = endpointUrl("api/v1/track/stream", listOf("guid" to id))
        val range = if (position > 0 || length >= 0) {
            "bytes=$position-" + if (length > 0) "${position + length - 1}" else ""
        } else null
        val response = execute("GET", url, null, streamClient, range, onCall)
        try {
            checkHttp(response)
            if (response.code != 200 && response.code != 206) throw ApiException("音频流返回 HTTP ${response.code}")
        } catch (error: Exception) {
            response.close()
            throw error
        }
        return response
    }

    fun cancelRequests() {
        // All derived clients share the pool. Only covers use a separate dispatcher.
        coverClient.dispatcher.cancelAll()
        unsignedClient.dispatcher.cancelAll()
        unsignedClient.connectionPool.evictAll()
    }

    fun resetSession() {
        cancelRequests()
        cookieJar.clear()
        authenticated = false
        blockedGeneration = null
        baseUrl = null
        cooldowns.clear()
    }

    private suspend fun passwordLogin(base: HttpUrl, username: String, passwordHash: String, deviceId: String): Pair<String, JSONObject?> {
        val body = JSONObject()
            .put("username", username)
            .put("password", passwordHash)
            .put("deviceId", deviceId)
            .toString()
        val url = base.newBuilder().addPathSegments("api/v1/user/password-login").build()
        val root = requestJsonAt("POST", url, body, authenticated = false)
        val data = root.optJSONObject("data") ?: throw ApiException("登录响应缺少会话数据")
        val token = data.optString("userToken")
        if (token.isBlank()) throw ApiException("登录响应缺少 userToken")
        return token to data.optJSONObject("user")
    }

    private suspend fun systemConfig(): JSONObject = requestData("GET", "api/v1/sys/config")
    private suspend fun currentUser(): JSONObject = requestData("GET", "api/v1/user/me")

    private suspend fun requestData(
        method: String,
        path: String,
        query: List<Pair<String, String>> = emptyList(),
        body: String? = null,
        fresh: Boolean = false,
    ): JSONObject {
        val url = endpointUrl(path, query)
        suspend fun fetch(): JSONObject {
            val root = requestJsonAt(method, url, body, authenticated = true)
            if (method != "GET") {
                when {
                    "/event/" in path || "/play-history/" in path -> cache.invalidate("history")
                    "/playlist/" in path -> cache.invalidate("playlist", "search")
                    else -> cache.invalidate("lists", "history", "playlist", "detail", "search")
                }
            }
            return root.optJSONObject("data") ?: JSONObject()
        }
        if (method != "GET" || !isAuthenticated() || "/sys/" in path || "/user/" in path) return fetch()
        val account = vault.load()?.accountId ?: return fetch()
        val meta = path.endsWith("/metadata") || path.endsWith("/detail") || "/lyric/" in path
        val group = when {
            "/play-history/" in path -> "history"
            "/playlist/" in path || "/playlist-detail/" in path -> "playlist"
            "/search/" in path -> "search"
            "/lyric/" in path -> "lyrics"
            meta -> "detail"
            else -> "lists"
        }
        val type = if (meta) CacheType.METADATA else CacheType.LISTS
        return withContext(Dispatchers.IO) {
            val bytes = cache.load(type, group, "$account/${url.encodedPath}?${url.encodedQuery}", fresh) {
                fetch().toString().toByteArray()
            }
            JSONObject(bytes.toString(Charsets.UTF_8))
        }
    }

    private suspend fun requestSuccess(
        method: String,
        path: String,
        query: List<Pair<String, String>> = emptyList(),
        body: String? = null,
    ): JSONObject = requestData(method, path, query, body)

    private suspend fun <T> requestBuffered(
        method: String, url: HttpUrl, body: String?, transport: OkHttpClient, consume: (Response) -> T,
    ): T {
        val generation = vault.generation
        val base = baseUrl
        try {
            return withNetworkRecovery(method, { generation == vault.generation && base === baseUrl }) {
                // Include the body read, close the failed response and sign every new attempt.
                execute(method, url, body, transport).use(consume)
            }
        } catch (failure: ApiException) {
            if (failure.retryableNetwork) {
                // No server address, query, response text, credentials or exception message.
                val category = if (transport === coverClient) "cover" else "api"
                Log.w("FeiniuNetwork", "$method $category failed: ${failure.cause?.javaClass?.simpleName}")
            }
            throw failure
        }
    }

    private suspend fun requestJsonAt(
        method: String,
        url: HttpUrl,
        body: String?,
        authenticated: Boolean,
    ): JSONObject = withContext(Dispatchers.IO) {
        if (authenticated && blockedGeneration == vault.generation) {
            throw ApiException("登录状态已失效，请重新连接飞牛音乐", authentication = true)
        }
        val transport = if (method == "GET") readClient else unsignedClient
        requestBuffered(method, url, body, transport) {
            checkHttp(it)
            val text = it.body?.string() ?: throw ApiException("服务器返回空响应")
            if (text.length > MAX_RESPONSE_CHARS) throw ApiException("服务器响应过大，请缩小请求范围")
            val contentType = it.body?.contentType()?.toString().orEmpty()
            val trimmed = text.trimStart()
            if (contentType.contains("html", true) || trimmed.startsWith("<")) {
                throw ApiException("地址返回了网页而不是飞牛音乐 API，请检查地址或 FN Connect 中继")
            }
            val root = runCatching { JSONObject(text) }.getOrElse {
                throw ApiException("响应不是有效的飞牛音乐 JSON，请检查服务地址和版本")
            }
            val code = root.optInt("code", -1)
            if (code != 0) {
                val message = root.optString("msg").ifBlank { "飞牛音乐返回错误 $code" }
                if (code == 401) {
                    if (authenticated) blockedGeneration = vault.generation
                    throw ApiException("登录状态已失效，请重新连接飞牛音乐", authentication = true, code = code)
                }
                throw ApiException(message, code = code)
            }
            root
        }
    }

    private fun execute(
        method: String,
        url: HttpUrl,
        body: String?,
        transport: OkHttpClient,
        range: String? = null,
        onCall: ((Call) -> Unit)? = null,
    ): Response {
        val requestBody = if (method == "GET" || method == "HEAD") null
        else (body ?: "").toRequestBody(JSON_MEDIA_TYPE)
        val authx = signAuthx(method, url, body ?: "")
        val builder = Request.Builder()
            .url(url)
            .header("Accept", "application/json, text/plain, */*")
            .header("Accept-Encoding", "identity")
            .header("authx", authx)
            .header("User-Agent", "FeiniuMusicGo/0.2 Android")
            .method(method, requestBody)
        if (range != null) builder.header("Range", range)
        return try {
            val call = transport.newCall(builder.build())
            onCall?.invoke(call)
            call.execute()
        } catch (error: IOException) {
            throw safeNetworkError(error)
        }
    }

    private fun endpointUrl(path: String, query: List<Pair<String, String>> = emptyList()): HttpUrl {
        val base = baseUrl ?: throw ApiException("飞牛音乐服务地址尚未准备好", authentication = true)
        val builder = base.newBuilder().addPathSegments(path.removePrefix("/"))
        query.forEach { (key, value) -> builder.addQueryParameter(key, value) }
        return builder.build()
    }

    private fun checkHttp(response: Response) {
        when (response.code) {
            401 -> {
                blockedGeneration = vault.generation
                throw ApiException("登录状态已失效，请重新连接飞牛音乐", authentication = true)
            }
            403 -> throw ApiException("服务器拒绝此操作，请检查飞牛账号权限", permission = true)
            404, 501 -> throw ApiException("服务器不支持此接口或路径不可用，请检查飞牛音乐版本", unsupported = true)
            429 -> {
                val seconds = (response.header("Retry-After")?.toLongOrNull() ?: 15L).coerceIn(1, 300)
                throw ApiException("请求过于频繁，请在 $seconds 秒后重试", retryAfterSeconds = seconds)
            }
        }
        if (!response.isSuccessful) throw ApiException("飞牛音乐返回 HTTP ${response.code}，请检查服务和网络", code = response.code)
    }

    private suspend fun validateAndNormalizeDirect(value: String): HttpUrl =
        withContext(Dispatchers.IO) {
            val raw = value.trim()
            val url = raw.toHttpUrlOrNull() ?: throw ApiException("请输入完整的 http:// 或 https:// 飞牛音乐地址")
            if (url.username.isNotEmpty() || url.password.isNotEmpty() || url.query != null || url.fragment != null) {
                throw ApiException("地址不能包含账号、查询参数或锚点")
            }
            val current = url.encodedPath.trimEnd('/')
            val path = when {
                current.endsWith("/music") -> "$current/"
                current.isBlank() || current == "/" -> "/music/"
                else -> "$current/music/"
            }
            url.newBuilder().encodedPath(path).query(null).fragment(null).build()
        }

    private fun parseTrackPage(data: JSONObject, forceFavorite: Boolean = false): PageResult<Song> {
        val array = data.optJSONArray("list") ?: JSONArray()
        val songs = (0 until array.length()).mapNotNull { index ->
            array.optJSONObject(index)?.let { parseSong(it, forceFavorite = forceFavorite) }
        }
        return PageResult(songs, data.optInt("total", songs.size))
    }

    private fun parseAlbumPage(data: JSONObject): PageResult<Album> {
        val array = data.optJSONArray("list") ?: JSONArray()
        val albums = (0 until array.length()).mapNotNull { array.optJSONObject(it)?.let(::parseAlbum) }
        return PageResult(albums, data.optInt("total", albums.size))
    }

    private fun parseArtistPage(data: JSONObject): PageResult<Artist> {
        val array = data.optJSONArray("list") ?: JSONArray()
        val artists = (0 until array.length()).mapNotNull { array.optJSONObject(it)?.let(::parseArtist) }
        return PageResult(artists, data.optInt("total", artists.size))
    }

    private fun parseSong(json: JSONObject, audioSpec: JSONObject? = null, forceFavorite: Boolean = false): Song {
        val artists = json.optJSONArray("artists")?.let { array ->
            (0 until array.length()).mapNotNull { array.optJSONObject(it)?.optString("name")?.takeIf(String::isNotBlank) }
        }.orEmpty()
        val albumJson = json.optJSONObject("album")
        val albumArtists = albumJson?.optJSONArray("artists")?.let { array ->
            (0 until array.length()).mapNotNull { array.optJSONObject(it)?.optString("name")?.takeIf(String::isNotBlank) }
        }.orEmpty()
        val artistText = (if (artists.isNotEmpty()) artists else albumArtists).joinToString(" / ").ifBlank { "未知艺术家" }
        val durationMs = json.optDouble("duration", 0.0).takeIf { it.isFinite() && it > 0 }?.toLong()
            ?: audioSpec?.optDouble("duration", 0.0)?.takeIf { it.isFinite() && it > 0 }?.toLong()
            ?: json.optJSONObject("audioSpec")?.optDouble("duration", 0.0)?.takeIf { it.isFinite() && it > 0 }?.toLong()
            ?: 0L
        val accessStatus = if (json.has("accessStatus") && !json.isNull("accessStatus")) json.optInt("accessStatus") else null
        val adminDeleted = json.optBoolean("isAdminDeleted", false)
        val available = !adminDeleted && (accessStatus == null || accessStatus == 0)
        val reason = when {
            adminDeleted -> "已从媒体库移除"
            accessStatus == 1 || accessStatus == 3 -> "文件缺失"
            accessStatus != null && accessStatus != 0 -> "无访问权限"
            else -> ""
        }
        val coverId = json.optString("coverId").takeUnless { it.isBlank() || it == "null" }
            ?: albumJson?.optString("coverId").orEmpty()
        val artistId = json.optJSONArray("artists")?.optJSONObject(0)?.optString("guid").orEmpty()
        val audio = audioSpec ?: json.optJSONObject("audioSpec")
        return Song(
            id = json.optString("guid"),
            title = json.optString("title").ifBlank { "未命名歌曲" },
            artist = artistText,
            album = albumJson?.optString("name").orEmpty(),
            cover = coverId,
            durationSeconds = durationMs / 1000,
            albumId = albumJson?.optString("guid").orEmpty(),
            starred = forceFavorite || json.optBoolean("isFavorite", false),
            rating = 0,
            quality = "RAW",
            durationMs = durationMs,
            playCount = null,
            artistId = artistId,
            favoriteKnown = true,
            available = available,
            unavailableReason = reason,
            sizeBytes = audio?.optLong("size")?.coerceAtLeast(0) ?: 0L,
            audioFormat = audio?.optString("format").orEmpty().ifBlank { audio?.optString("codec").orEmpty() },
        )
    }

    private fun parseAlbum(json: JSONObject): Album {
        val artists = json.optJSONArray("artists")?.let { array ->
            (0 until array.length()).mapNotNull { array.optJSONObject(it)?.optString("name")?.takeIf(String::isNotBlank) }
        }.orEmpty()
        return Album(
            id = json.optString("guid"),
            name = json.optString("name").ifBlank { "未命名专辑" },
            artist = artists.joinToString(" / ").ifBlank { "未知艺术家" },
            cover = json.optString("coverId"),
            count = json.optInt("trackCount", 0),
        )
    }

    private fun parseArtist(json: JSONObject): Artist = Artist(
        id = json.optString("guid"),
        name = json.optString("name").ifBlank { "未知艺术家" },
        cover = json.optString("coverId"),
        trackCount = json.optInt("trackCount", 0),
        albumCount = json.optInt("albumCount", 0),
    )

    private fun parsePlaylist(json: JSONObject): ServerPlaylist = ServerPlaylist(
        id = json.optString("guid"),
        name = json.optString("name").ifBlank { "未命名歌单" },
        cover = json.optString("coverId").takeUnless { it == "null" }.orEmpty(),
        count = json.optInt("trackCount", 0),
        owner = "",
        readonly = false,
        changed = json.optString("updatedAt"),
        public = null,
    )

    private suspend fun loadAllTracks(path: String, query: List<Pair<String, String>>, forceFavorite: Boolean = false): List<Song> {
        val result = ArrayList<Song>()
        var page = 1
        val size = 200
        while (true) {
            val data = requestData("GET", path, query + listOf("page" to page.toString(), "size" to size.toString()))
            val current = parseTrackPage(data, forceFavorite)
            result += current.items
            if (current.items.isEmpty() || result.size >= current.total) break
            page++
        }
        return result
    }

    private suspend fun loadAllAlbums(path: String, query: List<Pair<String, String>>): List<Album> {
        val result = ArrayList<Album>()
        var page = 1
        val size = 200
        while (true) {
            val data = requestData("GET", path, query + listOf("page" to page.toString(), "size" to size.toString()))
            val current = parseAlbumPage(data)
            result += current.items
            if (current.items.isEmpty() || result.size >= current.total) break
            page++
        }
        return result
    }

    private fun signAuthx(method: String, url: HttpUrl, body: String): String {
        val dataHash = if (method.equals("GET", ignoreCase = true) || method.equals("HEAD", ignoreCase = true)) {
            val values = linkedMapOf<String, String>()
            for (index in 0 until url.querySize) {
                val key = url.queryParameterName(index)
                val value = url.queryParameterValue(index) ?: ""
                if (value != "undefined" && value != "null") values[key] = value
            }
            val encoded = values.toSortedMap().entries.joinToString("&") { (key, value) ->
                "${encodeComponent(key)}=${encodeComponent(value)}"
            }
            URLDecoder.decode(encoded, StandardCharsets.UTF_8.name()).md5()
        } else {
            body.md5()
        }
        val nonce = SecureRandom().nextInt(900_000).plus(100_000).toString()
        val timestamp = System.currentTimeMillis().toString()
        val signingText = listOf(AUTHX_PREFIX, url.encodedPath, nonce, timestamp, dataHash, MUSIC_API_KEY).joinToString("_")
        return "nonce=$nonce&timestamp=$timestamp&sign=${signingText.md5()}"
    }

    private fun encodeComponent(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8.name()).replace("+", "%20")

    companion object {
        const val ENDPOINT_DIRECT = "direct"
        const val ENDPOINT_FN_CONNECT = "fn"
        private const val AUTHX_PREFIX = "NDzZTVxnRKP8Z0jXg1VAMonaG8akvh"
        private const val MUSIC_API_KEY = "6D5602D4-A342-4799-A0F0-BB795E7167D0"
        private const val MAX_RESPONSE_CHARS = 16 * 1024 * 1024
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        fun safeNetworkError(error: IOException): ApiException = when (error) {
            is ApiException -> error
            is SocketTimeoutException -> ApiException("连接超时，请检查网络后重试", retryableNetwork = true).apply { initCause(error) }
            is InterruptedIOException -> if (error.message == "timeout") {
                ApiException("连接超时，请检查网络后重试", retryableNetwork = true).apply { initCause(error) }
            } else ApiException("请求已取消")
            is UnknownHostException -> ApiException("无法解析服务器域名，请检查地址和网络", retryableNetwork = true).apply { initCause(error) }
            is SocketException -> ApiException("网络连接中断，请检查网络后重试", retryableNetwork = true).apply { initCause(error) }
            is SSLException -> ApiException("HTTPS 证书校验失败，请使用受信任证书")
            else -> {
                val message = error.message.orEmpty()
                when {
                    message.equals("Canceled", ignoreCase = true) -> ApiException("请求已取消")
                    // OkHttp can report stale pooled connections and truncated streams as plain IOExceptions.
                    else -> ApiException("网络连接中断，请检查网络后重试", retryableNetwork = true).apply { initCause(error) }
                }
            }
        }
    }
}

data class Genre(val id: String, val name: String, val count: Int)

data class PageResult<T>(val items: List<T>, val total: Int)

private class MemoryCookieJar : CookieJar {
    private val cookies = java.util.concurrent.CopyOnWriteArrayList<Cookie>()

    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        cookies.forEach { incoming ->
            this.cookies.removeAll { it.name == incoming.name && it.domain == incoming.domain && it.path == incoming.path }
            if (incoming.expiresAt > System.currentTimeMillis()) this.cookies += incoming
        }
    }

    override fun loadForRequest(url: HttpUrl): List<Cookie> {
        val now = System.currentTimeMillis()
        cookies.removeAll { it.expiresAt <= now }
        return cookies.filter { it.matches(url) }
    }

    fun setMusicToken(url: HttpUrl, token: String) {
        val encoded = URLEncoder.encode(token, StandardCharsets.UTF_8.name()).replace("+", "%20")
        val builder = Cookie.Builder().name("music-token").value(encoded).domain(url.host).path("/")
        if (url.isHttps) builder.secure()
        saveFromResponse(url, listOf(builder.build()))
    }

    fun clear() = cookies.clear()
}

private class FnConnectResolver(
    private val client: OkHttpClient,
    private val cookieJar: MemoryCookieJar,
) {
    private val jsonClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .callTimeout(35, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    suspend fun resolveAndActivate(fnId: String): HttpUrl = withContext(Dispatchers.IO) {
        val normalized = fnId.trim()
        val body = JSONObject().put("fnId", normalized).toString()
        val timestamp = System.currentTimeMillis().toString()
        val nonce = SecureRandom().nextInt(900_000).plus(100_000).toString()
        val signingText = listOf(
            AUTHX_PREFIX,
            "/api/v1/fn/con",
            nonce,
            timestamp,
            body.md5(),
            FN_CONNECT_API_KEY,
        ).joinToString("_")
        val fnSign = "trim_connect`$normalized`$timestamp`anna".sha256()
        val request = Request.Builder()
            .url("https://fnos.net/api/v1/fn/con")
            .post(body.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .header("Accept", "application/json, text/plain, */*")
            .header("authx", "nonce=$nonce&timestamp=$timestamp&sign=${signingText.md5()}")
            .header("fn-sign", fnSign)
            .build()
        val response = try {
            jsonClient.newCall(request).execute()
        } catch (error: IOException) {
            throw FeiniuApi.safeNetworkError(error)
        }
        response.use {
            if (!it.isSuccessful) throw ApiException("FN Connect 定位失败（HTTP ${it.code}）")
            val root = runCatching { JSONObject(it.body?.string().orEmpty()) }.getOrElse {
                throw ApiException("FN Connect 定位响应无效")
            }
            val code = root.optInt("code", -1)
            if (code != 0) throw ApiException(root.optString("msg").ifBlank { "FN Connect 返回错误 $code" }, code = code)
            val fn = root.optJSONObject("data")?.optJSONArray("fn") ?: JSONArray()
            val relay = (0 until fn.length()).mapNotNull { index ->
                fn.optString(index).takeIf { it.isNotBlank() }
            }.firstNotNullOfOrNull(::permittedRelay)
                ?: throw ApiException("FN Connect 未返回受支持的 HTTPS 中继")
            activate(relay, normalized)
        }
    }

    private fun permittedRelay(candidate: String): HttpUrl? {
        val parsed = runCatching { "https://$candidate/music/".toHttpUrl() }.getOrNull() ?: return null
        if (parsed.port != 443) return null
        val host = parsed.host.lowercase(Locale.US)
        return parsed.takeIf { host.endsWith(".fnos.net") || host.endsWith(".5ddd.com") }
    }

    private fun activate(base: HttpUrl, fnId: String): HttpUrl {
        val request = Request.Builder()
            .url(base)
            .header("Accept", "text/html,application/xhtml+xml")
            .header("Origin", "https://fnos.net")
            .header("Referer", "https://fnos.net/$fnId/music/")
            .build()
        try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw ApiException("FN Connect 中继激活失败（HTTP ${response.code}）")
                val finalUrl = response.request.url
                val html = response.peekBody(2L * 1024 * 1024).string()
                val sameTarget = finalUrl.scheme == base.scheme && finalUrl.host == base.host &&
                    finalUrl.port == base.port && finalUrl.encodedPath.trimEnd('/') == base.encodedPath.trimEnd('/')
                if (!sameTarget || !html.contains("<title>飞牛音乐</title>")) {
                    throw ApiException("FN Connect 中继未返回飞牛音乐页面")
                }
                // 让 CookieJar 持有激活过程中可能下发的 mode=relay 路由 Cookie。
                cookieJar.loadForRequest(finalUrl)
            }
        } catch (error: ApiException) {
            throw error
        } catch (error: IOException) {
            throw FeiniuApi.safeNetworkError(error)
        }
        return base
    }

    companion object {
        private const val AUTHX_PREFIX = "NDzZTVxnRKP8Z0jXg1VAMonaG8akvh"
        private const val FN_CONNECT_API_KEY = "zIGtkc3dqZnJpd29qZXJqa2w7c"
    }
}

private fun String.md5(): String = toByteArray(StandardCharsets.UTF_8).digestHex("MD5")
private fun String.sha256(): String = toByteArray(StandardCharsets.UTF_8).digestHex("SHA-256")
private fun ByteArray.digestHex(algorithm: String): String =
    MessageDigest.getInstance(algorithm).digest(this).joinToString("") { "%02x".format(Locale.US, it) }
