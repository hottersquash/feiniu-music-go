package dev.feiniumusicgo.data

import com.google.gson.JsonElement
import com.google.gson.JsonParser
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.time.LocalDate

internal data class AppVersion(val code: Long, val name: String)

internal data class Release(
    val version: AppVersion,
    val minSdk: Int,
    val fileSize: Long,
    val sha256: String,
    val changelog: List<String>,
    val date: String,
    val url: String,
)

internal enum class UpdateStatus {
    IDLE, DISABLED, NOT_CONFIGURED, CHECKING, NETWORK_ERROR, INVALID, EXPIRED,
    PAUSED, EMPTY, CURRENT, REVOKED, INCOMPATIBLE, AVAILABLE, DOWNLOADING,
    VERIFYING, DOWNLOAD_FAILED, REJECTED, READY,
}

internal data class UpdateState(
    val status: UpdateStatus,
    val release: Release? = null,
    val revoked: Boolean = false,
    val expiresAt: Long = 0,
    val progress: Int = 0,
)

internal fun checkForUpdate(enabled: Boolean, api: (() -> UpdateState)?): UpdateState = when {
    !enabled -> UpdateState(UpdateStatus.DISABLED)
    api == null -> UpdateState(UpdateStatus.NOT_CONFIGURED)
    else -> api()
}

private fun JsonElement.number(): Long {
    require(asJsonPrimitive.isNumber)
    return asString.toLong()
}

private fun JsonElement.string(): String {
    require(asJsonPrimitive.isString && asString.isNotBlank())
    return asString
}

// Times in the snapshot are UTC epoch seconds, never the device's last fetch time.
internal fun parseUpdate(json: String, current: AppVersion, sdk: Int, now: Long): UpdateState {
    val reader = JsonReader(json.reader()).apply { strictness = Strictness.STRICT }
    val data = JsonParser.parseReader(reader).asJsonObject
    require(reader.peek() == JsonToken.END_DOCUMENT)
    val enabled = data.getAsJsonPrimitive("enabled").also { require(it.isBoolean) }.asBoolean
    val blocked = data.getAsJsonArray("blockedVersions").map { it.number().also { n -> require(n in 1..2_100_000_000L) } }
    val revoked = current.code in blocked
    fun status(value: UpdateStatus) = UpdateState(value, revoked = revoked)
    if (!enabled) return status(UpdateStatus.PAUSED)
    val success = data["lastSuccessAt"].number()
    val expiry = data["expiresAt"].number()
    if (expiry <= now) return status(UpdateStatus.EXPIRED)
    require(success > 0 && success <= now + 300 && expiry - success in 1..86_400)
    if (data["versionCode"].isJsonNull) {
        require(!data.has("downloadUrl"))
        return status(if (revoked) UpdateStatus.REVOKED else UpdateStatus.EMPTY)
    }
    val code = data["versionCode"].number()
    val name = data["versionName"].string()
    require(code in 1..2_100_000_000L && code !in blocked)
    require(name.matches(Regex("""(0|[1-9]\d{0,5})(\.(0|[1-9]\d?)){2}""")))
    val (major, minor, patch) = name.split('.').map { it.toLong() }
    require(code == major * 10_000 + minor * 100 + patch)
    val minSdk = data["minSdk"].number().also { require(it in 28..999) }.toInt()
    val file = data["fileName"].string()
    require(file.matches(Regex("""[A-Za-z0-9._-]{1,160}\.apk""")))
    val url = data["downloadUrl"].string().toHttpUrl()
    require(url.isHttps && url.username.isEmpty() && url.password.isEmpty() && url.fragment == null)
    val size = data["fileSize"].number().also { require(it in 1..536_870_912L) }
    val sha = data["sha256"].string().lowercase().also { require(it.matches(Regex("[0-9a-f]{64}"))) }
    val notes = data.getAsJsonArray("changelog").map { it.string().also { line -> require(line.length <= 500) } }
    require(notes.size in 1..50)
    val date = LocalDate.parse(data["releaseDate"].string()).toString()
    if (code <= current.code) return status(if (revoked) UpdateStatus.REVOKED else UpdateStatus.CURRENT)
    if (minSdk > sdk) return status(UpdateStatus.INCOMPATIBLE)
    val release = Release(AppVersion(code, name), minSdk, size, sha, notes, date, url.toString())
    return UpdateState(UpdateStatus.AVAILABLE, release, revoked, expiry)
}
