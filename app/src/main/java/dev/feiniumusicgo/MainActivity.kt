@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.feiniumusicgo

import android.app.Activity
import android.animation.ValueAnimator
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import dev.feiniumusicgo.data.Album
import dev.feiniumusicgo.data.ApiException
import dev.feiniumusicgo.data.Artist
import dev.feiniumusicgo.data.FeiniuApi
import dev.feiniumusicgo.data.FeiniuSession
import dev.feiniumusicgo.data.Genre
import dev.feiniumusicgo.data.CacheType
import dev.feiniumusicgo.playback.PlaybackAudioCache
import dev.feiniumusicgo.data.LyricTrack
import dev.feiniumusicgo.data.MusicDirectory
import dev.feiniumusicgo.data.PageResult
import dev.feiniumusicgo.data.PlaylistDetail
import dev.feiniumusicgo.data.QueueCursor
import dev.feiniumusicgo.data.ServerPlaylist
import dev.feiniumusicgo.data.Song
import dev.feiniumusicgo.data.UpdateStatus
import android.net.Uri
import android.provider.Settings
import android.text.format.Formatter
import android.widget.ProgressBar
import androidx.core.content.FileProvider
import dev.feiniumusicgo.playback.PLAYBACK_ERROR
import dev.feiniumusicgo.playback.PlaybackService
import dev.feiniumusicgo.playback.ShuffleStrategy
import dev.feiniumusicgo.ui.ActionItem
import dev.feiniumusicgo.ui.HomeTileBackdrop
import dev.feiniumusicgo.ui.ListCoverView
import dev.feiniumusicgo.ui.AppearanceSettingsView
import dev.feiniumusicgo.ui.ArtworkStyle
import dev.feiniumusicgo.ui.CarLayout
import dev.feiniumusicgo.ui.CarLayoutHost
import dev.feiniumusicgo.ui.CoverLoader
import dev.feiniumusicgo.ui.MiniPlayerView
import dev.feiniumusicgo.ui.PlayingBars
import dev.feiniumusicgo.ui.UiColors
import dev.feiniumusicgo.ui.UiBackdrop
import dev.feiniumusicgo.ui.UiKit
import dev.feiniumusicgo.ui.formatTime
import dev.feiniumusicgo.ui.UiTheme
import dev.feiniumusicgo.ui.UiThemeLoader
import dev.feiniumusicgo.ui.NowPlayingView
import dev.feiniumusicgo.ui.NowPlayingView.Action
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import dev.feiniumusicgo.ui.UiButtonStyle

private enum class Tab(val label: String, val icon: Int) {
    HOME("首页", R.drawable.ic_home),
    FAVORITES("收藏", R.drawable.ic_nav_favorites),
    RECENT("最近", R.drawable.ic_history),
    PLAYLISTS("歌单", R.drawable.ic_nav_playlists),
    ALBUMS("专辑", R.drawable.ic_album),
    ARTISTS("歌手", R.drawable.ic_person),
    GENRES("风格", R.drawable.ic_genre),
    LIBRARY("音乐库", R.drawable.ic_library_music),
    FOLDERS("文件夹", R.drawable.ic_folder),
}

private enum class SettingsSection(val title: String) {
    CONNECTION("飞牛音乐"),
    APPEARANCE("界面"),
    NAVIGATION("导航标签"),
    CACHE("缓存"),
    PLAYBACK("播放"),
    UPDATES("版本更新"),
    ABOUT("关于与兼容性"),
}

private enum class ListKind(val title: String) {
    SONGS("全部歌曲"),
    ALBUMS("专辑"),
    ARTISTS("歌手"),
    FAVORITES("收藏"),
    PLAYLIST("歌单"),
    RECENT("最近播放"),
    ADDED("最近添加的歌曲"),
}

private enum class SearchFilter(val label: String) {
    ALL("全部"),
    SONGS("歌曲"),
    ALBUMS("专辑"),
    ARTISTS("歌手"),
    PLAYLISTS("歌单"),
}

private sealed class Destination {
    data class Root(val tab: Tab) : Destination()
    data object Settings : Destination()
    data object LibraryPage : Destination()
    data class ListPage(val kind: ListKind) : Destination()
    data class AlbumPage(val id: String) : Destination()
    data class ArtistPage(val id: String) : Destination()
    data class PlaylistPage(val id: String) : Destination()
    data class SettingsDetail(val section: SettingsSection) : Destination()
    data object NowPlaying : Destination()
    data object Search : Destination()
    data class FolderPage(val path: String, val name: String) : Destination()
}

private data class NavItem(val tab: Tab, val container: View, val icon: ImageView, val label: TextView)

private data class FolderSnapshot(val directory: MusicDirectory, val scrollY: Int, val generation: Long)

class MainActivity : Activity(), CarLayoutHost {
    override val carLayout by lazy { CarLayout.forWindow(this) }
    private val car get() = carLayout != null
    private val screenWidthDp get() = carLayout?.widthDp ?: resources.configuration.screenWidthDp
    private val app get() = application as MusicApp
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var theme: UiTheme
    private lateinit var colors: UiColors
    private lateinit var coverLoader: CoverLoader
    private val queueClient by lazy { QueueClient(this, app, scope, { controller }, ::awaitQueueController, ::onPlaybackStarted) }
    private val integration by lazy { IntegrationUi(this, app, scope, queueClient) }

    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var controllerReady = CompletableDeferred<MediaController?>()
    private var started = false
    private var controller: MediaController? = null
    private var destroying = false
    private var pageJob: Job? = null
    private var mixJob: Job? = null
    private var connectJob: Job? = null
    private var pageToken = 0L
    private var tickerJob: Job? = null
    private var pendingSeek: Pair<String, Long>? = null

    private var destination: Destination = Destination.Root(Tab.HOME)
    private var activeTab = Tab.HOME
    private val history = ArrayDeque<Destination>()
    private val folderParents = mutableMapOf<Destination, FolderSnapshot>()
    private var queueDrawer: QueueDrawer? = null

    private var wide = false
    private lateinit var layers: FrameLayout
    private var playerOverlay = false
    private val homeTiles = mutableListOf<HomeTileBackdrop>()
    private lateinit var root: LinearLayout
    private lateinit var contentHost: FrameLayout
    private lateinit var mainColumn: LinearLayout
    private var bottomNav: View? = null
    private var navRail: ScrollView? = null
    private lateinit var searchToolbar: View
    private lateinit var searchInput: EditText
    private lateinit var searchAccount: TextView
    private var syncingSearchInput = false
    private lateinit var miniPlayer: MiniPlayerView
    private lateinit var miniPlayerHost: FrameLayout
    private var imeVisible = false
    private val navItems = mutableListOf<NavItem>()

    private var connectionMode = FeiniuApi.ENDPOINT_DIRECT
    private var connectionStatusMessage = ""
    private var connecting = false
    private var reportingStatusView: TextView? = null

    private var songSort = "title,asc"
    private var favoriteSort = "favoriteAt,desc"
    private var playlistSort = "position,asc"
    private val playlistCoverLimit = Semaphore(4)
    private var artistSort = "trackCount,desc"
    private var artistDetailJob: Job? = null
    private var albumSort: String? = "newTrackAddedAt,desc"

    private var searchQuery = ""
    private var searchFilter = SearchFilter.ALL
    private var searchDebounceJob: Job? = null
    private var searchRequestJob: Job? = null
    private var searchToken = 0L
    private var searchClear: ImageView? = null
    private var searchFilterRow: LinearLayout? = null
    private var searchResultsHost: FrameLayout? = null

    private var nowPlaying: NowPlayingView? = null
    private var vinylSelected = false
    private var portraitLyrics = false
    private var lyricScale = 1f
    private var lyricsTracks: List<LyricTrack> = emptyList()
    private var lyricsTrackIndex = 0
    private var lyricsSongKey = ""
    private var lyricsJob: Job? = null

