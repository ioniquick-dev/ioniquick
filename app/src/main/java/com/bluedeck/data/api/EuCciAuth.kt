package com.bluedeck.data.api

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.math.BigInteger
import java.security.KeyFactory
import java.security.spec.RSAPublicKeySpec
import java.time.OffsetDateTime
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

// Protocol derived from Hyundai-Kia-Connect's MIT-licensed EU implementation.
// See THIRD-PARTY-EU-AUTH.txt. No password, token, URL or response body is logged.
internal class EuAuthFailure(message: String) : Exception(message)

internal class EuCciConfig(
    val region: String, val identityUrl: String, val apiUrl: String,
    val clientId: String, val redirectUri: String, val packageId: String,
    val brand: String, val signingKey: String
) {
    companion object {
        fun forRegion(region: Region): EuCciConfig? = when (region) {
            Region.EU -> EuCciConfig(region.name, region.euIdentityBaseUrl,
                "https://cci-api-eu.hyundai.com", "4f4953b5-02e1-4dbc-8599-87e983ee1be5",
                "https://oneapp.hyundai.com/redirect", "com.hyundai.oneapp.eu", "Hyundai",
                "OsZDfDuCyVX" + "yfqjCoA2JbX" + "2MrLpGwNBC")
            else -> null // Other regions retain their existing authentication implementation.
        }
    }
}

/** Deliberately not a data class: default toString must never expose token fields. */
internal class EuCciSession(
    val region: String, val username: String, val deviceId: String,
    val tokens: JsonObject, val ccsToken: String = "", val expiresAt: Long = 0
) {
    fun toJson(): String = JsonObject().apply {
        addProperty("region", region); addProperty("username", username)
        addProperty("deviceId", deviceId); add("tokens", tokens)
        addProperty("ccsToken", ccsToken); addProperty("expiresAt", expiresAt)
    }.toString()

    companion object {
        fun fromJson(value: String): EuCciSession {
            try {
                val j = JsonParser.parseString(value).asJsonObject
                return EuCciSession(j.get("region").asString, j.get("username").asString,
                    j.get("deviceId").asString, j.getAsJsonObject("tokens"),
                    j.get("ccsToken").asString, j.get("expiresAt").asLong)
            } catch (_: Exception) { throw EuAuthFailure("Stored Europe session is unreadable. Sign in again.") }
        }
    }
}

