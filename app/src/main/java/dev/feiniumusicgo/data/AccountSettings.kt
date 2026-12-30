package dev.feiniumusicgo.data

import android.content.Context
import dev.feiniumusicgo.playback.ShuffleStrategy
import org.json.JSONArray

enum class StreamQuality(val title: String, val format: String?, val bitrate: Int?) {
    RAW("原音 · 禁用转码", "raw", null),
    SERVER("服务器默认 · 跟随服务端播放器设置", null, null),
    MP3("MP3 · 最高 192 kbps", "mp3", 192),
    OPUS("Opus · 最高 96 kbps", "opus", 96),
    ECONOMY("省流 · 最高 64 kbps / 服务端格式", null, 64);

    companion object {
        // 飞牛音乐当前统一使用原始音频流；旧账号的转码档位不迁移。
        fun fromKey(key: String) = RAW
    }
}

// Uses the existing private preferences approach; no database or credentials are stored here.
class AccountSettings(context: Context, private val vault: CredentialVault) {
    private val prefs = context.getSharedPreferences("account_settings", Context.MODE_PRIVATE)
    private val listeners = mutableSetOf<() -> Unit>()
    fun quality(): StreamQuality = StreamQuality.RAW
    fun setQuality(value: StreamQuality) { prefs.edit().putString(key("quality"), value.name).apply() }
    fun reporting(): Boolean = prefs.getBoolean(key("reporting"), false)
    fun strategy(): ShuffleStrategy = ShuffleStrategy.fromKey(prefs.getString(key("strategy"), null))
    fun shuffle(): Boolean = prefs.getBoolean(key("shuffle"), false)
    fun repeat(): Int = prefs.getInt(key("repeat"), 0).coerceIn(0, 2)
    fun setPlayback(strategy: ShuffleStrategy, shuffle: Boolean, repeat: Int) {
        prefs.edit().putString(key("strategy"), strategy.name).putBoolean(key("shuffle"), shuffle)
            .putInt(key("repeat"), repeat.coerceIn(0, 2)).apply()
    }
    fun recent(): List<String> = runCatching {
        val array = JSONArray(prefs.getString(key("recent"), "[]"))
        (0 until array.length()).map { array.getString(it) }.take(50)
    }.getOrDefault(emptyList())
    fun recordPlayed(id: String) {
        val recent = (listOf(id) + recent().filter { it != id }).take(50)
        prefs.edit().putString(key("recent"), JSONArray(recent).toString()).apply()
    }
    fun setReporting(value: Boolean) {
        prefs.edit().putBoolean(key("reporting"), value).apply()
        listeners.toList().forEach { it() }
    }
    fun addListener(listener: () -> Unit) { listeners.add(listener) }
    fun removeListener(listener: () -> Unit) { listeners.remove(listener) }
    fun clearCurrent() {
        prefs.edit().remove(key("quality")).remove(key("reporting")).remove(key("strategy"))
            .remove(key("shuffle")).remove(key("repeat")).remove(key("recent")).apply()
    }
    private fun key(name: String) = "${vault.load()?.accountId ?: "none"}:$name"
}
