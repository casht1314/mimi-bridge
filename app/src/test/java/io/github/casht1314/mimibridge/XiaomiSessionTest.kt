package io.github.casht1314.mimibridge

import io.github.casht1314.mimibridge.cloud.LoginPayloadResult
import io.github.casht1314.mimibridge.cloud.XiaomiAuthException
import io.github.casht1314.mimibridge.cloud.XiaomiCloudException
import io.github.casht1314.mimibridge.cloud.XiaomiCredentials
import io.github.casht1314.mimibridge.cloud.XiaomiSession
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class XiaomiSessionTest {

    @Test
    fun loginPayloadFixturesMatchExpectedOutcomes() {
        val root = XiaomiProtocolTest.loadProtocolVectors()
        val fixtures = root.getAsJsonArray("login_payload_fixtures")
        assertEquals(2, fixtures.size())

        for (elem in fixtures) {
            val fixture = elem.asJsonObject
            val name = fixture.get("name").asString
            val rawResponse = fixture.get("raw_response").asString
            val expectedOutcome = fixture.get("expected_outcome").asString

            when (expectedOutcome) {
                "persist_refreshed_pass_token" -> {
                    val result = XiaomiSession.parseLoginPayload(rawResponse)
                    assertTrue("[$name] expected Success", result is LoginPayloadResult.Success)
                    val success = result as LoginPayloadResult.Success
                    assertEquals("SYNTHETIC_REFRESHED_PASS_TOKEN_ONLY", success.passToken)
                    assertEquals(
                        "AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA=",
                        success.ssecurity
                    )
                    assertEquals(
                        "https://account.xiaomi.com/fixture/miothealth",
                        success.location
                    )
                }
                "verification_required" -> {
                    val result = XiaomiSession.parseLoginPayload(rawResponse)
                    assertTrue(
                        "[$name] expected VerificationRequired",
                        result is LoginPayloadResult.VerificationRequired
                    )
                    val verification = result as LoginPayloadResult.VerificationRequired
                    assertEquals(
                        XiaomiSession.VERIFICATION_REQUIRED_MESSAGE,
                        verification.message
                    )
                }
                else -> fail("Unexpected fixture outcome: $expectedOutcome")
            }
        }
    }

    @Test
    fun notificationUrlTakesPrecedenceEvenWhenRegularFieldsExist() {
        val mixedRaw = "&&&START&&&{\"code\":0,\"userId\":\"1001\",\"passToken\":\"NEW_TOKEN\"," +
            "\"ssecurity\":\"AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA=\"," +
            "\"location\":\"https://account.xiaomi.com/fixture/miothealth\"," +
            "\"notificationUrl\":\"https://account.xiaomi.com/fe/service/identity/authStart\"}"

        val result = XiaomiSession.parseLoginPayload(mixedRaw)
        assertTrue(result is LoginPayloadResult.VerificationRequired)
        assertEquals(
            XiaomiSession.VERIFICATION_REQUIRED_MESSAGE,
            (result as LoginPayloadResult.VerificationRequired).message
        )
    }

    @Test
    fun missingPrefixThrowsInvalidResponse() {
        try {
            XiaomiSession.parseLoginPayload("{\"code\":0}")
            fail("Expected InvalidResponse")
        } catch (e: XiaomiAuthException.InvalidResponse) {
            assertTrue(e.message!!.contains("prefix"))
        }
    }

    @Test
    fun disallowNonAllowlistedHostAndNonHttps() {
        val session = XiaomiSession()

        // 核实通过的小米官方 HTTPS 主机应放行
        assertEquals("sts-hlth.io.mi.com", session.validateAllowedUrl("https://sts-hlth.io.mi.com/sts").host)
        assertEquals("hlth.io.mi.com", session.validateAllowedUrl("https://hlth.io.mi.com/app/v1/data/get_fitness_data_by_time").host)

        try {
            session.validateAllowedUrl("https://evil.example.com/sts")
            fail("Expected DisallowedHost for unapproved domain")
        } catch (_: XiaomiAuthException.DisallowedHost) {
            // expected
        }

        try {
            session.validateAllowedUrl("https://account.xiaomi.com.evil.com/sts")
            fail("Expected DisallowedHost for suffix spoof domain")
        } catch (_: XiaomiAuthException.DisallowedHost) {
            // expected
        }

        try {
            session.validateAllowedUrl("http://account.xiaomi.com/pass/serviceLogin")
            fail("Expected DisallowedHost for non-HTTPS URL")
        } catch (_: XiaomiAuthException.DisallowedHost) {
            // expected
        }
    }

    @Test
    fun loginRefreshesPassTokenAndExtractsServiceTokenWithoutAutoRedirect() {
        val server = MockWebServer()
        server.start()
        try {
            val locationUrl = server.url("/fixture/miothealth").toString()
            val loginRaw = "&&&START&&&{\"code\":0,\"userId\":\"123456\"," +
                "\"passToken\":\"SYNTHETIC_REFRESHED_PASS_TOKEN_ONLY\"," +
                "\"ssecurity\":\"AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA=\"," +
                "\"location\":\"$locationUrl\"}"

            server.enqueue(MockResponse().setResponseCode(200).setBody(loginRaw))
            // 返回 302 跳转 + Set-Cookie，验证不会自动跟随跳转且能正确提取 serviceToken
            server.enqueue(
                MockResponse()
                    .setResponseCode(302)
                    .addHeader("Location", "https://evil.example.com/should-not-follow")
                    .addHeader("Set-Cookie", "serviceToken=SYNTHETIC_SERVICE_TOKEN; Path=/; HttpOnly")
                    .addHeader("Set-Cookie", "cUserId=SYNTHETIC_CUID; Path=/")
            )

            val session = XiaomiSession(
                baseClient = OkHttpClient(),
                serviceLoginUrl = server.url("/pass/serviceLogin?_json=true&sid=miothealth").toString(),
                allowedHosts = setOf(server.hostName),
                requireHttps = false
            )

            var persistedPassToken: String? = null
            val state = session.login(
                credentials = XiaomiCredentials("123456", "OLD_PASS_TOKEN"),
                onPassTokenRefreshed = { persistedPassToken = it }
            )

            assertEquals("SYNTHETIC_REFRESHED_PASS_TOKEN_ONLY", persistedPassToken)
            assertEquals("123456", state.userId)
            assertEquals("SYNTHETIC_SERVICE_TOKEN", state.serviceToken)
            assertEquals("SYNTHETIC_CUID", state.cookies["cUserId"])

            // 仅发起 2 次请求：serviceLogin 与显式 location，不跟随 302
            assertEquals(2, server.requestCount)
            val req1 = server.takeRequest()
            assertEquals("userId=123456; passToken=OLD_PASS_TOKEN", req1.getHeader("Cookie"))
            val req2 = server.takeRequest()
            assertNull("location request must not carry account passToken cookie", req2.getHeader("Cookie"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun loginBlocksDisallowedLocationRedirectHost() {
        val server = MockWebServer()
        server.start()
        try {
            val loginRaw = "&&&START&&&{\"code\":0,\"userId\":\"123456\"," +
                "\"ssecurity\":\"AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA=\"," +
                "\"location\":\"https://untrusted.example.com/steal\"}"
            server.enqueue(MockResponse().setResponseCode(200).setBody(loginRaw))

            val session = XiaomiSession(
                baseClient = OkHttpClient(),
                serviceLoginUrl = server.url("/pass/serviceLogin").toString(),
                allowedHosts = setOf(server.hostName),
                requireHttps = false
            )

            try {
                session.login(XiaomiCredentials("123456", "TOKEN"))
                fail("Expected DisallowedHost")
            } catch (e: XiaomiAuthException.DisallowedHost) {
                assertEquals("DISALLOWED_HOST:untrusted.example.com", e.diagCode)
                assertEquals(1, server.requestCount)
            }
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun loginTreats429And5xxAsTransientFailure() {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setResponseCode(503))

            val locationUrl = server.url("/fixture/miothealth").toString()
            val loginRaw = "&&&START&&&{\"code\":0,\"userId\":\"123456\"," +
                "\"ssecurity\":\"AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA=\"," +
                "\"location\":\"$locationUrl\"}"
            server.enqueue(MockResponse().setResponseCode(200).setBody(loginRaw))
            server.enqueue(MockResponse().setResponseCode(429))

            val session = XiaomiSession(
                baseClient = OkHttpClient(),
                serviceLoginUrl = server.url("/pass/serviceLogin").toString(),
                allowedHosts = setOf(server.hostName),
                requireHttps = false
            )

            try {
                session.login(XiaomiCredentials("123456", "TOKEN"))
                fail("Expected TransientFailure on 503 serviceLogin")
            } catch (_: XiaomiCloudException.TransientFailure) {
                // expected
            }

            try {
                session.login(XiaomiCredentials("123456", "TOKEN"))
                fail("Expected TransientFailure on 429 location exchange")
            } catch (_: XiaomiCloudException.TransientFailure) {
                // expected
            }
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun loginForwardsDeviceIdAndUserAgentAndFollowsAllowlistedRedirectsBounded() {
        val server = MockWebServer()
        server.start()
        try {
            val hop1Url = server.url("/sts/hop1").toString()
            val hop2Url = server.url("/sts/hop2").toString()
            val loginRaw = "&&&START&&&{\"code\":0,\"userId\":\"123456\"," +
                "\"ssecurity\":\"AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA=\"," +
                "\"location\":\"$hop1Url\"}"

            server.enqueue(MockResponse().setResponseCode(200).setBody(loginRaw))
            // 第一跳：302 跳到白名单内的 hop2，下发中间 cookie，不带 serviceToken
            server.enqueue(
                MockResponse()
                    .setResponseCode(302)
                    .addHeader("Location", hop2Url)
                    .addHeader("Set-Cookie", "cUserId=SYNTHETIC_CUID; Path=/")
            )
            // 第二跳：200 下发 serviceToken
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .addHeader("Set-Cookie", "serviceToken=SYNTHETIC_MULTI_HOP_TOKEN; Path=/")
            )

            val customUa = "Mozilla/5.0 SyntheticDesktop"
            val session = XiaomiSession(
                baseClient = OkHttpClient(),
                serviceLoginUrl = server.url("/pass/serviceLogin").toString(),
                allowedHosts = setOf(server.hostName),
                requireHttps = false
            )

            val state = session.login(
                XiaomiCredentials(
                    userId = "123456",
                    passToken = "PASS_TOKEN",
                    deviceId = "wb_synthetic_dev",
                    userAgent = customUa
                )
            )

            assertEquals("SYNTHETIC_MULTI_HOP_TOKEN", state.serviceToken)
            assertEquals("SYNTHETIC_CUID", state.cookies["cUserId"])
            assertEquals(3, server.requestCount)

            val req1 = server.takeRequest()
            assertEquals("userId=123456; passToken=PASS_TOKEN; deviceId=wb_synthetic_dev", req1.getHeader("Cookie"))
            assertEquals(customUa, req1.getHeader("User-Agent"))

            val req2 = server.takeRequest()
            assertNull("hop1 must not carry passToken cookie", req2.getHeader("Cookie"))
            assertEquals(customUa, req2.getHeader("User-Agent"))

            val req3 = server.takeRequest()
            assertNull("hop2 must not carry passToken cookie", req3.getHeader("Cookie"))
            assertEquals(customUa, req3.getHeader("User-Agent"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun loginBlocksDisallowedHostOnStsRedirectHop() {
        val server = MockWebServer()
        server.start()
        try {
            val hop1Url = server.url("/sts/hop1").toString()
            val loginRaw = "&&&START&&&{\"code\":0,\"userId\":\"123456\"," +
                "\"ssecurity\":\"AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA=\"," +
                "\"location\":\"$hop1Url\"}"
            server.enqueue(MockResponse().setResponseCode(200).setBody(loginRaw))
            server.enqueue(
                MockResponse()
                    .setResponseCode(302)
                    .addHeader("Location", "https://evil.example.com/phish")
            )

            val session = XiaomiSession(
                baseClient = OkHttpClient(),
                serviceLoginUrl = server.url("/pass/serviceLogin").toString(),
                allowedHosts = setOf(server.hostName),
                requireHttps = false
            )

            try {
                session.login(XiaomiCredentials("123456", "PASS_TOKEN"))
                fail("Expected DisallowedHost on 302 redirect to unapproved host")
            } catch (e: XiaomiAuthException.DisallowedHost) {
                assertEquals("DISALLOWED_HOST:evil.example.com", e.diagCode)
            }
        } finally {
            server.shutdown()
        }
    }
}
