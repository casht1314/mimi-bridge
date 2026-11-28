package io.github.casht1314.mimibridge.cloud

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import okhttp3.FormBody
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * 小米云端加密请求表单，同时携带用于解密对应响应的 signedNonce。
 */
data class EncryptedRequestForm(
    val plainHash: String,
    val data: String,
    val rc4Hash: String,
    val signature: String,
    val nonceB64: String,
    val signedNonce: ByteArray
) {
    fun toFormBody(): FormBody = FormBody.Builder()
        .add("data", data)
        .add("rc4_hash__", rc4Hash)
        .add("signature", signature)
        .add("_nonce", nonceB64)
        .build()

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is EncryptedRequestForm) return false
        return plainHash == other.plainHash &&
            data == other.data &&
            rc4Hash == other.rc4Hash &&
            signature == other.signature &&
            nonceB64 == other.nonceB64 &&
            signedNonce.contentEquals(other.signedNonce)
    }

    override fun hashCode(): Int {
        var result = plainHash.hashCode()
        result = 31 * result + data.hashCode()
        result = 31 * result + rc4Hash.hashCode()
        result = 31 * result + signature.hashCode()
        result = 31 * result + nonceB64.hashCode()
        result = 31 * result + signedNonce.contentHashCode()
        return result
    }
}

/**
 * 小米运动健康 CN 云端协议的签名、Nonce 派生与 RC4-drop1024 加解密实现。
 */
object XiaomiProtocol {

    private const val RC4_DROP_BYTES = 1024
    private val gson = Gson()
    private val base64Encoder = Base64.getEncoder()
    private val base64Decoder = Base64.getDecoder()

    /**
     * 生成 12 字节 nonce：8 字节随机数 || uint32BE(floor(unixSeconds / 60))。
     */
    fun newNonce(
        nowEpochSeconds: Long = System.currentTimeMillis() / 1000L,
        random: SecureRandom = SecureRandom()
    ): ByteArray {
        val nonce = ByteArray(12)
        val randomPart = ByteArray(8)
        random.nextBytes(randomPart)
        System.arraycopy(randomPart, 0, nonce, 0, 8)

        val minutes = Math.floorDiv(nowEpochSeconds, 60L)
        nonce[8] = ((minutes ushr 24) and 0xFF).toByte()
        nonce[9] = ((minutes ushr 16) and 0xFF).toByte()
        nonce[10] = ((minutes ushr 8) and 0xFF).toByte()
        nonce[11] = (minutes and 0xFF).toByte()
        return nonce
    }

    /**
     * 派生 signedNonce = SHA256(base64Decode(ssecurity) || nonce)。
     */
    fun deriveSignedNonce(ssecurityB64: String, nonce: ByteArray): ByteArray {
        val ssecurityBytes = decodeBase64(ssecurityB64)
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(ssecurityBytes)
        digest.update(nonce)
        return digest.digest()
    }

    /**
     * 计算请求签名：
     * BASE64(SHA1(UTF8("POST&" + apiPath + "&data=" + data + [&rc4_hash__=rc4Hash] + "&" + BASE64(signedNonce))))
     */
    fun sign(
        apiPath: String,
        data: String,
        signedNonce: ByteArray,
        rc4Hash: String? = null,
        method: String = "POST"
    ): String {
        val sb = StringBuilder()
            .append(method)
            .append('&')
            .append(apiPath)
            .append("&data=")
            .append(data)
        if (rc4Hash != null) {
            sb.append("&rc4_hash__=").append(rc4Hash)
        }
        sb.append('&').append(encodeBase64(signedNonce))

        val sha1 = MessageDigest.getInstance("SHA-1")
            .digest(sb.toString().toByteArray(StandardCharsets.UTF_8))
        return encodeBase64(sha1)
    }

    /**
     * RC4-drop1024：每次独立执行 KSA，丢弃 PRGA 前 1024 字节，所有字节按无符号参与运算。
     */
    fun rc4Drop1024(key: ByteArray, input: ByteArray): ByteArray {
        require(key.isNotEmpty()) { "RC4 key must not be empty" }

        val s = IntArray(256) { it }
        var j = 0
        for (i in 0 until 256) {
            val keyByte = key[i % key.size].toInt() and 0xFF
            j = (j + s[i] + keyByte) and 0xFF
            val tmp = s[i]
            s[i] = s[j]
            s[j] = tmp
        }

        var i = 0
        j = 0
        repeat(RC4_DROP_BYTES) {
            i = (i + 1) and 0xFF
            j = (j + s[i]) and 0xFF
            val tmp = s[i]
            s[i] = s[j]
            s[j] = tmp
        }

        val out = ByteArray(input.size)
        for (idx in input.indices) {
            i = (i + 1) and 0xFF
            j = (j + s[i]) and 0xFF
            val tmp = s[i]
            s[i] = s[j]
            s[j] = tmp
            val k = s[(s[i] + s[j]) and 0xFF]
            out[idx] = ((input[idx].toInt() and 0xFF) xor k).toByte()
        }
        return out
    }