internal class EuCciAuth(
    private val config: EuCciConfig,
    private val client: OkHttpClient = baseOkHttpBuilder().followRedirects(false).retryOnConnectionFailure(false).build(),
    private val now: () -> Long = System::currentTimeMillis
) {
    suspend fun login(username: String, password: String, deviceId: String): EuCciSession = withContext(Dispatchers.IO) {
        val identity = config.identityUrl.trimEnd('/').toHttpUrl()
        val loginClient = client.newBuilder().cookieJar(inMemoryCookieJar()).followRedirects(false).build()
        val state = UUID.randomUUID().toString()
        val authorize = identity.newBuilder().encodedPath("/auth/api/v2/user/oauth2/authorize")
            .addQueryParameter("response_type", "code").addQueryParameter("client_id", config.clientId)
            .addQueryParameter("redirect_uri", config.redirectUri).addQueryParameter("lang", "en")
            .addQueryParameter("state", state).addQueryParameter("country", "gb").build()
        // Hyundai serves the authorize page on CCAPI, but accepts credentials only at IDPConnect.
        var url = authorize
        var loaded = false
        for (step in 0 until 8) {
            loginClient.newCall(Request.Builder().url(url).header("User-Agent", MOBILE_UA).build()).execute().use { response ->
                if (response.code in 300..399) {
                    val next = response.header("Location")?.let { url.resolve(it) }
                        ?: throw EuAuthFailure("Europe authorize returned an invalid redirect.")
                    if (!allowedAuthorizeRedirect(identity, next)) {
                        throw EuAuthFailure("Europe login stopped at an unrecognized redirect. The app's login flow may need updating; this does not establish an account-consent problem.")
                    }
                    url = next
                } else {
                    if (!response.isSuccessful) throw EuAuthFailure("Europe authorize failed (HTTP ${response.code}).")
                    loaded = true
                }
            }
            if (loaded) break
        }
        if (!loaded) throw EuAuthFailure("Europe authorize redirected too many times.")
        val certUrl = identity.newBuilder().encodedPath("/auth/api/v1/accounts/certs").build()
        val cert = loginClient.newCall(Request.Builder().url(certUrl).header("User-Agent", MOBILE_UA).build())
            .execute().use { response ->
                if (!response.isSuccessful) throw EuAuthFailure("Europe public-key request failed (HTTP ${response.code}).")
                parse(response.body?.string()).getAsJsonObject("retValue")
                    ?: throw EuAuthFailure("Europe public-key response was invalid.")
            }
        val encrypted = encryptPassword(cert.get("n").asString, cert.get("e").asString, password)
        val form = FormBody.Builder().add("client_id", config.clientId)
            .add("encryptedPassword", "true").add("password", encrypted)
            .add("redirect_uri", config.redirectUri).add("scope", "").add("nonce", "")
            .add("state", state).add("username", username).add("connector_session_key", "")
            .add("kid", cert.get("kid").asString).add("_csrf", "").build()
        val signin = identity.newBuilder().encodedPath("/auth/account/signin").build()
        val code = loginClient.newCall(Request.Builder().url(signin).header("User-Agent", MOBILE_UA)
            .post(form).build()).execute().use { response ->
            if (response.code != 302) throw EuAuthFailure("Europe sign-in failed (HTTP ${response.code}). Complete any verification in the official app, then retry.")
            authorizationCode(response.header("Location"), config.redirectUri, state)
        }
        val tokens = post("/auth/v1/token", deviceId, query = "code" to code)
        requireTokens(tokens)
        exchange(EuCciSession(config.region, username, deviceId, tokens))
    }

    suspend fun refresh(session: EuCciSession, saveRotated: suspend (EuCciSession) -> Unit): EuCciSession = withContext(Dispatchers.IO) {
        if (session.region != config.region) throw EuAuthFailure("Europe account region changed. Sign in again.")
        val body = JsonObject().apply { TOKEN_FIELDS.forEach { addProperty(it, session.tokens.get(it)?.asString.orEmpty()) } }.toString()
        val next = post("/auth/v2/token-refresh", session.deviceId, body)
        val merged = session.tokens.deepCopy()
        TOKEN_FIELDS.forEach { field -> next.get(field)?.takeUnless { it.isJsonNull }?.asString
            ?.takeIf { it.isNotBlank() }?.let { merged.addProperty(field, it) } }
        requireTokens(merged)
        val rotated = EuCciSession(session.region, session.username, session.deviceId, merged,
            session.ccsToken, session.expiresAt)
        // Save rotation before CCS exchange: a network failure must not lose the new refresh token.
        saveRotated(rotated)
        exchange(rotated)
    }

    private fun exchange(session: EuCciSession): EuCciSession {
        val json = post("/auth/v1/token-exchange", session.deviceId, query = "serviceType" to "CCS", tokens = session.tokens)
        val access = json.get("accessToken")?.asString?.takeIf { it.isNotBlank() }
            ?: throw EuAuthFailure("Europe CCS exchange returned no access token.")
        return EuCciSession(session.region, session.username, session.deviceId, session.tokens, access,
            expiry(json.get("expiresTime")?.asLong ?: 3600, now()))
    }

    private fun post(path: String, deviceId: String, body: String = "", query: Pair<String, String>? = null, tokens: JsonObject? = null): JsonObject {
        val url = config.apiUrl.toHttpUrl().newBuilder().encodedPath(path).apply {
            query?.let { addQueryParameter(it.first, it.second) }
        }.build()
        val headers = signedHeaders(config, deviceId, body, now())
        val request = Request.Builder().url(url)
        headers.forEach { (name, value) -> request.header(name, value) }
        tokens?.let {
            request.header("authorization", "Bearer " + it.get("accessToken").asString.removePrefix("Bearer "))
            request.header("Authentication", it.get("nonCcsToken")?.asString.orEmpty())
            request.header("exchangeable-token", it.get("exchangeableAccessToken")?.asString.orEmpty())
            request.header("non-ccs-token", it.get("nonCcsToken")?.asString.orEmpty())
        }
        request.post(body.toRequestBody(if (body.isEmpty()) null else "application/json; charset=utf-8".toMediaType()))
        return client.newCall(request.build()).execute().use { response ->
            val json = runCatching { parse(response.body?.string()) }.getOrNull()
            if (!response.isSuccessful) {
                val code = json?.get("code")?.takeIf { it.isJsonPrimitive }?.asString
                    ?.takeIf { it.matches(Regex("[0-9]{1,6}")) }
                val detail = if (code == null) "" else ", code $code"
                throw EuAuthFailure("Europe ${path.substringAfterLast('/')} failed (HTTP ${response.code}$detail). " +
                    if (code in setOf("9035", "9036", "9037")) "Hyundai rejected the app signature or timestamp. Check automatic date/time; the app identity may need updating."
                    else "Retry later; if the session has expired, sign in again. Complete any account verification in the official app.")
            }
            val result = json ?: throw EuAuthFailure("Europe authentication returned an invalid response.")
            // The refresh response can rotate this token through the t cookie.
            if (path == "/auth/v2/token-refresh") {
                response.headers("Set-Cookie").mapNotNull { okhttp3.Cookie.parse(url, it) }
                    .firstOrNull { it.name == "t" && it.value.isNotBlank() }
                    ?.let { result.addProperty("exchangeableAccessToken", it.value) }
            }
            result
        }
    }

    companion object {
        internal fun allowedAuthorizeRedirect(identity: okhttp3.HttpUrl, next: okhttp3.HttpUrl): Boolean {
            if (next.scheme == identity.scheme && next.host == identity.host && next.port == identity.port) return true
            return identity.scheme == "https" && identity.host == "idpconnect-eu.hyundai.com" &&
                next.scheme == "https" && next.host == "prd.eu-ccapi.hyundai.com" &&
                next.port in setOf(443, 8080) && next.encodedPath.startsWith("/web/v1/user/")
        }
        private const val MOBILE_UA = "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36_CCS_APP_AOS"
        private val TOKEN_FIELDS = listOf("accessToken", "refreshToken", "exchangeableAccessToken",
            "exchangeableRefreshToken", "nonCcsToken", "nonCcsRefreshToken", "idToken")
        private fun parse(body: String?): JsonObject = try { JsonParser.parseString(body).asJsonObject }
            catch (_: Exception) { throw EuAuthFailure("Europe authentication returned an invalid response.") }
        private fun requireTokens(tokens: JsonObject) {
            if (listOf("accessToken", "refreshToken").any { tokens.get(it)?.asString.isNullOrBlank() })
                throw EuAuthFailure("Europe authentication returned an incomplete token bundle.")
        }
        internal fun authorizationCode(location: String?, redirect: String, state: String): String {
            val url = runCatching { location?.toHttpUrl() }.getOrNull()
            val expected = redirect.toHttpUrl()
            if (url == null) throw EuAuthFailure("Europe sign-in returned no readable redirect (EU-S1).")
            val callback = url.scheme == expected.scheme && url.host == expected.host &&
                url.port == expected.port && url.encodedPath == expected.encodedPath
            if (callback) {
                if (url.queryParameter("state") != state) {
                    throw EuAuthFailure("Europe sign-in reached the callback but its security state was missing or different (EU-S2). The app rejected it; this is not a PIN error.")
                }
                url.queryParameter("code")?.takeIf { it.isNotBlank() }?.let { return it }
                throw EuAuthFailure("Europe sign-in reached the callback without an authorization code (EU-S3).")
            }
            val knownLoginHost = url.scheme == "https" && url.host in setOf(
                "idpconnect-eu.hyundai.com", "prd.eu-ccapi.hyundai.com") && url.port in setOf(443, 8080)
            if (knownLoginHost && url.encodedPath == "/web/v1/user/authorization") {
                throw EuAuthFailure("Hyundai redirected sign-in to account authorization (EU-S4). Check for outstanding consent in the official myHyundai app.")
            }
            if (knownLoginHost && url.encodedPath.contains("authorize")) {
                throw EuAuthFailure("Hyundai returned sign-in to its login page (EU-S5). This can mean credentials were rejected or an account/browser step is required. The vehicle PIN was not checked.")
            }
            throw EuAuthFailure("Europe sign-in redirected outside the expected callback (EU-S6). No authorization code was accepted. The login flow needs further investigation.")
        }
        internal fun encryptPassword(n: String, e: String, password: String): String {
            val decoder = Base64.getUrlDecoder()
            val key = KeyFactory.getInstance("RSA").generatePublic(RSAPublicKeySpec(
                BigInteger(1, decoder.decode(n)), BigInteger(1, decoder.decode(e))))
            return Cipher.getInstance("RSA/ECB/PKCS1Padding").run {
                init(Cipher.ENCRYPT_MODE, key)
                val plain = password.toByteArray(Charsets.UTF_8)
                try { doFinal(plain).joinToString("") { "%02x".format(it.toInt() and 255) } }
                finally { plain.fill(0) }
            }
        }
        internal fun expiry(value: Long, now: Long): Long {
            val seconds = if (value in 120..86400) value
                else if (value > now / 1000 && value <= now / 1000 + 86400) value - now / 1000
                else 3600
            return now + (seconds - 120) * 1000
        }
        internal fun fingerprint(headers: Map<String, String>, keySuffix: String, body: String): String {
            val identity = listOf("client-id", "client-name", "client-version", "client-os-code").joinToString("") { headers[it].orEmpty() }
            val message = identity + headers["client-os-version"] + headers["X-Timestamp"] + body.filterNot { it in " \t\n\u000b\u000c\r" }
            return Mac.getInstance("HmacSHA256").run {
                init(SecretKeySpec((identity + keySuffix).toByteArray(Charsets.UTF_8), "HmacSHA256"))
                doFinal(message.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 255) }
            }
        }
        internal fun signedHeaders(config: EuCciConfig, deviceId: String, body: String, timestamp: Long): Map<String, String> {
            val headers = linkedMapOf("client-id" to config.packageId, "client-name" to "${config.brand}EU",
                "client-version" to "1.4.0", "client-os-code" to "android", "client-os-version" to "14",
                "client-device-id" to deviceId, "client-device-model" to "SM-S918B",
                "client-notification-provider-type" to "FCM", "locale" to "EN",
                "timezone" to OffsetDateTime.now().offset.id.replace("Z", "+00:00"),
                "App-Request-Id" to "${UUID.randomUUID().toString().replace("-", "").take(24).uppercase()}_${deviceId.replace("-", "")}_AOS",
                "X-Brand" to config.brand, "X-Region" to "eu", "User-Agent" to "okhttp/4.12.0",
                "Accept" to "*/*", "Accept-Language" to "en", "X-Timestamp" to timestamp.toString())
            headers["X-Fingerprint"] = fingerprint(headers, config.signingKey, body)
            return headers
        }
    }
}
