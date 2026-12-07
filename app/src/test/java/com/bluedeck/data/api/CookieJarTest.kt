package com.bluedeck.data.api

import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test

class CookieJarTest {
    @Test fun domainCookieCrossesHyundaiLoginHostsButNotUnrelatedDomains() {
        val jar = inMemoryCookieJar()
        val page = "https://prd.eu-ccapi.hyundai.com:8080/web/v1/user/authorize".toHttpUrl()
        val session = Cookie.Builder().name("session").value("synthetic")
            .domain("hyundai.com").path("/").build()
        jar.saveFromResponse(page, listOf(session))
        assertEquals(listOf(session), jar.loadForRequest("https://idpconnect-eu.hyundai.com/auth/account/signin".toHttpUrl()))
        assertTrue(jar.loadForRequest("https://hyundai.com.evil.example/".toHttpUrl()).isEmpty())
        assertTrue(jar.loadForRequest("https://kia.com/".toHttpUrl()).isEmpty())
    }

    @Test fun cookieReplacementAndDeletionUseNameDomainAndPath() {
        val jar = inMemoryCookieJar()
        val url = "https://example.com/auth/login".toHttpUrl()
        val root = Cookie.Builder().name("session").value("root").domain("example.com").path("/").build()
        val auth = Cookie.Builder().name("session").value("auth").domain("example.com").path("/auth").build()
        jar.saveFromResponse(url, listOf(root, auth))
        assertEquals(2, jar.loadForRequest(url).size)
        jar.saveFromResponse(url, listOf(Cookie.Builder().name("session").value("rotated").domain("example.com").path("/auth").build()))
        assertEquals(setOf("root", "rotated"), jar.loadForRequest(url).map { it.value }.toSet())
        jar.saveFromResponse(url, listOf(Cookie.Builder().name("session").value("expired").domain("example.com").path("/auth").expiresAt(1).build()))
        assertEquals(listOf(root), jar.loadForRequest(url))
    }
    @Test fun securePathScopedCookieStaysOnItsOriginAndPath() {
        val jar = inMemoryCookieJar()
        val origin = "https://example.com/auth/login".toHttpUrl()
        val cookie = Cookie.Builder().name("session").value("synthetic-test-value")
            .hostOnlyDomain("example.com").path("/auth").secure().build()
        jar.saveFromResponse(origin, listOf(cookie))
        assertEquals(listOf(cookie), jar.loadForRequest("https://example.com/auth/token".toHttpUrl()))
        assertTrue(jar.loadForRequest("https://example.com/other".toHttpUrl()).isEmpty())
        assertTrue(jar.loadForRequest("http://example.com/auth/token".toHttpUrl()).isEmpty())
        assertTrue(jar.loadForRequest("https://other.example.com/auth/token".toHttpUrl()).isEmpty())
    }

    @Test fun expiredCookieIsNotReturned() {
        val jar = inMemoryCookieJar()
        val origin = "https://example.com/".toHttpUrl()
        jar.saveFromResponse(origin, listOf(Cookie.Builder().name("session").value("expired")
            .hostOnlyDomain("example.com").expiresAt(1).build()))
        assertTrue(jar.loadForRequest(origin).isEmpty())
    }
}
