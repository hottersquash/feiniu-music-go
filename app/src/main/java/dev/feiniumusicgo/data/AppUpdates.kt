package dev.feiniumusicgo.data

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import dev.feiniumusicgo.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.ResponseBody
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

// Owned by MusicApp. Activities observe this state only while the update page is open.
internal class AppUpdates(context: Context) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("app_updates", Context.MODE_PRIVATE)
    private val installed = app.packageManager.getPackageInfo(app.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
    val current = AppVersion(installed.longVersionCode, installed.versionName.orEmpty())
    val configured = BuildConfig.UPDATE_URL.isNotEmpty() && installed.signerSha256() == BuildConfig.UPDATE_CERT_SHA256
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val state = MutableStateFlow(UpdateState(UpdateStatus.IDLE))
    val updates = state.asStateFlow()
    private var task: Job? = null

    // Deliberately independent of the NAS session, its cookies and authentication headers.
    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .followSslRedirects(false)
        .build()
    private val directory = File(app.cacheDir, "updates")
    private fun file(release: Release) = File(directory, "${release.sha256}.apk")
    private fun now() = System.currentTimeMillis() / 1000

    var enabled: Boolean
        get() = configured && prefs.getBoolean("enabled", true)
        set(value) {
            prefs.edit().putBoolean("enabled", value).apply()
            if (!value) stop()
            state.value = UpdateState(if (value) UpdateStatus.IDLE else UpdateStatus.DISABLED)
        }

    private fun stop() {
        task?.cancel()
        client.dispatcher.cancelAll()
    }

    private fun <T> fetch(url: String, seconds: Long, read: (ResponseBody) -> T): T {
        val call = client.newCall(Request.Builder().url(url).header("Cache-Control", "no-cache").build())
        call.timeout().timeout(seconds, TimeUnit.SECONDS)
        return call.execute().use {
            if (it.code != 200 || !it.request.url.isHttps) throw IOException()
            read(it.body ?: throw IOException())
        }
    }

    private fun fetchManifest() = fetch(BuildConfig.UPDATE_URL, 20) { body ->
        val source = body.source()
        require(!source.request(65_537))
        parseUpdate(source.readUtf8(), current, Build.VERSION.SDK_INT, now())
    }

    fun check() {
        if (task?.isActive == true) return
        if (!enabled) {
            state.value = UpdateState(if (configured) UpdateStatus.DISABLED else UpdateStatus.NOT_CONFIGURED)
            return
        }
        state.value = UpdateState(UpdateStatus.CHECKING)
        task = scope.launch {
            val result = try {
                withContext(Dispatchers.IO) { checkForUpdate(enabled, ::fetchManifest) }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: IOException) {
                UpdateState(UpdateStatus.NETWORK_ERROR)
            } catch (_: Exception) {
                UpdateState(UpdateStatus.INVALID)
            }
            ensureActive()
            state.value = result
        }
    }

    fun cancel() {
        val previous = state.value
        if (previous.status != UpdateStatus.DOWNLOADING) return
        stop()
        state.value = previous.copy(status = UpdateStatus.AVAILABLE, progress = 0)
    }

    private fun verify(file: File, release: Release) {
        val info = app.packageManager.getPackageArchiveInfo(file.path, PackageManager.GET_SIGNING_CERTIFICATES)
            ?: throw InvalidUpdatePackage()
        verifyIdentity(
            release, app.packageName, BuildConfig.UPDATE_CERT_SHA256, info.packageName,
            AppVersion(info.longVersionCode, info.versionName.orEmpty()), info.applicationInfo?.minSdkVersion,
            info.signerSha256(),
        )
    }

    fun download() {
        val offer = state.value
        val release = offer.release ?: return
        if (!enabled || task?.isActive == true || offer.status !in setOf(
                UpdateStatus.AVAILABLE, UpdateStatus.DOWNLOAD_FAILED, UpdateStatus.REJECTED,
            )) return
        if (now() >= offer.expiresAt) {
            state.value = UpdateState(UpdateStatus.EXPIRED)
            return
        }
        val start = offer.copy(status = UpdateStatus.DOWNLOADING, progress = 0)
        state.value = start
        task = scope.launch {
            val result = try {
                withContext(Dispatchers.IO) {
                    directory.mkdirs()
                    directory.listFiles()?.filter { it.extension == "apk" }?.forEach { it.delete() }
                    val temp = File.createTempFile("download-", ".apk", directory)
                    try {
                        fetch(release.url, 900) { body ->
                            val length = body.contentLength()
                            if (length >= 0 && length != release.fileSize) throw InvalidUpdatePackage()
                            temp.outputStream().use { output ->
                                copyVerified(body.byteStream(), output, release) { percent ->
                                    ensureActive()
                                    val previous = state.value
                                    if (previous.status == UpdateStatus.DOWNLOADING && previous.progress != percent) {
                                        state.compareAndSet(previous, start.copy(progress = percent))
                                    }
                                }
                            }
                        }
                        ensureActive()
                        withContext(Dispatchers.Main.immediate) {
                            state.value = start.copy(status = UpdateStatus.VERIFYING, progress = 100)
                        }
                        verify(temp, release)
                        ensureActive()
                        if (!temp.renameTo(file(release))) throw IOException()
                    } finally {
                        temp.delete()
                    }
                }
                offer.copy(status = UpdateStatus.READY, progress = 100)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: IOException) {
                offer.copy(status = UpdateStatus.DOWNLOAD_FAILED)
            } catch (_: Exception) {
                offer.copy(status = UpdateStatus.REJECTED)
            }
            ensureActive()
            state.value = result
        }
    }

    fun readyFile(): File? {
        val ready = state.value
        val release = ready.release ?: return null
        if (!enabled || ready.status != UpdateStatus.READY) return null
        val apk = file(release)
        if (now() >= ready.expiresAt) {
            state.value = UpdateState(UpdateStatus.EXPIRED)
        } else if (apk.length() != release.fileSize) {
            apk.delete()
            state.value = ready.copy(status = UpdateStatus.REJECTED)
        } else {
            return apk
        }
        return null
    }
}
