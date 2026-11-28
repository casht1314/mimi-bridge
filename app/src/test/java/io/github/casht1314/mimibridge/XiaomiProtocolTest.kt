package io.github.casht1314.mimibridge

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.github.casht1314.mimibridge.cloud.XiaomiProtocol
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.charset.StandardCharsets
import java.security.SecureRandom

class XiaomiProtocolTest {

    @Test
    fun cryptoVectorsMatchByteForByte() {
        val root = loadProtocolVectors()
        val vectors = root.getAsJsonArray("crypto_vectors")
        assertEquals(2, vectors.size())

        for (elem in vectors) {
            val vec = elem.asJsonObject
            val name = vec.get("name").asString
            val method = vec.get("method").asString
            val ssecurityB64 = vec.get("ssecurity_b64").asString
            val nonceBytes = XiaomiProtocol.decodeBase64(vec.get("nonce_b64").asString)
            val apiPath = vec.get("api_path").asString
            val plainJson = vec.get("plain_json").asString
            val expectedSignedNonceB64 = vec.get("signed_nonce_b64").asString
            val expectedPlainHash = vec.get("plain_hash").asString
            val expectedEncryptedDataB64 = vec.get("encrypted_data_b64").asString
            val expectedEncryptedRc4HashB64 = vec.get("encrypted_rc4_hash_b64").asString
            val expectedSignature = vec.get("signature").asString
            val encryptedResponseB64 = vec.get("encrypted_response_b64").asString
            val expectedDecryptedResponse = vec.get("decrypted_response_json").asString

            // 使用 plain_json 原样校验字节级一致性
            val signedNonce = XiaomiProtocol.deriveSignedNonce(ssecurityB64, nonceBytes)
            assertEquals("[$name] signedNonce mismatch", expectedSignedNonceB64, XiaomiProtocol.encodeBase64(signedNonce))

            val form = XiaomiProtocol.buildEncryptedForm(
                apiPath = apiPath,
                plainJson = plainJson,
                ssecurityB64 = ssecurityB64,
                nonce = nonceBytes,
                method = method
            )
            assertEquals("[$name] plainHash mismatch", expectedPlainHash, form.plainHash)
            assertEquals("[$name] encrypted data mismatch", expectedEncryptedDataB64, form.data)
            assertEquals("[$name] encrypted rc4_hash__ mismatch", expectedEncryptedRc4HashB64, form.rc4Hash)
            assertEquals("[$name] signature mismatch", expectedSignature, form.signature)
            assertEquals("[$name] _nonce mismatch", vec.get("nonce_b64").asString, form.nonceB64)

            // 验证响应解密字节级一致
            val decrypted = XiaomiProtocol.decryptResponse(encryptedResponseB64, signedNonce)
            assertEquals("[$name] decrypted response mismatch", expectedDecryptedResponse, decrypted)

            // 校验紧凑 ASCII JSON 编码与 plain_json 一致，且反序列化 payload 一致（重点验证中文用例）
            val payloadElement = vec.get("payload")
            val reencodedPlainJson = XiaomiProtocol.encodeCompactAsciiJson(payloadElement)
            assertEquals("[$name] compact ascii json mismatch", plainJson, reencodedPlainJson)
            assertEquals(
                "[$name] deserialized payload mismatch",
                payloadElement,
                JsonParser.parseString(plainJson)
            )

            if (name == "sport_unicode_nested") {
                val decodedResponseObj = XiaomiProtocol.decryptResponseJson(encryptedResponseB64, signedNonce)
                assertEquals(0, decodedResponseObj.get("code").asInt)
                val fixtureText = decodedResponseObj.getAsJsonObject("result").get("fixture").asString
                assertEquals("模拟响应", fixtureText)
            }
        }
    }

    @Test
    fun newNonceEncodesEightRandomBytesPlusMinuteUint32BE() {
        val fixedRandom = object : SecureRandom() {
            override fun nextBytes(bytes: ByteArray) {
                for (i in bytes.indices) {
                    bytes[i] = (i + 1).toByte()
                }
            }
        }
        val epochSeconds = 1936713600L // floor(1936713600 / 60) = 32278560 = 0x01EC8820
        val nonce = XiaomiProtocol.newNonce(nowEpochSeconds = epochSeconds, random = fixedRandom)
        assertEquals(12, nonce.size)
        assertArrayEquals(
            byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 0x01, 0xEC.toByte(), 0x88.toByte(), 0x20),
            nonce
        )
    }

    @Test
    fun rc4Drop1024HandlesHighBitSignedBytesCorrectly() {
        val key = byteArrayOf(0xFF.toByte(), 0x80.toByte(), 0xFE.toByte(), 0x01)
        val plain = "高字节与中文测试 123".toByteArray(StandardCharsets.UTF_8)
        val cipher = XiaomiProtocol.rc4Drop1024(key, plain)
        assertTrue(!plain.contentEquals(cipher))
        val roundTrip = XiaomiProtocol.rc4Drop1024(key, cipher)
        assertArrayEquals(plain, roundTrip)
    }

    companion object {
        internal fun loadProtocolVectors(): JsonObject {
            val candidates = listOf(
                File("docs/protocol-vectors.json"),
                File("../docs/protocol-vectors.json")
            )
            val file = candidates.firstOrNull { it.isFile }
                ?: error("Cannot locate docs/protocol-vectors.json from ${File(".").absolutePath}")
            return JsonParser.parseString(file.readText(StandardCharsets.UTF_8)).asJsonObject
        }
    }
}