    /**
     * 使用已知明文 JSON 构造加密表单。
     */
    fun buildEncryptedForm(
        apiPath: String,
        plainJson: String,
        ssecurityB64: String,
        nonce: ByteArray = newNonce(),
        method: String = "POST"
    ): EncryptedRequestForm {
        val signedNonce = deriveSignedNonce(ssecurityB64, nonce)
        val plainHash = sign(
            apiPath = apiPath,
            data = plainJson,
            signedNonce = signedNonce,
            rc4Hash = null,
            method = method
        )
        val encryptedData = encodeBase64(
            rc4Drop1024(signedNonce, plainJson.toByteArray(StandardCharsets.UTF_8))
        )
        val encryptedRc4Hash = encodeBase64(
            rc4Drop1024(signedNonce, plainHash.toByteArray(StandardCharsets.UTF_8))
        )
        val signature = sign(
            apiPath = apiPath,
            data = encryptedData,
            signedNonce = signedNonce,
            rc4Hash = encryptedRc4Hash,
            method = method
        )
        return EncryptedRequestForm(
            plainHash = plainHash,
            data = encryptedData,
            rc4Hash = encryptedRc4Hash,
            signature = signature,
            nonceB64 = encodeBase64(nonce),
            signedNonce = signedNonce
        )
    }

    /**
     * 将 Map 或 JsonElement 按紧凑 ASCII-escaped JSON 序列化后构造加密表单。
     */
    fun buildEncryptedForm(
        apiPath: String,
        payload: Any,
        ssecurityB64: String,
        nonce: ByteArray = newNonce(),
        method: String = "POST"
    ): EncryptedRequestForm {
        val plainJson = when (payload) {
            is String -> payload
            is JsonElement -> encodeCompactAsciiJson(payload)
            else -> encodeCompactAsciiJson(gson.toJsonTree(payload))
        }
        return buildEncryptedForm(apiPath, plainJson, ssecurityB64, nonce, method)
    }

    /**
     * 解密云端响应文本（Base64 解码后执行 RC4-drop1024）。
     */
    fun decryptResponse(responseText: String, signedNonce: ByteArray): String {
        val trimmed = responseText.trim()
        require(trimmed.isNotEmpty()) { "Empty encrypted response" }
        val cipherBytes = decodeBase64(trimmed)
        val plainBytes = rc4Drop1024(signedNonce, cipherBytes)
        return String(plainBytes, StandardCharsets.UTF_8)
    }

    /**
     * 解密并校验响应为合法 JSON Object。
     */
    fun decryptResponseJson(responseText: String, signedNonce: ByteArray): JsonObject {
        val plain = decryptResponse(responseText, signedNonce)
        val element = JsonParser.parseString(plain)
        require(element.isJsonObject) { "Decrypted response is not a JSON object" }
        return element.asJsonObject
    }

    /**
     * 按 Python `json.dumps(..., separators=(",", ":"), ensure_ascii=True)` 规范序列化为紧凑 JSON。
     */
    fun encodeCompactAsciiJson(element: JsonElement): String {
        val sb = StringBuilder()
        appendJsonElement(sb, element)
        return sb.toString()
    }

    fun encodeBase64(bytes: ByteArray): String = base64Encoder.encodeToString(bytes)

    fun decodeBase64(text: String): ByteArray = base64Decoder.decode(text)

    private fun appendJsonElement(sb: StringBuilder, element: JsonElement) {
        when {
            element.isJsonNull -> sb.append("null")
            element.isJsonObject -> {
                sb.append('{')
                var first = true
                for ((k, v) in element.asJsonObject.entrySet()) {
                    if (!first) sb.append(',')
                    first = false
                    appendEscapedAsciiString(sb, k)
                    sb.append(':')
                    appendJsonElement(sb, v)
                }
                sb.append('}')
            }
            element.isJsonArray -> {
                sb.append('[')
                val array: JsonArray = element.asJsonArray
                for (idx in 0 until array.size()) {
                    if (idx > 0) sb.append(',')
                    appendJsonElement(sb, array[idx])
                }
                sb.append(']')
            }
            element.isJsonPrimitive -> {
                val prim: JsonPrimitive = element.asJsonPrimitive
                when {
                    prim.isString -> appendEscapedAsciiString(sb, prim.asString)
                    prim.isBoolean -> sb.append(if (prim.asBoolean) "true" else "false")
                    prim.isNumber -> sb.append(prim.asString)
                    else -> sb.append(prim.toString())
                }
            }
        }
    }

    private fun appendEscapedAsciiString(sb: StringBuilder, text: String) {
        sb.append('"')
        for (ch in text) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> {
                    val code = ch.code
                    if (code < 0x20 || code > 0x7F) {
                        sb.append("\\u")
                        sb.append(String.format("%04x", code))
                    } else {
                        sb.append(ch)
                    }
                }
            }
        }
        sb.append('"')
    }
}
