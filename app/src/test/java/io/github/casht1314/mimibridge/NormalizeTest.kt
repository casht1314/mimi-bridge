package io.github.casht1314.mimibridge

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.github.casht1314.mimibridge.cloud.XiaomiCloudClient
import io.github.casht1314.mimibridge.cloud.XiaomiCredentials
import io.github.casht1314.mimibridge.cloud.XiaomiProtocol
import io.github.casht1314.mimibridge.cloud.XiaomiSessionState
import io.github.casht1314.mimibridge.sync.ActiveKcalSource
import io.github.casht1314.mimibridge.sync.Normalize
import io.github.casht1314.mimibridge.sync.SleepStageType
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicInteger

class NormalizeTest {

    @Test
    fun normalizeFixturesAllPass() {
        val root = XiaomiProtocolTest.loadProtocolVectors()
        val fixtures = root.getAsJsonArray("normalize_fixtures")
        assertEquals(3, fixtures.size())

        // 1. 跨页双形态去重与步数聚合
        val stepsFixture = fixtures[0].asJsonObject
        assertEquals("deduplicate_steps_across_pages_and_parse_both_value_shapes", stepsFixture.get("name").asString)
        val stepsList1 = flattenPages(stepsFixture.getAsJsonArray("steps_pages"))
        val caloriesList1 = toObjectList(stepsFixture.getAsJsonArray("calories_records"))
        val days1 = Normalize.aggregateDailyActivity(stepsList1, caloriesList1, accountNamespace = "acct-1")
        assertEquals(1, days1.size)
        val expectedDay1 = stepsFixture.getAsJsonObject("expected_day")
        assertEquals(LocalDate.parse(expectedDay1.get("date").asString), days1[0].date)
        assertEquals(expectedDay1.get("steps").asLong, days1[0].steps)
        assertEquals(expectedDay1.get("distance_m").asDouble, days1[0].distanceMeters, 1e-6)
        assertEquals(expectedDay1.get("active_kcal").asDouble, days1[0].activeKcal, 1e-6)
        assertEquals(expectedDay1.get("active_kcal_source").asString, days1[0].activeKcalSource.wireName)

        // 2. 独立热量覆盖当日 steps.calories
        val calFixture = fixtures[1].asJsonObject
        assertEquals("explicit_calories_replace_steps_calories", calFixture.get("name").asString)
        val stepsList2 = flattenPages(calFixture.getAsJsonArray("steps_pages"))
        val caloriesList2 = toObjectList(calFixture.getAsJsonArray("calories_records"))
        val days2 = Normalize.aggregateDailyActivity(stepsList2, caloriesList2, accountNamespace = "acct-1")
        assertEquals(1, days2.size)
        val expectedDay2 = calFixture.getAsJsonObject("expected_day")
        assertEquals(LocalDate.parse(expectedDay2.get("date").asString), days2[0].date)
        assertEquals(expectedDay2.get("steps").asLong, days2[0].steps)
        assertEquals(expectedDay2.get("distance_m").asDouble, days2[0].distanceMeters, 1e-6)
        assertEquals(expectedDay2.get("active_kcal").asDouble, days2[0].activeKcal, 1e-6)
        assertEquals(ActiveKcalSource.CALORIES, days2[0].activeKcalSource)
        assertEquals(expectedDay2.get("active_kcal_source").asString, days2[0].activeKcalSource.wireName)

        // 3. 睡眠四阶段编码、起止边界与统计值分离
        val sleepFixture = fixtures[2].asJsonObject
        assertEquals("sleep_four_stage_codes_with_real_fixture_boundaries", sleepFixture.get("name").asString)
        val sleepRecords = toObjectList(sleepFixture.getAsJsonArray("sleep_records"))
        val sessions = Normalize.normalizeSleepRecords(sleepRecords, accountNamespace = "acct-1")
        assertEquals(1, sessions.size)
        val actual = sessions[0]
        val expected = sleepFixture.getAsJsonObject("expected_session")
        assertEquals(Instant.ofEpochSecond(expected.get("start_time").asLong), actual.startTime)
        assertEquals(Instant.ofEpochSecond(expected.get("end_time").asLong), actual.endTime)
        assertEquals(expected.get("session_minutes").asLong, actual.sessionMinutes)
        assertEquals(expected.get("asleep_minutes").asInt, actual.asleepMinutes)
        assertEquals(expected.get("awake_minutes").asInt, actual.awakeMinutes)
        assertEquals(expected.get("in_bed_minutes").asLong, actual.inBedMinutes)
        assertEquals(3000L, actual.inBedSeconds)

        val expectedStages = expected.getAsJsonArray("stages")
        assertEquals(expectedStages.size(), actual.stages.size)
        for (i in 0 until expectedStages.size()) {
            val es = expectedStages[i].asJsonObject
            val asStage = actual.stages[i]
            assertEquals(Instant.ofEpochSecond(es.get("start_time").asLong), asStage.startTime)
            assertEquals(Instant.ofEpochSecond(es.get("end_time").asLong), asStage.endTime)
            assertEquals(es.get("stage").asString, asStage.stage.wireName)
        }
    }

