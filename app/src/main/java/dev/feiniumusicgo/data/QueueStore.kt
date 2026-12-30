package dev.feiniumusicgo.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

// Local metadata only; never serialize a stream URL, a token or a password.
class QueueStore(context: Context) {
    private val preferences = context.getSharedPreferences("playback", Context.MODE_PRIVATE)

    fun load(accountId: String): PlaybackSnapshot? {
        val encoded = preferences.getString("queue", null) ?: return null
        return runCatching {
            val json = JSONObject(encoded)
            if (json.optString("account_id") != accountId) return@runCatching null
            val array = json.getJSONArray("songs")
            val songs = (0 until array.length()).map { Song.fromJson(array.getJSONObject(it)) }
            fun strings(name: String): List<String> = json.optJSONArray(name)?.let { values ->
                (0 until values.length()).map { values.getString(it) }
            }.orEmpty()
            val keys = strings("entry_keys").takeIf { it.size == songs.size && it.distinct().size == it.size && it.none(String::isBlank) }
                ?: songs.map { UUID.randomUUID().toString() }
            val previousArray = json.optJSONArray("previous_songs") ?: JSONArray()
            val previousSongs = (0 until previousArray.length()).map { Song.fromJson(previousArray.getJSONObject(it)) }
            val previousKeys = strings("previous_keys")
            val previousBase = strings("previous_base")
            val validPrevious = previousSongs.isNotEmpty() && previousKeys.size == previousSongs.size &&
                previousKeys.distinct().size == previousKeys.size && previousBase.toSet() == previousKeys.toSet() &&
                previousBase.size == previousKeys.size && previousKeys.last() in keys
            val canonicalKeys = if (validPrevious) keys.filter { it != previousKeys.last() } else keys
            val base = strings("base_keys").takeIf { it.size == canonicalKeys.size && it.toSet() == canonicalKeys.toSet() } ?: canonicalKeys
            if (songs.isEmpty()) null else PlaybackSnapshot(songs, json.optInt("index").coerceIn(songs.indices),
                json.optLong("position").coerceAtLeast(0), json.optBoolean("shuffle"), json.optInt("repeat").coerceIn(0, 2),
                keys, base, strings("pinned_keys").filter { it in keys }.distinct(), json.optString("strategy", "UNIFORM"),
                json.optString("scope", "恢复的队列"), json.optBoolean("next_round_prepared") && validPrevious, json.optInt("round", 1).coerceAtLeast(1),
                if (validPrevious) previousSongs else emptyList(), if (validPrevious) previousKeys else emptyList(),
                if (validPrevious) previousBase else emptyList(),
                json.optJSONObject("cursor")?.let(QueueCursor::fromJson))
        }.getOrNull()
    }

    fun save(snapshot: PlaybackSnapshot, accountId: String) {
        val songs = JSONArray().apply { snapshot.songs.forEach { put(it.toJson()) } }
        val json = JSONObject().put("songs", songs).put("index", snapshot.index).put("position", snapshot.positionMs)
            .put("shuffle", snapshot.shuffle).put("repeat", snapshot.repeat)
            .put("account_id", accountId)
            .put("version", 2).put("entry_keys", JSONArray(snapshot.entryKeys)).put("base_keys", JSONArray(snapshot.baseKeys))
            .put("pinned_keys", JSONArray(snapshot.pinnedKeys)).put("strategy", snapshot.strategy).put("scope", snapshot.scope)
            .put("next_round_prepared", snapshot.nextRoundPrepared).put("round", snapshot.round)
            .put("previous_songs", JSONArray().apply { snapshot.previousSongs.forEach { put(it.toJson()) } })
            .put("previous_keys", JSONArray(snapshot.previousKeys)).put("previous_base", JSONArray(snapshot.previousBase))
            .put("cursor", snapshot.cursor?.toJson())
        preferences.edit().putString("queue", json.toString()).apply()
    }

    fun clear() { preferences.edit().clear().commit() }
}
