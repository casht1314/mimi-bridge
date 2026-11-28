package io.github.casht1314.mimibridge.storage

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.github.casht1314.mimibridge.cloud.XiaomiCredentials
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 基于 Android Keystore AES-GCM 的本地凭证加密存储。
 * 仅保存 userId、passToken 及可选 deviceId / userAgent 的 IV + 密文，绝不向日志输出任何明文或密文。
 */
class CredentialVault(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(
        PREFS_NAME,
        Context.MODE_PRIVATE
    )

    @Synchronized
    fun save(credentials: XiaomiCredentials) {
        val uid = credentials.userId.trim()
        val token = credentials.passToken.trim()
        val deviceId = credentials.deviceId?.trim()?.takeIf { it.isNotEmpty() }
        val userAgent = credentials.userAgent?.trim()?.takeIf { it.isNotEmpty() }
        require(uid.isNotEmpty() && token.isNotEmpty()) { "userId and passToken must not be blank" }

        val json = JsonObject().apply {
            addProperty("userId", uid)
            addProperty("passToken", token)
            if (deviceId != null) addProperty("deviceId", deviceId)
            if (userAgent != null) addProperty("userAgent", userAgent)
        }
        val payload = json.toString().toByteArray(StandardCharsets.UTF_8)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(payload)

        val encoder = Base64.getEncoder()
        prefs.edit()
            .putString(KEY_IV, encoder.encodeToString(iv))
            .putString(KEY_CIPHERTEXT, encoder.encodeToString(ciphertext))
            .apply()
    }

    @Synchronized
    fun load(): XiaomiCredentials? {
        val ivB64 = prefs.getString(KEY_IV, null) ?: return null
        val cipherB64 = prefs.getString(KEY_CIPHERTEXT, null) ?: return null
        return try {
            val decoder = Base64.getDecoder()
            val iv = decoder.decode(ivB64)
            val ciphertext = decoder.decode(cipherB64)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
            val plain = String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8)
            decodePlainPayload(plain)
        } catch (_: Exception) {
            null
        }
    }

    /**
     * 与登录续期回调对接：仅更新 passToken，保留现有 userId / deviceId / userAgent 并立即加密回写。
     */
    @Synchronized
    fun updatePassToken(newPassToken: String) {
        val trimmed = newPassToken.trim()
        if (trimmed.isEmpty()) return
        val current = load() ?: return
        if (current.passToken == trimmed) return
        save(current.copy(passToken = trimmed))
    }

    @Synchronized
    fun hasCredentials(): Boolean = load() != null

    @Synchronized
    fun clear() {
        prefs.edit()
            .remove(KEY_IV)
            .remove(KEY_CIPHERTEXT)
            .apply()
    }

    private fun decodePlainPayload(plain: String): XiaomiCredentials? {
        val trimmed = plain.trim()
        if (trimmed.startsWith("{")) {
            val elem = JsonParser.parseString(trimmed)
            if (!elem.isJsonObject) return null
            val obj = elem.asJsonObject
            val uid = obj.optionalTrimmedString("userId") ?: return null
            val token = obj.optionalTrimmedString("passToken") ?: return null
            return XiaomiCredentials(
                userId = uid,
                passToken = token,
                deviceId = obj.optionalTrimmedString("deviceId"),
                userAgent = obj.optionalTrimmedString("userAgent")
            )
        }

        // 向下兼容旧版两行纯文本格式：userId\npassToken
        val sep = plain.indexOf('\n')
        if (sep <= 0 || sep >= plain.length - 1) return null
        val uid = plain.substring(0, sep).trim()
        val token = plain.substring(sep + 1).trim()
        if (uid.isEmpty() || token.isEmpty()) return null
        return XiaomiCredentials(userId = uid, passToken = token)
    }

    private fun JsonObject.optionalTrimmedString(key: String): String? {
        val elem = get(key) ?: return null
        if (elem.isJsonNull || !elem.isJsonPrimitive) return null
        return elem.asString.trim().takeIf { it.isNotEmpty() }
    }

    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing

        val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        keyGenerator.init(spec)
        return keyGenerator.generateKey()
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "mimi_bridge_credentials_aes_gcm"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128
        private const val PREFS_NAME = "mimi_bridge_credential_vault"
        private const val KEY_IV = "cred_iv"
        private const val KEY_CIPHERTEXT = "cred_ciphertext"
    }
}