    @Test
    fun sleepRejectsOutOfBoundsAndOverlappingStagesAndDoesNotFabricateMissingStages() {
        val raw = JsonParser.parseString(
            """
            [
              {
                "key": "sleep",
                "sid": "s1",
                "time": 1936719900,
                "zone_offset": 28800,
                "value": {
                  "bedtime": 1936717200,
                  "wake_up_time": 1936719900,
                  "duration": 40,
                  "items": [
                    {"state": 2, "start_time": 1936717000, "end_time": 1936717500},
                    {"state": 3, "start_time": 1936717200, "end_time": 1936718100},
                    {"state": 4, "start_time": 1936718000, "end_time": 1936718600},
                    {"state": 9, "start_time": 1936718600, "end_time": 1936719000}
                  ]
                }
              },
              {
                "key": "sleep",
                "sid": "s2",
                "time": 1936806300,
                "value": {
                  "device_bedtime": 1936803600,
                  "device_wake_up_time": 1936806300,
                  "duration": 45
                }
              }
            ]
            """.trimIndent()
        ).asJsonArray

        val sessions = Normalize.normalizeSleepRecords(toObjectList(raw))
        assertEquals(2, sessions.size)
        // 第一条：越界(state=2)、重叠(state=4)、未知状态(state=9)均被拒绝，仅保留合法的 state=3
        assertEquals(1, sessions[0].stages.size)
        assertEquals(SleepStageType.LIGHT, sessions[0].stages[0].stage)
        // 第二条：无 items，不伪造任何分期
        assertTrue(sessions[1].stages.isEmpty())
        assertNull(sessions[1].zoneOffsetSeconds)
    }

    @Test
    fun mapsHeartRateRestingBodySpO2AndSportRecords() {
        val hrRaw = toObjectList(
            JsonParser.parseString(
                """[{"key":"heart_rate","sid":"hr1","time":1936742400,"zone_offset":28800,"value":"{\"bpm\":72,\"type\":1}"}]"""
            ).asJsonArray
        )
        val hr = Normalize.normalizeHeartRateRecords(hrRaw)
        assertEquals(1, hr.size)
        assertEquals(72, hr[0].bpm)
        assertEquals(1, hr[0].type)

        val rhrRaw = toObjectList(
            JsonParser.parseString(
                """[{"key":"resting_heart_rate","sid":"r1","time":1936742400,"value":{"bpm":58,"date_time":1936738800}}]"""
            ).asJsonArray
        )
        val rhr = Normalize.normalizeRestingHeartRateRecords(rhrRaw)
        assertEquals(1, rhr.size)
        assertEquals(LocalDate.of(2031, 5, 17), rhr[0].statDate)
        assertEquals(Instant.ofEpochSecond(1936738800), rhr[0].measuredAt)
        assertEquals(58, rhr[0].bpm)

        val bodyRaw = toObjectList(
            JsonParser.parseString(
                """[{"key":"weight","sid":"w1","time":1936742400,"value":{"weight":68.5,"body_fat_rate":18.2}}]"""
            ).asJsonArray
        )
        val body = Normalize.normalizeBodyMeasurements(bodyRaw)
        assertEquals(1, body.size)
        assertEquals(68.5, body[0].weightKg!!, 1e-6)
        assertEquals(18.2, body[0].bodyFatPercent!!, 1e-6)

        val spo2Raw = toObjectList(
            JsonParser.parseString(
                """[{"key":"spo2","sid":"o1","time":1936742400,"value":{"spo2":98}}]"""
            ).asJsonArray
        )
        val spo2 = Normalize.normalizeSpO2Records(spo2Raw)
        assertEquals(1, spo2.size)
        assertEquals(98.0, spo2[0].percentage, 1e-6)

        val sportRaw = toObjectList(
            JsonParser.parseString(
                """[{"category":"outdoor_running","key":"run","start_time":1936742400,"end_time":1936744200,"zone_offset":28800,"value":{"duration":1800,"distance":5000,"total_cal":320,"avg_hrm":152,"max_hrm":171,"sport_type":1}}]"""
            ).asJsonArray
        )
        val sports = Normalize.normalizeSportRecords(sportRaw)
        assertEquals(1, sports.size)
        assertEquals("outdoor_running", sports[0].category)
        assertEquals(1800L, sports[0].durationSeconds)
        assertEquals(5000.0, sports[0].distanceMeters!!, 1e-6)
        assertEquals(320.0, sports[0].caloriesKcal!!, 1e-6)
        assertEquals(152, sports[0].avgHeartRate)
        assertEquals(171, sports[0].maxHeartRate)
    }

