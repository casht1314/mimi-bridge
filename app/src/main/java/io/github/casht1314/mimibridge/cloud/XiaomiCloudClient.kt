package io.github.casht1314.mimibridge.cloud

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

data class PagedCloudResponse(
    val pages: List<JsonObject>,
    val items: List<JsonObject>,
    val stoppedByDuplicateCursor: Boolean,
    val stoppedByPageLimit: Boolean
)

sealed class XiaomiCloudException(message: String, cause: Throwable? = null) : RuntimeException(message, cause) {
    class TransientFailure(message: String, cause: Throwable? = null) : XiaomiCloudException(message, cause)
    class ProtocolError(message: String, cause: Throwable? = null) : XiaomiCloudException(message, cause)
}

/**
 * 小米运动健康 CN 云端数据客户端。
 * 支持健身指标与运动记录分页拉取、重复游标检测、401/403/-6/-10001 单次串行续期重放以及 429/5xx 有界退避。
 */
class XiaomiCloudClient internal constructor(
    baseClient: OkHttpClient,
    private val baseUrl: String,
    private val allowedHosts: Set<String>,
    private val requireHttps: Boolean,
    private val credentialsProvider: () -> XiaomiCredentials,
    private val sessionProvider: (XiaomiCredentials, ((String) -> Unit)?) -> XiaomiSessionState,
    private val onPassTokenRefreshed: ((String) -> Unit)? = null,
    private val maxRetries: Int = DEFAULT_MAX_RETRIES,
    private val initialBackoffMs: Long = DEFAULT_INITIAL_BACKOFF_MS,
    private val maxBackoffMs: Long = DEFAULT_MAX_BACKOFF_MS,
    private val sleeper: (Long) -> Unit = { ms -> Thread.sleep(ms) },
    private val nonceProvider: () -> ByteArray = { XiaomiProtocol.newNonce(random = SecureRandom()) }
) {

    constructor(
        sessionManager: XiaomiSession,
        credentialsProvider: () -> XiaomiCredentials,
        onPassTokenRefreshed: ((String) -> Unit)? = null,
        baseClient: OkHttpClient = defaultOkHttpClient(),
        allowedHosts: Set<String> = XiaomiSession.DEFAULT_ALLOWED_HOSTS
    ) : this(
        baseClient = baseClient,
        baseUrl = DEFAULT_BASE_URL,
        allowedHosts = allowedHosts,
        requireHttps = true,
        credentialsProvider = credentialsProvider,
        sessionProvider = { creds, callback -> sessionManager.login(creds, callback) },
        onPassTokenRefreshed = onPassTokenRefreshed
    )

    private val client: OkHttpClient = baseClient.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    private val normalizedAllowedHosts: Set<String> =
        allowedHosts.map { it.lowercase(Locale.US) }.toSet()

    private val refreshLock = ReentrantLock()

    @Volatile
    private var activeSession: XiaomiSessionState? = null

    /**
     * 线程安全地清空内存中的会话缓存（用于切换账号、更新凭证或退出登录）。
     */
    fun clearSession() {
        refreshLock.withLock {
            activeSession = null
        }
    }

    /**
     * 按时间窗口查询健身数据（`get_fitness_data_by_time`），自动处理分页。
     */
    fun fetchFitnessData(
        key: String,
        startTime: Long,
        endTime: Long,
        maxPages: Int = DEFAULT_MAX_PAGES
    ): PagedCloudResponse {
        require(key.isNotBlank()) { "key must not be blank" }
        return fetchPaged(
            apiPath = GET_FITNESS_DATA_PATH,
            listField = "data_list",
            maxPages = maxPages
        ) { cursor ->
            LinkedHashMap<String, Any>().apply {
                put("start_time", startTime)
                put("end_time", endTime)
                put("key", key)
                if (cursor != null) {
                    put("next_key", cursor)
                }
            }
        }
    }

    /**
     * 按时间窗口查询运动记录（`get_sport_records_by_time`），自动处理分页。
     */
    fun fetchSportRecords(
        startTime: Long,
        endTime: Long,
        limit: Int = DEFAULT_SPORT_LIMIT,
        maxPages: Int = DEFAULT_MAX_PAGES
    ): PagedCloudResponse {
        require(limit > 0) { "limit must be positive" }
        return fetchPaged(
            apiPath = GET_SPORT_RECORDS_PATH,
            listField = "sport_records",
            maxPages = maxPages
        ) { cursor ->
            LinkedHashMap<String, Any>().apply {
                put("start_time", startTime)
                put("end_time", endTime)
                put("limit", limit)
                if (cursor != null) {
                    put("next_key", cursor)
                }
            }
        }
    }

    private fun fetchPaged(
        apiPath: String,
        listField: String,
        maxPages: Int,
        payloadBuilder: (cursor: String?) -> Map<String, Any>
    ): PagedCloudResponse {
        require(maxPages > 0) { "maxPages must be positive" }

        val pages = mutableListOf<JsonObject>()
        val items = mutableListOf<JsonObject>()
        val seenCursors = mutableSetOf<String>()
        var nextCursor: String? = null
        var stoppedByDuplicateCursor = false
        var stoppedByPageLimit = false

        for (pageIndex in 0 until maxPages) {
            val responseJson = executeAuthenticatedPost(apiPath, payloadBuilder(nextCursor))
            val resultObj = responseJson.getAsJsonObject("result")
                ?: throw XiaomiCloudException.ProtocolError("Cloud response missing result object")
            pages.add(resultObj)

            val listElem = resultObj.get(listField)
            if (listElem != null && listElem.isJsonArray) {
                for (item in listElem.asJsonArray) {
                    if (item.isJsonObject) {
                        items.add(item.asJsonObject)
                    }
                }
            }

            val hasMore = resultObj.optionalBoolean("has_more") == true
            val cursor = resultObj.optionalNonBlankString("next_key")
            if (!hasMore || cursor == null) {
                break
            }

            if (!seenCursors.add(cursor)) {
                stoppedByDuplicateCursor = true
                break
            }

            if (pageIndex == maxPages - 1) {
                stoppedByPageLimit = true
                break
            }
            nextCursor = cursor
        }

        return PagedCloudResponse(
            pages = pages,
            items = items,
            stoppedByDuplicateCursor = stoppedByDuplicateCursor,
            stoppedByPageLimit = stoppedByPageLimit
        )
    }

    /**
     * 发送加密 POST 请求；若命中会话失效则串行续期并最多重放一次。
     */
    internal fun executeAuthenticatedPost(
        apiPath: String,
        payload: Map<String, Any>
    ): JsonObject {
        var session = getOrCreateSession()
        var replayedAfterRefresh = false

        while (true) {
            val outcome = executeWithRetry(apiPath, payload, session)
            when (outcome) {
                is SingleCallOutcome.Success -> return outcome.json
                is SingleCallOutcome.AuthExpired -> {
                    if (replayedAfterRefresh) {
                        throw XiaomiAuthException.PermanentAuthFailure(
                            diagCode = "API_REPLAY_AUTH_FAILED",
                            message = "Authentication failed again after session refresh"
                        )
                    }
                    session = refreshSessionSerially(failedSession = session)
                    replayedAfterRefresh = true
                }
            }
        }
    }

    private sealed class SingleCallOutcome {
        data class Success(val json: JsonObject) : SingleCallOutcome()
        object AuthExpired : SingleCallOutcome()
    }

    private fun executeWithRetry(
        apiPath: String,
        payload: Map<String, Any>,
        session: XiaomiSessionState
    ): SingleCallOutcome {
        val targetUrl = validateApiUrl(apiPath)
        var lastError: Throwable? = null

        for (attempt in 0..maxRetries) {
            val form = XiaomiProtocol.buildEncryptedForm(
                apiPath = apiPath,
                payload = payload,
                ssecurityB64 = session.ssecurityB64,
                nonce = nonceProvider()
            )
            val request = Request.Builder()
                .url(targetUrl)
                .post(form.toFormBody())
                .header("Cookie", session.buildCookieHeader())
                .build()

            try {
                client.newCall(request).execute().use { response ->
                    val statusCode = response.code
                    if (statusCode == 401 || statusCode == 403) {
                        return SingleCallOutcome.AuthExpired
                    }
                    if (statusCode == 429 || statusCode in 500..599) {
                        if (attempt < maxRetries) {
                            backoff(attempt)
                            return@use
                        }
                        throw XiaomiCloudException.TransientFailure(
                            "Cloud API failed with HTTP $statusCode after retries"
                        )
                    }
                    if (statusCode !in 200..299) {
                        throw XiaomiCloudException.ProtocolError(
                            "Cloud API returned unexpected HTTP $statusCode"
                        )
                    }

                    val bodyText = response.body?.string().orEmpty()
                    val decryptedJson = try {
                        XiaomiProtocol.decryptResponseJson(bodyText, form.signedNonce)
                    } catch (e: Exception) {
                        throw XiaomiCloudException.ProtocolError(
                            "Failed to decrypt cloud API response",
                            e
                        )
                    }

                    if (isSessionExpiredPayload(decryptedJson)) {
                        return SingleCallOutcome.AuthExpired
                    }

                    val bizCode = decryptedJson.optionalInt("code")
                    if (bizCode != null && bizCode != 0) {
                        throw XiaomiCloudException.ProtocolError(
                            "Cloud API returned business error code $bizCode"
                        )
                    }

                    return SingleCallOutcome.Success(decryptedJson)
                }
            } catch (e: IOException) {
                lastError = e
                if (attempt < maxRetries) {
                    backoff(attempt)
                } else {
                    throw XiaomiCloudException.TransientFailure(
                        "Temporary network failure after retries",
                        e
                    )
                }
            }
        }

        throw XiaomiCloudException.TransientFailure("Cloud request exhausted retries", lastError)
    }

    private fun getOrCreateSession(): XiaomiSessionState {
        activeSession?.let { return it }
        return refreshLock.withLock {
            activeSession ?: sessionProvider(credentialsProvider(), onPassTokenRefreshed).also {
                activeSession = it
            }
        }
    }

    private fun refreshSessionSerially(failedSession: XiaomiSessionState): XiaomiSessionState {
        return refreshLock.withLock {
            val current = activeSession
            if (current != null && current !== failedSession) {
                return@withLock current
            }
            val refreshed = sessionProvider(credentialsProvider(), onPassTokenRefreshed)
            activeSession = refreshed
            refreshed
        }
    }

    private fun backoff(attempt: Int) {
        val delayMs = (initialBackoffMs shl attempt).coerceAtMost(maxBackoffMs)
        if (delayMs > 0) {
            sleeper(delayMs)
        }
    }

    private fun validateApiUrl(apiPath: String): HttpUrl {
        val normalizedBase = baseUrl.trimEnd('/')
        val normalizedPath = if (apiPath.startsWith("/")) apiPath else "/$apiPath"
        val url = "$normalizedBase$normalizedPath".toHttpUrlOrNull()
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
        const val DEFAULT_BASE_URL = "https://hlth.io.mi.com"
        const val GET_FITNESS_DATA_PATH = "/app/v1/data/get_fitness_data_by_time"
        const val GET_SPORT_RECORDS_PATH = "/app/v1/data/get_sport_records_by_time"
        const val DEFAULT_SPORT_LIMIT = 50
        const val DEFAULT_MAX_PAGES = 200
        const val DEFAULT_MAX_RETRIES = 3
        const val DEFAULT_INITIAL_BACKOFF_MS = 500L
        const val DEFAULT_MAX_BACKOFF_MS = 4000L
        const val DEFAULT_TIMEOUT_SECONDS = 20L

        fun defaultOkHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(DEFAULT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(DEFAULT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()

        private val AUTH_ERROR_CODES = setOf(401, 403, -6, -10001)
        private val SESSION_EXPIRED_HINTS = listOf(
            "session expired",
            "token expired",
            "invalid token",
            "auth failed",
            "not login",
            "need login",
            "login expired"
        )

        internal fun isSessionExpiredPayload(json: JsonObject): Boolean {
            val code = json.optionalInt("code")
            if (code != null && code in AUTH_ERROR_CODES) {
                return true
            }
            val message = (json.optionalNonBlankString("message")
                ?: json.optionalNonBlankString("msg")
                ?: "").lowercase(Locale.US)
            return message.isNotEmpty() && SESSION_EXPIRED_HINTS.any { it in message }
        }

        private fun JsonObject.optionalNonBlankString(key: String): String? {
            val elem: JsonElement = get(key) ?: return null
            if (elem.isJsonNull || !elem.isJsonPrimitive) return null
            return elem.asString.takeIf { it.isNotBlank() }
        }

        private fun JsonObject.optionalInt(key: String): Int? {
            val elem: JsonElement = get(key) ?: return null
            if (elem.isJsonNull || !elem.isJsonPrimitive) return null
            return try {
                elem.asInt
            } catch (_: Exception) {
                null
            }
        }

        private fun JsonObject.optionalBoolean(key: String): Boolean? {
            val elem: JsonElement = get(key) ?: return null
            if (elem.isJsonNull || !elem.isJsonPrimitive) return null
            return try {
                elem.asBoolean
            } catch (_: Exception) {
                null
            }
        }
    }
}
