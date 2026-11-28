package io.github.casht1314.mimibridge.cloud

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.Locale

data class XiaomiCredentials(
    val userId: String,
    val passToken: String,
    val deviceId: String? = null,
    val userAgent: String? = null
)

data class XiaomiSessionState(
    val userId: String,
    val ssecurityB64: String,
    val serviceToken: String,
    val cookies: Map<String, String>
) {
    fun buildCookieHeader(): String {
        val merged = LinkedHashMap<String, String>()
        merged["userId"] = userId
        merged.putAll(cookies)
        merged["serviceToken"] = serviceToken
        return merged.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }
}

sealed class LoginPayloadResult {
    data class Success(
        val userId: String?,
        val passToken: String?,
        val ssecurity: String,
        val location: String
    ) : LoginPayloadResult()

    data class VerificationRequired(
        val message: String = XiaomiSession.VERIFICATION_REQUIRED_MESSAGE
    ) : LoginPayloadResult()
}

sealed class XiaomiAuthException(
    val diagCode: String,
    message: String,
    cause: Throwable? = null
) : RuntimeException(message, cause) {
    class VerificationRequired(
        message: String = XiaomiSession.VERIFICATION_REQUIRED_MESSAGE
    ) : XiaomiAuthException("VERIFICATION_REQUIRED", message)

    class PermanentAuthFailure(
        diagCode: String,
        message: String = diagCode
    ) : XiaomiAuthException(diagCode, message)

    class DisallowedHost(
        diagCode: String,
        message: String = diagCode
    ) : XiaomiAuthException(diagCode, message)

    class InvalidResponse(
        diagCode: String,
        message: String = diagCode,
        cause: Throwable? = null
    ) : XiaomiAuthException(diagCode, message, cause)
}

/**
 * 小米账户登录与健康会话 Cookie 提取。
 * 显式禁用 OkHttp 自动重定向，并基于精确 HTTPS 主机许可清单校验登录及跳转目标。
 */
