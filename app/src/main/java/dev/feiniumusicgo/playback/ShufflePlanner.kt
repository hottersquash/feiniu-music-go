package dev.feiniumusicgo.playback

import dev.feiniumusicgo.data.Song
import kotlin.math.ln
import kotlin.math.sqrt
import kotlin.random.Random

enum class ShuffleStrategy(val title: String, val description: String) {
    UNIFORM("均匀洗牌", "无偏置洗牌，每轮每个队列条目一次"),
    ARTIST("艺人打散", "随机选择不同主艺人，尽量避免相邻同艺人"),
    LESS_PLAYED("少播优先", "服务端播放次数越少，随机靠前概率越高；未知次数采用中性权重"),
    FAVORITE("收藏加权", "已收藏条目的靠前权重为普通条目的 3 倍；普通歌曲仍有机会"),
    AVOID_RECENT("近期避让", "本账号本机最近实际播放的 50 首尽量后置，候选不足时自动放宽");
    companion object { fun fromKey(key: String?) = entries.firstOrNull { it.name == key } ?: UNIFORM }
}

data class QueueEntry(val key: String, val song: Song)
data class PlannedOrder(val entries: List<QueueEntry>, val note: String)

// Pure bounded planning on Dispatchers.Default. Identity is a queue occurrence, never a song ID.
object ShufflePlanner {
    const val MAX_QUEUE = 300

    fun order(entries: List<QueueEntry>, strategy: ShuffleStrategy, recent: List<String>,
              preceding: Song? = null, random: Random = Random.Default): PlannedOrder {
        if (entries.isEmpty()) return PlannedOrder(emptyList(), "没有待排条目")
        var note = "每轮每条目一次；只调整未来顺序"
        val result = when (strategy) {
            ShuffleStrategy.UNIFORM -> fisherYates(entries, random)
            ShuffleStrategy.ARTIST -> {
                fun artist(entry: QueueEntry): String = entry.song.artistId.takeIf { it.isNotBlank() }?.let { "id:$it" }
                    ?: entry.song.artist.trim().lowercase(java.util.Locale.ROOT)
                        .takeIf { it.isNotEmpty() && it !in setOf("未知艺术家", "未知艺人", "unknown artist", "[unknown artist]", "unknown") }
                        ?.let { "name:$it" } ?: "unknown:${entry.key}"
                val groups = entries.groupBy(::artist).mapValues { fisherYates(it.value, random).toMutableList() }.toMutableMap()
                var last = preceding?.let { artist(QueueEntry("preceding", it)) }
                val output = ArrayList<QueueEntry>(entries.size)
                var remaining = entries.size
                while (groups.isNotEmpty()) {
                    val eligible = groups.keys.filter { it != last }.ifEmpty { groups.keys.toList() }
                    // A group holding more than half of the remaining entries must go now, or a
                    // same-artist neighbour becomes unavoidable later. Otherwise pick a group with
                    // probability proportional to its remaining entries (each eligible entry equally
                    // likely), so artists spread over the whole round. One entry per step, no retries.
                    val forced = eligible.firstOrNull { 2 * groups.getValue(it).size > remaining }
                    val key = forced ?: run {
                        var ticket = random.nextInt(eligible.sumOf { groups.getValue(it).size })
                        eligible.first { candidate -> ticket -= groups.getValue(candidate).size; ticket < 0 }
                    }
                    val group = groups.getValue(key)
                    output.add(group.removeAt(group.lastIndex)); last = key; remaining--
                    if (group.isEmpty()) groups.remove(key)
                }
                note = "按剩余条目数随机选择不同主艺人；某艺人超过剩余一半时先排它以免被迫相邻；未知艺人按独立条目降级"
                output
            }
            ShuffleStrategy.LESS_PLAYED -> {
                val known = entries.mapNotNull { it.song.playCount }.sorted()
                val fallback = known.getOrNull(known.size / 2) ?: 0L
                note = if (known.isEmpty()) "飞牛音乐列表未提供有效 playCount，均匀降级；未知不代表从未听过"
                    else "按可用 playCount；${entries.size - known.size} 条次数未知，采用已知中位数；权重限制在 0.05～1"
                if (known.isEmpty()) fisherYates(entries, random) else
                    weighted(entries, random) { 1.0 / sqrt(1.0 + (it.song.playCount ?: fallback).coerceIn(0, 399).toDouble()) }
            }
            ShuffleStrategy.FAVORITE -> {
                val favorites = entries.count { it.song.favoriteKnown && it.song.starred }
                note = "收藏是概率偏好，不是音乐推荐模型；${entries.count { !it.song.favoriteKnown }} 条状态未知按普通权重" +
                    if (favorites == 0) "；无已确认收藏，均匀降级" else ""
                if (favorites == 0) fisherYates(entries, random) else
                    weighted(entries, random) { if (it.song.favoriteKnown && it.song.starred) 3.0 else 1.0 }
            }
            ShuffleStrategy.AVOID_RECENT -> {
                val recentSet = recent.toSet()
                note = "参考本账号本机最近 ${recent.size} 首实际播放；近期条目后置，不删除候选"
                fisherYates(entries.filter { it.song.id !in recentSet }, random) +
                    fisherYates(entries.filter { it.song.id in recentSet }, random)
            }
        }
        return PlannedOrder(result, note)
    }

    private fun fisherYates(entries: List<QueueEntry>, random: Random): List<QueueEntry> {
        val output = entries.toMutableList()
        for (i in output.lastIndex downTo 1) {
            val j = random.nextInt(i + 1)
            val old = output[i]; output[i] = output[j]; output[j] = old
        }
        return output
    }

    // Exponential race / weighted sampling without replacement. Positive bounded weights;
    // each occurrence gets exactly one key, including repeated songs in a playlist.
    private fun weighted(entries: List<QueueEntry>, random: Random, weight: (QueueEntry) -> Double): List<QueueEntry> =
        entries.map { entry -> entry to (-ln(1.0 - random.nextDouble()) / weight(entry).coerceIn(0.05, 3.0)) }
            .sortedBy { it.second }.map { it.first }
}
