package dev.feiniumusicgo.data

import android.content.Context

internal data class AppVersion(val code: Long, val name: String)

internal fun interface AppUpdateApi {
    suspend fun latestVersion(current: AppVersion): AppVersion
}

internal sealed interface UpdateResult {
    data object Disabled : UpdateResult
    data object NotConfigured : UpdateResult
    data object UpToDate : UpdateResult
    data class Available(val version: AppVersion) : UpdateResult
}

internal class AppUpdates(context: Context, private val api: AppUpdateApi? = null) {
    private val prefs = context.getSharedPreferences("app_updates", Context.MODE_PRIVATE)
    var enabled: Boolean
        get() = prefs.getBoolean("enabled", true)
        set(value) { prefs.edit().putBoolean("enabled", value).apply() }

    val current = context.packageManager.getPackageInfo(context.packageName, 0).let {
        AppVersion(it.longVersionCode, it.versionName ?: it.longVersionCode.toString())
    }

    suspend fun check() = checkForUpdate(enabled, current, api)
}

internal suspend fun checkForUpdate(enabled: Boolean, current: AppVersion, api: AppUpdateApi?): UpdateResult {
    if (!enabled) return UpdateResult.Disabled
    if (api == null) return UpdateResult.NotConfigured
    val latest = api.latestVersion(current)
    return if (latest.code > current.code) UpdateResult.Available(latest) else UpdateResult.UpToDate
}
