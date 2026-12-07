package com.bluedeck.data.api

import android.util.Base64
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.TimeUnit

internal const val USER_AGENT_OK_HTTP = "okhttp/3.12.0"

fun newAuPushRegistrationId(): String {
    val random = SecureRandom()
    val alphabet = "0123456789abcdef"
    return buildString(64) {
        repeat(64) { append(alphabet[random.nextInt(alphabet.length)]) }
    }
}

fun newAuUuid(): String = UUID.randomUUID().toString()

internal fun buildCcspStamp(appId: String, cfbBase64: String): String {
    val cfb = Base64.decode(cfbBase64, Base64.DEFAULT)
    val raw = "$appId:${System.currentTimeMillis() / 1000}".encodeToByteArray()
    val stamped = ByteArray(minOf(cfb.size, raw.size)) { index ->
        (cfb[index].toInt() xor raw[index].toInt()).toByte()
    }
    return Base64.encodeToString(stamped, Base64.NO_WRAP)
}

internal fun inMemoryCookieJar(): CookieJar = object : CookieJar {
    private val store = mutableListOf<Cookie>()

    @Synchronized
    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        cookies.forEach { cookie ->
            store.removeAll { it.name == cookie.name && it.domain == cookie.domain && it.path == cookie.path }
            if (cookie.expiresAt > System.currentTimeMillis()) store.add(cookie)
        }
    }

    @Synchronized
    override fun loadForRequest(url: HttpUrl): List<Cookie> =
        store.filter { it.expiresAt > System.currentTimeMillis() && it.matches(url) }
}

internal fun buildRetrofit(
    baseUrl: String,
    client: OkHttpClient
): Retrofit = Retrofit.Builder()
    .baseUrl(baseUrl)
    .client(client)
    .addConverterFactory(GsonConverterFactory.create())
    .build()

internal fun baseOkHttpBuilder(
    cookieJar: CookieJar? = null
): OkHttpClient.Builder {
    val builder = OkHttpClient.Builder()
        .connectTimeout(BluelinkConstants.TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .readTimeout(BluelinkConstants.TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .writeTimeout(BluelinkConstants.TIMEOUT_SECONDS, TimeUnit.SECONDS)
    cookieJar?.let { builder.cookieJar(it) }
    return builder
}
