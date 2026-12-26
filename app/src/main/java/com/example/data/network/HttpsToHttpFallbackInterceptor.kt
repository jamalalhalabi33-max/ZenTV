package com.example.data.network

import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.Response
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.SSLException

/**
 * Automatically falls back from `https://` (default port 443) to `http://` (port 80)
 * when a live streaming host refuses port 443 connections, drops SYNs during connect,
 * or fails TLS handshake. Confirmed HTTP-only hosts are cached with a TTL so follow-up
 * HLS variant playlists and TS segments skip dead port 443 immediately.
 */
class HttpsToHttpFallbackInterceptor(
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val triggerPort: Int = 443,
    private val fallbackPort: Int = 80,
    private val cacheTtlMs: Long = DEFAULT_CACHE_TTL_MS,
    private val allowLoopbackForTest: Boolean = false
) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val original = chain.request()
        val url = original.url
        val hostLower = url.host.lowercase(Locale.US)

        if (!isEligibleForFallback(original.method, url, hostLower)) {
            return chain.proceed(original)
        }

        if (isDowngraded(hostLower)) {
            val httpReq = original.newBuilder().url(rewriteToHttp(url)).build()
            return try {
                chain.proceed(httpReq)
            } catch (httpError: IOException) {
                if (chain.call().isCanceled()) throw httpError
                clearHost(hostLower)
                try {
                    chain.proceed(original)
                } catch (_: IOException) {
                    throw httpError
                }
            }
        }

        return try {
            chain.proceed(original)
        } catch (httpsError: IOException) {
            if (chain.call().isCanceled() || !shouldFallbackToHttp(httpsError)) {
                throw httpsError
            }
            val httpReq = original.newBuilder().url(rewriteToHttp(url)).build()
            val response = try {
                chain.proceed(httpReq)
            } catch (_: IOException) {
                throw httpsError
            }
            if (response.code in 200..599) {
                markDowngraded(hostLower)
            }
            response
        }
    }

    private fun isEligibleForFallback(method: String, url: HttpUrl, hostLower: String): Boolean {
        if (!url.isHttps || url.port != triggerPort) return false
        if (method != "GET" && method != "HEAD") return false
        if (hostLower.isEmpty()) return false
        if (!allowLoopbackForTest && (hostLower == "localhost" || hostLower == "127.0.0.1" || hostLower == "::1")) {
            return false
        }
        return true
    }

    private fun rewriteToHttp(url: HttpUrl): HttpUrl {
        return url.newBuilder()
            .scheme("http")
            .port(fallbackPort)
            .build()
    }

    private fun isDowngraded(hostLower: String): Boolean {
        val expiresAt = downgradedHosts[hostLower] ?: return false
        if (clockMs() >= expiresAt) {
            downgradedHosts.remove(hostLower, expiresAt)
            return false
        }
        return true
    }

    private fun markDowngraded(hostLower: String) {
        val now = clockMs()
        if (downgradedHosts.size >= MAX_CACHED_HOSTS) {
            downgradedHosts.entries.removeIf { now >= it.value }
            if (downgradedHosts.size >= MAX_CACHED_HOSTS) {
                downgradedHosts.clear()
            }
        }
        downgradedHosts[hostLower] = now + cacheTtlMs
    }

    private fun clearHost(hostLower: String) {
        downgradedHosts.remove(hostLower)
    }

    companion object {
        const val DEFAULT_CACHE_TTL_MS = 10 * 60_000L
        private const val MAX_CACHED_HOSTS = 256

        private val downgradedHosts = ConcurrentHashMap<String, Long>()

        fun isHostDowngraded(host: String?): Boolean {
            val h = host?.trim()?.lowercase(Locale.US)?.takeIf { it.isNotEmpty() } ?: return false
            val expiresAt = downgradedHosts[h] ?: return false
            return System.currentTimeMillis() < expiresAt
        }

        fun clearCacheForTest() {
            downgradedHosts.clear()
        }

        internal fun shouldFallbackToHttp(error: Throwable): Boolean {
            var cur: Throwable? = error
            var depth = 0
            while (cur != null && depth < 6) {
                when (cur) {
                    is ConnectException,
                    is NoRouteToHostException,
                    is SSLException -> return true
                    is SocketTimeoutException -> {
                        val msg = cur.message?.lowercase(Locale.US).orEmpty()
                        if (msg.contains("failed to connect") ||
                            msg.contains("connect timed out") ||
                            msg.contains("connection timed out")
                        ) {
                            return true
                        }
                    }
                }
                cur = cur.cause
                depth++
            }
            return false
        }
    }
}
