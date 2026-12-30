package dev.feiniumusicgo.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.security.KeyStore
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

// Deliberately no data-class toString: secrets must never be printable in diagnostics.
class Credentials(
    val baseUrl: String,
    val username: String,
    val passwordHash: String,
    val deviceId: String,
    val token: String,
    val endpointKind: String,
    val fnId: String,
) {
    // Queue ownership uses a non-reversible identifier, never credentials or an authenticated URL.
    // FN Connect 中继地址可能变化，因此 FN ID 优先作为账号身份。
    val accountId: String = MessageDigest.getInstance("SHA-256").run {
        val identity = if (endpointKind == "fn" && fnId.isNotBlank()) "fn:$fnId" else baseUrl
        update(identity.toByteArray(Charsets.UTF_8))
        update(0.toByte())
        digest(username.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}

class CredentialVault(context: Context) {
    private val preferences = context.getSharedPreferences("account", Context.MODE_PRIVATE)
    private val alias = "feiniu_music_go_account_v1"
    @Volatile private var cached: Credentials? = null
    @Volatile var readFailed = false
        private set
    @Volatile var generation = 0L
        private set

    @Synchronized fun load(): Credentials? {
        cached?.let { return it }
        if (readFailed) return null
        val encoded = preferences.getString("sealed", null) ?: return null
        return try {
            val parts = encoded.split(":")
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, Base64.decode(parts[0], Base64.NO_WRAP)))
            val json = JSONObject(String(cipher.doFinal(Base64.decode(parts[1], Base64.NO_WRAP)), Charsets.UTF_8))
            Credentials(
                baseUrl = json.getString("base"),
                username = json.getString("user"),
                passwordHash = json.getString("password_hash"),
                deviceId = json.getString("device_id"),
                token = json.optString("token"),
                endpointKind = json.optString("endpoint_kind", "direct"),
                fnId = json.optString("fn_id"),
            ).also { cached = it }
        } catch (_: Exception) {
            readFailed = true
            null
        }
    }

    @Synchronized fun save(credentials: Credentials) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val plain = JSONObject()
            .put("base", credentials.baseUrl)
            .put("user", credentials.username)
            .put("password_hash", credentials.passwordHash)
            .put("device_id", credentials.deviceId)
            .put("token", credentials.token)
            .put("endpoint_kind", credentials.endpointKind)
            .put("fn_id", credentials.fnId)
            .toString().toByteArray(Charsets.UTF_8)
        val sealed = cipher.doFinal(plain)
        plain.fill(0)
        val encoded = Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" + Base64.encodeToString(sealed, Base64.NO_WRAP)
        check(preferences.edit().putString("sealed", encoded).commit()) { "账号保存失败，请重试" }
        cached = credentials
        readFailed = false
        generation++
    }

    @Synchronized fun clear() {
        cached = null
        generation++
        preferences.edit().remove("sealed").commit()
        runCatching { KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(alias) }
        readFailed = false
    }

    /** 每次安装生成一次设备 ID；飞牛音乐登录请求需要稳定的 32 位十六进制设备标识。 */
    fun deviceId(): String {
        preferences.getString("device_id", null)?.takeIf { it.length == 32 }?.let { return it }
        val generated = java.util.UUID.randomUUID().toString().replace("-", "")
        preferences.edit().putString("device_id", generated).commit()
        return generated
    }

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true).build())
        }.generateKey()
    }
}
