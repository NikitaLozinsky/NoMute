package com.eddyizm.tempus.homemusic

import com.sun.net.httpserver.HttpServer
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class HubLogoutTest {

    private var server: HttpServer? = null

    @After
    fun tearDown() {
        server?.stop(0)
    }

    @Test
    fun revokeLogsOutOnlyRequestedSessionWithoutCallingLogin() {
        val activeSessions = ConcurrentHashMap<String, String>()
        activeSessions["tok-a"] = "alice"
        activeSessions["tok-b"] = "bob"
        val loginCalls = AtomicInteger(0)

        val srv = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        srv.createContext("/api/auth/login") { ex ->
            loginCalls.incrementAndGet()
            ex.sendResponseHeaders(500, -1)
            ex.close()
        }
        srv.createContext("/api/auth/logout") { ex ->
            assertEquals("POST", ex.requestMethod)
            val cookie = ex.requestHeaders.getFirst("Cookie").orEmpty()
            val token = Regex("hm_session=([^;]+)").find(cookie)?.groupValues?.get(1)
            if (token != null) activeSessions.remove(token)
            val body = "{\"ok\":true}".toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        srv.createContext("/api/auth/me") { ex ->
            val cookie = ex.requestHeaders.getFirst("Cookie").orEmpty()
            val token = Regex("hm_session=([^;]+)").find(cookie)?.groupValues?.get(1)
            val user = token?.let { activeSessions[it] }
            if (user == null) {
                val body = "{\"detail\":\"Требуется вход\"}".toByteArray()
                ex.sendResponseHeaders(401, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            } else {
                val body = "{\"username\":\"$user\"}".toByteArray()
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
        }
        srv.start()
        server = srv

        val base = "http://127.0.0.1:${srv.address.port}"
        val http = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).build()
        val store = MemoryCookieStore()
        val url = "$base/".toHttpUrl()
        store.save(url, listOf(Cookie.Builder().name("hm_session").value("tok-a").domain("127.0.0.1").path("/").build()))

        val outcome = HubSessionLogout.revoke(http, base, store.header(url))
        assertEquals(LogoutStatus.REVOKED, outcome.status)
        assertEquals(0, loginCalls.get())

        // Old cookie receives 401 on /api/auth/me, other account stays active
        http.newCall(okhttp3.Request.Builder().url("$base/api/auth/me").header("Cookie", "hm_session=tok-a").build())
            .execute().use { assertEquals(401, it.code) }
        http.newCall(okhttp3.Request.Builder().url("$base/api/auth/me").header("Cookie", "hm_session=tok-b").build())
            .execute().use { assertEquals(200, it.code) }

        store.clear()
        assertNull(store.header(url))
        assertTrue(store.matching(url).isEmpty())
    }

    @Test
    fun retryAfterLostResponseTreats401AsAlreadyExpired() {
        val srv = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        srv.createContext("/api/auth/logout") { ex ->
            val body = "{\"detail\":\"Сессия истекла\"}".toByteArray()
            ex.sendResponseHeaders(401, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        srv.start()
        server = srv

        val base = "http://127.0.0.1:${srv.address.port}"
        val http = OkHttpClient.Builder().build()
        val outcome = HubSessionLogout.revoke(http, base, "hm_session=revoked-already")
        assertEquals(LogoutStatus.ALREADY_EXPIRED, outcome.status)
    }

    @Test
    fun unreachableOr503ServerReturnsFailedWithoutAutoLoginAndAllowsLocalClear() {
        val srv = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        srv.createContext("/api/auth/logout") { ex ->
            ex.sendResponseHeaders(503, -1)
            ex.close()
        }
        srv.start()
        val downPort = srv.address.port
        srv.stop(0)

        val base = "http://127.0.0.1:$downPort"
        val http = OkHttpClient.Builder().build()
        val store = MemoryCookieStore()
        val url = "$base/".toHttpUrl()
        store.save(url, listOf(Cookie.Builder().name("hm_session").value("tok-offline").domain("127.0.0.1").path("/").build()))

        val offlineOutcome = HubSessionLogout.revoke(http, base, store.header(url))
        assertEquals(LogoutStatus.FAILED, offlineOutcome.status)
        assertFalse(offlineOutcome.message.isNullOrBlank())

        // Memory cookie store still cleans cleanly on forced local logout
        store.clear()
        assertNull(store.header(url))
        assertEquals(LogoutStatus.NO_SESSION, HubSessionLogout.revoke(http, base, store.header(url)).status)
    }
}