class XiaomiSession internal constructor(
    baseClient: OkHttpClient,
    private val serviceLoginUrl: String,
    private val allowedHosts: Set<String>,
    private val requireHttps: Boolean
) {

    constructor(
        baseClient: OkHttpClient = XiaomiCloudClient.defaultOkHttpClient(),
        allowedHosts: Set<String> = DEFAULT_ALLOWED_HOSTS
    ) : this(
        baseClient = baseClient,
        serviceLoginUrl = SERVICE_LOGIN_URL,
        allowedHosts = allowedHosts,
        requireHttps = true
    )

    // 强制禁用自动重定向，防止凭证或会话 Cookie 被泄露到未验证目标
    private val client: OkHttpClient = baseClient.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    private val normalizedAllowedHosts: Set<String> =
        allowedHosts.map { it.lowercase(Locale.US) }.toSet()

    /**
     * 使用 userId + passToken 登录并提取健康服务会话 Cookie。
     * 若服务端返回有效新 passToken，会立即通过 [onPassTokenRefreshed] 通知持久化层回写。
     */
    @Throws(IOException::class, XiaomiAuthException::class)
    fun login(
        credentials: XiaomiCredentials,
        onPassTokenRefreshed: ((String) -> Unit)? = null
    ): XiaomiSessionState {
        val cleanUserId = credentials.userId.trim()
        val cleanPassToken = credentials.passToken.trim()
        val cleanDeviceId = credentials.deviceId?.trim()?.takeIf { it.isNotEmpty() }
        val cleanUserAgent = credentials.userAgent?.trim()?.takeIf { it.isNotEmpty() }
        require(cleanUserId.isNotEmpty()) { "userId must not be blank" }
        require(cleanPassToken.isNotEmpty()) { "passToken must not be blank" }

        val loginUrl = validateAllowedUrl(serviceLoginUrl)
        val loginCookieHeader = buildString {
            append("userId=").append(cleanUserId)
            append("; passToken=").append(cleanPassToken)
            if (cleanDeviceId != null) {
                append("; deviceId=").append(cleanDeviceId)
            }
        }
        val loginRequestBuilder = Request.Builder()
            .url(loginUrl)
            .get()
            .header("Cookie", loginCookieHeader)
        if (cleanUserAgent != null) {
            loginRequestBuilder.header("User-Agent", cleanUserAgent)
        }

        val rawLoginBody = client.newCall(loginRequestBuilder.build()).execute().use { response ->
            if (response.code == 429 || response.code in 500..599) {
                throw XiaomiCloudException.TransientFailure(
                    "LOGIN_HTTP_${response.code}"
                )
            }
            if (!response.isSuccessful) {
                throw XiaomiAuthException.PermanentAuthFailure(
                    diagCode = "LOGIN_HTTP_${response.code}",
                    message = "Service login failed: LOGIN_HTTP_${response.code}"
                )
            }
            response.body?.string().orEmpty()
        }

        val parsed = parseLoginPayload(rawLoginBody)
        val loginSuccess = when (parsed) {
            is LoginPayloadResult.VerificationRequired ->
                throw XiaomiAuthException.VerificationRequired(parsed.message)
            is LoginPayloadResult.Success -> parsed
        }

        val refreshedPassToken = loginSuccess.passToken
        if (!refreshedPassToken.isNullOrBlank()) {
            onPassTokenRefreshed?.invoke(refreshedPassToken)
        }

        // 在精确 HTTPS 白名单主机内执行有界手动跳转（最多 MAX_STS_REDIRECTS 跳），绝不跨主机携带 passToken
        var currentUrl = validateAllowedUrl(loginSuccess.location)
        val collectedCookies = LinkedHashMap<String, String>()
        var lastStatusCode = 0
        var lastNextHost: String? = null
        var hopsUsed = 0

        for (hop in 0..MAX_STS_REDIRECTS) {
            hopsUsed = hop
            val stsRequestBuilder = Request.Builder()
                .url(currentUrl)
                .get()
            if (cleanUserAgent != null) {
                stsRequestBuilder.header("User-Agent", cleanUserAgent)
            }

            var nextRedirectUrl: HttpUrl? = null
            client.newCall(stsRequestBuilder.build()).execute().use { response ->
                lastStatusCode = response.code
                if (response.code == 429 || response.code in 500..599) {
                    throw XiaomiCloudException.TransientFailure(
                        "STS_HTTP_${response.code}"
                    )
                }
                if (response.code !in 200..399) {
                    throw XiaomiAuthException.PermanentAuthFailure(
                        diagCode = "STS_HTTP_${response.code}",
                        message = "Session exchange failed: STS_HTTP_${response.code}"
                    )
                }

                collectedCookies.putAll(parseSetCookies(response.headers("Set-Cookie")))

                if (collectedCookies["serviceToken"].isNullOrBlank() && response.code in 300..399) {
                    val nextLoc = response.header("Location")
                    if (!nextLoc.isNullOrBlank()) {
                        val resolved = currentUrl.resolve(nextLoc)
                        lastNextHost = resolved?.host?.lowercase(Locale.US) ?: "INVALID_URL"
                        if (hop < MAX_STS_REDIRECTS) {
                            nextRedirectUrl = validateAllowedUrl(resolved?.toString().orEmpty())
                        }
                    }
                }
            }

            if (!collectedCookies["serviceToken"].isNullOrBlank()) {
                break
            }
            if (nextRedirectUrl != null) {
                currentUrl = nextRedirectUrl
            } else {
                break
            }
        }

        val serviceToken = collectedCookies["serviceToken"]
        if (serviceToken.isNullOrBlank()) {
            val names = collectedCookies.keys.sorted().joinToString(",")
            val extra = buildString {
                append(",status=").append(lastStatusCode)
                append(",hops=").append(hopsUsed)
                if (lastNextHost != null) {
                    append(",nextHost=").append(lastNextHost)
                }
            }
            val code = "STS_MISSING_SERVICE_TOKEN(cookieNames=[$names]$extra)"
            throw XiaomiAuthException.PermanentAuthFailure(
                diagCode = code,
                message = code
            )
        }

        val effectiveUserId = loginSuccess.userId?.takeIf { it.isNotBlank() } ?: cleanUserId
        return XiaomiSessionState(
            userId = effectiveUserId,
            ssecurityB64 = loginSuccess.ssecurity,
            serviceToken = serviceToken,
            cookies = collectedCookies
        )
    }

    /**
     * 校验目标 URL 必须为合法 URL、满足 HTTPS 约束且命中精确主机许可清单。
     */
    fun validateAllowedUrl(rawUrl: String): HttpUrl {
        val url = rawUrl.toHttpUrlOrNull()
            ?: throw XiaomiAuthException.DisallowedHost("DISALLOWED_HOST:INVALID_URL")
        val host = url.host.lowercase(Locale.US)
        if (requireHttps && !url.isHttps) {
            throw XiaomiAuthException.DisallowedHost("DISALLOWED_HOST:NON_HTTPS:$host")
        }
        if (host !in normalizedAllowedHosts) {
            throw XiaomiAuthException.DisallowedHost("DISALLOWED_HOST:$host")
        }
        return url
    }

    companion object {
        const val SERVICE_LOGIN_URL =
            "https://account.xiaomi.com/pass/serviceLogin?_json=true&sid=miothealth"

        const val RESPONSE_PREFIX = "&&&START&&&"

        const val VERIFICATION_REQUIRED_MESSAGE =
            "请先在浏览器打开 https://account.xiaomi.com/pass/serviceLogin?sid=miothealth 完成二次验证，再复制最新的 passToken 回到应用。"

        const val MAX_STS_REDIRECTS = 3

        val DEFAULT_ALLOWED_HOSTS: Set<String> = setOf(
            "account.xiaomi.com",
            "hlth.io.mi.com",
            "sts-hlth.io.mi.com",
            "sts.hlth.io.mi.com"
        )

        /**
         * 解析 serviceLogin 原始响应：
         * 1. 严格校验并剥离 `&&&START&&&` 前缀；
         * 2. 优先检查 `notificationUrl` 并返回 [LoginPayloadResult.VerificationRequired]；
         * 3. 校验正常响应字段并验证 `ssecurity` 为有效 Base64。
         */
        fun parseLoginPayload(rawResponse: String): LoginPayloadResult {
            val trimmed = rawResponse.trimStart()
            if (!trimmed.startsWith(RESPONSE_PREFIX)) {
                throw XiaomiAuthException.InvalidResponse(
                    diagCode = "LOGIN_MISSING_PREFIX",
                    message = "Login response missing required prefix"
                )
            }
            val jsonText = trimmed.removePrefix(RESPONSE_PREFIX).trim()
            val obj = try {
                val element = JsonParser.parseString(jsonText)
                if (!element.isJsonObject) {
                    throw XiaomiAuthException.InvalidResponse(
                        diagCode = "LOGIN_NON_OBJECT_JSON",
                        message = "Login payload is not a JSON object"
                    )
                }
                element.asJsonObject
            } catch (e: XiaomiAuthException) {
                throw e
            } catch (e: Exception) {
                throw XiaomiAuthException.InvalidResponse(
                    diagCode = "LOGIN_INVALID_JSON",
                    message = "Failed to parse login payload JSON",
                    cause = e
                )
            }

            // 优先检查 notificationUrl，即使响应同时包含常规字段
            val notificationUrl = obj.optionalNonBlankString("notificationUrl")
            if (notificationUrl != null) {
                return LoginPayloadResult.VerificationRequired(VERIFICATION_REQUIRED_MESSAGE)
            }

            val ssecurity = obj.optionalNonBlankString("ssecurity")
            val location = obj.optionalNonBlankString("location")
            val code = obj.optionalInt("code")
            if (code != null && code != 0) {
                val diag = "LOGIN_BIZ_CODE_$code(hasSsecurity=${ssecurity != null},hasLocation=${location != null},hasNotificationUrl=false)"
                throw XiaomiAuthException.PermanentAuthFailure(diagCode = diag, message = diag)
            }

            if (ssecurity == null) {
                throw XiaomiAuthException.PermanentAuthFailure(
                    diagCode = "LOGIN_MISSING_SSECURITY",
                    message = "LOGIN_MISSING_SSECURITY"
                )
            }
            try {
                XiaomiProtocol.decodeBase64(ssecurity)
            } catch (e: IllegalArgumentException) {
                throw XiaomiAuthException.InvalidResponse(
                    diagCode = "LOGIN_INVALID_SSECURITY_B64",
                    message = "Invalid base64 ssecurity",
                    cause = e
                )
            }

            if (location == null) {
                throw XiaomiAuthException.PermanentAuthFailure(
                    diagCode = "LOGIN_MISSING_LOCATION",
                    message = "LOGIN_MISSING_LOCATION"
                )
            }

            return LoginPayloadResult.Success(
                userId = obj.optionalNonBlankString("userId"),
                passToken = obj.optionalNonBlankString("passToken"),
                ssecurity = ssecurity,
                location = location
            )
        }

        internal fun parseSetCookies(setCookieHeaders: List<String>): Map<String, String> {
            val cookies = LinkedHashMap<String, String>()
            for (header in setCookieHeaders) {
                val firstSegment = header.substringBefore(';').trim()
                val eqIndex = firstSegment.indexOf('=')
                if (eqIndex <= 0) continue
                val name = firstSegment.substring(0, eqIndex).trim()
                val value = firstSegment.substring(eqIndex + 1).trim()
                if (name.isNotEmpty() && value.isNotEmpty()) {
                    cookies[name] = value
                }
            }
            return cookies
        }

        private fun JsonObject.optionalNonBlankString(key: String): String? {
            val elem = get(key) ?: return null
            if (elem.isJsonNull || !elem.isJsonPrimitive) return null
            return elem.asString.takeIf { it.isNotBlank() }
        }

        private fun JsonObject.optionalInt(key: String): Int? {
            val elem = get(key) ?: return null
            if (elem.isJsonNull || !elem.isJsonPrimitive) return null
            return try {
                elem.asInt
            } catch (_: Exception) {
                null
            }
        }
    }
}
