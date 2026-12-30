package dev.feiniumusicgo

import android.app.Application
import dev.feiniumusicgo.data.AppUpdates
import dev.feiniumusicgo.data.CredentialVault
import dev.feiniumusicgo.data.CoverRepository
import dev.feiniumusicgo.data.FeiniuApi
import dev.feiniumusicgo.data.FeiniuSession
import dev.feiniumusicgo.data.QueueStore
import dev.feiniumusicgo.data.AccountSettings
import dev.feiniumusicgo.data.LibraryRepository
import dev.feiniumusicgo.data.LyricsRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class MusicApp : Application() {
    val vault by lazy { CredentialVault(this) }
    val queueStore by lazy { QueueStore(this) }
    val cachePolicy by lazy { dev.feiniumusicgo.data.CachePolicy(this) }
    val libraryCache by lazy { dev.feiniumusicgo.data.LibraryCache(this, cachePolicy) }
    val api by lazy { FeiniuApi(vault, libraryCache) }
    val covers by lazy { CoverRepository(api) }
    val settings by lazy { AccountSettings(this, vault) }
    internal val updates by lazy { AppUpdates(this) }
    val library by lazy { LibraryRepository(api, vault) }
    val lyrics by lazy { LyricsRepository(api, vault) }
    val reportingStatus = MutableStateFlow("播放上报已关闭")
    @Volatile var session: FeiniuSession? = null
    private val restoreLock = Mutex()

    // A car can bind before MainActivity, or at the same time as a cold launch.
    suspend fun ensureSession(): FeiniuSession? = restoreLock.withLock {
        if (api.isAuthenticated() && session != null) session
        else api.restoreSession().also { session = it }
    }
    var beforeAccountChange: (suspend () -> Unit)? = null
    var afterAccountChange: (() -> Unit)? = null

    fun resetAccountState() {
        library.clear(); covers.clear()
        afterAccountChange?.invoke()
    }

    fun logout() {
        api.logout()
        session = null
        resetAccountState()
    }
}
