package dev.feiniumusicgo.data

import org.json.JSONObject

// The cursor counts server rows, including unavailable songs, independently of player indices.
data class QueueCursor(
    val sort: String,
    val total: Int,
    val nextPage: Int,
    val trimmed: Boolean = false,
    val skipId: String = "",
    val folderPath: String? = null,
) {
    fun toJson() = JSONObject().put("sort", sort).put("total", total).put("next", nextPage)
        .put("trimmed", trimmed).put("skip", skipId).put("folder", folderPath)

    companion object {
        const val PAGE_SIZE = 50
        fun fromJson(json: JSONObject) = QueueCursor(
            json.getString("sort"), json.getInt("total"), json.getInt("next").coerceAtLeast(0),
            json.optBoolean("trimmed"), json.optString("skip"), json.optString("folder").ifBlank { null },
        )
    }
}
