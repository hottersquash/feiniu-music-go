package dev.feiniumusicgo.data

import android.content.Context
import android.util.AtomicFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest

enum class CacheType(val title: String, val defaultMb: Int, val defaultMinutes: Int) {
    METADATA("元数据与封面", 64, 1440),
    LISTS("列表数据", 32, 5),
    AUDIO("歌曲", 512, 43200),
}

class CachePolicy(context: Context) {
    private val prefs = context.getSharedPreferences("cache_policy", Context.MODE_PRIVATE)
    fun enabled(type: CacheType) = prefs.getBoolean(type.name, true)
    fun mb(type: CacheType) = prefs.getInt("${type}_mb", type.defaultMb)
    fun minutes(type: CacheType) = prefs.getInt("${type}_minutes", type.defaultMinutes)
    fun limit(type: CacheType) = if (enabled(type)) mb(type) * 1048576L else 0L
    fun ttl(type: CacheType) = minutes(type) * 60000L
    fun update(type: CacheType, enabled: Boolean = enabled(type), size: Int = mb(type), life: Int = minutes(type)) {
        prefs.edit().putBoolean(type.name, enabled).putInt("${type}_mb", size)
            .putInt("${type}_minutes", life).apply()
    }
}

// The filename stores the insertion time. Last modification tracks access independently for LRU.
class LibraryCache(context: Context, val policy: CachePolicy) {
    private val root = File(context.cacheDir, "music-responses")
    private val lock = Any()
    private var revision = 0L
    private data class Entry(val file: File, val size: Long, val created: Long)
    private val indices = mutableMapOf<CacheType, LinkedHashMap<String, Entry>>()

    private fun files(type: CacheType) = indices.getOrPut(type) {
        val dir = File(root, type.name)
        dir.mkdirs()
        val result = LinkedHashMap<String, Entry>(32, 0.75f, true)
        for (file in dir.listFiles().orEmpty().sortedBy { it.lastModified() }) {
            val created = file.extension.toLongOrNull() ?: continue
            val previous = result.put(file.nameWithoutExtension, Entry(file, file.length(), created))
            previous?.file?.delete()
        }
        result
    }

    private fun trim(type: CacheType): Long {
        val entries = files(type)
        val now = System.currentTimeMillis()
        val ttl = policy.ttl(type)
        val budget = policy.limit(type)
        var size = 0L
        entries.values.removeAll { entry ->
            if (now - entry.created !in 0 until ttl) {
                entry.file.delete()
                true
            } else {
                size += entry.size
                false
            }
        }
        val oldest = entries.values.iterator()
        while (size > budget && oldest.hasNext()) {
            val entry = oldest.next()
            size -= entry.size
            entry.file.delete()
            oldest.remove()
        }
        return size
    }

    suspend fun maintain(type: CacheType, clear: Boolean = false) = withContext(Dispatchers.IO) {
        synchronized(lock) {
            if (clear || !policy.enabled(type)) {
                revision++
                files(type).values.forEach { it.file.delete() }
                files(type).clear()
            }
            trim(type)
        }
    }

    suspend fun invalidate(vararg groups: String) = withContext(Dispatchers.IO) {
        synchronized(lock) {
            revision++
            for (type in listOf(CacheType.LISTS, CacheType.METADATA)) {
                files(type).entries.removeAll { (key, entry) ->
                    (key.substringBefore('-') in groups).also { if (it) entry.file.delete() }
                }
            }
        }
    }

    suspend fun load(type: CacheType, group: String, key: String, fresh: Boolean = false,
                     fetch: suspend () -> ByteArray): ByteArray = withContext(Dispatchers.IO) {
        if (!policy.enabled(type)) return@withContext fetch()
        val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray())
        val name = group + "-" + android.util.Base64.encodeToString(digest, android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP)
        val version = synchronized(lock) {
            val entry = files(type)[name]
            if (!fresh && entry != null && System.currentTimeMillis() - entry.created in 0 until policy.ttl(type)) {
                val file = entry.file
                val cached = runCatching { file.readBytes() }.getOrNull()
                if (cached != null && cached.isNotEmpty()) {
                    file.setLastModified(System.currentTimeMillis())
                    return@withContext cached
                }
            }
            revision
        }
        val bytes = fetch()
        synchronized(lock) {
            if (version == revision && bytes.isNotEmpty() && bytes.size <= policy.limit(type)) {
                val entries = files(type)
                val now = System.currentTimeMillis()
                val file = File(root, "${type.name}/$name.$now")
                val atomic = AtomicFile(file)
                try {
                    val stream = atomic.startWrite()
                    try {
                        stream.write(bytes)
                        atomic.finishWrite(stream)
                    } catch (error: java.io.IOException) {
                        atomic.failWrite(stream)
                        throw error
                    }
                    entries.put(name, Entry(file, bytes.size.toLong(), now))?.file?.takeIf { it != file }?.delete()
                    trim(type)
                } catch (_: java.io.IOException) {
                    // A full or unavailable cache must not prevent browsing.
                }
            }
        }
        bytes
    }
}
