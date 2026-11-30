package com.darkxvenom.airbeats.utils

import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * Shared OkHttp client factory so callers reuse a single ConnectionPool and Dispatcher
 * instead of spawning separate thread pools and socket pools per class/request.
 */
object SharedOkHttp {
    val baseClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectionPool(ConnectionPool(8, 5, TimeUnit.MINUTES))
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    fun clientWithTimeouts(
        connectSeconds: Long = 15,
        readSeconds: Long = 20,
        writeSeconds: Long = 20,
    ): OkHttpClient =
        baseClient.newBuilder()
            .connectTimeout(connectSeconds, TimeUnit.SECONDS)
            .readTimeout(readSeconds, TimeUnit.SECONDS)
            .writeTimeout(writeSeconds, TimeUnit.SECONDS)
            .build()

    /**
     * Upgrades remote cleartext http:// URLs to https:// while keeping local LAN / loopback URLs
     * untouched so Chromecast and LAN Listen Together continue working.
     */
    fun upgradeRemoteUrlToHttps(url: String): String {
        val trimmed = url.trim()
        if (!trimmed.startsWith("http://", ignoreCase = true)) return trimmed
        val host = trimmed.substringAfter("://").substringBefore('/').substringBefore(':').lowercase()
        val isLocalHost =
            host == "localhost" ||
                host == "127.0.0.1" ||
                host == "::1" ||
                host.endsWith(".local") ||
                host.startsWith("192.168.") ||
                host.startsWith("10.") ||
                isPrivate172(host)
        return if (isLocalHost) trimmed else "https://${trimmed.substring(7)}"
    }

    private fun isPrivate172(host: String): Boolean {
        if (!host.startsWith("172.")) return false
        val secondOctet = host.removePrefix("172.").substringBefore('.').toIntOrNull() ?: return false
        return secondOctet in 16..31
    }
}
