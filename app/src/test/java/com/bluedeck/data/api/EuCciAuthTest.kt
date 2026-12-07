package com.bluedeck.data.api

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPublicKey
import java.util.Base64
import javax.crypto.Cipher

class EuCciAuthTest {
    @Test fun permitsHyundaiLoginPageButRejectsOtherOriginsAndPaths() {
        val identity = "https://idpconnect-eu.hyundai.com/".toHttpUrl()
        assertTrue(EuCciAuth.allowedAuthorizeRedirect(identity,
            "https://prd.eu-ccapi.hyundai.com/web/v1/user/authorize".toHttpUrl()))
        assertTrue(EuCciAuth.allowedAuthorizeRedirect(identity,
            "https://prd.eu-ccapi.hyundai.com:8080/web/v1/user/authorize".toHttpUrl()))
        for (url in listOf("http://prd.eu-ccapi.hyundai.com/web/v1/user/authorize",
            "https://prd.eu-ccapi.hyundai.com.evil.example/web/v1/user/authorize",
            "https://prd.eu-ccapi.hyundai.com/api/v1/other",
            "https://prd.eu-ccapi.hyundai.com:8443/web/v1/user/authorize")) {
            assertFalse(EuCciAuth.allowedAuthorizeRedirect(identity, url.toHttpUrl()))
        }
    }
    private val production = EuCciConfig.forRegion(Region.EU)!!
    private fun config(server: MockWebServer) = EuCciConfig(production.region,
        server.url("/").toString(), server.url("/").toString(), production.clientId,
        production.redirectUri, production.packageId, production.brand, production.signingKey)
    private fun tokens() = JsonParser.parseString("""{"accessToken":"synthetic-cci","refreshToken":"synthetic-refresh","nonCcsToken":"synthetic-nonccs","exchangeableAccessToken":"synthetic-exchange"}""").asJsonObject

    @Test fun matchesIndependentHyundaiSigningVector() {
        val headers = EuCciAuth.signedHeaders(production, "dev-1", "", 1792000084084)
        assertEquals("df04e3dadd52288ce5b280b368af261272556b5360adbc90a817a167526e2946", headers["X-Fingerprint"])
        val plain = "{\"accessToken\":\"synthetic\"}"
        assertEquals(EuCciAuth.fingerprint(headers, production.signingKey, plain),
            EuCciAuth.fingerprint(headers, production.signingKey, " \t\n$plain\r"))
        assertNotEquals(EuCciAuth.fingerprint(headers, production.signingKey, plain),
            EuCciAuth.fingerprint(headers, production.signingKey, plain + "\u00a0"))
    }

    @Test fun rsaEncryptsFullUnicodePasswordWithoutTruncation() {
        val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val pub = pair.public as RSAPublicKey
        val enc = Base64.getUrlEncoder().withoutPadding()
        val password = "synthetic-password-over-20-characters-£"
        val hex = EuCciAuth.encryptPassword(enc.encodeToString(pub.modulus.toByteArray()),
            enc.encodeToString(pub.publicExponent.toByteArray()), password)
        val cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding").apply { init(Cipher.DECRYPT_MODE, pair.private) }
        assertEquals(password, String(cipher.doFinal(hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()), Charsets.UTF_8))
    }

    @Test fun validatesRedirectHostPathAndState() {
        val redirect = production.redirectUri
        assertEquals("synthetic", EuCciAuth.authorizationCode("$redirect?state=expected&code=synthetic", redirect, "expected"))
        for (url in listOf("https://evil.example/redirect?state=expected&code=synthetic",
            "$redirect?state=wrong&code=synthetic", "$redirect/other?state=expected&code=synthetic")) {
            try { EuCciAuth.authorizationCode(url, redirect, "expected"); fail("Invalid redirect accepted") }
            catch (_: EuAuthFailure) { }
        }
    }

    @Test fun signInDiagnosticsDoNotExposeRedirectSecrets() {
        val redirect = production.redirectUri
        val cases = mapOf(
            "$redirect?state=wrong&code=synthetic-secret" to "EU-S2",
            "$redirect?state=expected" to "EU-S3",
            "https://prd.eu-ccapi.hyundai.com:8080/web/v1/user/authorization?token=synthetic-secret" to "EU-S4",
            "https://idpconnect-eu.hyundai.com/auth/api/v2/user/oauth2/authorize?reqUsername=synthetic-secret" to "EU-S5",
            "https://other.example/?code=synthetic-secret" to "EU-S6")
        cases.forEach { (url, expected) ->
            try { EuCciAuth.authorizationCode(url, redirect, "expected"); fail("Unexpected success") }
            catch (e: EuAuthFailure) {
                assertTrue(e.message!!.contains(expected))
                assertFalse(e.message!!.contains("synthetic-secret"))
                assertFalse(e.message!!.contains("https://"))
            }
        }
    }