    private val playerListener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            applyPendingSeek()
            refreshPlayerUi()
            if (events.contains(Player.EVENT_TIMELINE_CHANGED)) queueDrawer?.refreshItems()
        }

        override fun onPlayerError(error: PlaybackException) {
            pendingSeek = null
            refreshPlayerUi()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        theme = UiThemeLoader.load(this)
        colors = theme.colors
        vinylSelected = theme.artworkStyle == ArtworkStyle.VINYL
        setTheme(if (theme.isDark) R.style.AppTheme else R.style.AppTheme_Light)
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        connectionMode = app.vault.load()?.endpointKind ?: FeiniuApi.ENDPOINT_DIRECT
        coverLoader = CoverLoader(app.covers, scope)
        activeTab = visibleTabs().first()
        destination = Destination.Root(activeTab)
        restoreDestination(savedInstanceState)
        if (savedInstanceState == null && intent.action == Intent.ACTION_APPLICATION_PREFERENCES) {
            destination = Destination.SettingsDetail(SettingsSection.CONNECTION)
        }
        buildRoot()
        observeReporting()
        scope.launch {
            app.library.updates.collect {
                refreshPlayerUi()
            }
        }
        when {
            app.vault.load() == null -> if (destination is Destination.Settings || destination is Destination.SettingsDetail) {
                renderCurrentDestination()
            } else openSettings(resetHistory = true)
            app.api.isAuthenticated() && app.session != null -> renderCurrentDestination()
            else -> restoreSessionThenShow()
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1)
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // A small window resize may not cross an Android resource breakpoint. Rebuild the
        // programmatic layout only if its sizing changed, restoring the current destination.
        if (carLayout != CarLayout.forWindow(this)) recreate()
    }

    override fun onStart() {
        super.onStart()
        started = true
        connectController()
        startTicker()
        refreshPlayerUi()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK -> {
                    togglePlayback()
                    return true
                }
                KeyEvent.KEYCODE_MEDIA_PLAY -> {
                    controller?.play()
                    return true
                }
                KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                    controller?.pause()
                    return true
                }
                KeyEvent.KEYCODE_MEDIA_NEXT -> {
                    controller?.seekToNext()
                    return true
                }
                KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                    controller?.seekToPrevious()
                    return true
                }
                KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN -> return super.dispatchKeyEvent(event)
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onStop() {
        started = false
        releaseController()
        tickerJob?.cancel()
        tickerJob = null
        super.onStop()
    }

    private fun startTicker() {
        if (tickerJob?.isActive == true) return
        tickerJob = scope.launch {
            while (isActive) {
                delay(250)
                refreshProgressUi()
            }
        }
    }

    private fun applySystemBars() {
        val player = nowPlaying != null
        val dark = player || colors.isDark
        val backdrop = when (val current = destination) {
            is Destination.Root -> when (current.tab) {
                Tab.FAVORITES -> UiBackdrop.FAVORITES
                Tab.RECENT -> UiBackdrop.RECENT
                else -> UiBackdrop.DEFAULT
            }
            is Destination.PlaylistPage -> UiBackdrop.FAVORITES
            is Destination.ListPage -> when (current.kind) {
                ListKind.FAVORITES -> UiBackdrop.FAVORITES
                ListKind.RECENT -> UiBackdrop.RECENT
                else -> UiBackdrop.DEFAULT
            }
            else -> UiBackdrop.DEFAULT
        }
        // The outer layer also paints the insets around the content and player overlay.
        layers.background = if (player) NowPlayingView.backdrop() else UiThemeLoader.backdrop(colors, backdrop)
        if (Build.VERSION.SDK_INT >= 30) {
            val light = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            window.insetsController?.setSystemBarsAppearance(if (dark) 0 else light, light)
        } else {
            @Suppress("DEPRECATION")
            var flags = window.decorView.systemUiVisibility
            flags = if (dark) {
                flags and View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR.inv() and View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR.inv()
            } else {
                flags or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            }
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = flags
        }
    }

    @Suppress("DEPRECATION")
    private fun restoreDestination(state: Bundle?) {
        if (state == null) return
        vinylSelected = state.getBoolean("vinyl_selected")
        portraitLyrics = state.getBoolean("portrait_lyrics")
        lyricScale = state.getFloat("lyric_scale", 1f)
        activeTab = Tab.entries.firstOrNull { it.name == state.getString("tab") } ?: Tab.HOME
        destination = readDestination(state) ?: Destination.Root(activeTab)
        (destination as? Destination.Root)?.let { activeTab = it.tab }
        state.getParcelableArrayList<Bundle>("history").orEmpty().mapNotNull(::readDestination).forEach(history::addLast)
        searchQuery = state.getString("search_query").orEmpty()
        searchFilter = SearchFilter.entries.firstOrNull { it.name == state.getString("search_filter") } ?: SearchFilter.ALL
    }

    private fun readDestination(state: Bundle): Destination? {
        val id = state.getString("dest_id")?.takeIf { it.isNotBlank() }
        return when (state.getString("dest_type")) {
            "root" -> if (state.getString("dest_tab") == "SETTINGS") Destination.Settings
                else Tab.entries.firstOrNull { it.name == state.getString("dest_tab") }?.let(Destination::Root)
            "settings_root" -> Destination.Settings
            "library" -> Destination.LibraryPage
            "list" -> ListKind.entries.firstOrNull { it.name == state.getString("dest_kind") }?.let(Destination::ListPage)
            "album" -> id?.let(Destination::AlbumPage)
            "artist" -> id?.let(Destination::ArtistPage)
            "playlist" -> id?.let(Destination::PlaylistPage)
            "settings" -> SettingsSection.entries.firstOrNull { it.name == state.getString("dest_section") }
                ?.let(Destination::SettingsDetail)
            "now", "lyrics" -> Destination.NowPlaying
            "search" -> Destination.Search
            "folder" -> id?.let { Destination.FolderPage(it, state.getString("dest_name").orEmpty()) }
            else -> null
        }
    }

    private fun writeDestination(out: Bundle, current: Destination) {
        val type = when (current) {
            is Destination.Root -> "root".also { out.putString("dest_tab", current.tab.name) }
            Destination.Settings -> "settings_root"
            Destination.LibraryPage -> "library"
            is Destination.ListPage -> "list".also { out.putString("dest_kind", current.kind.name) }
            is Destination.AlbumPage -> "album".also { out.putString("dest_id", current.id) }
            is Destination.ArtistPage -> "artist".also { out.putString("dest_id", current.id) }
            is Destination.PlaylistPage -> "playlist".also { out.putString("dest_id", current.id) }
            is Destination.SettingsDetail -> "settings".also { out.putString("dest_section", current.section.name) }
            Destination.Search -> "search"
            is Destination.FolderPage -> "folder".also {
                out.putString("dest_id", current.path)
                out.putString("dest_name", current.name)
            }
            Destination.NowPlaying -> "now"
        }
        out.putString("dest_type", type)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        rememberPlayerOptions()
        outState.putBoolean("vinyl_selected", vinylSelected)
        outState.putBoolean("portrait_lyrics", portraitLyrics)
        outState.putFloat("lyric_scale", lyricScale)
        outState.putString("tab", activeTab.name)
        outState.putString("search_query", searchQuery)
        outState.putString("search_filter", searchFilter.name)
        writeDestination(outState, destination)
        outState.putParcelableArrayList("history", ArrayList(history.map { current ->
            Bundle().also { writeDestination(it, current) }
        }))
        super.onSaveInstanceState(outState)
    }

    private fun buildRoot() {
        @Suppress("DEPRECATION")
        window.apply {
            if (Build.VERSION.SDK_INT >= 30) {
                setDecorFitsSystemWindows(false)
            } else {
                decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            }
            statusBarColor = Color.TRANSPARENT
            navigationBarColor = Color.TRANSPARENT
            navigationBarDividerColor = Color.TRANSPARENT
            if (Build.VERSION.SDK_INT >= 29) isNavigationBarContrastEnforced = false
        }
        wide = screenWidthDp >= 600
        root = LinearLayout(this).apply {
            orientation = if (wide) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        }
        layers = FrameLayout(this)
        layers.setOnApplyWindowInsetsListener { view, insets ->
            val wasVisible = imeVisible
            if (Build.VERSION.SDK_INT >= 30) {
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                val keyboard = insets.getInsets(WindowInsets.Type.ime())
                imeVisible = insets.isVisible(WindowInsets.Type.ime())
                view.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, keyboard.bottom))
            } else {
                @Suppress("DEPRECATION")
                imeVisible = insets.systemWindowInsetBottom > insets.stableInsetBottom + dp(80)
                @Suppress("DEPRECATION")
                view.setPadding(
                    insets.systemWindowInsetLeft,
                    insets.systemWindowInsetTop,
                    insets.systemWindowInsetRight,
                    insets.systemWindowInsetBottom,
                )
            }
            if (wasVisible != imeVisible) updateChrome()
            insets
        }
        contentHost = FrameLayout(this).apply { id = R.id.page_content }
        mainColumn = column().apply { isFocusableInTouchMode = true }
        searchToolbar = buildGlobalSearchToolbar()
        miniPlayer = buildMiniPlayer()
        val playerWidthDp = if (wide) minOf(768, screenWidthDp - railWidth - 48) else 0
        miniPlayerHost = FrameLayout(this).apply {
            setPadding(dp(12), 0, dp(12), dp(if (car) 6 else 12))
            addView(miniPlayer, FrameLayout.LayoutParams(
                if (wide && !car) dp(playerWidthDp) else ViewGroup.LayoutParams.MATCH_PARENT,
                if (car) ViewGroup.LayoutParams.WRAP_CONTENT else dp(if (playerWidthDp >= 640) 72 else 80),
                Gravity.CENTER_HORIZONTAL,
            ))
        }
        mainColumn.addView(searchToolbar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        mainColumn.addView(contentHost, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        mainColumn.addView(miniPlayerHost, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        if (wide) {
            navRail = buildNavRail()
            root.addView(
                navRail,
                LinearLayout.LayoutParams(dp(railWidth), ViewGroup.LayoutParams.MATCH_PARENT).apply {
                    setMargins(dp(8), dp(8), 0, dp(8))
                },
            )
            root.addView(mainColumn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        } else {
            bottomNav = buildBottomNav()
            mainColumn.addView(
                bottomNav,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(68)).apply {
                    setMargins(dp(12), 0, dp(12), dp(8))
                },
            )
            root.addView(mainColumn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        layers.addView(root)
        setContentView(layers)
        mainColumn.requestFocus()
        syncSearchToolbar()
        refreshPlayerUi()
        applySystemBars()
    }

    private fun buildGlobalSearchToolbar(): View = row().apply {
        id = R.id.global_search_toolbar
        val side = dp(if (wide && !car) 24 else 16)
        val vertical = dp(if (car) 4 else 10)
        val fieldHeight = dp(if (car) 48 else 44)
        val searchIcon = dp(if (car) 24 else 18)
        setPadding(side, vertical, side, vertical)
        minimumHeight = fieldHeight + 2 * vertical
        val field = row().apply {
            setPadding(dp(12), 0, dp(4), 0)
            background = UiThemeLoader.glassSurface(this@MainActivity, colors, 44f, theme.liquidGlass)
            elevation = if (theme.liquidGlass) dpf(3f).toFloat() else 0f
        }
        field.addView(ImageView(this@MainActivity).apply {
            setImageResource(R.drawable.ic_nav_search)
            imageTintList = ColorStateList.valueOf(colors.onSurfaceVariant)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(searchIcon, searchIcon).apply { rightMargin = dp(8) })
        searchInput = UiKit.input(this@MainActivity, colors, "搜索歌曲/歌手/专辑/歌单", searchQuery).apply {
            id = R.id.global_search_input
            contentDescription = "搜索歌曲、歌手、专辑或歌单"
            background = null
            textSize = UiKit.sp(this@MainActivity, if (car) 16f else 13f)
            setPadding(0, dp(8), 0, dp(8))
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            inputType = InputType.TYPE_CLASS_TEXT
            setOnFocusChangeListener { _, focused ->
                if (focused && destination !is Destination.Search) openSearch()
            }
            setOnClickListener { if (destination !is Destination.Search) openSearch() }
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                    searchDebounceJob?.cancel()
                    performSearch()
                    hideSearchKeyboard(clearFocus = false)
                    true
                } else false
            }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    if (syncingSearchInput) return
                    searchQuery = s?.toString().orEmpty()
                    searchClear?.visibility = if (searchQuery.isEmpty()) View.GONE else View.VISIBLE
                    searchDebounceJob?.cancel()
                    searchRequestJob?.cancel()
                    searchToken++
                    if (destination !is Destination.Search) {
                        searchFilter = SearchFilter.ALL
                        navigate(Destination.Search)
                        return
                    }
                    searchDebounceJob = scope.launch {
                        delay(350)
                        if (!destroying && destination is Destination.Search) performSearch()
                    }
                }
            })
        }
        field.addView(searchInput, LinearLayout.LayoutParams(0, fieldHeight, 1f))
        searchClear = UiKit.iconButton(this@MainActivity, R.drawable.ic_close, "清除搜索", colors.onSurfaceVariant, 36, UiKit.rippleColor(colors)) {
            searchInput.setText("")
            searchDebounceJob?.cancel()
            performSearch()
            searchInput.requestFocus()
        }.apply {
            id = R.id.global_search_clear
            visibility = if (searchQuery.isEmpty()) View.GONE else View.VISIBLE
        }
        field.addView(searchClear)
        addView(field, if (wide) LinearLayout.LayoutParams(dp(if (car) 360 else 300), fieldHeight)
            else LinearLayout.LayoutParams(0, fieldHeight, 1f))
        if (wide) addView(View(this@MainActivity), LinearLayout.LayoutParams(0, 1, 1f))
        val accountControls = row().apply {
            setPadding(dp(2), 0, dp(4), 0)
            background = UiThemeLoader.glassSurface(this@MainActivity, colors, 44f, theme.liquidGlass)
            addView(UiKit.iconButton(this@MainActivity, R.drawable.ic_nav_settings, "设置", colors.onSurfaceVariant, 40, UiKit.rippleColor(colors)) {
                openSettings()
            }.apply { id = R.id.global_settings_button })
        }
        searchAccount = label("♫", 13f, colors.onSurface, 600).apply {
            gravity = Gravity.CENTER
            background = clickableBackground(this@MainActivity, UiKit.withAlpha(colors.onSurface, 0.08f), 999f)
            isFocusable = true
            setOnClickListener { navigate(Destination.SettingsDetail(SettingsSection.CONNECTION)) }
        }
        val accountSize = dp(if (car) 46 else 32)
        accountControls.addView(searchAccount, LinearLayout.LayoutParams(accountSize, accountSize).apply { leftMargin = dp(2) })
        addView(accountControls, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, fieldHeight).apply { leftMargin = dp(12) })
    }

    private fun syncSearchToolbar() {
        val text = if (destination == Destination.Search) searchQuery else ""
        if (searchInput.text.toString() != text) {
            syncingSearchInput = true
            searchInput.setText(text)
            searchInput.setSelection(text.length)
            syncingSearchInput = false
        }
        searchClear?.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
        val username = app.session?.username
        searchAccount.text = username?.trim()?.firstOrNull()?.uppercaseChar()?.toString() ?: "♫"
        searchAccount.contentDescription = username?.let { "当前账号，$it" } ?: "连接飞牛音乐"
    }

    private fun hideSearchKeyboard(clearFocus: Boolean = true) {
        getSystemService(android.view.inputmethod.InputMethodManager::class.java)
            .hideSoftInputFromWindow(searchInput.windowToken, 0)
        if (clearFocus) {
            searchInput.clearFocus()
            mainColumn.requestFocus()
        }
    }

    private val navigation by lazy { getSharedPreferences("navigation", MODE_PRIVATE) }
    private val railWidth get() = when {
        car -> 148
        screenWidthDp >= 900 -> 136
        else -> 88
    }

    private fun orderedTabs(): List<Tab> {
        val saved = navigation.getString("order", "").orEmpty().split(',').mapNotNull { name ->
            Tab.entries.find { it.name == name }
        }
        return (saved + Tab.entries).distinct()
    }

    private fun visibleTabs(): List<Tab> {
        val hidden = navigation.getStringSet("hidden", emptySet()).orEmpty()
        return orderedTabs().filterNot { it.name in hidden }.ifEmpty { listOf(Tab.HOME) }
    }

    private fun buildBottomNav(): View {
        val bar = LinearLayout(this).apply {
            id = R.id.bottom_navigation
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(6), dp(6), dp(6), dp(6))
            background = UiThemeLoader.glassSurface(this@MainActivity, colors, 24f, theme.liquidGlass)
            elevation = if (theme.liquidGlass) dpf(4f).toFloat() else 0f
        }
        visibleTabs().forEach { tab ->
            val name = tab.label
            val iconRes = tab.icon
            val icon = ImageView(this).apply {
                setImageResource(iconRes)
                scaleType = ImageView.ScaleType.FIT_CENTER
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            val label = label(name, 11f, colors.onSurfaceVariant, 500).apply {
                gravity = Gravity.CENTER
                includeFontPadding = false
            }
            val container = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                background = selectableBackground(
                    this@MainActivity,
                    Color.TRANSPARENT,
                    if (colors.isDark) 0x14FFFFFF else colors.secondaryContainer,
                    20f,
                    UiKit.rippleColor(colors),
                )
                setOnClickListener { navigateRoot(tab) }
            }
            container.addView(icon, LinearLayout.LayoutParams(dp(24), dp(24)))
            container.addView(label, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(2)
            })
            bar.addView(container, LinearLayout.LayoutParams(dp(58), dp(56), 1f).apply { setMargins(dp(2), 0, dp(2), 0) })
            navItems += NavItem(tab, container, icon, label)
        }
        return UiKit.horizontalScroll(this).apply {
            isFillViewport = true
            addView(bar, FrameLayout.LayoutParams(-2, -1))
        }
    }

    private fun buildNavRail(): ScrollView {
        val rail = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            val edge = dp(if (car) 4 else 10)
            setPadding(dp(6), edge, dp(6), edge)
        }
        val scroll = ScrollView(this).apply {
            id = R.id.nav_rail
            isFillViewport = true
            isVerticalScrollBarEnabled = car
            if (car) isScrollbarFadingEnabled = false
            background = UiThemeLoader.glassSurface(this@MainActivity, colors, 20f, theme.liquidGlass,
                if (colors.isDark) 0x1A000000 else 0x99FFFFFF.toInt())
            elevation = if (theme.liquidGlass) dpf(4f).toFloat() else 0f
            addView(rail, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        if (!car) rail.addView(brandMark(), LinearLayout.LayoutParams(dp(44), dp(44)).apply { bottomMargin = dp(12) })
        val horizontal = railWidth >= 120
        visibleTabs().forEach { tab ->
            val name = tab.label
            val iconRes = tab.icon
            val icon = ImageView(this).apply {
                setImageResource(iconRes)
                scaleType = ImageView.ScaleType.FIT_CENTER
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            val label = label(name, if (car) 19f else if (horizontal) 14f else 11f, colors.onSurfaceVariant, 500).apply { gravity = Gravity.CENTER }
            val container = LinearLayout(this).apply {
                orientation = if (horizontal) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
                gravity = if (horizontal) Gravity.CENTER_VERTICAL else Gravity.CENTER
                if (horizontal) setPadding(dp(14), 0, 0, 0)
                isClickable = true
                isFocusable = true
                background = selectableBackground(
                    this@MainActivity,
                    Color.TRANSPARENT,
                    if (colors.isDark) 0x14FFFFFF else colors.secondaryContainer,
                    12f,
                    UiKit.rippleColor(colors),
                )
                setOnClickListener { navigateRoot(tab) }
            }
            val iconSize = dp(if (car) 30 else 24)
            container.addView(icon, LinearLayout.LayoutParams(iconSize, iconSize))
            container.addView(label, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                if (horizontal) leftMargin = dp(10) else topMargin = dp(2)
            })
            rail.addView(container, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(if (car) 50 else if (horizontal) 44 else 56)).apply {
                topMargin = dp(if (car) 2 else 4)
            })
            navItems += NavItem(tab, container, icon, label)
        }
        return scroll
    }

    private fun buildMiniPlayer(): MiniPlayerView = MiniPlayerView(
        this, colors, wide && screenWidthDp - railWidth - 48 >= 640, theme.liquidGlass, ::miniPlayerAction,
    ).apply {
        onSeek = { fraction, finished ->
            if (finished && currentDuration() > 0) seekToPosition((currentDuration() * fraction).toLong())
        }
    }

    private fun seekToPosition(positionMs: Long) {
        val player = controller ?: return
        val item = player.currentMediaItem ?: return
        val key = item.mediaMetadata.extras?.getString("entry_key") ?: item.mediaId
        pendingSeek = key to positionMs.coerceIn(0L, currentDuration().coerceAtLeast(0L))
        // Restored queues start idle, with a placeholder timeline that cannot seek yet.
        if (player.playbackState == Player.STATE_IDLE) player.prepare()
        applyPendingSeek()
    }

    private fun applyPendingSeek() {
        val requested = pendingSeek ?: return
        val player = controller ?: return
        val item = player.currentMediaItem
        val key = item?.mediaMetadata?.extras?.getString("entry_key") ?: item?.mediaId
        if (key != requested.first) {
            pendingSeek = null
            return
        }
        if (player.playbackState != Player.STATE_IDLE &&
            player.isCommandAvailable(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)
        ) {
            pendingSeek = null
            player.seekTo(requested.second)
        }
    }

    private fun miniPlayerAction(action: MiniPlayerView.Action) {
        when (action) {
            MiniPlayerView.Action.OPEN -> openNowPlaying()
            MiniPlayerView.Action.PREVIOUS -> controller?.seekToPrevious()
            MiniPlayerView.Action.PLAY -> togglePlayback()
            MiniPlayerView.Action.NEXT -> controller?.seekToNext()
            MiniPlayerView.Action.REPEAT -> cycleRepeat()
            MiniPlayerView.Action.SHUFFLE -> showShuffleOptions()
            MiniPlayerView.Action.FAVORITE -> currentSong()?.let { integration.toggleFavorite(it, ::refreshPlayerUi) }
            MiniPlayerView.Action.QUEUE -> showQueueDrawer(Gravity.END)
            MiniPlayerView.Action.MORE -> currentSong()?.let { song ->
                integration.songActions(song, extraActions = listOf(
                    ActionItem(R.drawable.ic_repeat, "切换循环模式", onClick = ::cycleRepeat),
                    ActionItem(R.drawable.ic_shuffle, "随机播放", onClick = ::showShuffleOptions),
                    ActionItem(R.drawable.ic_volume, "音量", onClick = ::showMusicVolume),
                ), onChanged = ::refreshPlayerUi)
            }
        }
    }

    private fun showMusicVolume() {
        volumeControlStream = AudioManager.STREAM_MUSIC
        getSystemService(AudioManager::class.java)
            .adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_SAME, AudioManager.FLAG_SHOW_UI)
    }

    private fun connectController() {
        if (!started || controllerFuture != null) return
        val token = SessionToken(this, ComponentName(this, PlaybackService::class.java))
        val ready = CompletableDeferred<MediaController?>()
        controllerReady = ready
        val future = MediaController.Builder(this, token).setListener(object : MediaController.Listener {
            override fun onExtrasChanged(controller: MediaController, extras: Bundle) {
                if (controller === this@MainActivity.controller) queueDrawer?.updateInfo(extras)
            }

            override fun onDisconnected(controller: MediaController) {
                // Media3 also notifies us on an intentional release.
                if (controller !== this@MainActivity.controller) return
                releaseController()
                refreshPlayerUi()
                scope.launch {
                    delay(300) // Let a stopping service finish unbinding.
                    connectController()
                }
            }
        }).buildAsync()
        controllerFuture = future
        future.addListener({
            if (controllerFuture !== future) return@addListener
            val connected = try {
                future.get().takeIf { it.isConnected }
            } catch (error: Exception) {
                Log.w(TAG, "controller connect failed", error)
                null
            }
            if (connected == null) {
                controllerFuture = null
                ready.complete(null)
                return@addListener
            }
            controller = connected
            connected.addListener(playerListener)
            ready.complete(connected)
            refreshPlayerUi()
            queueDrawer?.refreshItems()
        }, mainExecutor)
    }

    private fun releaseController() {
        val future = controllerFuture
        controllerFuture = null
        queueDrawer?.dialog?.dismiss()
        controller?.removeListener(playerListener)
        controller = null
        pendingSeek = null
        future?.let { MediaController.releaseFuture(it) }
        controllerReady.complete(null)
    }

    private suspend fun awaitQueueController(command: SessionCommand): MediaController? {
        // Share the pending bind. Only retry before dispatch, never replay a queue mutation.
        repeat(2) { attempt ->
            if (!started) return null
            connectController()
            val ready = controllerReady
            val player = withTimeoutOrNull(3_000) { ready.await() }
            if (player != null && player === controller && player.isConnected &&
                player.availableSessionCommands.contains(command)) return player
            if (ready === controllerReady) releaseController()
            if (!started) return null
            if (attempt == 0) delay(300)
        }
        return null
    }

    private fun restoreSessionThenShow() {
        pageJob?.cancel()
        pageToken++
        contentHost.removeAllViews()
        contentHost.addView(pageWithTopBar(topBar(getString(R.string.app_name)), loadingBox("正在恢复飞牛音乐会话…")))
        connectJob?.cancel()
        connectJob = scope.launch {
            try {
                val restored = app.ensureSession()
                if (destroying) return@launch
                app.session = restored
                connectionStatusMessage = ""
                renderCurrentDestination()
                refreshPlayerUi()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (destroying) return@launch
                app.session = null
                connectionStatusMessage = error.message ?: "恢复飞牛音乐会话失败，请重新连接"
                openSettings(resetHistory = true)
            }
        }
    }

    private fun openSettings(resetHistory: Boolean = false) {
        if (resetHistory) {
            hideSearchKeyboard()
            clearHistory()
            destination = Destination.Settings
            renderCurrentDestination()
        } else navigate(Destination.Settings)
    }

    private fun clearHistory() {
        history.clear()
        folderParents.clear()
    }

    private fun navigateRoot(tab: Tab) {
        if (tab !in visibleTabs() && destination is Destination.Root) {
            navigate(Destination.Root(tab))
            return
        }
        hideSearchKeyboard()
        clearHistory()
        activeTab = tab.takeIf { it in visibleTabs() } ?: visibleTabs().first()
        destination = Destination.Root(activeTab)
        renderCurrentDestination()
    }

    private fun navigate(target: Destination) {
        if (destination == target) return
        if (target !is Destination.Search) hideSearchKeyboard()
        history.addLast(destination)
        destination = target
        renderCurrentDestination()
    }

    private fun openSearch() {
        searchFilter = SearchFilter.ALL
        navigate(Destination.Search)
        searchInput.requestFocus()
        searchInput.post {
            if (destination is Destination.Search) {
                getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                    .showSoftInput(searchInput, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
            }
        }
    }

    private fun navigateBack() {
        if (playerOverlay) {
            rememberPlayerOptions()
            lyricsJob?.cancel()
            lyricsSongKey = ""
            queueDrawer?.dialog?.dismiss()
            layers.removeView(nowPlaying)
            nowPlaying = null
            playerOverlay = false
            destination = history.removeLast()
            homeTiles.forEach { it.paused = false }
            root.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
            applySystemBars()
            refreshPlayerUi()
            return
        }
        if (destination is Destination.Search) {
            hideSearchKeyboard()
        }
        val previous = history.removeLastOrNull()
        when {
            previous != null -> {
                destination = previous
                if (previous is Destination.Root) activeTab = previous.tab
                renderCurrentDestination()
            }
            intent.action == Intent.ACTION_APPLICATION_PREFERENCES -> finish()
            destination !is Destination.Root -> navigateRoot(activeTab)
            activeTab != visibleTabs().first() -> navigateRoot(visibleTabs().first())
            else -> moveTaskToBack(true)
        }
    }

    private fun renderCurrentDestination() {
        artistDetailJob?.cancel()
        homeTiles.clear()
        if (playerOverlay) {
            layers.removeView(nowPlaying)
            playerOverlay = false
            root.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        }
        contentHost.animate().cancel()
        contentHost.alpha = 1f
        contentHost.translationY = 0f
        pageJob?.cancel()
        pageToken++
        searchDebounceJob?.cancel()
        searchDebounceJob = null
        searchRequestJob?.cancel()
        searchRequestJob = null
        searchToken++
        searchFilterRow = null
        searchResultsHost = null
        lyricsJob?.cancel()
        lyricsJob = null
        rememberPlayerOptions()
        queueDrawer?.dialog?.dismiss()
        nowPlaying = null
        lyricsTracks = emptyList()
        lyricsSongKey = ""
        reportingStatusView = null
        contentHost.removeAllViews()
        when (val current = destination) {
            is Destination.Root -> when (current.tab) {
                Tab.HOME -> renderHome()
                Tab.FAVORITES -> renderSongListPage(ListKind.FAVORITES)
                Tab.RECENT -> renderSongListPage(ListKind.RECENT)
                Tab.PLAYLISTS -> renderPlaylistListPage()
                Tab.FOLDERS -> renderFolders(null)
                Tab.ALBUMS -> renderAlbumListPage()
                Tab.ARTISTS -> renderArtistListPage()
                Tab.GENRES -> renderGenres()
                Tab.LIBRARY -> renderSongListPage(ListKind.SONGS)
            }
            Destination.Settings -> renderSettings()
            Destination.LibraryPage -> renderLibraryRoot()
            is Destination.ListPage -> when (current.kind) {
                ListKind.SONGS, ListKind.FAVORITES, ListKind.RECENT, ListKind.ADDED -> renderSongListPage(current.kind)
                ListKind.PLAYLIST -> renderPlaylistListPage()
                ListKind.ALBUMS -> renderAlbumListPage()
                ListKind.ARTISTS -> renderArtistListPage()
            }
            is Destination.AlbumPage -> renderAlbumPage(current.id)
            is Destination.ArtistPage -> renderArtistPage(current.id)
            is Destination.PlaylistPage -> renderSongListPage(ListKind.PLAYLIST, current.id)
            is Destination.SettingsDetail -> renderSettingsDetail(current.section)
            Destination.NowPlaying -> renderNowPlaying()
            Destination.Search -> renderSearch()
            is Destination.FolderPage -> renderFolders(current)
        }
        syncSearchToolbar()
        applySystemBars()
        updateChrome()
        if (theme.advancedAnimations && ValueAnimator.areAnimatorsEnabled() &&
            destination !is Destination.Search && destination !is Destination.NowPlaying
        ) {
            contentHost.alpha = 0.65f
            contentHost.translationY = dpf(4f).toFloat()
            contentHost.animate().alpha(1f).translationY(0f).setDuration(180L).start()
        }
    }

    private fun rememberPlayerOptions() {
        nowPlaying?.let { view ->
            vinylSelected = view.artwork.isVinyl
            if (!view.split) portraitLyrics = view.lyrics.visibility == View.VISIBLE
        }
    }

    private fun updateChrome() {
        if (playerOverlay) return
        val fullScreen = destination is Destination.NowPlaying
        val editingConnection = imeVisible &&
            (destination as? Destination.SettingsDetail)?.section == SettingsSection.CONNECTION &&
            !searchToolbar.hasFocus()
        val hideControls = fullScreen || editingConnection
        navRail?.visibility = if (fullScreen) View.GONE else View.VISIBLE
        bottomNav?.visibility = if (hideControls) View.GONE else View.VISIBLE
        val inSettings = destination is Destination.Settings || destination is Destination.SettingsDetail
        searchToolbar.visibility = if (hideControls || car && inSettings) View.GONE else View.VISIBLE
        miniPlayerHost.visibility = if (hideControls || car && imeVisible) View.GONE else View.VISIBLE
        val currentTab = if (inSettings) null
            else (destination as? Destination.Root)?.tab ?: activeTab
        navItems.forEach { item ->
            val selected = item.tab == currentTab
            if (selected && !item.container.isActivated) item.container.post {
                item.container.requestRectangleOnScreen(android.graphics.Rect(0, 0, item.container.width, item.container.height), true)
            }
            item.container.isActivated = selected
            item.icon.imageTintList = ColorStateList.valueOf(
                if (selected) colors.onSecondaryContainer else colors.onSurfaceVariant,
            )
            item.label.setTextColor(if (selected) colors.onSecondaryContainer else colors.onSurfaceVariant)
            item.container.contentDescription = "${item.label.text}${if (selected) "，当前页面" else ""}"
        }
    }

    private fun onPlaybackStarted() {
        val origin = destination
        scope.launch {
            // Session results can arrive just before the controller's timeline update.
            for (attempt in 0..20) {
                if (destroying || isFinishing || destination != origin) return@launch
                if (controller?.currentMediaItem != null && hasWindowFocus()) {
                    openNowPlaying()
                    return@launch
                }
                delay(50)
            }
        }
    }

    private fun openNowPlaying() {
        if (destination == Destination.NowPlaying) return
        if (controller?.currentMediaItem == null) {
            toast("当前没有播放中的歌曲")
            return
        }
        if (history.lastOrNull() == Destination.NowPlaying) {
            navigateBack()
            return
        }
        hideSearchKeyboard()
        history.addLast(destination)
        destination = Destination.NowPlaying
        // Keep the loaded list and scroll position underneath the full-screen player.
        playerOverlay = true
        homeTiles.forEach { it.paused = true }
        root.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        renderNowPlaying()
        applySystemBars()
    }

    private fun togglePlayback() {
        val player = controller ?: run {
            toast("播放服务尚未连接")
            return
        }
        if (player.currentMediaItem == null) {
            toast("请先选择歌曲")
            return
        }
        if (player.isPlaying) {
            player.pause()
        } else {
            player.prepare()
            player.play()
        }
    }

    private fun currentSong(): Song? = controller?.currentMediaItem?.let(Song::fromMediaItem)

    private fun currentDuration(): Long {
        val player = controller ?: return currentSong()?.durationMs ?: 0L
        val duration = player.duration
        return if (duration != C.TIME_UNSET && duration > 0) duration else currentSong()?.durationMs ?: 0L
    }

    private fun refreshPlayerUi() {
        if (!::contentHost.isInitialized) return
        val player = controller
        val song = currentSong()
        updateChrome()
        val starred = song?.let(app.library::favorite)
        miniPlayer.showSong(song, coverLoader, starred)
        miniPlayer.setPlayback(player?.isPlaying == true, player?.repeatMode ?: Player.REPEAT_MODE_OFF,
            player?.sessionExtras?.getBoolean("queue_shuffle") == true)
        queueDrawer?.refreshPlayback()
        refreshProgressUi()
        // The controller may connect after a configuration change has restored the page.
        if (destination is Destination.NowPlaying && app.session != null && player != null &&
            (nowPlaying == null) != (song == null)
        ) {
            renderCurrentDestination()
            return
        }
        val view = nowPlaying
        if (view != null && player != null && song != null) {
            view.showSong(song, audioFormat(player), coverLoader)
            view.showPlayback(
                player.isPlaying, player.repeatMode, player.sessionExtras.getBoolean("queue_shuffle"),
                player.sessionExtras.getString(PLAYBACK_ERROR).orEmpty(),
            )
            if (lyricsSongKey != "${app.vault.generation}:${song.id}") loadLyrics(song)
            refreshProgressUi()
        } else {
            refreshSongRows()
        }
    }

    private fun audioFormat(player: Player): String {
        val group = player.currentTracks.groups.firstOrNull { it.type == C.TRACK_TYPE_AUDIO && it.isSelected }
            ?: return "原始音质"
        val selected = (0 until group.length).firstOrNull { group.isTrackSelected(it) } ?: return "原始音质"
        return when (val mime = group.getTrackFormat(selected).sampleMimeType) {
            "audio/mpeg" -> "MP3"
            "audio/mp4a-latm" -> "AAC"
            "audio/flac" -> "FLAC"
            "audio/opus" -> "OPUS"
            "audio/vorbis" -> "VORBIS"
            "audio/raw" -> "PCM"
            "audio/alac" -> "ALAC"
            else -> mime?.substringAfter("audio/", "")?.takeIf { it.length in 2..8 }?.uppercase() ?: "原始音质"
        }
    }

    private fun refreshProgressUi() {
        val player = controller ?: return
        val duration = currentDuration()
        val position = pendingSeek?.second ?: player.currentPosition
        miniPlayer.showProgress(position, duration, player.bufferedPosition)
        nowPlaying?.showProgress(position, duration, player.bufferedPosition)
    }

    private fun refreshSongRows() {
        if (!::contentHost.isInitialized) return
        val currentId = controller?.currentMediaItem?.mediaId
        val playing = controller?.isPlaying == true
        fun apply(view: View) {
            val id = view.getTag(R.id.row_song_id) as? String
            if (id != null) {
                val liveFavorite = app.library.song(id)?.starred
                if (liveFavorite != null && view is ViewGroup) {
                    for (index in 0 until view.childCount) {
                        val child = view.getChildAt(index)
                        if (child is ImageView && child.contentDescription in listOf("收藏", "取消收藏")) {
                            child.setImageResource(if (liveFavorite) R.drawable.ic_nav_favorites else R.drawable.ic_favorite_border)
                            child.contentDescription = if (liveFavorite) "取消收藏" else "收藏"
                            child.imageTintList = ColorStateList.valueOf(if (liveFavorite) colors.primary else colors.onSurfaceVariant)
                        }
                    }
                }
                updateSongRowPlayback(view, id == currentId, playing)
            }
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) apply(view.getChildAt(index))
            }
        }
        apply(contentHost)
    }

    private fun updateSongRowPlayback(view: View, active: Boolean, playing: Boolean) {
        view.isActivated = active
        val bars = view.getTag(R.id.row_indicator) as? PlayingBars
        bars?.visibility = if (active) View.VISIBLE else View.GONE
        bars?.setState(playing, active)
        val duration = view.getTag(R.id.row_duration) as? TextView
        duration?.visibility = if (active) View.GONE else View.VISIBLE
        val title = view.getTag(R.id.row_title) as? TextView
        title?.setTextColor(if (active) colors.primary else colors.onSurface)
    }

    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

    private fun row() = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    private fun dp(value: Int) = UiKit.dp(this, value)

    private fun dpf(value: Float) = UiKit.dp(this, value)

    private fun rounded(color: Int, radius: Float, strokeColor: Int = 0, strokeDp: Float = 0f) =
        UiKit.rounded(this, color, radius, strokeColor, strokeDp)

    private fun clickableBackground(
        context: Context,
        color: Int,
        radius: Float,
        ripple: Int = UiKit.rippleColor(colors),
        strokeColor: Int = 0,
        strokeDp: Float = 0f,
    ) = UiKit.clickableBackground(context, color, radius, ripple, strokeColor, strokeDp)

    private fun selectableBackground(
        context: Context,
        normalColor: Int,
        selectedColor: Int,
        radius: Float,
        ripple: Int,
        strokeColor: Int = 0,
        strokeDp: Float = 0f,
    ) = UiKit.selectableBackground(context, normalColor, selectedColor, radius, ripple, strokeColor, strokeDp)

    private fun label(
        value: String,
        size: Float,
        color: Int = colors.onSurface,
        weight: Int = 400,
        maxLines: Int = Int.MAX_VALUE,
        ellipsize: TextUtils.TruncateAt? = null,
    ): TextView = UiKit.text(this, value, size, color, weight, maxLines, ellipsize)

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun brandMark() = ImageView(this).apply {
        setImageResource(R.mipmap.ic_launcher)
        scaleType = ImageView.ScaleType.FIT_CENTER
        UiKit.roundClip(this, 12f)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private fun listTitle(title: String) =
        label(title, if (car) 24f else 30f, colors.onSurface, 700, 1, TextUtils.TruncateAt.END)

    private fun topBar(
        title: String,
        subtitle: String? = null,
        onBack: () -> Unit = ::navigateBack,
        actions: List<View> = emptyList(),
    ): View {
        val bar = row().apply {
            val vertical = dp(if (car) 2 else 6)
            setPadding(dp(8), vertical, dp(8), vertical)
            minimumHeight = dp(if (car) 52 else 56)
        }
        val tab = (destination as? Destination.Root)?.tab
        val listRoot = tab != null
        val folderPage = destination is Destination.FolderPage
        if (tab == null && !folderPage) bar.addView(backButton(onBack))
        val texts = column().apply { setPadding(dp(if (listRoot || folderPage) 8 else 4), 0, dp(8), 0) }
        texts.addView(if (listRoot) listTitle(title) else label(title, 20f, colors.onSurface, 700, 1, TextUtils.TruncateAt.END))
        if (!subtitle.isNullOrBlank()) {
            texts.addView(label(subtitle, 12f, colors.onSurfaceVariant, 400, 1, TextUtils.TruncateAt.END))
        }
        bar.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        actions.forEach { bar.addView(it) }
        return bar
    }

    private fun backButton(onBack: () -> Unit = ::navigateBack): ImageView =
        UiKit.iconButton(this, R.drawable.ic_arrow_back, "返回", colors.onSurface, 48, UiKit.rippleColor(colors), onBack)

    private fun pageWithTopBar(top: View, content: View): View = column().apply {
        addView(top, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        addView(content, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
    }

    private fun scrollBody(): ScrollView = ScrollView(this).apply {
        isFillViewport = true
        overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
        addView(column().apply { setPadding(dp(16), dp(4), dp(16), dp(24)) })
    }

    private fun scrollContent(scroll: ScrollView): LinearLayout = scroll.getChildAt(0) as LinearLayout

    private fun loadingBox(message: String): View = FrameLayout(this).apply {
        addView(
            column().apply {
                gravity = Gravity.CENTER_HORIZONTAL
                addView(UiKit.progressBar(this@MainActivity, colors.primary), LinearLayout.LayoutParams(dp(32), dp(32)))
                addView(
                    label(message, 14f, colors.onSurfaceVariant).apply {
                        gravity = Gravity.CENTER
                        setPadding(0, dp(12), 0, 0)
                    },
                )
            },
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER),
        )
    }

    private fun emptyBox(
        iconRes: Int,
        title: String,
        subtitle: String,
        actionLabel: String? = null,
        onAction: (() -> Unit)? = null,
    ): View = column().apply {
        gravity = if (car) Gravity.CENTER else Gravity.CENTER_HORIZONTAL
        val vertical = dp(if (car) 4 else 40)
        setPadding(dp(24), vertical, dp(24), vertical)
        if (!car) addView(
            iconBadge(iconRes, colors.surfaceContainerHigh, colors.onSurfaceVariant, 64),
            LinearLayout.LayoutParams(dp(64), dp(64)),
        )
        addView(
            label(title, 18f, colors.onSurface, 600).apply {
                gravity = Gravity.CENTER
                if (!car) setPadding(0, dp(16), 0, 0)
            },
        )
        addView(
            label(subtitle, 14f, colors.onSurfaceVariant).apply {
                gravity = Gravity.CENTER
                setPadding(0, dp(6), 0, 0)
            },
        )
        if (actionLabel != null && onAction != null) {
            addView(
                UiKit.button(this@MainActivity, colors, actionLabel, UiButtonStyle.TONAL) { onAction() },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(18)
                },
            )
        }
    }

    private fun errorBox(message: String, retry: () -> Unit): View = column().apply {
        val vertical = dp(if (car) 4 else 24)
        setPadding(dp(20), vertical, dp(20), vertical)
        gravity = Gravity.CENTER_HORIZONTAL
        if (!car) addView(
            iconBadge(R.drawable.ic_info, colors.errorContainer, colors.onErrorContainer, 56),
            LinearLayout.LayoutParams(dp(56), dp(56)),
        )
        addView(
            label(message, 14f, colors.onSurface, 400, 4, TextUtils.TruncateAt.END).apply {
                gravity = Gravity.CENTER
                setPadding(0, dp(12), 0, 0)
            },
        )
        addView(
            UiKit.button(this@MainActivity, colors, "重试", UiButtonStyle.OUTLINED, R.drawable.ic_refresh) { retry() },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(14)
            },
        )
    }

    private fun emptySmall(message: String): TextView = label(message, 13f, colors.onSurfaceVariant).apply {
        setPadding(dp(4), dp(12), dp(4), dp(12))
    }

    private fun retrySmall(message: String, retry: () -> Unit): TextView = label(message, 13f, colors.primary, 600).apply {
        setPadding(dp(4), dp(12), dp(4), dp(12))
        background = clickableBackground(this@MainActivity, Color.TRANSPARENT, 12f, UiKit.rippleColor(colors))
        isClickable = true
        setOnClickListener { retry() }
    }

    private fun card(color: Int = colors.surfaceContainerLow, radius: Float = 20f): LinearLayout = column().apply {
        setPadding(dp(16), dp(16), dp(16), dp(16))
        background = rounded(color, radius)
    }

    private fun iconBadge(iconRes: Int, bg: Int, tint: Int, sizeDp: Int = 40): FrameLayout = FrameLayout(this).apply {
        background = rounded(bg, (sizeDp * 0.34f).coerceAtLeast(10f))
        val icon = ImageView(this@MainActivity).apply {
            setImageResource(iconRes)
            imageTintList = ColorStateList.valueOf(tint)
            scaleType = ImageView.ScaleType.FIT_CENTER
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        addView(
            icon,
            FrameLayout.LayoutParams(dp((sizeDp * 0.5f).toInt()), dp((sizeDp * 0.5f).toInt()), Gravity.CENTER),
        )
    }

    private fun filledIconButton(
        iconRes: Int,
        description: String,
        sizeDp: Int,
        background: Int,
        tint: Int,
        onClick: () -> Unit,
    ): ImageView {
        val size = dp(sizeDp)
        val icon = dp((sizeDp * 0.52f).toInt())
        val inset = ((size - icon) / 2f).toInt()
        return ImageView(this).apply {
            setImageResource(iconRes)
            imageTintList = ColorStateList.valueOf(tint)
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(inset, inset, inset, inset)
            this.background = clickableBackground(this@MainActivity, background, 999f, UiKit.rippleColor(colors))
            contentDescription = description
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
    }

    private fun settingRow(
        iconRes: Int,
        title: String,
        subtitle: String? = null,
        trailing: View? = null,
        onClick: (() -> Unit)? = null,
    ): View {
        val row = row().apply {
            minimumHeight = dp(if (car) 52 else 60)
            val vertical = dp(if (car) 2 else 8)
            setPadding(dp(4), vertical, dp(4), vertical)
            if (onClick != null) {
                background = clickableBackground(this@MainActivity, Color.TRANSPARENT, 16f, UiKit.rippleColor(colors))
                isClickable = true
                isFocusable = true
                setOnClickListener { onClick() }
            }
        }
        row.addView(
            iconBadge(iconRes, colors.surfaceContainerLow, colors.onSurface, 40),
            LinearLayout.LayoutParams(dp(40), dp(40)).apply { rightMargin = dp(12) },
        )
        val texts = column()
        texts.addView(label(title, 15f, colors.onSurface, 600))
        if (!subtitle.isNullOrBlank()) {
            texts.addView(label(subtitle, 12f, colors.onSurfaceVariant, 400, 2, TextUtils.TruncateAt.END))
        }
        row.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (trailing != null) {
            row.addView(trailing, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                leftMargin = dp(8)
            })
        }
        return row
    }

    private fun themedSwitch(checked: Boolean, onChanged: (Boolean) -> Unit): android.widget.Switch =
        android.widget.Switch(this).apply {
            showText = false
            if (car) {
                minHeight = dp(48)
                switchMinWidth = dp(56)
                splitTrack = false
                thumbDrawable = rounded(Color.WHITE, 999f).apply { setSize(dp(26), dp(26)) }
                trackDrawable = rounded(Color.WHITE, 999f).apply { setSize(dp(56), dp(28)) }
            }
            isChecked = checked
            val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
            thumbTintList = ColorStateList(states, intArrayOf(colors.onPrimary, colors.outline))
            trackTintList = ColorStateList(states, intArrayOf(colors.primary, colors.surfaceContainerHighest))
            setOnCheckedChangeListener { _, value -> onChanged(value) }
        }

    private fun infoLine(title: String, value: String): View = row().apply {
        setPadding(0, dp(4), 0, dp(4))
        addView(label(title, 12f, colors.onSurfaceVariant), LinearLayout.LayoutParams(dp(72), ViewGroup.LayoutParams.WRAP_CONTENT))
        addView(
            label(value, 13f, colors.onSurface, 400, 4, TextUtils.TruncateAt.END),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
    }

    private fun statusPill(text: String, background: Int, foreground: Int): TextView =
        label(text, 11f, foreground, 600).apply {
            setPadding(dp(10), dp(5), dp(10), dp(5))
            this.background = rounded(background, 999f)
        }

    private fun mixCard(
        title: String,
        subtitle: String,
        iconRes: Int,
        background: Int,
        foreground: Int,
        onClick: () -> Unit,
    ): View = column().apply {
        gravity = Gravity.CENTER_HORIZONTAL
        setPadding(dp(10), dp(12), dp(10), dp(12))
        this.background = clickableBackground(this@MainActivity, background, 20f, UiKit.rippleColor(colors))
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
        val icon = ImageView(this@MainActivity).apply {
            setImageResource(iconRes)
            imageTintList = ColorStateList.valueOf(foreground)
            scaleType = ImageView.ScaleType.FIT_CENTER
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        addView(icon, LinearLayout.LayoutParams(dp(26), dp(26)))
        addView(
            label(title, 14f, foreground, 700, 1, TextUtils.TruncateAt.END).apply {
                gravity = Gravity.CENTER
                setPadding(0, dp(8), 0, 0)
            },
        )
        addView(
            label(subtitle, 11f, UiKit.withAlpha(foreground, 0.78f), 400, 1, TextUtils.TruncateAt.END).apply {
                gravity = Gravity.CENTER
            },
        )
    }

    private fun albumCard(album: Album, coverHeightDp: Int, quickPlay: Boolean = false): View = column().apply {
        if (car) gravity = Gravity.CENTER_HORIZONTAL
        background = clickableBackground(this@MainActivity, Color.TRANSPARENT, 18f, UiKit.rippleColor(colors))
        isClickable = true
        isFocusable = true
        setOnClickListener { navigate(Destination.AlbumPage(album.id)) }
        val coverFrame = FrameLayout(this@MainActivity).apply {
            background = rounded(colors.surfaceContainerLow, 18f)
            UiKit.roundClip(this, 18f)
        }
        val cover = ListCoverView(this@MainActivity).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            UiKit.roundClip(this, 18f)
        }
        coverFrame.addView(cover, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        coverLoader.load(cover, album.cover, colors.onSurfaceVariant)
        if (quickPlay) {
            val play = UiKit.iconButton(this@MainActivity, R.drawable.ic_play_arrow, "播放专辑 " + album.name, Color.WHITE, 40) {
                val token = pageToken
                mixJob?.cancel()
                mixJob = scope.launch {
                    try {
                        val songs = app.api.album(album.id)
                        if (token == pageToken) playAllSongs(songs, false, "专辑 · ${album.name}")
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        if (token == pageToken) toast(error.message ?: "读取专辑失败")
                    }
                }
            }
            play.background = clickableBackground(this@MainActivity, 0x88000000.toInt(), 24f)
            val playSize = dp(if (car) 48 else 40)
            coverFrame.addView(play, FrameLayout.LayoutParams(playSize, playSize, Gravity.BOTTOM or Gravity.END).apply {
                setMargins(0, 0, dp(8), dp(8))
            })
            if (album.count > 0) coverFrame.addView(label("${album.count} 首", 11f, Color.WHITE, 600).apply {
                background = rounded(0x88000000.toInt(), 10f)
                setPadding(dp(8), dp(3), dp(8), dp(3))
            }, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply { setMargins(0, dp(8), dp(8), 0) })
        }
        // Leave the album and artist visible under a square cover on short head units.
        val side = dp(if (car) 94 else coverHeightDp)
        addView(coverFrame, LinearLayout.LayoutParams(if (car) side else ViewGroup.LayoutParams.MATCH_PARENT, side))
        addView(
            label(album.name, 14f, colors.onSurface, 600, 1, TextUtils.TruncateAt.END).apply {
                if (car) gravity = Gravity.CENTER
                setPadding(dp(2), dp(if (car) 4 else 8), dp(2), 0)
            },
        )
        addView(
            label(album.artist, 12f, colors.onSurfaceVariant, 400, 1, TextUtils.TruncateAt.END).apply {
                if (car) gravity = Gravity.CENTER
                setPadding(dp(2), dp(2), dp(2), 0)
            },
        )
    }

    private fun bindPlaylistCover(cover: ImageView, playlist: ServerPlaylist, coverScope: CoroutineScope?) {
        fun show(id: String) = coverLoader.load(cover, id, colors.onSurfaceVariant, R.drawable.ic_nav_playlists)
        if (coverScope == null || playlist.count <= 0) {
            show(playlist.cover)
            return
        }
        show("")
        coverScope.launch {
            val id = try {
                playlistCoverLimit.withPermit { app.api.playlistTrackCover(playlist) }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                playlist.cover
            }
            show(id)
        }
    }

    private fun loadHomePlaylists(section: LinearLayout, page: CoroutineScope) {
        page.launch {
            val playlists = try {
                app.api.playlists(limit = 10)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                return@launch
            }
            if (!isActive || destroying) return@launch
            section.addView(UiKit.sectionHeader(this@MainActivity, colors, "收藏歌单", "查看全部") {
                navigateRoot(Tab.PLAYLISTS)
            })
            val cards = if (playlists.isEmpty()) {
                UiKit.button(this@MainActivity, colors, "新建第一个歌单", UiButtonStyle.TONAL, R.drawable.ic_add) {
                    integration.newPlaylist { renderCurrentDestination() }
                }.apply { setPadding(dp(18), dp(10), dp(18), dp(10)) }
            } else horizontalCards(playlists.map { playlistCard(it, this) }, 172)
            section.addView(cards, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        }
    }

    private fun playlistCard(playlist: ServerPlaylist, coverScope: CoroutineScope): View = column().apply {
        background = clickableBackground(this@MainActivity, Color.TRANSPARENT, 18f, UiKit.rippleColor(colors))
        isClickable = true
        isFocusable = true
        setOnClickListener { navigate(Destination.PlaylistPage(playlist.id)) }
        val coverFrame = FrameLayout(this@MainActivity).apply {
            background = rounded(colors.surfaceContainerLow, 18f)
            UiKit.roundClip(this, 18f)
        }
        val cover = ImageView(this@MainActivity).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            UiKit.roundClip(this, 18f)
        }
        coverFrame.addView(cover, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        bindPlaylistCover(cover, playlist, coverScope)
        val count = label("${playlist.count} 首", 11f, colors.onPrimary, 600).apply {
            setPadding(dp(8), dp(4), dp(8), dp(4))
            background = rounded(UiKit.withAlpha(colors.primary, 0.9f), 999f)
        }
        coverFrame.addView(count, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.END).apply {
            setMargins(0, 0, dp(8), dp(8))
        })
        addView(coverFrame, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(112)))
        addView(
            label(playlist.name, 14f, colors.onSurface, 600, 1, TextUtils.TruncateAt.END).apply {
                setPadding(dp(2), dp(8), dp(2), 0)
            },
        )
        addView(
            label("飞牛音乐歌单", 12f, colors.onSurfaceVariant, 400, 1, TextUtils.TruncateAt.END).apply {
                setPadding(dp(2), dp(2), dp(2), 0)
            },
        )
    }

    private fun horizontalCards(cards: List<View>, cardWidthDp: Int): View {
        val scroll = UiKit.horizontalScroll(this)
        val strip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, dp(4), 0)
        }
        cards.forEach { card ->
            strip.addView(
                card,
                LinearLayout.LayoutParams(dp(cardWidthDp), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    rightMargin = dp(12)
                },
            )
        }
        scroll.addView(strip)
        return scroll
    }

    private fun historyCards(songs: List<Song>): View {
        val cards = songs.mapIndexed { index, song ->
            FrameLayout(this).apply {
                background = rounded(colors.surfaceContainerLow, 20f)
                UiKit.roundClip(this, 20f)
                val cover = ImageView(this@MainActivity).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    UiKit.roundClip(this, 20f)
                }
                addView(cover, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                coverLoader.load(cover, song.cover, colors.onSurfaceVariant)
                val overlay = View(this@MainActivity).apply {
                    background = GradientDrawable(
                        GradientDrawable.Orientation.BOTTOM_TOP,
                        intArrayOf(0xE6000000.toInt(), 0x22000000),
                    )
                }
                addView(overlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                val play = filledIconButton(R.drawable.ic_play_arrow, "播放 ${song.title}", 34, colors.primary, colors.onPrimary) {
                    playSongAt(songs, index, null, "最近播放")
                }
                addView(
                    play,
                    FrameLayout.LayoutParams(dp(34), dp(34), Gravity.BOTTOM or Gravity.START).apply {
                        setMargins(dp(10), 0, 0, dp(10))
                    },
                )
                val texts = column().apply {
                    setPadding(dp(54), 0, dp(10), dp(9))
                    gravity = Gravity.BOTTOM
                }
                texts.addView(label(song.title, 14f, Color.WHITE, 600, 1, TextUtils.TruncateAt.END))
                texts.addView(label(song.artist, 12f, 0xDDFFFFFF.toInt(), 400, 1, TextUtils.TruncateAt.END))
                addView(texts, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
                setOnClickListener { playSongAt(songs, index, null, "最近播放") }
            }
        }
        val scroll = UiKit.horizontalScroll(this)
        val strip = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        cards.forEach { card ->
            strip.addView(
                card,
                LinearLayout.LayoutParams(dp(224), dp(132)).apply { rightMargin = dp(12) },
            )
        }
        scroll.addView(strip)
        return scroll
    }

    private fun renderHome() {
        if (wide) {
            renderWideHome()
            return
        }
        val homeTop = topBar("首页")
        val scroll = scrollBody()
        val body = scrollContent(scroll)
        val mosaic = homeShortcuts(body)
        body.addView(label("立即播放", 14f, colors.onSurfaceVariant, 600).apply { setPadding(dp(4), dp(4), 0, dp(8)) })
        val quick = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            weightSum = 3f
        }
        quick.addView(
            mixCard("歌曲混合", "全库随机", R.drawable.ic_shuffle, colors.primaryContainer, colors.onPrimaryContainer) {
                playLibraryMix()
            },
            LinearLayout.LayoutParams(0, dp(108), 1f).apply { rightMargin = dp(8) },
        )
        quick.addView(
            mixCard("专辑混合", "随机挑一张", R.drawable.ic_album, colors.secondaryContainer, colors.onSecondaryContainer) {
                playAlbumMix()
            },
            LinearLayout.LayoutParams(0, dp(108), 1f).apply {
                leftMargin = dp(4)
                rightMargin = dp(4)
            },
        )
        quick.addView(
            mixCard("收藏混合", "收藏里随机", R.drawable.ic_nav_favorites, colors.tertiaryContainer, colors.onTertiaryContainer) {
                playFavoritesMix()
            },
            LinearLayout.LayoutParams(0, dp(108), 1f).apply { leftMargin = dp(8) },
        )
        body.addView(quick)
        body.addView(UiKit.spacer(this, 18))
        val continueSection = column()
        val playlistSection = column()
        val albumSection = column()
        body.addView(continueSection)
        body.addView(UiKit.spacer(this, 14))
        body.addView(playlistSection)
        body.addView(UiKit.spacer(this, 14))
        body.addView(albumSection)
        contentHost.addView(pageWithTopBar(homeTop, scroll))

        pageJob = scope.launch {
            val token = pageToken
            val readVersion = app.library.version
            val historyResult = async { runCatching { app.api.history(1, 12) } }
            loadHomePlaylists(playlistSection, this)
            val albumsResult = async { runCatching { app.api.albums(1, 12, "newTrackAddedAt,desc") } }
            val historyPage = historyResult.await()
            val albumsPage = albumsResult.await()
            if (token != pageToken || destroying) return@launch
            mosaic.bind(albumsPage.getOrNull()?.items.orEmpty().map { it.cover } +
                historyPage.getOrNull()?.items.orEmpty().map { it.cover }, app.covers, scope)
            if (historyPage.isFailure && albumsPage.isFailure) {
                continueSection.addView(
                    errorBox(historyPage.exceptionOrNull()?.message ?: "首页加载失败") { renderCurrentDestination() },
                )
                return@launch
            }
            historyPage.getOrNull()?.let { page ->
                app.library.seed(page.items, readVersion)
                continueSection.addView(
                    UiKit.sectionHeader(this@MainActivity, colors, "继续收听", "查看全部") {
                        navigateRoot(Tab.RECENT)
                    },
                )
                continueSection.addView(
                    if (page.items.isEmpty()) emptySmall("还没有播放记录")
                    else historyCards(page.items),
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = dp(8)
                    },
                )
            }
            albumsPage.getOrNull()?.let { page ->
                albumSection.addView(
                    UiKit.sectionHeader(this@MainActivity, colors, "最近添加的专辑", "查看全部") {
                        navigate(Destination.ListPage(ListKind.ALBUMS))
                    },
                )
                albumSection.addView(
                    if (page.items.isEmpty()) emptySmall("还没有专辑")
                    else horizontalCards(page.items.map { albumCard(it, 140) }, 148),
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = dp(8)
                    },
                )
            }
        }
    }

    private fun homeShortcuts(body: LinearLayout): HomeTileBackdrop {
        val cards = column()
        val availableWidth = screenWidthDp - (if (wide) railWidth + 8 + 48 else 32)
        val tilesPerRow = if (availableWidth >= 4 * 132 + 3 * 16) 4 else 2
        var tileIndex = 0
        lateinit var mosaic: HomeTileBackdrop
        val tileHeight = when {
            car -> 52
            tilesPerRow == 4 -> (resources.configuration.screenHeightDp / 4).coerceIn(104, 148)
            else -> 108
        }
        val iconSize = if (tileHeight >= 120) 56 else 44

        fun addTile(title: String, icon: Int, gradient: IntArray, showCover: Boolean, action: () -> Unit) {
            val radius = 14f
            val card = FrameLayout(this).apply {
                background = GradientDrawable(GradientDrawable.Orientation.TL_BR, gradient).apply { cornerRadius = dpf(radius).toFloat() }
            }
            val layer = HomeTileBackdrop(this, tileIndex, theme.advancedAnimations)
            homeTiles.add(layer)
            card.addView(layer, FrameLayout.LayoutParams(-1, -1))
            if (showCover) mosaic = layer
            if (car) {
                // Keep the whole shortcut tappable without pushing the first songs below the fold.
                card.addView(row().apply {
                    gravity = Gravity.CENTER
                    setBackgroundColor(if (showCover) 0x90000000.toInt() else 0x52000000)
                    addView(ImageView(this@MainActivity).apply {
                        setImageResource(icon)
                        imageTintList = ColorStateList.valueOf(Color.WHITE)
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    }, LinearLayout.LayoutParams(dp(26), dp(26)).apply { rightMargin = dp(8) })
                    addView(label(title, 18f, Color.WHITE, 600, 1, TextUtils.TruncateAt.END))
                }, FrameLayout.LayoutParams(-1, -1))
            } else {
                if (showCover) {
                    card.addView(View(this).apply {
                        background = GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP, intArrayOf(0xC9000000.toInt(), 0x15000000))
                    }, FrameLayout.LayoutParams(-1, -1))
                }
                card.addView(ImageView(this).apply {
                    setImageResource(icon)
                    imageTintList = ColorStateList.valueOf(0xEEFFFFFF.toInt())
                    setPadding(dp(12), dp(12), dp(12), dp(12))
                    background = rounded(0x23FFFFFF, 999f)
                    contentDescription = title
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }, FrameLayout.LayoutParams(dp(iconSize), dp(iconSize), Gravity.CENTER).apply {
                    bottomMargin = dp(10)
                })
                card.addView(label(title, 14f, Color.WHITE, 600, 1, TextUtils.TruncateAt.END).apply {
                    setShadowLayer(dpf(3f).toFloat(), 0f, dpf(1f).toFloat(), 0x8A000000.toInt())
                }, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply {
                    setMargins(dp(12), 0, dp(10), dp(10))
                })
            }
            card.background = android.graphics.drawable.RippleDrawable(
                ColorStateList.valueOf(UiKit.rippleColor(colors)),
                card.background,
                rounded(Color.WHITE, radius),
            )
            UiKit.roundClip(card, radius)
            card.isClickable = true
            card.isFocusable = true
            card.setOnClickListener { action() }
            val rowIndex = tileIndex / tilesPerRow
            if (cards.childCount <= rowIndex) {
                cards.addView(LinearLayout(this@MainActivity).apply { orientation = LinearLayout.HORIZONTAL },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(tileHeight)).apply {
                        bottomMargin = if (rowIndex == 0 && tilesPerRow == 2) dp(12) else 0
                    })
            }
            val tileRow = cards.getChildAt(rowIndex) as LinearLayout
            val columnIndex = tileIndex % tilesPerRow
            tileRow.addView(card, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                leftMargin = if (columnIndex == 0) 0 else dp(8)
                rightMargin = if (columnIndex == tilesPerRow - 1) 0 else dp(8)
            })
            tileIndex++
        }

        addTile("漫游", R.drawable.ic_shuffle, intArrayOf(0xFF30444D.toInt(), 0xFF151A24.toInt()), true, ::playLibraryMix)
        addTile("收藏", R.drawable.ic_nav_favorites, intArrayOf(0xFFFF1555.toInt(), 0xFFFF9D27.toInt()), false) {
            navigateRoot(Tab.FAVORITES)
        }
        addTile("最近播放", R.drawable.ic_history, intArrayOf(0xFF087D56.toInt(), 0xFF29C879.toInt()), false) {
            navigateRoot(Tab.RECENT)
        }
        addTile("最近添加", R.drawable.ic_add, intArrayOf(0xFF646466.toInt(), 0xFF999896.toInt()), false) {
            navigate(Destination.ListPage(ListKind.ADDED))
        }
        body.addView(cards)
        return mosaic
    }

    private fun renderWideHome() {
        val scroll = scrollBody()
        val body = scrollContent(scroll).apply {
            val side = dp(if (car) 16 else 24)
            setPadding(side, dp(if (car) 2 else 6), side, dp(26))
        }
        val mosaic = homeShortcuts(body)
        val recent = column()
        val albums = column()
        val added = column()
        val playlistSection = column()
        body.addView(recent, LinearLayout.LayoutParams(-1, -2).apply { topMargin = if (car) 0 else dp(20) })
        body.addView(albums, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(20) })
        body.addView(added, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(20) })
        body.addView(playlistSection, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(20) })
        contentHost.addView(scroll)

        pageJob = scope.launch {
            val token = pageToken
            val readVersion = app.library.version
            loadHomePlaylists(playlistSection, this)
            val historyTask = async { runCatching { app.api.history(1, 12) } }
            val albumTask = async { runCatching { app.api.albums(1, 12, "newTrackAddedAt,desc") } }
            val songTask = async { runCatching { app.api.tracks(1, 12, "createdAt,desc") } }
            val history = historyTask.await()
            val albumPage = albumTask.await()
            val songPage = songTask.await()
            if (token != pageToken || destroying) return@launch
            if (history.isFailure && albumPage.isFailure && songPage.isFailure) {
                recent.addView(errorBox(history.exceptionOrNull()?.message ?: "首页加载失败") { renderCurrentDestination() })
                return@launch
            }
            val recentSongs = history.getOrNull()?.items.orEmpty()
            val newSongs = songPage.getOrNull()?.items.orEmpty()
            val newAlbums = albumPage.getOrNull()?.items.orEmpty()
            app.library.seed(recentSongs + newSongs, readVersion)
            mosaic.bind(newAlbums.map { it.cover } + (recentSongs + newSongs).map { it.cover }, app.covers, scope)
            history.getOrNull()?.let { page ->
                recent.addView(UiKit.sectionHeader(this@MainActivity, colors, "最近播放", "查看全部") {
                    navigateRoot(Tab.RECENT)
                })
                recent.addView(homeSongGrid(page.items, "最近播放"))
            }
            albumPage.getOrNull()?.let { page ->
                albums.addView(UiKit.sectionHeader(this@MainActivity, colors, "最近添加专辑", "查看全部") {
                    navigate(Destination.ListPage(ListKind.ALBUMS))
                })
                albums.addView(albumGrid(page.items.take(12)))
            }
            songPage.getOrNull()?.let { page ->
                added.addView(UiKit.sectionHeader(this@MainActivity, colors, "最近添加歌曲", "查看全部") {
                    navigate(Destination.ListPage(ListKind.ADDED))
                })
                added.addView(homeSongGrid(page.items, "最近添加"))
            }
        }
    }

    private fun homeSongGrid(songs: List<Song>, source: String): View {
        if (songs.isEmpty()) return emptySmall("还没有歌曲")
        val items = songs.take(12)
        return column().apply {
            items.chunked(3).forEach { group ->
                val line = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.HORIZONTAL }
                group.forEachIndexed { index, song ->
                    line.addView(homeSongItem(song, items, source), LinearLayout.LayoutParams(0, if (car) -2 else dp(58), 1f).apply {
                        leftMargin = if (index == 0) 0 else dp(8)
                        rightMargin = dp(8)
                    })
                }
                repeat(3 - group.size) { line.addView(View(this@MainActivity), LinearLayout.LayoutParams(0, 1, 1f)) }
                addView(line)
            }
        }
    }

    private fun homeSongItem(song: Song, songs: List<Song>, source: String): View = row().apply {
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(50)
        val vertical = if (car) 0 else dp(4)
        setPadding(dp(5), vertical, dp(5), vertical)
        background = clickableBackground(this@MainActivity, Color.TRANSPARENT, 10f, UiKit.rippleColor(colors))
        contentDescription = song.title + "，" + song.artist
        isClickable = true
        isFocusable = true
        setOnClickListener {
            val index = songs.indexOfFirst { it.id == song.id }
            if (index >= 0) playSongAt(songs, index, null, source)
        }
        val cover = ImageView(this@MainActivity).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = rounded(colors.surfaceContainerLow, 7f)
            UiKit.roundClip(this, 7f)
        }
        coverLoader.load(cover, song.cover, colors.onSurfaceVariant)
        val coverSide = dp(if (car) 44 else 36)
        addView(cover, LinearLayout.LayoutParams(coverSide, coverSide).apply { rightMargin = dp(9) })
        val details = column()
        details.addView(label(song.title, if (car) 18f else 12f, colors.onSurface, 500, 1, TextUtils.TruncateAt.END))
        details.addView(label(song.artist, 11f, colors.onSurfaceVariant, 400, 1, TextUtils.TruncateAt.END).apply {
            setPadding(0, dp(if (car) 1 else 3), 0, 0)
        })
        addView(details, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
    }

    private val carAlbumColumns get() = ((screenWidthDp - railWidth - 48) / 144).coerceIn(3, 8)

    private fun albumGrid(items: List<Album>): View {
        if (items.isEmpty()) return emptySmall("还没有专辑")
        val columns = if (car) carAlbumColumns else ((screenWidthDp - railWidth - 48) / 160).coerceIn(3, 8)
        return column().apply {
            items.chunked(columns).forEach { group ->
                val line = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.HORIZONTAL }
                group.forEachIndexed { index, album ->
                    line.addView(albumCard(album, 138), LinearLayout.LayoutParams(0, -2, 1f).apply {
                        leftMargin = if (index == 0) 0 else dp(6)
                        rightMargin = dp(6)
                    })
                }
                repeat(columns - group.size) { line.addView(View(this@MainActivity), LinearLayout.LayoutParams(0, 1, 1f)) }
                addView(line)
            }
        }
    }

    private fun playLibraryMix() {
        if (app.vault.load() == null) {
            toast("请先连接飞牛音乐")
            return
        }
        mixJob?.cancel()
        mixJob = null
        queueClient.send("library")
    }

    private fun playAlbumMix() {
        if (app.vault.load() == null) {
            toast("请先连接飞牛音乐")
            return
        }
        mixJob?.cancel()
        mixJob = scope.launch {
            try {
                val albums = app.api.albums(1, 50).items
                if (albums.isEmpty()) {
                    toast("飞牛音乐里还没有专辑")
                    return@launch
                }
                val picked = albums.random()
                val songs = app.api.album(picked.id)
                if (songs.isEmpty()) {
                    toast("这张专辑里没有可播放的歌曲")
                    return@launch
                }
                queueClient.replace(songs, -1, "专辑混合 · ${picked.name}", shuffle = true)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                toast(error.message ?: "专辑混合准备失败")
            }
        }
    }

    private fun playFavoritesMix() {
        if (app.vault.load() == null) {
            toast("请先连接飞牛音乐")
            return
        }
        mixJob?.cancel()
        mixJob = scope.launch {
            try {
                val songs = app.api.starred().songs
                if (songs.isEmpty()) {
                    toast("还没有收藏歌曲")
                    return@launch
                }
                queueClient.replace(songs, -1, "收藏混合", shuffle = true)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                toast(error.message ?: "收藏加载失败")
            }
        }
    }

    private fun renderLibraryRoot() {
        val top = topBar(
            "资料库",
            app.session?.serverName,
            actions = listOf(
                UiKit.iconButton(this, R.drawable.ic_nav_search, "搜索", colors.onSurfaceVariant, 48, UiKit.rippleColor(colors)) { openSearch() },
                UiKit.iconButton(this, R.drawable.ic_refresh, "刷新", colors.onSurfaceVariant, 44, UiKit.rippleColor(colors)) {
                    refreshLists()
                },
            ),
        )
        val scroll = scrollBody()
        val body = scrollContent(scroll)
        body.addView(label("浏览", 14f, colors.onSurfaceVariant, 600).apply { setPadding(dp(4), dp(4), 0, dp(8)) })
        val entries = listOf(
            Triple("全部歌曲", "按标题浏览", R.drawable.ic_nav_songs) to { navigate(Destination.ListPage(ListKind.SONGS)) },
            Triple("专辑", "封面与曲目", R.drawable.ic_album) to { navigate(Destination.ListPage(ListKind.ALBUMS)) },
            Triple("歌手", "按艺人浏览", R.drawable.ic_person) to { navigate(Destination.ListPage(ListKind.ARTISTS)) },
            Triple("收藏", "已收藏的歌曲", R.drawable.ic_nav_favorites) to { navigateRoot(Tab.FAVORITES) },
            Triple("最近播放", "播放历史", R.drawable.ic_history) to { navigateRoot(Tab.RECENT) },
            Triple("最近添加", "最近入库的歌曲", R.drawable.ic_add) to { navigate(Destination.ListPage(ListKind.ADDED)) },
        )
        val grid = column()
        entries.chunked(2).forEachIndexed { rowIndex, pair ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            pair.forEachIndexed { index, (info, action) ->
                val (title, subtitle, iconRes) = info
                val itemIndex = rowIndex * 2 + index
                val background = when (itemIndex) {
                    0, 3 -> colors.primaryContainer
                    1, 4 -> colors.secondaryContainer
                    else -> colors.tertiaryContainer
                }
                val foreground = when (itemIndex) {
                    0, 3 -> colors.onPrimaryContainer
                    1, 4 -> colors.onSecondaryContainer
                    else -> colors.onTertiaryContainer
                }
                row.addView(
                    categoryCard(title, subtitle, iconRes, background, foreground, action),
                    LinearLayout.LayoutParams(0, dp(116), 1f).apply {
                        setMargins(if (index == 0) 0 else dp(5), 0, if (index == 0) dp(5) else 0, dp(10))
                    },
                )
            }
            if (pair.size == 1) row.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
            grid.addView(row)
        }
        body.addView(grid)
        val recentSection = column()
        body.addView(UiKit.spacer(this, 6))
        body.addView(recentSection)
        contentHost.addView(pageWithTopBar(top, scroll))

        pageJob = scope.launch {
            val token = pageToken
            try {
                val page = app.api.albums(1, 10, "newTrackAddedAt,desc")
                if (token != pageToken || destroying) return@launch
                recentSection.addView(
                    UiKit.sectionHeader(this@MainActivity, colors, "最近添加的专辑", "查看全部") {
                        navigate(Destination.ListPage(ListKind.ALBUMS))
                    },
                )
                recentSection.addView(
                    if (page.items.isEmpty()) emptySmall("还没有专辑")
                    else horizontalCards(page.items.map { albumCard(it, 140) }, 148),
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = dp(8)
                    },
                )
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                if (token != pageToken || destroying) return@launch
                recentSection.addView(UiKit.sectionHeader(this@MainActivity, colors, "最近添加的专辑"))
                recentSection.addView(retrySmall("专辑加载失败，点击重试") { renderCurrentDestination() })
            }
        }
    }

    private fun categoryCard(
        title: String,
        subtitle: String,
        iconRes: Int,
        background: Int,
        foreground: Int,
        onClick: () -> Unit,
    ): View = column().apply {
        setPadding(dp(14), dp(12), dp(14), dp(12))
        this.background = clickableBackground(this@MainActivity, background, 20f, UiKit.rippleColor(colors))
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
        addView(
            iconBadge(iconRes, UiKit.withAlpha(foreground, 0.14f), foreground, 38),
            LinearLayout.LayoutParams(dp(38), dp(38)),
        )
        addView(
            label(title, 16f, foreground, 700, 1, TextUtils.TruncateAt.END).apply {
                setPadding(0, dp(8), 0, 0)
            },
        )
        addView(label(subtitle, 12f, UiKit.withAlpha(foreground, 0.76f), 400, 1, TextUtils.TruncateAt.END))
    }

    private fun pageFooter(scroll: ScrollView, next: () -> Unit): TextView {
        val token = pageToken
        val footer = label("", 13f, colors.onSurfaceVariant).apply {
            gravity = Gravity.CENTER
            visibility = View.GONE
            setOnClickListener { next() }
            isEnabled = false
        }
        fun checkDistance() {
            if (token != pageToken || !scroll.isAttachedToWindow || footer.visibility != View.VISIBLE ||
                footer.isEnabled || scroll.height <= 0 || scroll.getChildAt(0).isLayoutRequested) return
            if (scroll.getChildAt(0).height - scroll.height - scroll.scrollY <= dp(360)) next()
        }
        scroll.setOnScrollChangeListener { _, _, _, _, _ -> checkDistance() }
        scroll.getChildAt(0).addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> scroll.post { checkDistance() } }
        return footer
    }

    private fun renderSongListPage(kind: ListKind, playlistId: String? = null) {
        var title = (destination as? Destination.Root)?.tab?.label ?: kind.title
        var playlist: PlaylistDetail? = null
        val isLibrary = destination == Destination.Root(Tab.LIBRARY)
        val hasListMenu = kind == ListKind.FAVORITES || kind == ListKind.PLAYLIST
        val compact = !wide || screenWidthDp - railWidth - 48 < 640
        val showCover = kind == ListKind.FAVORITES || (kind == ListKind.SONGS && !compact)
        val compactWithCover = compact && showCover
        val outer = column()
        val items = mutableListOf<Song>()
        var total = 0
        var nextPage = 1
        var loading = false
        var selectionMode = false
        val selected = linkedSetOf<String>()
        var selectingHistory = false
        val headingCount = label("共 0 首歌曲", 13f, colors.onSurfaceVariant, 400, 1, TextUtils.TruncateAt.END)
        val heading = row().apply {
            setPadding(dp(16), dp(if (car) 1 else 4), dp(12), dp(if (car) 1 else 6))
            gravity = Gravity.CENTER_VERTICAL
        }
        if (destination !is Destination.Root) heading.addView(backButton())
        val headingTitle = if (compact) label(title, 22f, colors.onSurface, 700, 1, TextUtils.TruncateAt.END) else listTitle(title)
        val headingText = if (car) row().apply {
            addView(headingTitle, LinearLayout.LayoutParams(0, -2, 1f))
            addView(headingCount, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(16) })
        } else column().apply {
            addView(headingTitle)
            addView(headingCount, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(2) })
        }
        heading.addView(headingText, LinearLayout.LayoutParams(0, -2, 1f))
        lateinit var renderRows: () -> Unit
        lateinit var renderSelectionControls: () -> Unit
        lateinit var loadNext: () -> Unit
        lateinit var loadMore: TextView
        val actionRow = row().apply { id = R.id.song_list_actions }
        heading.addView(actionRow)
        outer.addView(heading)
        val batchRow = row().apply { id = R.id.song_list_batch_actions }
        val batchScroll = UiKit.horizontalScroll(this).apply {
            addView(batchRow)
            setPadding(dp(12), 0, dp(12), dp(6))
        }
        outer.addView(batchScroll)
        val normalActions = row()
        actionRow.addView(normalActions)
        var moreButton: View? = null
        var shuffleButton: View? = null
        if (hasListMenu) {
            shuffleButton = UiKit.iconButton(this, R.drawable.ic_shuffle, "随机播放", colors.onSurfaceVariant, 44, UiKit.rippleColor(colors)) {
                playAllSongs(items, true, "$title · 随机")
            }
            normalActions.addView(shuffleButton)
            val sortButton = UiKit.iconButton(this, R.drawable.ic_sort, "排序", colors.onSurfaceVariant, 44, UiKit.rippleColor(colors)) {
                if (playlistId == null) {
                    showListSort(favoriteSort, "按收藏日期", "favoriteAt") {
                        favoriteSort = it
                        renderCurrentDestination()
                    }
                } else {
                    val detail = playlist ?: return@iconButton
                    showListSort(playlistSort, "按歌单顺序", "position") {
                        playlistSort = it
                        items.clear()
                        items.addAll(sortedPlaylistSongs(detail.songs))
                        renderRows()
                    }
                }
            }
            normalActions.addView(sortButton)
            moreButton = UiKit.iconButton(this, R.drawable.ic_more_vert, "更多", colors.onSurfaceVariant, 44, UiKit.rippleColor(colors)) {
                val select = {
                    selectionMode = true
                    selected.clear()
                    renderSelectionControls()
                    renderRows()
                }
                if (playlistId == null) {
                    showFavoriteMore(select)
                } else {
                    val detail = playlist ?: return@iconButton
                    integration.playlistActions(
                        detail.info,
                        onRenamed = { renderCurrentDestination() },
                        onDeleted = { navigateBack() },
                        extraActions = listOf(
                            ActionItem(R.drawable.ic_playlist_add, "多选", onClick = select),
                            ActionItem(R.drawable.ic_delete, "清除失效歌曲", tint = colors.error) {
                                val invalid = detail.songs.filterNot { it.available }
                                if (invalid.isEmpty()) toast("歌单中没有失效歌曲")
                                else integration.removePlaylistEntries(detail, invalid) { renderCurrentDestination() }
                            },
                        ),
                    )
                }
            }
            normalActions.addView(moreButton)
        } else if (kind == ListKind.SONGS) {
            if (isLibrary) {
                normalActions.addView(UiKit.iconButton(this, R.drawable.ic_shuffle, "随机漫游", colors.onSurfaceVariant, 44, UiKit.rippleColor(colors)) {
                    playLibraryMix()
                })
            }
            normalActions.addView(UiKit.iconButton(this, R.drawable.ic_sort, "歌曲排序", colors.onSurfaceVariant, 44, UiKit.rippleColor(colors)) { showSongSort() })
        }
        val selectionToggle = UiKit.button(this, colors, "多选", UiButtonStyle.TONAL) {
            selectionMode = !selectionMode
            selectingHistory = false
            selected.clear()
            renderSelectionControls()
            renderRows()
        }.apply { id = R.id.song_list_selection_toggle }
        actionRow.addView(selectionToggle)
        if (kind == ListKind.RECENT || kind == ListKind.SONGS) {
            actionRow.addView(UiKit.iconButton(this, R.drawable.ic_refresh, "刷新", colors.onSurfaceVariant, 44, UiKit.rippleColor(colors)) { refreshLists() })
        }
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(column().apply { setPadding(dp(12), 0, dp(12), dp(24)) })
        }
        outer.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        contentHost.addView(outer)
        val content = scroll.getChildAt(0) as LinearLayout
        val loadingView = loadingBox("正在加载…")
        content.addView(loadingView, LinearLayout.LayoutParams(-1, dp(220)))
        // Keep the footer after the songs even when selection or sorting rebuilds the rows.
        val rowsHost = column()
        content.addView(rowsHost)

        renderSelectionControls = {
            normalActions.visibility = if (selectionMode) View.GONE else View.VISIBLE
            selectionToggle.text = if (selectionMode) "完成" else "多选"
            selectionToggle.visibility = if (selectionMode || (!hasListMenu && kind != ListKind.ADDED)) View.VISIBLE else View.GONE
            selectionToggle.isEnabled = items.isNotEmpty()
            shuffleButton?.isEnabled = items.isNotEmpty()
            moreButton?.isEnabled = playlistId == null || playlist != null
            batchScroll.visibility = if (selectionMode) View.VISIBLE else View.GONE
            batchRow.removeAllViews()
            headingCount.text = if (selectionMode) "已选 ${selected.size} / $total 首" else "共 $total 首歌曲"
            if (selectionMode) {
                val chosen = items.filter { it.id in selected }
                val all = items.isNotEmpty() && chosen.size == items.size
                fun addBatch(label: String, icon: Int, id: Int, action: () -> Unit) {
                    val style = if (icon == R.drawable.ic_delete) UiButtonStyle.DANGER else UiButtonStyle.TONAL
                    val button = UiKit.button(this, colors, label, style, icon, action)
                    button.id = id
                    button.isEnabled = chosen.isNotEmpty() && !selectingHistory
                    batchRow.addView(button, LinearLayout.LayoutParams(-2, dp(44)).apply { rightMargin = dp(6) })
                }
                batchRow.addView(UiKit.button(this, colors, if (all) "取消全选" else "全选", UiButtonStyle.TEXT) {
                    selectingHistory = false
                    if (all) selected.clear() else selected.addAll(items.map { it.id })
                    renderRows()
                    renderSelectionControls()
                })
                if (kind == ListKind.RECENT && total > items.size) {
                    batchRow.addView(UiKit.button(this, colors, if (selectingHistory) "正在加载…" else "全部 $total 首", UiButtonStyle.TEXT) {
                        selectingHistory = true
                        renderSelectionControls()
                        loadNext()
                    }.apply { isEnabled = !selectingHistory })
                }
                addBatch("播放", R.drawable.ic_play_arrow, R.id.song_list_play) {
                    playAllSongs(chosen, false, "$title · ${chosen.size} 首")
                }
                addBatch("加入队列", R.drawable.ic_queue_music, R.id.song_list_add_queue) {
                    queueClient.addSongs(chosen)
                }
                addBatch("添加到歌单", R.drawable.ic_playlist_add, R.id.song_list_add_playlist) { showBatchPlaylistPicker(chosen) }
                if (kind != ListKind.SONGS) addBatch("移除", R.drawable.ic_delete, R.id.song_list_remove) {
                    if (playlistId != null) {
                        playlist?.let { integration.removePlaylistEntries(it, chosen) { renderCurrentDestination() } }
                    } else confirmRemoveSelected(kind, chosen)
                }
            }
        }

        fun playRow(index: Int) {
            if (kind == ListKind.SONGS && items[index].available) {
                mixJob?.cancel()
                mixJob = null
                queueClient.playLibrary(items, index, songSort, total)
            } else playSongAt(items, index, null, "$title · 共 ${items.size} 首")
        }

        fun rowView(song: Song, index: Int): View {
            val checked = song.id in selected
            return row().apply {
                minimumHeight = dp(if (car) 50 else 56)
                val vertical = dp(if (car) 1 else 4)
                setPadding(dp(8), vertical, dp(6), vertical)
                isClickable = true
                isFocusable = true
                background = selectableBackground(this@MainActivity, if (checked) colors.secondaryContainer else Color.TRANSPARENT, colors.secondaryContainer, 10f, UiKit.rippleColor(colors))
                setTag(R.id.row_song_id, song.id)
                isActivated = checked
                setOnClickListener {
                    if (selectionMode) {
                        selectingHistory = false
                        if (!selected.add(song.id)) selected.remove(song.id)
                        renderRows()
                        renderSelectionControls()
                    } else playRow(index)
                }
                if (selectionMode) {
                    val mark = FrameLayout(this@MainActivity).apply {
                        background = rounded(if (checked) colors.primary else colors.surfaceContainerHigh, 18f, if (checked) 0 else colors.outlineVariant, if (checked) 0f else 1f)
                        if (checked) addView(ImageView(this@MainActivity).apply {
                            setImageResource(R.drawable.ic_check)
                            imageTintList = ColorStateList.valueOf(colors.onPrimary)
                            setPadding(dp(4), dp(4), dp(4), dp(4))
                        }, FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER))
                    }
                    addView(mark, LinearLayout.LayoutParams(dp(24), dp(24)).apply { rightMargin = dp(8) })
                } else {
                    val numberWidth = dp(if (compactWithCover) 32 else 40)
                    addView(label((index + 1).toString().padStart(2, '0'), 12f, colors.onSurfaceVariant), LinearLayout.LayoutParams(numberWidth, -2).apply { leftMargin = dp(4) })
                }
                if (showCover) {
                    val cover = ListCoverView(this@MainActivity).apply {
                        scaleType = ImageView.ScaleType.CENTER_CROP
                        UiKit.roundClip(this, 5f)
                    }
                    coverLoader.load(cover, song.cover, colors.onSurfaceVariant)
                    addView(cover, LinearLayout.LayoutParams(dp(38), dp(38)).apply { rightMargin = dp(8) })
                }
                val texts = column()
                val titleView = label(song.title, 14f, colors.onSurface, 600, 1, TextUtils.TruncateAt.END)
                texts.addView(titleView)
                texts.addView(label(song.artist, 11f, colors.onSurfaceVariant, 400, 1, TextUtils.TruncateAt.END))
                addView(texts, LinearLayout.LayoutParams(0, -2, 1.05f))
                if (!compact) {
                    val albumView = label(song.album.ifBlank { "未知专辑" }, 12f, colors.onSurfaceVariant, 400, 1, TextUtils.TruncateAt.END)
                    addView(albumView, LinearLayout.LayoutParams(0, -2, 1.05f).apply { rightMargin = dp(4) })
                }
                val favorite = UiKit.iconButton(
                    this@MainActivity, if (song.starred) R.drawable.ic_nav_favorites else R.drawable.ic_favorite_border,
                    if (song.starred) "取消收藏" else "收藏", if (song.starred) colors.primary else colors.onSurfaceVariant, 40, UiKit.rippleColor(colors),
                ) {
                    integration.toggleFavorite(song) {
                        if (kind == ListKind.FAVORITES) renderCurrentDestination() else refreshSongRows()
                    }
                }
                addView(favorite, LinearLayout.LayoutParams(dp(54), dp(if (car) 48 else 44)))
                val durationWidth = dp(if (compactWithCover) 44 else 64)
                addView(label(if (song.durationMs > 0) formatTime(song.durationMs) else "--:--", 12f, colors.onSurfaceVariant), LinearLayout.LayoutParams(durationWidth, -2))
                if (!compact) {
                    val size = if (song.sizeBytes > 0) String.format(java.util.Locale.US, "%.1f MB", song.sizeBytes / 1_000_000.0) else "—"
                    addView(label(size, 12f, colors.onSurfaceVariant, 400, 1, TextUtils.TruncateAt.END), LinearLayout.LayoutParams(dp(76), -2))
                    addView(label(song.audioFormat.uppercase().ifBlank { "—" }, 11f, colors.onSurfaceVariant, 500, 1, TextUtils.TruncateAt.END), LinearLayout.LayoutParams(dp(58), -2))
                }
                if (!selectionMode) {
                    addView(UiKit.iconButton(this@MainActivity, R.drawable.ic_more_vert, "更多操作", colors.onSurfaceVariant, 36, UiKit.rippleColor(colors)) {
                        integration.songActions(
                            song,
                            removeEntry = playlist?.let { detail ->
                                { integration.removePlaylistEntries(detail, listOf(song)) { renderCurrentDestination() } }
                            },
                            playInContext = { playRow(index) },
                        ) {
                            if (kind == ListKind.FAVORITES) renderCurrentDestination() else refreshSongRows()
                        }
                    }, LinearLayout.LayoutParams(dp(if (car) 48 else 32), dp(if (car) 48 else 40)))
                }
                setTag(R.id.row_title, titleView)
            }
        }

        fun addSongRow(index: Int) {
            val height = if (car) ViewGroup.LayoutParams.WRAP_CONTENT else dp(60)
            rowsHost.addView(rowView(items[index], index), LinearLayout.LayoutParams(-1, height))
        }

        renderRows = {
            rowsHost.removeAllViews()
            items.indices.forEach(::addSongRow)
            refreshSongRows()
        }

        loadNext = fun() {
            if (loading) return
            loading = true
            val requestedPage = nextPage
            val token = pageToken
            loadMore.isEnabled = false
            loadMore.text = "正在加载…"
            pageJob = scope.launch {
                try {
                    val readVersion = app.library.version
                    val result = when (kind) {
                        ListKind.SONGS -> app.api.tracks(requestedPage, PAGE_SIZE, songSort)
                        ListKind.ADDED -> app.api.tracks(requestedPage, PAGE_SIZE, "createdAt,desc")
                        ListKind.FAVORITES -> app.api.favorites(requestedPage, PAGE_SIZE, favoriteSort)
                        ListKind.PLAYLIST -> {
                            val detail = app.api.playlistDetails(requireNotNull(playlistId))
                            if (token != pageToken || destroying) return@launch
                            playlist = detail
                            title = detail.info.name
                            headingTitle.text = title
                            PageResult(sortedPlaylistSongs(detail.songs), detail.songs.size)
                        }
                        ListKind.RECENT -> app.api.history(requestedPage, PAGE_SIZE)
                        else -> error("不支持的歌曲列表")
                    }
                    if (token != pageToken || destroying) return@launch
                    loading = false
                    total = result.total
                    if (requestedPage == 1) {
                        content.removeView(loadingView)
                    }
                    if (requestedPage == 1 && result.items.isEmpty()) {
                        renderSelectionControls()
                        val emptySubtitle = when (kind) {
                            ListKind.PLAYLIST -> "在歌曲菜单中选择“添加到歌单”即可添加歌曲。"
                            ListKind.FAVORITES -> "收藏的歌曲会显示在这里。"
                            ListKind.RECENT -> "开始播放歌曲后，最近播放会显示在这里。"
                            else -> "在飞牛音乐中添加音乐后再回来看看。"
                        }
                        content.addView(emptyBox(
                            if (kind == ListKind.FAVORITES) R.drawable.ic_nav_favorites else R.drawable.ic_music_note,
                            when (kind) {
                                ListKind.PLAYLIST -> "歌单为空"
                                ListKind.FAVORITES -> "还没有收藏歌曲"
                                else -> "这里还没有歌曲"
                            },
                            emptySubtitle,
                        ))
                        loadMore.visibility = View.GONE
                        return@launch
                    }
                    app.library.seed(result.items, readVersion)
                    val start = items.size
                    items.addAll(result.items)
                    for (index in start until items.size) addSongRow(index)
                    nextPage = requestedPage + 1
                    val hasMore = result.items.isNotEmpty() && items.size < total
                    loadMore.visibility = if (hasMore) View.VISIBLE else View.GONE
                    loadMore.text = ""
                    if (selectingHistory) {
                        if (hasMore) {
                            scroll.post { if (selectingHistory && token == pageToken && !loading && !destroying) loadNext() }
                        } else {
                            selectingHistory = false
                            selected.addAll(items.map { it.id })
                            renderRows()
                        }
                    }
                    renderSelectionControls()
                    refreshSongRows()
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    if (token != pageToken || destroying) return@launch
                    loading = false
                    selectingHistory = false
                    renderSelectionControls()
                    loadMore.isEnabled = true
                    loadMore.text = "加载失败，点击重试"
                    if (requestedPage == 1) {
                        content.removeAllViews()
                        content.addView(errorBox(error.message ?: "加载失败") { renderCurrentDestination() })
                    } else {
                        toast(error.message ?: "加载更多失败")
                    }
                }
            }
        }

        loadMore = pageFooter(scroll, loadNext)
        loadMore.visibility = View.GONE
        content.addView(loadMore, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44)).apply {
            topMargin = dp(8)
        })
        renderSelectionControls()
        loadNext()
    }

    private fun showSongSort() {
        val options = listOf("标题 A→Z" to "title,asc", "标题 Z→A" to "title,desc", "最近添加" to "createdAt,desc")
        UiKit.showChoiceSheet(this, colors, "歌曲排序", options.map { it.first to (it.second == songSort) }) { index ->
            songSort = options[index].second
            renderCurrentDestination()
        }
    }

    private fun sortedPlaylistSongs(songs: List<Song>): List<Song> {
        val ordered = if (playlistSort.startsWith("title,")) {
            val collator = java.text.Collator.getInstance()
            songs.sortedWith { a, b -> collator.compare(a.title, b.title) }
        } else songs
        return if (playlistSort.endsWith(",desc")) ordered.asReversed() else ordered
    }

    private fun showListSort(sort: String, defaultLabel: String, defaultKey: String, applySort: (String) -> Unit) {
        val key = sort.substringBefore(',')
        val direction = sort.substringAfter(',')
        val options = listOf(
            defaultLabel to (key == defaultKey),
            "按歌曲名" to (key == "title"),
            "升序" to (direction == "asc"),
            "降序" to (direction == "desc"),
        )
        UiKit.showChoiceSheet(this, colors, "排序", options) { index ->
            applySort(when (index) {
                0 -> "$defaultKey,$direction"
                1 -> "title,$direction"
                2 -> "$key,asc"
                else -> "$key,desc"
            })
        }
    }

    private fun showFavoriteMore(onSelect: () -> Unit) {
        UiKit.showActionSheet(
            this, colors, "收藏",
            actions = listOf(
                ActionItem(R.drawable.ic_playlist_add, "多选", onClick = onSelect),
                ActionItem(R.drawable.ic_delete, "清除失效歌曲", tint = colors.error) {
                    UiKit.showConfirmDialog(
                        this, colors, "清除失效收藏？",
                        "此操作会修改飞牛音乐服务器上的收藏列表，仅会移除无法播放的收藏项。", "清除",
                    ) { purgeInvalidFavorites() }
                },
            ),
        )
    }

    private fun purgeInvalidFavorites() {
        pageJob?.cancel()
        pageJob = scope.launch {
            try {
                val result = app.api.favorites(1, -1)
                val invalid = result.items.filterNot { it.available }
                if (invalid.isEmpty()) {
                    toast("收藏中没有失效歌曲")
                    return@launch
                }
                invalid.forEach { app.api.purgeFavorite(it.id) }
                toast("已清除 ${invalid.size} 首失效歌曲")
                renderCurrentDestination()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                toast(error.message ?: "清理失效收藏失败")
            }
        }
    }

    private fun showBatchPlaylistPicker(songs: List<Song>) {
        if (songs.isEmpty()) return
        val token = pageToken
        val generation = app.vault.generation
        scope.launch {
            try {
                val playlists = app.api.playlists()
                if (generation != app.vault.generation || token != pageToken) return@launch
                val actions = mutableListOf(
                    ActionItem(R.drawable.ic_add, "新建歌单…") {
                        integration.newPlaylist { created ->
                            scope.launch {
                                try {
                                    app.library.addToPlaylist(created.info.id, songs.map { it.id })
                                    toast("已将 ${songs.size} 首歌曲添加到「${created.info.name}」")
                                } catch (error: Exception) { toast(error.message ?: "添加到歌单失败") }
                            }
                        }
                    },
                )
                actions += playlists.map { playlist ->
                    ActionItem(R.drawable.ic_nav_playlists, "${playlist.name} · ${playlist.count} 首") {
                        scope.launch {
                            try {
                                app.library.addToPlaylist(playlist.id, songs.map { it.id })
                                toast("已将 ${songs.size} 首歌曲添加到「${playlist.name}」")
                            } catch (error: Exception) { toast(error.message ?: "添加到歌单失败") }
                        }
                    }
                }
                UiKit.showActionSheet(this@MainActivity, colors, "添加到歌单", "已选择 ${songs.size} 首歌曲", actions)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) { toast(error.message ?: "读取歌单失败") }
        }
    }

    private fun confirmRemoveSelected(kind: ListKind, songs: List<Song>) {
        if (songs.isEmpty()) return
        UiKit.showConfirmDialog(
            this, colors,
            if (kind == ListKind.FAVORITES) "取消收藏 ${songs.size} 首歌曲？" else "从最近播放中移除 ${songs.size} 首歌曲？",
            if (kind == ListKind.FAVORITES) "这会从飞牛音乐收藏中移除所选歌曲，不会删除音频文件。"
            else "这会修改飞牛音乐服务器上的播放历史记录，不会删除音频文件。",
            if (kind == ListKind.FAVORITES) "取消收藏" else "移除",
        ) {
            scope.launch {
                try {
                    if (kind == ListKind.FAVORITES) songs.forEach { app.library.starSong(it.id, false) }
                    else app.api.deleteHistory(songs.map { it.id })
                    toast(if (kind == ListKind.FAVORITES) "已取消收藏 ${songs.size} 首歌曲" else "已从最近播放中移除 ${songs.size} 首歌曲")
                    renderCurrentDestination()
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) { toast(error.message ?: "移除最近播放失败") }
            }
        }
    }

    private fun showAlbumSort() {
        val options = listOf<Pair<String, String?>>(
            "最近添加" to "newTrackAddedAt,desc",
            "默认排序" to null,
            "名称 A→Z" to "name,asc",
        )
        UiKit.showChoiceSheet(this, colors, "专辑排序", options.map { it.first to (it.second == albumSort) }) { index ->
            albumSort = options[index].second
            renderCurrentDestination()
        }
    }

    private fun renderAlbumListPage() {
        val count = label("", 13f, colors.onSurfaceVariant)
        val top = topBar(
            "专辑",
            null,
            { navigateBack() },
            listOf(
                count,
                UiKit.iconButton(this, R.drawable.ic_sort, "排序", colors.onSurfaceVariant, 44, UiKit.rippleColor(colors)) {
                    showAlbumSort()
                },
            ),
        )
        val scroll = scrollBody()
        val body = scrollContent(scroll)
        val grid = column()
        body.addView(grid)
        val loadingView = loadingBox("正在加载专辑…")
        body.addView(loadingView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(220)))
        lateinit var loadMore: TextView
        contentHost.addView(pageWithTopBar(top, scroll))
        val albums = mutableListOf<Album>()
        var nextPage = 1
        var loading = false

        val columns = if (car) carAlbumColumns else
            ((screenWidthDp - if (wide) railWidth + 40 else 32) / 160).coerceIn(2, 7)
        fun appendAlbum(album: Album) {
            val col = albums.size % columns
            if (col == 0) {
                val line = row()
                repeat(columns) { line.addView(FrameLayout(this), LinearLayout.LayoutParams(0, -2, 1f).apply {
                    setMargins(dp(5), 0, dp(5), dp(14))
                }) }
                grid.addView(line)
            }
            val line = grid.getChildAt(grid.childCount - 1) as LinearLayout
            (line.getChildAt(col) as FrameLayout).addView(albumCard(album, 150, quickPlay = true))
            albums.add(album)
        }

        fun loadNext() {
            if (loading) return
            loading = true
            val requestedPage = nextPage
            val token = pageToken
            loadMore.isEnabled = false
            loadMore.text = "正在加载…"
            pageJob = scope.launch {
                try {
                    val result = app.api.albums(requestedPage, PAGE_SIZE, albumSort)
                    if (token != pageToken || destroying) return@launch
                    loading = false
                    if (requestedPage == 1) body.removeView(loadingView)
                    if (requestedPage == 1 && result.items.isEmpty()) {
                        body.addView(emptyBox(R.drawable.ic_album, "还没有专辑", "飞牛音乐扫描专辑后会显示在这里。"))
                        loadMore.visibility = View.GONE
                        return@launch
                    }
                    count.text = getString(R.string.album_count, result.total)
                    result.items.forEach(::appendAlbum)
                    nextPage = requestedPage + 1
                    val hasMore = result.items.isNotEmpty() && albums.size < result.total
                    loadMore.visibility = if (hasMore) View.VISIBLE else View.GONE
                    loadMore.text = ""
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    if (token != pageToken || destroying) return@launch
                    loading = false
                    loadMore.isEnabled = true
                    loadMore.text = "加载失败，点击重试"
                    if (requestedPage == 1) {
                        body.removeAllViews()
                        body.addView(errorBox(error.message ?: "专辑加载失败") { renderCurrentDestination() })
                    } else {
                        toast(error.message ?: "加载更多失败")
                    }
                }
            }
        }
        loadMore = pageFooter(scroll, ::loadNext)
        loadMore.visibility = View.GONE
        body.addView(loadMore, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44)).apply {
            topMargin = dp(8)
        })
        loadNext()
    }

    private fun artistRow(artist: Artist, select: ((View) -> Unit)? = null): View = row().apply {
        setPadding(dp(8), dp(6), dp(8), dp(6))
        minimumHeight = dp(68)
        background = clickableBackground(this@MainActivity, Color.TRANSPARENT, 16f, UiKit.rippleColor(colors))
        isClickable = true
        isFocusable = true
        if (select != null) background = selectableBackground(this@MainActivity, Color.TRANSPARENT, colors.secondaryContainer, 12f, UiKit.rippleColor(colors))
        setOnClickListener { if (select == null) navigate(Destination.ArtistPage(artist.id)) else select(this) }
        val cover = ListCoverView(this@MainActivity).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = rounded(colors.surfaceContainerLow, 999f)
            UiKit.circleClip(this)
        }
        coverLoader.load(cover, artist.cover, colors.onSurfaceVariant, R.drawable.ic_person)
        addView(cover, LinearLayout.LayoutParams(dp(52), dp(52)).apply { rightMargin = dp(12) })
        val texts = column()
        texts.addView(label(artist.name, 15f, colors.onSurface, 600, 1, TextUtils.TruncateAt.END))
        texts.addView(
            label("${artist.albumCount} 张专辑 · ${artist.trackCount} 首歌曲", 12f, colors.onSurfaceVariant, 400, 1, TextUtils.TruncateAt.END),
        )
        addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (select == null) addView(
            ImageView(this@MainActivity).apply {
                setImageResource(R.drawable.ic_chevron_right)
                imageTintList = ColorStateList.valueOf(colors.onSurfaceVariant)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            },
            LinearLayout.LayoutParams(dp(22), dp(22)),
        )
    }

    private fun renderArtistListPage() {
        val split = wide && screenWidthDp >= 800
        val details = FrameLayout(this)
        var selectedArtist: View? = null
        val count = label("", 13f, colors.onSurfaceVariant)
        val top = topBar(
            "歌手",
            null,
            { navigateBack() },
            listOf(
                count,
                UiKit.iconButton(this, R.drawable.ic_sort, "歌手排序", colors.onSurfaceVariant, 44, UiKit.rippleColor(colors)) {
                    val sorts = listOf("歌曲数量" to "trackCount,desc", "名称 A→Z" to "name,asc", "名称 Z→A" to "name,desc")
                    UiKit.showChoiceSheet(this, colors, "歌手排序", sorts.map { it.first to (it.second == artistSort) }) {
                        artistSort = sorts[it].second
                        renderCurrentDestination()
                    }
                },
                UiKit.iconButton(this, R.drawable.ic_refresh, "刷新", colors.onSurfaceVariant, 44, UiKit.rippleColor(colors)) {
                    refreshLists()
                },
            ),
        )
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(column().apply { setPadding(dp(12), 0, dp(12), dp(24)) })
        }
        val content = scroll.getChildAt(0) as LinearLayout
        val loadingView = loadingBox("正在加载歌手…")
        content.addView(loadingView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(220)))
        lateinit var loadMore: TextView
        val panel = if (split) row().apply {
            addView(scroll, LinearLayout.LayoutParams(dp(236), -1))
            addView(details, LinearLayout.LayoutParams(0, -1, 1f))
        } else scroll
        contentHost.addView(pageWithTopBar(top, panel))
        var nextPage = 1
        var loaded = 0
        var loading = false

        fun loadNext() {
            if (loading) return
            loading = true
            val requestedPage = nextPage
            val token = pageToken
            loadMore.isEnabled = false
            loadMore.text = "正在加载…"
            pageJob = scope.launch {
                try {
                    val result = app.api.artists(requestedPage, PAGE_SIZE, artistSort)
                    if (token != pageToken || destroying) return@launch
                    loading = false
                    if (requestedPage == 1) content.removeView(loadingView)
                    if (requestedPage == 1 && result.items.isEmpty()) {
                        content.addView(emptyBox(R.drawable.ic_person, "还没有歌手", "飞牛音乐扫描到艺人信息后会显示在这里。"))
                        loadMore.visibility = View.GONE
                        return@launch
                    }
                    count.text = getString(R.string.artist_count, result.total)
                    val insertAt = content.indexOfChild(loadMore).coerceAtLeast(0)
                    result.items.forEachIndexed { offset, artist ->
                        val item = if (!split) artistRow(artist) else artistRow(artist) { selected ->
                            selectedArtist?.isActivated = false
                            selectedArtist = selected
                            selected.isActivated = true
                            renderArtistPage(artist.id, details)
                        }
                        if (split && selectedArtist == null) item.performClick()
                        content.addView(
                            item,
                            insertAt + offset,
                            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
                        )
                    }
                    loaded += result.items.size
                    nextPage = requestedPage + 1
                    val hasMore = result.items.isNotEmpty() && loaded < result.total
                    loadMore.visibility = if (hasMore) View.VISIBLE else View.GONE
                    loadMore.text = ""
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    if (token != pageToken || destroying) return@launch
                    loading = false
                    loadMore.isEnabled = true
                    loadMore.text = "加载失败，点击重试"
                    if (requestedPage == 1) {
                        content.removeAllViews()
                        content.addView(errorBox(error.message ?: "歌手加载失败") { renderCurrentDestination() })
                    } else {
                        toast(error.message ?: "加载更多失败")
                    }
                }
            }
        }
        loadMore = pageFooter(scroll, ::loadNext)
        loadMore.visibility = View.GONE
        content.addView(loadMore, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44)).apply {
            topMargin = dp(8)
        })
        loadNext()
    }

    private fun playlistRow(
        playlist: ServerPlaylist,
        coverScope: CoroutineScope? = null,
        onMore: (() -> Unit)? = null,
    ): View = row().apply {
        setPadding(dp(8), dp(6), dp(6), dp(6))
        minimumHeight = dp(72)
        background = clickableBackground(this@MainActivity, Color.TRANSPARENT, 16f, UiKit.rippleColor(colors))
        isClickable = true
        isFocusable = true
        setOnClickListener { navigate(Destination.PlaylistPage(playlist.id)) }
        val cover = ImageView(this@MainActivity).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = rounded(colors.surfaceContainerLow, 14f)
            UiKit.roundClip(this, 14f)
        }
        bindPlaylistCover(cover, playlist, coverScope)
        addView(cover, LinearLayout.LayoutParams(dp(56), dp(56)).apply { rightMargin = dp(12) })
        val texts = column()
        texts.addView(label(playlist.name, 15f, colors.onSurface, 600, 1, TextUtils.TruncateAt.END))
        texts.addView(label("${playlist.count} 首歌曲", 12f, colors.onSurfaceVariant, 400, 1, TextUtils.TruncateAt.END))
        addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (onMore != null) {
            addView(
                UiKit.iconButton(this@MainActivity, R.drawable.ic_more_vert, "歌单操作", colors.onSurfaceVariant, 40, UiKit.rippleColor(colors)) {
                    onMore()
                },
            )
        } else {
            addView(
                ImageView(this@MainActivity).apply {
                    setImageResource(R.drawable.ic_chevron_right)
                    imageTintList = ColorStateList.valueOf(colors.onSurfaceVariant)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                },
                LinearLayout.LayoutParams(dp(22), dp(22)),
            )
        }
    }

    private var genreId: String? = null
    private var genreByName = false

    private fun renderGenres() {
        val top = topBar("风格", actions = listOf(
            UiKit.iconButton(this, R.drawable.ic_sort, "风格排序", colors.onSurfaceVariant, 44, UiKit.rippleColor(colors)) {
                UiKit.showChoiceSheet(this, colors, "风格排序", listOf("歌曲数量" to !genreByName, "名称" to genreByName)) {
                    genreByName = it == 1
                    renderCurrentDestination()
                }
            },
        ))
        val panel = LinearLayout(this).apply {
            orientation = if (wide) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            setPadding(dp(14), 0, dp(14), dp(8))
        }
        contentHost.addView(pageWithTopBar(top, panel))
        panel.addView(loadingBox("正在加载风格…"))
        val token = pageToken
        pageJob = scope.launch {
            val genres = try {
                app.api.genres().let { if (genreByName) it.sortedBy(Genre::name) else it.sortedByDescending(Genre::count) }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (token != pageToken) return@launch
                panel.removeAllViews()
                panel.addView(errorBox(error.message ?: "风格加载失败") { renderCurrentDestination() })
                return@launch
            }
            if (token != pageToken) return@launch
            panel.removeAllViews()
            if (genres.isEmpty()) {
                panel.addView(emptyBox(R.drawable.ic_genre, "暂无风格", ""))
                return@launch
            }
            val choices = if (wide) column() else row()
            if (wide) panel.addView(ScrollView(this@MainActivity).apply { addView(choices) }, LinearLayout.LayoutParams(dp(164), -1))
            else panel.addView(UiKit.horizontalScroll(this@MainActivity).apply { addView(choices) }, LinearLayout.LayoutParams(-1, -2))
            val detail = column().apply { if (wide) setPadding(dp(14), 0, 0, 0) }
            panel.addView(detail, if (wide) LinearLayout.LayoutParams(0, -1, 1f) else LinearLayout.LayoutParams(-1, 0, 1f))
            fun select(genre: Genre) {
                genreId = genre.id
                detail.removeAllViews()
                for (i in genres.indices) choices.getChildAt(i).isActivated = genres[i] == genre
                val tracks = mutableListOf<Song>()
                val scroll = scrollBody()
                detail.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
                val rows = scrollContent(scroll)
                var page = 1
                var busy = false
                lateinit var footer: TextView
                fun loadNext() {
                    if (busy || genreId != genre.id || token != pageToken) return
                    busy = true
                    footer.isEnabled = false
                    footer.text = "正在加载…"
                    pageJob = scope.launch {
                        try {
                            val readVersion = app.library.version
                            val result = app.api.genreTracks(genre.id, page, PAGE_SIZE)
                            if (token != pageToken || genreId != genre.id) return@launch
                            val start = tracks.size
                            tracks.addAll(result.items)
                            app.library.seed(result.items, readVersion)
                            for (index in start until tracks.size) {
                                val song = tracks[index]
                                rows.addView(songRow(song, { playSongAt(tracks, index, null, "风格 · ${genre.name}") },
                                    { integration.songActions(song, playInContext = { playSongAt(tracks, index, null, "风格 · ${genre.name}") }) }),
                                    rows.childCount - 1)
                            }
                            page++
                            footer.visibility = if (result.items.isNotEmpty() && tracks.size < result.total) View.VISIBLE else View.GONE
                            footer.text = ""
                            if (tracks.isEmpty()) rows.addView(emptySmall("这里还没有歌曲"))
                            refreshSongRows()
                        } catch (error: CancellationException) {
                            throw error
                        } catch (error: Exception) {
                            footer.isEnabled = true
                            footer.text = "加载失败，点击重试"
                        } finally { busy = false }
                    }
                }
                footer = pageFooter(scroll, ::loadNext)
                footer.visibility = View.VISIBLE
                rows.addView(footer, LinearLayout.LayoutParams(-1, dp(48)))
                loadNext()
            }
            genres.forEach { genre ->
                val option = label("${genre.name}  ·  ${genre.count} 首", 14f, colors.onSurface, 500, 1, TextUtils.TruncateAt.END).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(12), 0, dp(12), 0)
                    background = selectableBackground(this@MainActivity, Color.TRANSPARENT, colors.secondaryContainer, 12f, UiKit.rippleColor(colors))
                    setOnClickListener {
                        if (genreId != genre.id) {
                            pageJob?.cancel()
                            select(genre)
                        }
                    }
                }
                choices.addView(option, LinearLayout.LayoutParams(if (wide) -1 else -2, dp(50)))
            }
            select(genres.firstOrNull { it.id == genreId } ?: genres.first())
        }
    }

    private fun renderFolders(current: Destination.FolderPage?) {
        val top = topBar(
            current?.name ?: "文件夹",
            actions = listOf(
                UiKit.iconButton(this, R.drawable.ic_refresh, "刷新文件夹", colors.onSurfaceVariant, 48, UiKit.rippleColor(colors)) {
                    refreshLists()
                },
            ),
        )
        val scroll = scrollBody()
        val body = scrollContent(scroll)
        if (current != null) {
            body.addView(settingRow(R.drawable.ic_folder, "../", onClick = ::navigateBack).apply {
                contentDescription = "返回上层文件夹"
            })
        }
        contentHost.addView(pageWithTopBar(top, scroll))
        if (!app.api.isAuthenticated()) {
            body.addView(emptyBox(R.drawable.ic_folder, "尚未连接飞牛音乐", "连接后即可浏览曲库目录。", "去设置") {
                openSettings()
            })
            return
        }

        val generation = app.vault.generation
        val parent = folderParents.remove(destination)?.takeIf { it.generation == generation }
        val token = pageToken
        val folders = column()
        val tracks = column()
        body.addView(folders)
        body.addView(tracks)
        var directory = parent?.directory ?: MusicDirectory(emptyList(), emptyList(), 1)
        var loading = false
        lateinit var footer: TextView
        fun currentPage() = token == pageToken && generation == app.vault.generation && !destroying
        fun showDirectory() {
            // Display every returned row. Only a server continuation can trigger another load.
            while (folders.childCount < directory.folders.size) {
                val folder = directory.folders[folders.childCount]
                folders.addView(if (folder.available) {
                    settingRow(R.drawable.ic_folder, folder.name) {
                        folderParents[destination] = FolderSnapshot(directory, scroll.scrollY, generation)
                        navigate(Destination.FolderPage(folder.path, folder.name))
                    }
                } else settingRow(R.drawable.ic_folder, folder.name, "目录不可访问"))
            }
            while (tracks.childCount < directory.songs.size) {
                val index = tracks.childCount
                val song = directory.songs[index]
                fun play() {
                    val cursor = directory.nextPage?.let { QueueCursor("title,asc", -1, it, folderPath = current?.path) }
                    playSongAt(directory.songs, index, null, "文件夹 · ${current?.name.orEmpty()}", cursor)
                }
                tracks.addView(songRow(song, ::play, { integration.songActions(song, playInContext = ::play) }))
            }
            val more = directory.nextPage != null
            footer.visibility = if (more) View.VISIBLE else View.GONE
            footer.text = ""
            footer.isEnabled = false
            if (directory.folders.isEmpty() && directory.songs.isEmpty() && !more) {
                body.addView(emptyBox(R.drawable.ic_folder, if (current == null) "没有可浏览的曲库" else "此文件夹为空", ""))
            }
            refreshSongRows()
        }
        fun loadNext() {
            if (loading || !currentPage()) return
            val page = directory.nextPage ?: return
            loading = true
            footer.visibility = View.VISIBLE
            footer.text = "正在读取目录…"
            footer.isEnabled = false
            val readVersion = app.library.version
            pageJob = scope.launch {
                try {
                    val result = app.api.musicDirectory(current?.path, page, PAGE_SIZE)
                    if (!currentPage()) return@launch
                    directory = if (page == 1) result else directory.append(result)
                    if (result.songs.isNotEmpty()) app.library.seed(result.songs, readVersion)
                    showDirectory()
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    if (!currentPage()) return@launch
                    footer.isEnabled = true
                    footer.text = "读取文件夹失败，点击重试"
                    error.message?.let { toast(it) }
                } finally {
                    loading = false
                }
            }
        }
        footer = pageFooter(scroll, ::loadNext)
        body.addView(footer, LinearLayout.LayoutParams(-1, dp(48)))
        if (parent == null) loadNext() else {
            showDirectory()
            scroll.post { if (currentPage()) scroll.scrollTo(0, parent.scrollY) }
        }
    }

    private fun renderPlaylistListPage() {
        val top = topBar(
            "歌单",
            null,
            { navigateBack() },
            listOf(
                UiKit.iconButton(this, R.drawable.ic_add, "新建歌单", colors.onSurfaceVariant, 44, UiKit.rippleColor(colors)) {
                    integration.newPlaylist { renderCurrentDestination() }
                },
            ),
        )
        val scroll = scrollBody()
        val body = scrollContent(scroll)
        val listHost = column()
        body.addView(listHost)
        val loadingView = loadingBox("正在加载歌单…")
        body.addView(loadingView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(200)))
        contentHost.addView(pageWithTopBar(top, scroll))
        pageJob = scope.launch {
            val token = pageToken
            try {
                val playlists = app.api.playlists()
                if (token != pageToken || destroying) return@launch
                body.removeView(loadingView)
                if (playlists.isEmpty()) {
                    body.addView(emptyBox(R.drawable.ic_nav_playlists, "还没有歌单", "新建一个歌单，把喜欢的歌曲放进去。"))
                    return@launch
                }
                playlists.forEach { playlist ->
                    listHost.addView(
                        playlistRow(playlist, coverScope = this, onMore = {
                            integration.playlistActions(
                                playlist,
                                onRenamed = { renderCurrentDestination() },
                                onDeleted = { renderCurrentDestination() },
                            )
                        }),
                        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
                    )
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (token != pageToken || destroying) return@launch
                body.removeView(loadingView)
                body.addView(errorBox(error.message ?: "歌单加载失败") { renderCurrentDestination() })
            }
        }
    }

    private fun renderAlbumPage(id: String) {
        val top = topBar("专辑")
        val scroll = scrollBody()
        val body = scrollContent(scroll)
        val loadingView = loadingBox("正在加载专辑…")
        body.addView(loadingView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(240)))
        contentHost.addView(pageWithTopBar(top, scroll))
        pageJob = scope.launch {
            val token = pageToken
            try {
                val readVersion = app.library.version
                val detail = app.api.albumDetails(id)
                if (token != pageToken || destroying) return@launch
                app.library.seed(detail.songs, readVersion)
                body.removeAllViews()
                val album = detail.info
                body.addView(collectionHeader(
                    album.name, album.cover, listOf(album.artist, "${detail.songs.size} 首歌曲").filter { it.isNotBlank() }.joinToString(" · "),
                    detail.songs, artist = false,
                ))
                body.addView(UiKit.spacer(this@MainActivity, 12))
                body.addView(songListSection(detail.songs, "专辑 · ${detail.info.name}"))
                refreshSongRows()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (token != pageToken || destroying) return@launch
                body.removeAllViews()
                body.addView(errorBox(error.message ?: "专辑加载失败") { renderCurrentDestination() })
            }
        }
    }

    private fun collectionHeader(
        name: String,
        coverId: String,
        subtitle: String,
        songs: List<Song>,
        artist: Boolean,
    ): View {
        val cover = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = rounded(colors.surfaceContainerLow, if (artist) 999f else 14f)
            if (artist) UiKit.circleClip(this) else UiKit.roundClip(this, 14f)
        }
        coverLoader.load(cover, coverId, colors.onSurfaceVariant,
            if (artist) R.drawable.ic_person else R.drawable.ic_music_placeholder)
        val info = column().apply {
            gravity = if (wide) Gravity.START else Gravity.CENTER_HORIZONTAL
            addView(label(name, 20f, colors.onSurface, 700, 2, TextUtils.TruncateAt.END))
            addView(label(subtitle, 13f, colors.onSurfaceVariant, 400, 2, TextUtils.TruncateAt.END),
                LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(4) })
        }
        val shuffle = UiKit.button(this, colors, "随机播放", UiButtonStyle.TONAL, R.drawable.ic_shuffle) {
            val source = if (artist) "歌手" else "专辑"
            playAllSongs(songs, true, "$source · $name · 随机")
        }.apply { isEnabled = songs.isNotEmpty() }
        val size = dp(if (wide) 72 else if (artist) 112 else 148)
        return if (wide) row().apply {
            addView(cover, LinearLayout.LayoutParams(size, size))
            addView(info, LinearLayout.LayoutParams(0, -2, 1f).apply { setMargins(dp(14), 0, dp(12), 0) })
            addView(shuffle)
        } else column().apply {
            gravity = Gravity.CENTER_HORIZONTAL
            addView(cover, LinearLayout.LayoutParams(size, size))
            addView(info, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
            addView(shuffle, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(8) })
        }
    }

    private fun renderArtistPage(id: String, host: FrameLayout? = null) {
        artistDetailJob?.cancel()
        val scroll = scrollBody()
        val body = scrollContent(scroll)
        val loadingView = loadingBox("正在加载歌手…")
        body.addView(loadingView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(240)))
        if (host != null) {
            host.removeAllViews()
            host.addView(scroll)
        } else contentHost.addView(pageWithTopBar(topBar("歌手"), scroll))
        artistDetailJob = scope.launch {
            val token = pageToken
            val readVersion = app.library.version
            try {
                val (info, albums, tracks) = kotlinx.coroutines.coroutineScope {
                    val info = async { app.api.artistDetails(id) }
                    val albums = async { app.api.artistAlbums(id) }
                    val tracks = async { app.api.allArtistTracks(id) }
                    Triple(info.await(), albums.await(), tracks.await())
                }
                if (token != pageToken || destroying) return@launch
                app.library.seed(tracks, readVersion)
                body.removeAllViews()
                body.addView(collectionHeader(
                    info.name, info.cover, "${info.albumCount} 张专辑 · ${info.trackCount} 首歌曲", tracks, artist = true,
                ))
                body.addView(UiKit.spacer(this@MainActivity, 12))
                body.addView(UiKit.sectionHeader(this@MainActivity, colors, "专辑"))
                body.addView(
                    if (albums.isEmpty()) emptySmall("暂无专辑信息")
                    else horizontalCards(albums.map { albumCard(it, 140) }, 148),
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = dp(8)
                    },
                )
                body.addView(UiKit.spacer(this@MainActivity, 14))
                body.addView(UiKit.sectionHeader(this@MainActivity, colors, "歌曲"))
                body.addView(
                    songListSection(tracks, "歌手 · ${info.name}"),
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = dp(4)
                    },
                )
                refreshSongRows()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (token != pageToken || destroying) return@launch
                body.removeAllViews()
                body.addView(errorBox(error.message ?: "歌手加载失败") { renderArtistPage(id, host) })
            }
        }
    }

    private fun songListSection(songs: List<Song>, source: String): View {
        val container = column()
        if (songs.isEmpty()) {
            container.addView(emptySmall("这里还没有歌曲"))
            return container
        }
        songs.forEachIndexed { index, song ->
            container.addView(
                songRow(
                    song,
                    onClick = { playSongAt(songs, index, null, source) },
                    onMore = {
                        integration.songActions(
                            song,
                            playInContext = { playSongAt(songs, index, null, source) },
                            onChanged = { refreshSongRows() },
                        )
                    },
                ),
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
            )
        }
        return container
    }

    private fun songRow(
        song: Song,
        onClick: () -> Unit,
        onMore: (() -> Unit)? = null,
        rowKey: String = song.id,
    ): View = row().apply {
        minimumHeight = dp(68)
        setPadding(dp(8), dp(6), dp(4), dp(6))
        background = selectableBackground(
            this@MainActivity,
            Color.TRANSPARENT,
            colors.secondaryContainer,
            16f,
            UiKit.rippleColor(colors),
        )
        isClickable = true
        isFocusable = true
        setTag(R.id.row_song_id, rowKey)
        setOnClickListener { onClick() }
        val cover = ListCoverView(this@MainActivity).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = rounded(colors.surfaceContainerLow, 12f)
            UiKit.roundClip(this, 12f)
        }
        coverLoader.load(cover, song.cover, colors.onSurfaceVariant)
        addView(cover, LinearLayout.LayoutParams(dp(48), dp(48)).apply { rightMargin = dp(12) })
        val texts = column()
        val title = label(song.title, 15f, colors.onSurface, 600, 1, TextUtils.TruncateAt.END)
        val subtitle = when {
            !song.available && song.unavailableReason.isNotBlank() -> song.unavailableReason
            song.album.isNotBlank() -> "${song.artist} · ${song.album}"
            else -> song.artist
        }
        texts.addView(title)
        texts.addView(
            label(subtitle, 12f, if (!song.available) colors.error else colors.onSurfaceVariant, 400, 1, TextUtils.TruncateAt.END),
        )
        addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val bars = PlayingBars(this@MainActivity, colors.primary, colors.onSurfaceVariant, theme.advancedAnimations).apply {
            visibility = View.GONE
        }
        addView(bars, LinearLayout.LayoutParams(dp(18), dp(18)).apply { rightMargin = dp(6) })
        val duration = label(formatTime(song.durationMs), 12f, colors.onSurfaceVariant)
        addView(duration, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            rightMargin = dp(2)
        })
        if (onMore != null) {
            addView(
                UiKit.iconButton(this@MainActivity, R.drawable.ic_more_vert, "更多操作", colors.onSurfaceVariant, 40, UiKit.rippleColor(colors), onMore),
            )
        }
        setTag(R.id.row_indicator, bars)
        setTag(R.id.row_duration, duration)
        setTag(R.id.row_title, title)
    }

    private fun playSongAt(songs: List<Song>, index: Int, shuffle: Boolean?, source: String, cursor: QueueCursor? = null) {
        val song = songs.getOrNull(index) ?: return
        if (!song.available) {
            toast("无法播放：${song.unavailableReason.ifBlank { "歌曲不可用" }}")
            return
        }
        val before = songs.take(index)
        val playable = songs.filter { it.available }
        if (playable.isEmpty()) {
            toast("没有可播放的歌曲")
            return
        }
        mixJob?.cancel()
        mixJob = null
        val selected = if (shuffle == true) -1 else before.count { it.available }.coerceIn(0, playable.lastIndex)
        queueClient.replace(playable, selected, source, shuffle, cursor)
    }

    private fun playAllSongs(songs: List<Song>, shuffle: Boolean, source: String) {
        val playable = songs.filter { it.available }
        if (playable.isEmpty()) {
            toast("没有可播放的歌曲")
            return
        }
        mixJob?.cancel()
        mixJob = null
        queueClient.replace(playable, if (shuffle) -1 else 0, source, shuffle)
    }

    private fun renderSearch() {
        val outer = column()
        val filterRow = row()
        val filterScroll = UiKit.horizontalScroll(this).apply {
            setPadding(dp(16), 0, dp(16), dp(6))
            addView(filterRow)
        }
        searchFilterRow = filterRow
        if (car) {
            outer.addView(topBar("搜索", app.session?.serverName, actions = listOf(filterScroll)))
        } else {
            outer.addView(topBar("搜索", app.session?.serverName))
            outer.addView(filterScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val resultsHost = FrameLayout(this)
        searchResultsHost = resultsHost
        outer.addView(resultsHost, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        contentHost.addView(outer)
        rebuildSearchChips()
        if (searchQuery.isBlank()) renderSearchLanding() else performSearch()
    }

    private fun rebuildSearchChips() {
        val row = searchFilterRow ?: return
        row.removeAllViews()
        SearchFilter.entries.forEach { filter ->
            row.addView(
                UiKit.chip(this, colors, filter.label, filter == searchFilter) {
                    if (searchFilter != filter) {
                        searchFilter = filter
                        rebuildSearchChips()
                        performSearch()
                    }
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    rightMargin = dp(8)
                },
            )
        }
    }

    private fun renderSearchLanding() {
        val host = searchResultsHost ?: return
        host.removeAllViews()
        host.addView(
            emptyBox(R.drawable.ic_nav_search, "搜索你的飞牛音乐", "输入歌曲、专辑、歌手或歌单名称。"),
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER),
        )
    }

    private fun performSearch() {
        val host = searchResultsHost ?: return
        if (destination != Destination.Search) return
        val query = searchQuery.trim()
        searchToken++
        val token = searchToken
        searchRequestJob?.cancel()
        if (query.isEmpty()) {
            renderSearchLanding()
            return
        }
        host.removeAllViews()
        host.addView(loadingBox("正在搜索…"), FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val generation = app.vault.generation
        val readVersion = app.library.version
        searchRequestJob = scope.launch {
            try {
                val content: View = if (searchFilter == SearchFilter.ALL) {
                    val tracksTask = async { runCatching { app.api.searchTracks(query, 1, 12) } }
                    val albumsTask = async { runCatching { app.api.searchAlbums(query, 1, 12) } }
                    val artistsTask = async { runCatching { app.api.searchArtists(query, 1, 12) } }
                    val playlistsTask = async { runCatching { app.api.searchPlaylists(query, 1, 12) } }
                    val tracks = tracksTask.await()
                    val albums = albumsTask.await()
                    val artists = artistsTask.await()
                    val playlists = playlistsTask.await()
                    if (generation != app.vault.generation || token != searchToken) return@launch
                    if (tracks.isFailure && albums.isFailure && artists.isFailure && playlists.isFailure) {
                        throw tracks.exceptionOrNull() ?: ApiException("搜索失败")
                    }
                    tracks.getOrNull()?.let { app.library.seed(it.items, readVersion) }
                    buildAllSearchResults(
                        query,
                        tracks.getOrNull()?.items.orEmpty(),
                        albums.getOrNull()?.items.orEmpty(),
                        artists.getOrNull()?.items.orEmpty(),
                        playlists.getOrNull()?.items.orEmpty(),
                    )
                } else {
                    when (searchFilter) {
                        SearchFilter.SONGS -> {
                            val songs = app.api.searchTracks(query, 1, 50).items
                            if (generation != app.vault.generation || token != searchToken || destroying) return@launch
                            app.library.seed(songs, readVersion)
                            buildSongSearchResults(query, songs)
                        }
                        SearchFilter.ALBUMS -> buildAlbumSearchResults(app.api.searchAlbums(query, 1, 50).items)
                        SearchFilter.ARTISTS -> buildArtistSearchResults(app.api.searchArtists(query, 1, 50).items)
                        SearchFilter.PLAYLISTS -> buildPlaylistSearchResults(app.api.searchPlaylists(query, 1, 50).items)
                        SearchFilter.ALL -> error("unreachable")
                    }
                }
                if (generation != app.vault.generation || token != searchToken || destroying) return@launch
                host.removeAllViews()
                host.addView(content, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                refreshSongRows()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (generation != app.vault.generation || token != searchToken || destroying) return@launch
                host.removeAllViews()
                host.addView(errorBox(error.message ?: "搜索失败") { performSearch() })
            }
        }
    }

    private fun buildAllSearchResults(
        query: String,
        tracks: List<Song>,
        albums: List<Album>,
        artists: List<Artist>,
        playlists: List<ServerPlaylist>,
    ): View {
        if (tracks.isEmpty() && albums.isEmpty() && artists.isEmpty() && playlists.isEmpty()) {
            return emptyBox(R.drawable.ic_nav_search, "没有找到结果", "试试其他关键词或切换分类。")
        }
        val scroll = scrollBody()
        val body = scrollContent(scroll)
        if (tracks.isNotEmpty()) {
            body.addView(UiKit.sectionHeader(this, colors, "歌曲", "查看全部") {
                searchFilter = SearchFilter.SONGS
                rebuildSearchChips()
                performSearch()
            })
            tracks.take(5).forEachIndexed { index, song ->
                body.addView(
                    songRow(
                        song,
                        onClick = { playSongAt(tracks, index, null, "搜索 · $query") },
                        onMore = {
                            integration.songActions(
                                song,
                                playInContext = { playSongAt(tracks, index, null, "搜索 · $query") },
                                onChanged = { refreshSongRows() },
                            )
                        },
                    ),
                )
            }
            body.addView(UiKit.spacer(this, 10))
        }
        if (albums.isNotEmpty()) {
            body.addView(UiKit.sectionHeader(this, colors, "专辑", "查看全部") {
                searchFilter = SearchFilter.ALBUMS
                rebuildSearchChips()
                performSearch()
            })
            body.addView(
                horizontalCards(albums.take(8).map { albumCard(it, 140) }, 148),
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(8)
                },
            )
            body.addView(UiKit.spacer(this, 12))
        }
        if (artists.isNotEmpty()) {
            body.addView(UiKit.sectionHeader(this, colors, "歌手", "查看全部") {
                searchFilter = SearchFilter.ARTISTS
                rebuildSearchChips()
                performSearch()
            })
            artists.take(5).forEach { artist ->
                body.addView(artistRow(artist))
            }
            body.addView(UiKit.spacer(this, 10))
        }
        if (playlists.isNotEmpty()) {
            body.addView(UiKit.sectionHeader(this, colors, "歌单", "查看全部") {
                searchFilter = SearchFilter.PLAYLISTS
                rebuildSearchChips()
                performSearch()
            })
            playlists.take(5).forEach { playlist ->
                body.addView(playlistRow(playlist, onMore = {
                    integration.playlistActions(
                        playlist,
                        onRenamed = { performSearch() },
                        onDeleted = { performSearch() },
                    )
                }))
            }
        }
        return scroll
    }

    private fun buildSongSearchResults(query: String, songs: List<Song>): View {
        if (songs.isEmpty()) return emptyBox(R.drawable.ic_nav_search, "没有找到歌曲", "试试其他关键词。")
        val scroll = scrollBody()
        val body = scrollContent(scroll)
        body.addView(songListSection(songs, "搜索 · $query"))
        return scroll
    }

    private fun buildAlbumSearchResults(albums: List<Album>): View {
        if (albums.isEmpty()) return emptyBox(R.drawable.ic_album, "没有找到专辑", "试试其他关键词。")
        val scroll = scrollBody()
        val body = scrollContent(scroll)
        if (car) {
            body.addView(albumGrid(albums))
            return scroll
        }
        albums.chunked(2).forEach { pair ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            pair.forEachIndexed { index, album ->
                row.addView(
                    albumCard(album, 150),
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        setMargins(if (index == 0) 0 else dp(6), 0, if (index == 0) dp(6) else 0, dp(14))
                    },
                )
            }
            if (pair.size == 1) row.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
            body.addView(row)
        }
        return scroll
    }

    private fun buildArtistSearchResults(artists: List<Artist>): View {
        if (artists.isEmpty()) return emptyBox(R.drawable.ic_person, "没有找到歌手", "试试其他关键词。")
        val scroll = scrollBody()
        val body = scrollContent(scroll)
        artists.forEach { body.addView(artistRow(it)) }
        return scroll
    }

    private fun buildPlaylistSearchResults(playlists: List<ServerPlaylist>): View {
        if (playlists.isEmpty()) return emptyBox(R.drawable.ic_nav_playlists, "没有找到歌单", "试试其他关键词。")
        val scroll = scrollBody()
        val body = scrollContent(scroll)
        playlists.forEach { playlist ->
            body.addView(playlistRow(playlist, onMore = {
                integration.playlistActions(
                    playlist,
                    onRenamed = { performSearch() },
                    onDeleted = { performSearch() },
                )
            }))
        }
        return scroll
    }

    private fun renderSettings() {
        val top = topBar("设置", app.session?.serverName)
        val scroll = scrollBody()
        val body = scrollContent(scroll)
        val session = app.session
        if (!car) body.addView(settingsSectionTitle("设置"))
        body.addView(
            settingsGroup(
                listOf(
                    settingsNavRow(
                        R.drawable.ic_cloud,
                        "飞牛音乐",
                        if (session != null) "已连接 · ${session.serverName}" else "未连接，点击配置",
                    ) { navigate(Destination.SettingsDetail(SettingsSection.CONNECTION)) },
                    settingsNavRow(
                        R.drawable.ic_palette,
                        "界面",
                        "主题色、高级动画与液态玻璃",
                    ) { navigate(Destination.SettingsDetail(SettingsSection.APPEARANCE)) },
                    settingsNavRow(R.drawable.ic_sort, "导航标签", "显示、隐藏和调整标签顺序") {
                        navigate(Destination.SettingsDetail(SettingsSection.NAVIGATION))
                    },
                    settingsNavRow(R.drawable.ic_file_download, "缓存", "元数据、列表和歌曲的容量与有效期") {
                        navigate(Destination.SettingsDetail(SettingsSection.CACHE))
                    },
                    settingsNavRow(
                        R.drawable.ic_music_note,
                        "播放",
                        "随机策略、播放上报与音频流",
                    ) { navigate(Destination.SettingsDetail(SettingsSection.PLAYBACK)) },
                ),
            ),
        )
        body.addView(settingsSectionTitle("杂项"))
        body.addView(
            settingsGroup(
                listOf(
                    settingsNavRow(
                        R.drawable.ic_refresh,
                        SettingsSection.UPDATES.title,
                        "当前版本 ${app.updates.current.name}",
                    ) { navigate(Destination.SettingsDetail(SettingsSection.UPDATES)) },
                    settingsNavRow(
                        R.drawable.ic_info,
                        "关于与兼容性",
                        getString(R.string.app_name),
                    ) { navigate(Destination.SettingsDetail(SettingsSection.ABOUT)) },
                ),
            ),
        )
        contentHost.addView(pageWithTopBar(top, scroll))
    }

    private fun renderSettingsDetail(section: SettingsSection) {
        val top = topBar(section.title, null, { navigateBack() })
        val scroll = scrollBody()
        val body = scrollContent(scroll)
        when (section) {
            SettingsSection.CONNECTION -> {
                body.addView(buildConnectionCard())
                // The IME and the app controls can resize the viewport in different frames.
                scroll.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                    if (imeVisible) scroll.post {
                        val field = scroll.findFocus() as? EditText ?: return@post
                        val margin = dp(6)
                        field.requestRectangleOnScreen(
                            android.graphics.Rect(0, -margin, field.width, field.height + margin), true,
                        )
                    }
                }
            }
            SettingsSection.APPEARANCE -> buildAppearanceSettings(body)
            SettingsSection.NAVIGATION -> buildNavigationSettings(body)
            SettingsSection.CACHE -> buildCacheSettings(body)
            SettingsSection.PLAYBACK -> body.addView(buildPlaybackCard())
            SettingsSection.UPDATES -> body.addView(buildUpdatesCard())
            SettingsSection.ABOUT -> body.addView(buildAboutCard())
        }
        contentHost.addView(pageWithTopBar(top, scroll))
    }

    private fun settingsSectionTitle(title: String): TextView =
        label(title, 15f, colors.primary, 600).apply {
            setPadding(dp(4), dp(if (car) 6 else 18), dp(4), dp(if (car) 4 else 8))
        }

    private fun settingsGroup(rows: List<View>): LinearLayout = column().apply {
        rows.forEachIndexed { index, rowView ->
            addView(
                rowView,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = if (index == 0) 0 else dp(4)
                },
            )
        }
    }

    private fun settingsNavRow(
        iconRes: Int,
        title: String,
        subtitle: String?,
        onClick: () -> Unit,
    ): View = row().apply {
        minimumHeight = dp(if (car) 60 else 64)
        val vertical = dp(if (car) 6 else 12)
        setPadding(dp(16), vertical, dp(12), vertical)
        background = clickableBackground(this@MainActivity, colors.surfaceContainer, 14f, UiKit.rippleColor(colors))
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
        addView(
            ImageView(this@MainActivity).apply {
                setImageResource(iconRes)
                imageTintList = ColorStateList.valueOf(colors.onSurface)
                scaleType = ImageView.ScaleType.FIT_CENTER
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            },
            LinearLayout.LayoutParams(dp(24), dp(24)).apply { rightMargin = dp(18) },
        )
        val texts = column()
        texts.addView(label(title, 16f, colors.onSurface, 500, 1, TextUtils.TruncateAt.END))
        if (!subtitle.isNullOrBlank()) {
            texts.addView(label(subtitle, 12f, colors.onSurfaceVariant, 400, 1, TextUtils.TruncateAt.END))
        }
        addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        addView(
            ImageView(this@MainActivity).apply {
                setImageResource(R.drawable.ic_chevron_right)
                imageTintList = ColorStateList.valueOf(colors.onSurfaceVariant)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            },
            LinearLayout.LayoutParams(dp(22), dp(22)),
        )
    }

    private fun buildConnectionCard(): View {
        val card = card()
        val header = row()
        header.addView(
            iconBadge(R.drawable.ic_cloud, colors.primaryContainer, colors.onPrimaryContainer, 44),
            LinearLayout.LayoutParams(dp(44), dp(44)).apply { rightMargin = dp(12) },
        )
        val session = app.session
        val titleCol = column()
        titleCol.addView(label("连接状态", 18f, colors.onSurface, 700))
        titleCol.addView(
            label(
                if (session != null) "已连接 · ${session.serverName}" else "未连接",
                12f,
                if (session != null) colors.primary else colors.onSurfaceVariant,
            ),
        )
        header.addView(titleCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(
            if (session != null) statusPill("已连接", colors.primaryContainer, colors.onPrimaryContainer)
            else statusPill("未连接", colors.surfaceContainerHighest, colors.onSurfaceVariant),
        )
        card.addView(header)
        if (session != null) {
            card.addView(UiKit.spacer(this, 12))
            card.addView(infoLine("服务器", session.serverName))
            card.addView(infoLine("地址", session.baseUrl))
            card.addView(infoLine("账号", session.username))
            card.addView(infoLine("连接方式", if (session.fnConnect) "FN Connect" else "直接地址"))
            card.addView(UiKit.spacer(this, 12))
            card.addView(
                UiKit.button(this, colors, "注销并清除本机会话", UiButtonStyle.DANGER, R.drawable.ic_logout) {
                    confirmLogout()
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46)),
            )
            return card
        }
        if (connectionStatusMessage.isNotBlank()) {
            card.addView(
                label(connectionStatusMessage, 13f, colors.error, 400, 3, TextUtils.TruncateAt.END).apply {
                    setPadding(0, dp(10), 0, 0)
                },
            )
        }
        val modeRow = row().apply { setPadding(0, dp(12), 0, 0) }
        modeRow.addView(
            UiKit.chip(this, colors, "直接地址", connectionMode != FeiniuApi.ENDPOINT_FN_CONNECT) {
                if (connectionMode != FeiniuApi.ENDPOINT_DIRECT) {
                    connectionMode = FeiniuApi.ENDPOINT_DIRECT
                    renderCurrentDestination()
                }
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(8) },
        )
        modeRow.addView(
            UiKit.chip(this, colors, "FN Connect", connectionMode == FeiniuApi.ENDPOINT_FN_CONNECT) {
                if (connectionMode != FeiniuApi.ENDPOINT_FN_CONNECT) {
                    connectionMode = FeiniuApi.ENDPOINT_FN_CONNECT
                    renderCurrentDestination()
                }
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        card.addView(modeRow)
        val saved = app.vault.load()
        val savedDirect = saved?.takeIf { it.endpointKind == FeiniuApi.ENDPOINT_DIRECT }?.baseUrl.orEmpty()
        val savedFnId = saved?.takeIf { it.endpointKind == FeiniuApi.ENDPOINT_FN_CONNECT }?.fnId.orEmpty()
        val direct = UiKit.input(
            this,
            colors,
            "https://nas.example.com 或 http://192.168.1.10:5666（支持远程 IP:端口）",
            if (connectionMode == FeiniuApi.ENDPOINT_DIRECT) savedDirect else "",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI,
        )
        val fnId = UiKit.input(
            this,
            colors,
            "FN ID（至少 6 位）",
            if (connectionMode == FeiniuApi.ENDPOINT_FN_CONNECT) savedFnId else "",
            InputType.TYPE_CLASS_TEXT,
        )
        val username = UiKit.input(this, colors, "飞牛音乐用户名", saved?.username.orEmpty(), InputType.TYPE_CLASS_TEXT)
        val password = UiKit.input(this, colors, "密码", "", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        card.addView(
            if (connectionMode == FeiniuApi.ENDPOINT_FN_CONNECT) fnId else direct,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(12)
            },
        )
        card.addView(
            username,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(10)
            },
        )
        card.addView(
            password,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(10)
            },
        )
        val status = label(
            if (connecting) "正在连接飞牛音乐…" else "凭据使用 Android Keystore 加密保存在本机",
            12f,
            if (connectionStatusMessage.isNotBlank()) colors.error else colors.onSurfaceVariant,
            400,
            2,
            TextUtils.TruncateAt.END,
        ).apply { setPadding(dp(2), dp(10), dp(2), 0) }
        card.addView(status)
        lateinit var connectButton: TextView
        connectButton = UiKit.button(
            this,
            colors,
            if (connecting) "正在连接…" else "连接飞牛音乐",
            UiButtonStyle.FILLED,
            R.drawable.ic_cloud,
        ) {
            if (!connecting) {
                val address = direct.text.toString().trim()
                val fnValue = fnId.text.toString().trim()
                val user = username.text.toString().trim()
                val pass = password.text.toString()
                if (user.isBlank() || pass.isBlank()) {
                    toast("请输入用户名和密码")
                } else if (connectionMode == FeiniuApi.ENDPOINT_FN_CONNECT && fnValue.length < 6) {
                    toast("FN ID 至少需要 6 位")
                } else if (connectionMode == FeiniuApi.ENDPOINT_DIRECT && address.isBlank()) {
                    toast("请输入飞牛音乐地址")
                } else {
                    connecting = true
                    connectionStatusMessage = ""
                    connectButton.isEnabled = false
                    connectButton.alpha = 0.6f
                    connectButton.text = "正在连接…"
                    status.text = "正在验证服务器与账号…"
                    status.setTextColor(colors.onSurfaceVariant)
                    connectJob?.cancel()
                    connectJob = scope.launch {
                        try {
                            val result = if (connectionMode == FeiniuApi.ENDPOINT_FN_CONNECT) {
                                app.api.connectFnConnect(fnValue, user, pass)
                            } else {
                                app.api.connectDirect(address, user, pass)
                            }
                            if (destroying) return@launch
                            connecting = false
                            connectionStatusMessage = ""
                            app.session = result
                            app.resetAccountState()
                            toast("已连接 ${result.serverName}")
                            if (intent.action == Intent.ACTION_APPLICATION_PREFERENCES) finish()
                            else navigateRoot(Tab.HOME)
                        } catch (error: CancellationException) {
                            throw error
                        } catch (error: Exception) {
                            if (destroying) return@launch
                            connecting = false
                            val message = error.message ?: "连接失败，请检查地址与账号"
                            connectionStatusMessage = message
                            connectButton.isEnabled = true
                            connectButton.alpha = 1f
                            connectButton.text = "连接飞牛音乐"
                            status.text = message
                            status.setTextColor(colors.error)
                        }
                    }
                }
            }
        }
        card.addView(
            connectButton,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)).apply { topMargin = dp(12) },
        )
        return card
    }

    private fun confirmLogout() {
        UiKit.showConfirmDialog(
            this,
            colors,
            "注销飞牛音乐账号？",
            "将清除本机加密保存的账号、播放队列和当前账号设置。服务器上的音乐与歌单不会删除。",
            "注销",
        ) { logout() }
    }

    private fun logout() {
        connectJob?.cancel()
        mixJob?.cancel()
        mixJob = null
        connectJob = scope.launch {
            try {
                app.beforeAccountChange?.invoke()
            } catch (_: Exception) {
                // The playback service may not be running.
            }
            controller?.stop()
            app.settings.clearCurrent()
            app.logout()
            app.queueStore.clear()
            integration.accountChanged()
            pageJob?.cancel()
            clearHistory()
            activeTab = Tab.HOME
            connectionMode = FeiniuApi.ENDPOINT_DIRECT
            connectionStatusMessage = ""
            connecting = false
            destination = Destination.Settings
            toast("已清除账号和本机会话")
            renderCurrentDestination()
            refreshPlayerUi()
        }
    }

    private fun refreshLists() {
        val token = pageToken
        scope.launch {
            app.libraryCache.invalidate("lists", "history", "playlist", "search")
            if (!destroying && token == pageToken) renderCurrentDestination()
        }
    }

    private fun buildCacheSettings(body: LinearLayout) {
        val policy = app.cachePolicy
        val summaries = mutableMapOf<CacheType, TextView>()
        fun sizeLabel(mb: Int) = if (mb >= 1024) "${mb / 1024} GB" else "$mb MB"
        fun lifeLabel(minutes: Int) = when {
            minutes >= 1440 -> "${minutes / 1440} 天"
            minutes >= 60 -> "${minutes / 60} 小时"
            else -> "$minutes 分钟"
        }
        fun measure(type: CacheType, clear: Boolean = false) {
            if (type == CacheType.METADATA) app.covers.clear()
            val summary = summaries.getValue(type)
            summary.text = "正在计算…"
            scope.launch {
                try {
                    val bytes = withContext(Dispatchers.IO) {
                        if (type == CacheType.AUDIO) PlaybackAudioCache.maintain(app, clear)
                        else app.libraryCache.maintain(type, clear)
                    }
                    summary.text = String.format(java.util.Locale.US, "已用 %.1f MB", bytes / 1048576.0)
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    summary.text = "暂时无法读取缓存"
                }
            }
        }
        body.addView(emptySmall("达到容量上限时优先移除最久未使用的内容。关闭某项会清除该类缓存，歌曲设置从下一次加载生效。"))
        for (type in CacheType.entries) {
            val card = card()
            val description = when (type) {
                CacheType.METADATA -> "歌曲信息、专辑、歌手、歌词和封面"
                CacheType.LISTS -> "曲库、历史、歌单、文件夹和搜索结果"
                CacheType.AUDIO -> "已播放的音频片段与下一首预读"
            }
            val options = column()
            val toggle = themedSwitch(policy.enabled(type)) {
                policy.update(type, enabled = it)
                options.visibility = if (it) View.VISIBLE else View.GONE
                measure(type)
            }.apply { contentDescription = "缓存" + type.title }
            card.addView(settingRow(when (type) {
                CacheType.AUDIO -> R.drawable.ic_music_note
                CacheType.LISTS -> R.drawable.ic_queue_music
                CacheType.METADATA -> R.drawable.ic_album
            }, type.title, description, toggle))
            fun option(title: String, values: List<Int>, current: () -> Int, format: (Int) -> String, change: (Int) -> Unit) {
                val value = label(format(current()), 14f, colors.primary, 600)
                val line = row().apply {
                    minimumHeight = dp(48)
                    setPadding(dp(10), 0, dp(10), 0)
                    background = clickableBackground(this@MainActivity, Color.TRANSPARENT, 12f, UiKit.rippleColor(colors))
                    addView(label(title, 14f, colors.onSurface), LinearLayout.LayoutParams(0, -2, 1f))
                    addView(value)
                    setOnClickListener {
                        UiKit.showChoiceSheet(this@MainActivity, colors, type.title + " · " + title, values.map { format(it) to (it == current()) }) {
                            change(values[it])
                            value.text = format(current())
                            measure(type)
                        }
                    }
                }
                options.addView(line)
            }
            val sizes = if (type == CacheType.AUDIO) listOf(32, 128, 256, 512, 1024, 2048, 4096, 8192)
                else listOf(8, 16, 32, 64, 128, 256, 512)
            option("容量上限", sizes, { policy.mb(type) }, ::sizeLabel) { policy.update(type, size = it) }
            val lives = if (type == CacheType.LISTS) listOf(1, 5, 15, 30, 60, 360, 1440)
                else listOf(60, 360, 1440, 4320, 10080, 43200, 129600)
            option("有效期", lives, { policy.minutes(type) }, ::lifeLabel) { policy.update(type, life = it) }
            val usage = row().apply {
                val summary = label("", 13f, colors.onSurfaceVariant)
                summaries[type] = summary
                setPadding(dp(10), 0, 0, 0)
                addView(summary, LinearLayout.LayoutParams(0, -2, 1f))
                addView(UiKit.button(this@MainActivity, colors, "清除缓存", UiButtonStyle.TEXT) { measure(type, true) })
            }
            options.addView(usage)
            options.visibility = if (toggle.isChecked) View.VISIBLE else View.GONE
            card.addView(options)
            body.addView(card, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
            measure(type)
        }
    }

    private fun buildNavigationSettings(body: LinearLayout) {
        val order = orderedTabs().toMutableList()
        val hidden = navigation.getStringSet("hidden", emptySet()).orEmpty().toMutableSet()
        val list = column()
        body.addView(settingsSectionTitle("第一个可见标签是启动页"))
        body.addView(list)
        fun refreshNavigation() {
            navigation.edit().putString("order", order.joinToString(",") { it.name })
                .putStringSet("hidden", hidden.toSet()).apply()
            val tabs = visibleTabs()
            if (activeTab !in tabs) activeTab = tabs.first()
            for (i in history.indices) {
                val previous = history[i] as? Destination.Root ?: continue
                if (previous.tab !in tabs) history[i] = Destination.Root(activeTab)
            }
            val old = (navRail ?: bottomNav) ?: return
            val host = old.parent as ViewGroup
            val position = host.indexOfChild(old)
            val params = old.layoutParams
            host.removeView(old)
            navItems.clear()
            val replacement = if (wide) buildNavRail().also { navRail = it }
                else buildBottomNav().also { bottomNav = it }
            host.addView(replacement, position, params)
            updateChrome()
        }
        fun drawRows() {
            list.removeAllViews()
            order.forEachIndexed { index, tab ->
                val actions = row()
                fun move(delta: Int, description: String, rotation: Float) {
                    val target = index + delta
                    val button = UiKit.iconButton(this, R.drawable.ic_chevron_down, description + tab.label,
                        colors.onSurfaceVariant, 44, UiKit.rippleColor(colors)) {
                        java.util.Collections.swap(order, index, target)
                        refreshNavigation()
                        drawRows()
                    }
                    button.rotation = rotation
                    if (car) button.setPadding(dp(4), dp(4), dp(4), dp(4))
                    button.isEnabled = target in order.indices
                    if (!button.isEnabled) button.alpha = 0.25f
                    actions.addView(button)
                }
                move(-1, "上移", 180f)
                move(1, "下移", 0f)
                val toggle = themedSwitch(tab.name !in hidden) { enabled ->
                    if (enabled) hidden.remove(tab.name) else hidden.add(tab.name)
                    refreshNavigation()
                    drawRows()
                }
                toggle.contentDescription = "显示" + tab.label
                toggle.isEnabled = !toggle.isChecked || visibleTabs().size > 1
                actions.addView(toggle)
                val toggleRow: (() -> Unit)? = if (car && toggle.isEnabled) {
                    { toggle.performClick() }
                } else null
                list.addView(settingRow(tab.icon, tab.label, trailing = actions, onClick = toggleRow))
            }
        }
        drawRows()
        body.addView(UiKit.button(this, colors, "恢复默认导航", UiButtonStyle.TEXT) {
            hidden.clear()
            order.clear()
            order.addAll(Tab.entries)
            refreshNavigation()
            drawRows()
        })
    }

    private fun buildAppearanceSettings(body: LinearLayout) {
        body.addView(AppearanceSettingsView(
            this, theme,
            onAccent = { UiThemeLoader.setAccent(this, it); recreate() },
            onAnimations = { UiThemeLoader.setAdvancedAnimations(this, it); recreate() },
            onGlass = { UiThemeLoader.setLiquidGlass(this, it); recreate() },
            onArtworkStyle = {
                UiThemeLoader.setArtworkStyle(this, it)
                vinylSelected = it == ArtworkStyle.VINYL
                recreate()
            },
        ), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(10)
        })
    }

    private fun buildPlaybackCard(): View {
        val card = card()
        val strategy = app.settings.strategy()
        val strategySubtitle = label(getString(R.string.strategy_summary, strategy.title, strategy.description), 12f, colors.onSurfaceVariant, 400, 2, TextUtils.TruncateAt.END)
        val strategyRow = row().apply {
            minimumHeight = dp(64)
            setPadding(dp(4), dp(8), dp(4), dp(8))
            background = clickableBackground(this@MainActivity, Color.TRANSPARENT, 16f, UiKit.rippleColor(colors))
            isClickable = true
            isFocusable = true
            setOnClickListener {
                UiKit.showChoiceSheet(
                    this@MainActivity,
                    colors,
                    "随机策略",
                    ShuffleStrategy.entries.map { it.title to (it == app.settings.strategy()) },
                ) { index ->
                    val chosen = ShuffleStrategy.entries[index]
                    app.settings.setPlayback(chosen, app.settings.shuffle(), app.settings.repeat())
                    strategySubtitle.text = getString(R.string.strategy_summary, chosen.title, chosen.description)
                    if (controller != null) {
                        sendQueueOptions(chosen, app.settings.shuffle())
                    } else {
                        toast("已保存随机策略：${chosen.title}")
                    }
                }
            }
        }
        strategyRow.addView(
            iconBadge(R.drawable.ic_shuffle, colors.surfaceContainerLow, colors.onSurface, 40),
            LinearLayout.LayoutParams(dp(40), dp(40)).apply { rightMargin = dp(12) },
        )
        val strategyTexts = column()
        strategyTexts.addView(label("随机策略", 15f, colors.onSurface, 600))
        strategyTexts.addView(strategySubtitle)
        strategyRow.addView(strategyTexts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        strategyRow.addView(
            ImageView(this).apply {
                setImageResource(R.drawable.ic_chevron_right)
                imageTintList = ColorStateList.valueOf(colors.onSurfaceVariant)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            },
            LinearLayout.LayoutParams(dp(22), dp(22)),
        )
        card.addView(strategyRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8)
        })
        val shuffleSwitch = themedSwitch(app.settings.shuffle()) { checked ->
            val current = app.settings.strategy()
            app.settings.setPlayback(current, checked, app.settings.repeat())
            if (controller != null) sendQueueOptions(current, checked)
        }
        card.addView(settingRow(R.drawable.ic_shuffle, "默认随机播放", "控制当前队列与新队列的随机顺序", shuffleSwitch))
        val reportingSwitch = themedSwitch(app.settings.reporting()) { checked ->
            app.settings.setReporting(checked)
        }
        card.addView(settingRow(R.drawable.ic_refresh, "播放上报", "达到一半或 4 分钟（较小值）后上报一次", reportingSwitch))
        val reportingStatus = label(app.reportingStatus.value, 12f, colors.onSurfaceVariant).apply {
            setPadding(dp(4), 0, dp(4), dp(8))
        }
        reportingStatusView = reportingStatus
        card.addView(reportingStatus)
        card.addView(settingRow(R.drawable.ic_wifi, "音频流", "原始音质 · HTTP Range · 由飞牛音乐直接提供"))
        card.addView(
            label(
                "当前仅使用原始音频流，不提供转码档位。飞牛音乐不支持歌曲评分、专辑收藏，也不提供传统 Subsonic scrobble；播放上报使用飞牛音乐的 track_play 事件。",
                12f,
                colors.onSurfaceVariant,
                400,
                4,
                TextUtils.TruncateAt.END,
            ).apply { setPadding(dp(4), dp(10), dp(4), 0) },
        )
        return card
    }

    private fun buildUpdatesCard(): View {
        val updates = app.updates
        val toggle = themedSwitch(updates.enabled) { updates.enabled = it }.apply {
            id = R.id.app_updates_enabled
            contentDescription = "允许版本更新"
            isEnabled = updates.configured
        }
        val status = label("", 14f, colors.onSurfaceVariant).apply {
            id = R.id.app_update_status
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            setPadding(dp(4), dp(12), dp(4), dp(8))
        }
        val details = label("", 14f).apply { setPadding(dp(4), 0, dp(4), dp(12)) }
        val progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal)
        val check = UiKit.button(this, colors, "检查更新", UiButtonStyle.TONAL) {
            updates.check()
        }.apply {
            id = R.id.check_for_updates
            minHeight = dp(48)
        }
        val action = UiKit.button(this, colors, "下载更新") {
            when (updates.updates.value.status) {
                UpdateStatus.DOWNLOADING -> updates.cancel()
                UpdateStatus.READY -> installUpdate()
                else -> updates.download()
            }
        }.apply { minHeight = dp(48) }

        pageJob = scope.launch {
            updates.updates.collect { state ->
                val phase = state.status
                val release = state.release
                val message = when {
                    !updates.configured -> "此安装包没有匹配的更新源或签名"
                    !updates.enabled -> "版本更新已关闭"
                    else -> when (phase) {
                        UpdateStatus.IDLE -> "只在你点击时检查，不会自动下载或安装"
                        UpdateStatus.DISABLED -> "版本更新已关闭"
                        UpdateStatus.NOT_CONFIGURED -> "未配置更新服务"
                        UpdateStatus.CHECKING -> "正在检查更新…"
                        UpdateStatus.NETWORK_ERROR -> "无法连接更新服务，请检查网络后重试"
                        UpdateStatus.INVALID -> "更新信息异常，请稍后重试"
                        UpdateStatus.EXPIRED -> "更新信息已过期，请稍后重新检查"
                        UpdateStatus.PAUSED -> "更新服务已暂停"
                        UpdateStatus.EMPTY -> "暂无可用发行版"
                        UpdateStatus.CURRENT -> "已是最新版本"
                        UpdateStatus.REVOKED -> "请等待修复版本，当前应用可继续使用"
                        UpdateStatus.INCOMPATIBLE -> "新版需要更高的 Android 版本"
                        UpdateStatus.AVAILABLE -> "发现新版本"
                        UpdateStatus.DOWNLOADING -> "正在下载 ${state.progress}%"
                        UpdateStatus.VERIFYING -> "正在核对安装包和签名…"
                        UpdateStatus.DOWNLOAD_FAILED -> "下载失败，请检查网络和可用空间后重试"
                        UpdateStatus.REJECTED -> "安装包校验失败，文件已删除"
                        UpdateStatus.READY -> "校验通过，安装时需要系统确认"
                    }
                }
                status.text = if (state.revoked) "当前版本已撤回，请尽快升级。\n$message" else message
                details.visibility = if (release == null) View.GONE else View.VISIBLE
                if (release != null) {
                    val size = Formatter.formatFileSize(this@MainActivity, release.fileSize)
                    details.text = getString(
                        R.string.update_details, release.version.name, size, release.date,
                        release.changelog.joinToString("\n") { "• $it" },
                    )
                }
                progress.visibility = if (phase == UpdateStatus.DOWNLOADING) View.VISIBLE else View.GONE
                progress.progress = state.progress
                check.isEnabled = updates.enabled && phase !in listOf(
                    UpdateStatus.CHECKING, UpdateStatus.DOWNLOADING, UpdateStatus.VERIFYING,
                )
                val caption = when (phase) {
                    UpdateStatus.AVAILABLE -> "下载更新"
                    UpdateStatus.DOWNLOADING -> "取消下载"
                    UpdateStatus.DOWNLOAD_FAILED, UpdateStatus.REJECTED -> "重新下载"
                    UpdateStatus.READY -> "安装更新"
                    else -> null
                }
                action.visibility = if (caption == null) View.GONE else View.VISIBLE
                action.text = caption
            }
        }
        return card().apply {
            addView(settingRow(R.drawable.ic_refresh, "允许版本更新", "当前版本 ${updates.current.name}", toggle) {
                if (toggle.isEnabled) toggle.performClick()
            })
            addView(status)
            addView(details)
            addView(progress)
            addView(action, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
            addView(check, LinearLayout.LayoutParams(-1, -2))
        }
    }

    private fun installUpdate() {
        val apk = app.updates.readyFile() ?: return
        try {
            if (!packageManager.canRequestPackageInstalls()) {
                toast("请允许此应用安装更新，返回后再次点击安装")
                startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
                return
            }
            val uri = FileProvider.getUriForFile(this, "$packageName.updates", apk)
            startActivity(Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            })
        } catch (_: Exception) {
            toast("当前设备无法启动安装程序，现有版本仍可使用")
        }
    }

    private fun buildAboutCard(): View {
        val card = card(colors.surfaceContainerLow)
        card.addView(row().apply {
            addView(brandMark(), LinearLayout.LayoutParams(dp(44), dp(44)))
            addView(label(getString(R.string.app_name), 18f, colors.onSurface, 600),
                LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(12) })
        })
        card.addView(infoLine("接口", "飞牛音乐 Web 客户端协议（非官方兼容实现）"))
        card.addView(infoLine("播放", "Media3 / ExoPlayer · 原始音频流"))
        card.addView(
            label(
                "飞牛音乐接口来自当前 Web 客户端协议，并非官方稳定 API；NAS 或飞牛系统升级后可能需要更新路径与签名常量。当前不包含离线下载、均衡器、多账号同时播放与转码音质。",
                12f,
                colors.onSurfaceVariant,
                400,
                5,
                TextUtils.TruncateAt.END,
            ).apply { setPadding(dp(4), dp(10), dp(4), 0) },
        )
        return card
    }

    private fun observeReporting() {
        scope.launch {
            app.reportingStatus.collect { status ->
                reportingStatusView?.text = status
            }
        }
    }

    private fun renderNowPlaying() {
        val song = currentSong()
        if (song == null) {
            contentHost.addView(
                pageWithTopBar(
                    topBar("正在播放", null, { navigateBack() }),
                    emptyBox(R.drawable.ic_music_note, "当前没有播放中的歌曲", "从首页或资料库选择一首歌曲开始播放。", "去首页") {
                        navigateRoot(Tab.HOME)
                    },
                ),
            )
            return
        }
        val view = NowPlayingView(this, vinylSelected, theme.advancedAnimations, ::playerAction)
        nowPlaying = view
        view.showLyrics(portraitLyrics)
        view.lyrics.fontScale = lyricScale
        view.lyrics.onOptions = ::showLyricOptions
        view.lyrics.onSeek = ::seekToPosition
        view.progress.onSeek = { fraction, finished ->
            val duration = currentDuration()
            if (duration > 0) {
                val position = (duration * fraction).toLong()
                view.previewPosition(position)
                if (finished) seekToPosition(position)
            }
        }
        if (playerOverlay) {
            view.background = NowPlayingView.backdrop()
            layers.addView(view)
        } else contentHost.addView(view)
        if (theme.advancedAnimations && ValueAnimator.areAnimatorsEnabled()) {
            view.translationY = layers.height.toFloat()
            view.animate().translationY(0f).setDuration(280).setInterpolator(android.view.animation.DecelerateInterpolator()).start()
        }
        refreshPlayerUi()
    }

    private fun playerAction(action: Action) {
        when (action) {
            Action.BACK -> navigateBack()
            Action.QUEUE -> showQueueDrawer(Gravity.START)
            Action.ALBUM -> currentSong()?.albumId?.takeIf { it.isNotBlank() }
                ?.let { navigate(Destination.AlbumPage(it)) } ?: toast("当前歌曲没有专辑信息")
            Action.MORE -> currentSong()?.let { song ->
                integration.songActions(
                    song,
                    playInContext = { controller?.seekTo(0L); controller?.play() },
                    extraActions = listOf(
                        ActionItem(R.drawable.ic_shuffle, "随机播放", onClick = ::showShuffleOptions),
                        ActionItem(R.drawable.ic_album, "查看专辑") { playerAction(Action.ALBUM) },
                    ),
                    onChanged = ::refreshPlayerUi,
                )
            }
            Action.REPEAT -> cycleRepeat()
            Action.SHUFFLE -> showShuffleOptions()
            Action.PREVIOUS -> controller?.seekToPrevious()
            Action.PLAY -> togglePlayback()
            Action.NEXT -> controller?.seekToNext()
            Action.RETRY -> {
                controller?.prepare()
                controller?.play()
            }
        }
    }

    private fun showShuffleOptions() {
        val player = controller ?: run {
            toast("播放服务尚未连接")
            return
        }
        val current = ShuffleStrategy.fromKey(player.sessionExtras.getString("queue_strategy"))
        val enabled = player.sessionExtras.getBoolean("queue_shuffle")
        val actions = mutableListOf(
            ActionItem(
                if (enabled) R.drawable.ic_close else R.drawable.ic_shuffle,
                if (enabled) "关闭随机播放" else "开启随机播放",
            ) { sendQueueOptions(current, !enabled) },
            ActionItem(R.drawable.ic_refresh, "重新洗牌") { sendQueueOptions(current, true) },
        )
        ShuffleStrategy.entries.forEach { strategy ->
            actions += ActionItem(
                R.drawable.ic_shuffle,
                "${strategy.title} · ${strategy.description}",
                selected = enabled && strategy == current,
            ) {
                sendQueueOptions(strategy, true)
            }
        }
        UiKit.showActionSheet(
            this,
            colors,
            "随机播放",
            "当前策略：${current.title} · ${if (enabled) "已开启" else "已关闭"}",
            actions,
        )
    }

    private fun sendQueueOptions(strategy: ShuffleStrategy, shuffle: Boolean) {
        app.settings.setPlayback(strategy, shuffle, controller?.repeatMode ?: app.settings.repeat())
        queueClient.send(
            "options",
            Bundle().apply {
                putString("strategy", strategy.name)
                putBoolean("shuffle", shuffle)
            },
        )
    }

    private fun cycleRepeat() {
        val player = controller ?: return
        player.repeatMode = when (player.repeatMode) {
            Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
            Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
            else -> Player.REPEAT_MODE_OFF
        }
        refreshPlayerUi()
    }

    private fun loadLyrics(song: Song, force: Boolean = false) {
        val lyrics = nowPlaying?.lyrics ?: return
        val generation = app.vault.generation
        lyricsSongKey = "$generation:${song.id}"
        lyricsTracks = emptyList()
        lyricsTrackIndex = 0
        lyrics.showMessage("正在加载歌词…")
        lyricsJob?.cancel()
        val token = pageToken
        lyricsJob = scope.launch {
            try {
                val result = app.lyrics.load(song, force)
                if (generation != app.vault.generation || token != pageToken || currentSong()?.id != song.id) return@launch
                lyricsTracks = result
                renderLyricsLines()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (generation != app.vault.generation || token != pageToken || currentSong()?.id != song.id) return@launch
                lyrics.showMessage("歌词读取失败，点击重试") { loadLyrics(song, force = true) }
            }
        }
    }

    private fun renderLyricsLines() {
        val lyrics = nowPlaying?.lyrics ?: return
        val track = lyricsTracks.getOrNull(lyricsTrackIndex)
        if (track == null || track.lines.isEmpty()) {
            lyrics.showMessage("暂无歌词")
        } else {
            lyrics.setTrack(track)
            lyrics.updatePosition(controller?.currentPosition ?: 0L)
        }
    }

    private fun showLyricOptions() {
        val actions = mutableListOf<ActionItem>()
        if (lyricsTracks.size > 1) {
            actions += ActionItem(R.drawable.ic_subtitles, "歌词版本", onClick = ::showLyricVersions)
        }
        listOf("小号" to 0.85f, "标准" to 1f, "大号" to 1.2f).forEach { (name, scale) ->
            actions += ActionItem(R.drawable.ic_lyric_text, name, selected = lyricScale == scale) {
                lyricScale = scale
                nowPlaying?.lyrics?.fontScale = scale
            }
        }
        UiKit.showActionSheet(this, colors, "歌词设置", actions = actions)
    }

    private fun showLyricVersions() {
        if (lyricsTracks.size <= 1) return
        UiKit.showChoiceSheet(
            this,
            colors,
            "歌词版本",
            lyricsTracks.mapIndexed { index, track -> track.language to (index == lyricsTrackIndex) },
        ) { index ->
            lyricsTrackIndex = index
            renderLyricsLines()
        }
    }

    private fun showQueueDrawer(edge: Int) {
        if (queueDrawer?.dialog?.isShowing == true) return
        hideSearchKeyboard()
        queueDrawer = QueueDrawer().also { it.show(edge) }
    }

    private inner class QueueDrawer {
        val dialog = UiKit.dialog(this@MainActivity)
        private val clear = UiKit.button(this@MainActivity, colors, "清空", UiButtonStyle.TEXT, onClick = ::confirmClearQueue)
        private val info = label("", 12f, colors.onSurfaceVariant, 400, 3, TextUtils.TruncateAt.END).apply {
            setPadding(dp(8), dp(2), dp(8), dp(10))
        }
        private val list = ListView(this@MainActivity).apply {
            divider = null
            itemsCanFocus = true
            setPadding(0, dp(4), 0, 0)
        }
        private var items = emptyList<MediaItem>()
        private val adapter = object : BaseAdapter() {
            override fun getCount() = items.size
            override fun getItem(position: Int) = items[position]
            override fun getItemId(position: Int) = position.toLong()

            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val item = getItem(position)
                val key = item.mediaMetadata.extras?.getString("entry_key") ?: "legacy:$position"
                val row = convertView?.takeIf { it.tag == position && it.getTag(R.id.row_song_id) == key } ?: run {
                    val song = Song.fromMediaItem(item)
                    songRow(
                        song,
                        onClick = { jumpToQueueItem(key) },
                        onMore = { showQueueItemActions(position, items.size, key, song) },
                        rowKey = key,
                    ).apply { tag = position }
                }
                updateSongRowPlayback(row, position == controller?.currentMediaItemIndex, controller?.isPlaying == true)
                return row
            }
        }

        fun show(edge: Int) {
            val panel = UiKit.panel(this@MainActivity, colors).apply {
                setPadding(dp(12), dp(12), dp(12), dp(12))
            }
            val header = row().apply {
                setPadding(dp(8), 0, 0, 0)
                addView(label("播放列表", 18f, colors.onSurface, 700), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(clear)
                addView(UiKit.iconButton(this@MainActivity, R.drawable.ic_close, "收起播放列表",
                    colors.onSurfaceVariant, 44, UiKit.rippleColor(colors), dialog::dismiss))
            }
            panel.addView(header)
            panel.addView(info)
            val empty = emptyBox(R.drawable.ic_queue_music, "播放列表为空", "从首页、资料库或搜索中选择歌曲开始播放。", "浏览资料库") {
                dialog.dismiss()
                navigate(Destination.LibraryPage)
            }
            panel.addView(empty, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            panel.addView(list, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            list.emptyView = empty
            list.adapter = adapter
            refreshItems()

            dialog.setContentView(panel)
            dialog.setOnDismissListener { if (queueDrawer === this) queueDrawer = null }
            dialog.window?.apply {
                setGravity(edge)
                setLayout(minOf(dp(480), resources.displayMetrics.widthPixels - dp(24)), ViewGroup.LayoutParams.MATCH_PARENT)
                val leftEdge = if (root.layoutDirection == View.LAYOUT_DIRECTION_RTL) Gravity.END else Gravity.START
                setWindowAnimations(when {
                    !theme.advancedAnimations || !ValueAnimator.areAnimatorsEnabled() -> 0
                    edge == leftEdge -> R.style.QueueDrawerLeft
                    else -> R.style.QueueDrawerRight
                })
            }
            dialog.show()
        }

        fun refreshItems() {
            val player = controller
            val wasEmpty = items.isEmpty()
            items = if (player == null) emptyList() else List(player.mediaItemCount, player::getMediaItemAt)
            clear.visibility = if (items.isEmpty()) View.GONE else View.VISIBLE
            updateInfo(player?.sessionExtras ?: Bundle.EMPTY)
            adapter.notifyDataSetChanged()
            if (wasEmpty && player != null && items.isNotEmpty()) {
                list.setSelection((player.currentMediaItemIndex - 1).coerceAtLeast(0))
            }
        }

        fun updateInfo(extras: Bundle) {
            val text = listOfNotNull(extras.getString("queue_scope"), extras.getString("queue_note"))
                .filter { it.isNotBlank() }.joinToString("\n")
            info.visibility = if (items.isEmpty() || text.isEmpty()) View.GONE else View.VISIBLE
            if (info.text != text) info.text = text
        }

        fun refreshPlayback() {
            val player = controller ?: return
            for (i in 0 until list.childCount) {
                val active = list.firstVisiblePosition + i == player.currentMediaItemIndex
                updateSongRowPlayback(list.getChildAt(i), active, player.isPlaying)
            }
        }
    }

    private fun jumpToQueueItem(key: String) {
        queueClient.send("jump", Bundle().apply { putString("key", key) })
    }

    private fun showQueueItemActions(index: Int, total: Int, key: String, song: Song) {
        val actions = mutableListOf<ActionItem>()
        if (index > 0) {
            actions += ActionItem(R.drawable.ic_chevron_down, "上移") {
                queueClient.send("move", Bundle().apply {
                    putString("key", key)
                    putInt("delta", -1)
                })
            }
        }
        if (index < total - 1) {
            actions += ActionItem(R.drawable.ic_chevron_right, "下移") {
                queueClient.send("move", Bundle().apply {
                    putString("key", key)
                    putInt("delta", 1)
                })
            }
        }
        actions += ActionItem(R.drawable.ic_delete, "从队列移除") {
            queueClient.send("remove", Bundle().apply { putString("key", key) })
        }
        integration.songActions(
            song,
            playInContext = { jumpToQueueItem(key) },
            extraActions = actions,
            onChanged = ::refreshPlayerUi,
        )
    }

    private fun confirmClearQueue() {
        UiKit.showConfirmDialog(
            this,
            colors,
            "清空播放队列？",
            "会停止播放并清除当前恢复队列，此操作无法撤销。",
            "清空",
        ) {
            queueClient.send("clear")
        }
    }

    @Deprecated("Legacy back support for Android 9")
    override fun onBackPressed() = navigateBack()

    override fun onDestroy() {
        destroying = true
        releaseController()
        integration.accountChanged()
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "FeiniuMusicGo"
        private const val PAGE_SIZE = QueueCursor.PAGE_SIZE
    }
}
