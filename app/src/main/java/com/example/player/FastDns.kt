package com.example.player

import com.stalkerhek.tv.engine.RustEngineBridge
import okhttp3.Dns
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap

/**
 * High-performance in-memory cached DNS with TTL and IPv4 prioritization.
 * Delivers 0ms DNS resolution across stream refreshes while avoiding stale IPs.
 */
object FastDns : Dns {
    private const val TTL_MS = 5 * 60 * 1000L // 5-minute TTL

    private data class CacheEntry(
        val addresses: List<InetAddress>,
        val timestampMs: Long
    )

    private val cache = ConcurrentHashMap<String, CacheEntry>()

    override fun lookup(hostname: String): List<InetAddress> {
        val now = System.currentTimeMillis()
        cache[hostname]?.let { entry ->
            if (now - entry.timestampMs < TTL_MS && entry.addresses.isNotEmpty()) {
                return entry.addresses
            }
        }

        if (RustEngineBridge.isFullRustBackendActive) {
            val csv = RustEngineBridge.safeResolveHostIps(hostname)
            if (!csv.isNullOrBlank()) {
                val parsed = csv.split(',').mapNotNull { ip ->
                    ip.trim().takeIf { it.isNotEmpty() }?.let {
                        runCatching { InetAddress.getByName(it) }.getOrNull()
                    }
                }
                if (parsed.isNotEmpty()) {
                    cache[hostname] = CacheEntry(parsed, now)
                    return parsed
                }
            }
        }

        return try {
            val raw = Dns.SYSTEM.lookup(hostname)
            // Prefer IPv4 addresses first to avoid broken IPv6 timeouts on IPTV/TV sticks
            val sorted = raw.sortedByDescending { it is Inet4Address }
            if (sorted.isNotEmpty()) {
                cache[hostname] = CacheEntry(sorted, now)
            }
            sorted
        } catch (e: Exception) {
            cache[hostname]?.addresses?.takeIf { it.isNotEmpty() } ?: Dns.SYSTEM.lookup(hostname)
        }
    }

    private val prewarmExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "ZenFastDns").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY
        }
    }

    fun invalidate(hostname: String?) {
        if (!hostname.isNullOrBlank()) {
            cache.remove(hostname)
        }
    }

    fun prewarm(hostname: String) {
        if (hostname.isBlank()) return
        val isIpLiteral = hostname.all { it.isDigit() || it == '.' } || hostname.contains(':')
        if (isIpLiteral) return
        val existing = cache[hostname]
        if (existing != null && System.currentTimeMillis() - existing.timestampMs < TTL_MS) return

        prewarmExecutor.execute {
            try {
                lookup(hostname)
            } catch (_: Exception) {}
        }
    }
}