    @Test fun interpretsRelativeAndEpochExpiryWithSafetyMargin() {
        val now = 1792000084084L
        assertEquals(now + 3480000, EuCciAuth.expiry(3600, now))
        assertEquals(now + 3480000, EuCciAuth.expiry(now / 1000 + 3600, now))
        assertEquals(now + 3480000, EuCciAuth.expiry(-1, now))
    }

    @Test fun rotatesFullBundleSignsExactBodyAndExchangesCcs() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"accessToken":"synthetic-new-cci","refreshToken":"synthetic-new-refresh"}"""))
            server.enqueue(MockResponse().setBody("""{"accessToken":"synthetic-ccs","expiresTime":3600}"""))
            val auth = EuCciAuth(config(server))
            val old = EuCciSession(production.region, "synthetic@example.com", "dev-1", tokens())
            var saved: EuCciSession? = null
            val fresh = auth.refresh(old) { saved = it }
            assertEquals("synthetic-new-refresh", saved!!.tokens["refreshToken"].asString)
            assertEquals("synthetic-exchange", fresh.tokens["exchangeableAccessToken"].asString)
            assertEquals("synthetic-ccs", fresh.ccsToken)
            val req = server.takeRequest()
            assertEquals("/auth/v2/token-refresh", req.path)
            val body = req.body.readUtf8()
            val headers = listOf("client-id", "client-name", "client-version", "client-os-code", "client-os-version", "X-Timestamp")
                .associateWith { req.getHeader(it)!! }
            assertEquals(EuCciAuth.fingerprint(headers, production.signingKey, body), req.getHeader("X-Fingerprint"))
            val json = JsonParser.parseString(body).asJsonObject
            assertEquals(7, json.size())
            assertEquals("synthetic-refresh", json["refreshToken"].asString)
            val ccs = server.takeRequest()
            assertEquals("/auth/v1/token-exchange?serviceType=CCS", ccs.path)
            assertEquals("Bearer synthetic-new-cci", ccs.getHeader("authorization"))
            assertEquals("synthetic-nonccs", ccs.getHeader("Authentication"))
            assertEquals(fresh.toJson(), EuCciSession.fromJson(fresh.toJson()).toJson())
            assertFalse(fresh.toString().contains("synthetic-ccs"))
        }
    }

    @Test fun rotationSurvivesCcsFailureAndServerSecretsStayOutOfErrors() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"refreshToken":"synthetic-rotated"}"""))
            server.enqueue(MockResponse().setResponseCode(400).setBody("""{"code":9036,"message":"synthetic-secret-must-not-appear"}"""))
            var saved: EuCciSession? = null
            try {
                EuCciAuth(config(server)).refresh(EuCciSession(production.region, "test", "dev", tokens())) { saved = it }
                fail("Server rejection accepted")
            } catch (e: EuAuthFailure) {
                assertTrue(e.message!!.contains("9036"))
                assertFalse(e.message!!.contains("synthetic-secret"))
            }
            assertEquals("synthetic-rotated", saved!!.tokens["refreshToken"].asString)
            assertEquals(2, server.requestCount) // No unsigned or password retry.
        }
    }

    @Test fun passwordLoginUsesCookiesRsaAndSignedCodeExchange() = runBlocking {
        MockWebServer().use { server ->
            val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
            val pub = pair.public as RSAPublicKey
            val enc = Base64.getUrlEncoder().withoutPadding()
            val cert = JsonObject().apply { add("retValue", JsonObject().apply {
                addProperty("kid", "test"); addProperty("n", enc.encodeToString(pub.modulus.toByteArray()))
                addProperty("e", enc.encodeToString(pub.publicExponent.toByteArray()))
            }) }
            server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                var state = ""
                override fun dispatch(req: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                    val url = req.requestUrl!!
                    return when (url.encodedPath) {
                        "/auth/api/v2/user/oauth2/authorize" -> {
                            state = url.queryParameter("state")!!
                            MockResponse().setHeader("Set-Cookie", "session=synthetic; Path=/auth").setBody("login")
                        }
                        "/auth/api/v1/accounts/certs" -> MockResponse().setBody(cert.toString())
                        "/auth/account/signin" -> {
                            assertTrue(req.getHeader("Cookie")!!.contains("session=synthetic"))
                            val body = req.body.readUtf8()
                            assertFalse(body.contains("synthetic-password"))
                            assertTrue(body.contains("encryptedPassword=true"))
                            MockResponse().setResponseCode(302).setHeader("Location", "${production.redirectUri}?state=$state&code=synthetic-code")
                        }
                        "/auth/v1/token" -> MockResponse().setBody(tokens().toString())
                        "/auth/v1/token-exchange" -> MockResponse().setBody("""{"accessToken":"synthetic-ccs","expiresTime":3600}""")
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
            val result = EuCciAuth(config(server)).login("synthetic@example.com", "synthetic-password", "dev")
            assertEquals("synthetic-ccs", result.ccsToken)
            assertEquals(5, server.requestCount)
        }
    }
}