    @Test
    fun cloudClientStopsPaginationOnDuplicateCursor() {
        val ssecurityB64 = "AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA="
        val requestCounter = AtomicInteger(0)

        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val idx = requestCounter.incrementAndGet()
                val nonceB64 = extractFormField(request.body.readUtf8(), "_nonce")
                val signedNonce = XiaomiProtocol.deriveSignedNonce(
                    ssecurityB64,
                    XiaomiProtocol.decodeBase64(nonceB64)
                )
                val plainResp = when (idx) {
                    1 -> """{"code":0,"result":{"data_list":[{"key":"steps","time":1936742400,"value":{"steps":10}}],"has_more":true,"next_key":"cursor-A"}}"""
                    else -> """{"code":0,"result":{"data_list":[{"key":"steps","time":1936746000,"value":{"steps":20}}],"has_more":true,"next_key":"cursor-A"}}"""
                }
                val encrypted = XiaomiProtocol.encodeBase64(
                    XiaomiProtocol.rc4Drop1024(signedNonce, plainResp.toByteArray(StandardCharsets.UTF_8))
                )
                return MockResponse().setResponseCode(200).setBody(encrypted)
            }
        }
        server.start()

        try {
            val client = XiaomiCloudClient(
                baseClient = OkHttpClient(),
                baseUrl = server.url("/").toString(),
                allowedHosts = setOf(server.hostName),
                requireHttps = false,
                credentialsProvider = { XiaomiCredentials("1001", "TOKEN") },
                sessionProvider = { _, _ ->
                    XiaomiSessionState("1001", ssecurityB64, "SVC_TOKEN", emptyMap())
                },
                sleeper = {}
            )

            val result = client.fetchFitnessData("steps", 1936713600L, 1936799999L)
            assertTrue("Expected pagination to stop on duplicate cursor", result.stoppedByDuplicateCursor)
            assertFalse(result.stoppedByPageLimit)
            assertEquals(2, result.pages.size)
            assertEquals(2, result.items.size)
            assertEquals(2, requestCounter.get())
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun cloudClientRefreshesOnceOnAuthFailureAndBacksOffOn429() {
        val ssecurityB64 = "AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA="
        val callCount = AtomicInteger(0)
        val loginCount = AtomicInteger(0)
        val sleepDelays = mutableListOf<Long>()

        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val n = callCount.incrementAndGet()
                val nonceB64 = extractFormField(request.body.readUtf8(), "_nonce")
                val signedNonce = XiaomiProtocol.deriveSignedNonce(
                    ssecurityB64,
                    XiaomiProtocol.decodeBase64(nonceB64)
                )
                return when (n) {
                    1 -> MockResponse().setResponseCode(429)
                    2 -> {
                        // 返回解密后业务码 -10001，触发单次串行续期并重放
                        val plain = """{"code":-10001,"message":"session expired"}"""
                        val enc = XiaomiProtocol.encodeBase64(
                            XiaomiProtocol.rc4Drop1024(signedNonce, plain.toByteArray(StandardCharsets.UTF_8))
                        )
                        MockResponse().setResponseCode(200).setBody(enc)
                    }
                    else -> {
                        val plain = """{"code":0,"result":{"sport_records":[],"has_more":false}}"""
                        val enc = XiaomiProtocol.encodeBase64(
                            XiaomiProtocol.rc4Drop1024(signedNonce, plain.toByteArray(StandardCharsets.UTF_8))
                        )
                        MockResponse().setResponseCode(200).setBody(enc)
                    }
                }
            }
        }
        server.start()

        try {
            val client = XiaomiCloudClient(
                baseClient = OkHttpClient(),
                baseUrl = server.url("/").toString(),
                allowedHosts = setOf(server.hostName),
                requireHttps = false,
                credentialsProvider = { XiaomiCredentials("1001", "TOKEN") },
                sessionProvider = { _, _ ->
                    val count = loginCount.incrementAndGet()
                    XiaomiSessionState("1001", ssecurityB64, "SVC_TOKEN_$count", emptyMap())
                },
                initialBackoffMs = 100L,
                sleeper = { sleepDelays.add(it) }
            )

            val result = client.fetchSportRecords(1936713600L, 1936799999L)
            assertEquals(1, result.pages.size)
            assertEquals(2, loginCount.get()) // 初次登录 + -10001 触发一次续期
            assertEquals(listOf(100L), sleepDelays) // 429 触发一次退避
            assertEquals(3, callCount.get())

            // 验证 clearSession() 后再次请求会重新触发登录
            client.clearSession()
            val afterClear = client.fetchSportRecords(1936713600L, 1936799999L)
            assertEquals(1, afterClear.pages.size)
            assertEquals(3, loginCount.get())
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun sameDeviceDidAcrossDifferentTimestampsDoesNotCollapseDistinctRecords() {
        val stepsRaw = toObjectList(
            JsonParser.parseString(
                """
                [
                  {"key":"steps","did":"watch-device-001","sid":"src-1","time":1936742400,"value":{"steps":100,"distance":70,"calories":4}},
                  {"key":"steps","did":"watch-device-001","sid":"src-1","time":1936746000,"value":{"steps":250,"distance":180,"calories":10}},
                  {"key":"steps","did":"watch-device-001","sid":"src-1","time":1936746000,"value":"{\"steps\":250,\"distance\":180,\"calories\":10}"}
                ]
                """.trimIndent()
            ).asJsonArray
        )
        val days = Normalize.aggregateDailyActivity(stepsRaw, accountNamespace = "acct-1")
        assertEquals(1, days.size)
        assertEquals(350L, days[0].steps)
        assertEquals(250.0, days[0].distanceMeters, 1e-6)
        assertEquals(14.0, days[0].activeKcal, 1e-6)
    }

    @Test
    fun restingHeartRateMergesSameStatDateKeepingLatestAndFiltersNonFiniteDoubles() {
        val rhrRaw = toObjectList(
            JsonParser.parseString(
                """
                [
                  {"key":"resting_heart_rate","did":"dev-1","sid":"r","time":1936742400,"update_time":100,"value":{"bpm":62,"date_time":1936738800}},
                  {"key":"resting_heart_rate","did":"dev-1","sid":"r","time":1936746000,"update_time":200,"value":{"bpm":57,"date_time":1936742400}}
                ]
                """.trimIndent()
            ).asJsonArray
        )
        val rhr = Normalize.normalizeRestingHeartRateRecords(rhrRaw, accountNamespace = "acct-1")
        assertEquals(1, rhr.size)
        assertEquals(LocalDate.of(2031, 5, 17), rhr[0].statDate)
        assertEquals(57, rhr[0].bpm)
        assertEquals(Instant.ofEpochSecond(1936742400), rhr[0].measuredAt)

        // 验证非有限浮点值（NaN / Infinity）被安全过滤
        val nonFiniteBody = JsonObject().apply {
            addProperty("key", "weight")
            addProperty("time", 1936742400L)
            add("value", JsonObject().apply {
                addProperty("weight", "NaN")
                addProperty("body_fat_rate", "Infinity")
            })
        }
        val body = Normalize.normalizeBodyMeasurements(listOf(nonFiniteBody))
        assertTrue(body.isEmpty())
    }

    private fun flattenPages(pages: com.google.gson.JsonArray): List<JsonObject> {
        val result = mutableListOf<JsonObject>()
        for (p in pages) {
            val list = p.asJsonObject.getAsJsonArray("data_list")
            for (item in list) {
                result.add(item.asJsonObject)
            }
        }
        return result
    }

    private fun toObjectList(array: com.google.gson.JsonArray): List<JsonObject> =
        array.map { it.asJsonObject }

    private fun extractFormField(body: String, key: String): String {
        for (pair in body.split('&')) {
            val idx = pair.indexOf('=')
            if (idx <= 0) continue
            val k = URLDecoder.decode(pair.substring(0, idx), StandardCharsets.UTF_8.name())
            if (k == key) {
                return URLDecoder.decode(pair.substring(idx + 1), StandardCharsets.UTF_8.name())
            }
        }
        error("Form field $key not found")
    }
}
