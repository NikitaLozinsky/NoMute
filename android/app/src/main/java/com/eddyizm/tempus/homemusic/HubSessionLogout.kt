package com.eddyizm.tempus.homemusic

import okhttp3.Cookie
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

enum class LogoutStatus {
    REVOKED,
    ALREADY_EXPIRED,
    NO_SESSION,
    FAILED,
}

data class LogoutOutcome(val status: LogoutStatus, val message: String? = null)

/** Thread-safe in-memory cookie store used when WebView CookieManager is unavailable and cleared on logout. */
internal class MemoryCookieStore {
    private val cookiesByHost = ConcurrentHashMap<String, MutableMap<String, Cookie>>()

    fun save(url: HttpUrl, cookies: List<Cookie>) {
        if (cookies.isEmpty()) return
        val bucket = cookiesByHost.getOrPut(url.host) { ConcurrentHashMap() }
        for (c in cookies) {
            if (c.value.isEmpty() || c.expiresAt <= System.currentTimeMillis()) {
                bucket.remove(c.name)
            } else {
                bucket[c.name] = c
            }
        }
    }

    fun matching(url: HttpUrl): List<Cookie> {
        val bucket = cookiesByHost[url.host] ?: return emptyList()
        val now = System.currentTimeMillis()
        return bucket.values.filter { it.expiresAt > now && it.matches(url) }
    }

    fun header(url: HttpUrl): String? {
        val list = matching(url)
        return if (list.isEmpty()) null else list.joinToString("; ") { "${it.name}=${it.value}" }
    }

    fun clear() {
        cookiesByHost.clear()
    }
}

/**
 * Performs server session revocation without triggering automatic login.
 */
object HubSessionLogout {
    private val EMPTY_BODY = ByteArray(0).toRequestBody(null)

    fun revoke(http: OkHttpClient, baseUrl: String, cookieHeader: String?): LogoutOutcome {
        val base = baseUrl.trim().trimEnd('/')
        if (base.isEmpty() || cookieHeader.isNullOrBlank()) {
            return LogoutOutcome(LogoutStatus.NO_SESSION)
        }
        val req = Request.Builder()
            .url("$base/api/auth/logout")
            .header("Cookie", cookieHeader)
            .post(EMPTY_BODY)
            .build()
        return try {
            http.newCall(req).execute().use { r ->
                when {
                    r.isSuccessful -> LogoutOutcome(LogoutStatus.REVOKED)
                    r.code == 401 -> LogoutOutcome(LogoutStatus.ALREADY_EXPIRED)
                    else -> LogoutOutcome(LogoutStatus.FAILED, "HTTP ${r.code}")
                }
            }
        } catch (e: IOException) {
            LogoutOutcome(LogoutStatus.FAILED, e.message ?: e.javaClass.simpleName)
        }
    }
}
