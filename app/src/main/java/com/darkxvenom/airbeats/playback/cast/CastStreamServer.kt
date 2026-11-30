package com.darkxvenom.airbeats.playback.cast

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSourceInputStream
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import fi.iki.elonen.NanoHTTPD
import java.net.Inet4Address
import java.util.UUID

data class ResolvedCastStream(
    val url: String,
    val mimeType: String = "audio/mp4",
    val requestHeaders: Map<String, String> = emptyMap(),
)

/**
 * Embedded HTTP server that proxies audio streams over the local network to Chromecast devices,
 * handling byte-range requests (206 Partial Content), chunking, and CORS headers.
 */
@OptIn(UnstableApi::class)
internal class CastStreamServer(
    private val context: Context,
    private val address: String,
) : NanoHTTPD(address, 0) {

    private val wakeLock = context.getSystemService(PowerManager::class.java)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AirBeats:CastStream").apply {
            setReferenceCounted(false)
        }
    private val wifiLock = context.getSystemService(WifiManager::class.java)
        .createWifiLock(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            },
            "AirBeats:CastStream",
        ).apply {
            setReferenceCounted(false)
        }

    private data class StreamEntry(val path: String, val source: ResolvedCastStream)
    @Volatile private var currentStream: StreamEntry? = null

    private fun ensureLocksAcquired() {
        if (!wakeLock.isHeld) {
            wakeLock.acquire(WAKE_LOCK_TIMEOUT_MS)
        } else {
            // Refresh timeout on new track / active range serve so long cast sessions never stall
            wakeLock.acquire(WAKE_LOCK_TIMEOUT_MS)
        }
        if (!wifiLock.isHeld) {
            wifiLock.acquire()
        }
    }

    fun publish(source: ResolvedCastStream): String {
        val path = "/${UUID.randomUUID()}"
        currentStream = StreamEntry(path, source)
        ensureLocksAcquired()
        return "http://$address:$listeningPort$path"
    }

    override fun stop() {
        currentStream = null
        try {
            super.stop()
        } finally {
            if (wakeLock.isHeld) wakeLock.release()
            if (wifiLock.isHeld) wifiLock.release()
        }
    }

    override fun serve(session: IHTTPSession): Response {
        val selected = currentStream
        if (selected == null || session.uri != selected.path) {
            return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Not found")
        }
        ensureLocksAcquired()
        if (session.method == Method.OPTIONS) return cors(newFixedLengthResponse(""))
        if (session.method != Method.GET && session.method != Method.HEAD) {
            return newFixedLengthResponse(Response.Status.METHOD_NOT_ALLOWED, MIME_PLAINTEXT, "Method not allowed")
        }

        val source = selected.source
        val httpFactory = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15000)
            .setReadTimeoutMs(15000)
        if (source.requestHeaders.isNotEmpty()) {
            httpFactory.setDefaultRequestProperties(source.requestHeaders)
        }

        val factory = DefaultDataSource.Factory(context, httpFactory)
        val dataSource = factory.createDataSource()
        var input: DataSourceInputStream? = null

        try {
            val spec = DataSpec.Builder().setUri(source.url).build()
            val total = dataSource.open(spec)
            dataSource.close()

            if (total == 0L) {
                return cors(newFixedLengthResponse(Response.Status.OK, source.mimeType, ""))
            }

            val range = session.headers["range"]
            val match = range?.let { Regex("bytes=(\\d*)-(\\d*)").matchEntire(it) }
            var start = 0L
            var end = if (total != C.LENGTH_UNSET.toLong()) total - 1 else Long.MAX_VALUE

            if (range != null) {
                if (match == null || total <= 0) return rangeError(total)
                val first = match.groupValues[1]
                val last = match.groupValues[2]
                if (first.isEmpty()) {
                    val suffix = last.toLongOrNull()?.takeIf { it > 0 } ?: return rangeError(total)
                    start = (total - suffix).coerceAtLeast(0)
                } else {
                    start = first.toLongOrNull() ?: return rangeError(total)
                    if (last.isNotEmpty()) end = minOf(last.toLongOrNull() ?: return rangeError(total), end)
                }
                if (start >= total || end < start) return rangeError(total)
            }

            val length = if (total >= 0) end - start + 1 else C.LENGTH_UNSET.toLong()
            input = DataSourceInputStream(
                factory.createDataSource(),
                spec.buildUpon().setPosition(start).setLength(length).build()
            )

            val status = if (range == null) Response.Status.OK else Response.Status.PARTIAL_CONTENT
            val response = if (length >= 0) {
                newFixedLengthResponse(status, source.mimeType, input, length)
            } else {
                newChunkedResponse(status, source.mimeType, input)
            }

            response.addHeader("Accept-Ranges", "bytes")
            if (range != null) response.addHeader("Content-Range", "bytes $start-$end/$total")
            return cors(response)
        } catch (error: Exception) {
            input?.close()
            return cors(newFixedLengthResponse(Response.Status.INTERNAL_ERROR, MIME_PLAINTEXT, "Stream unavailable"))
        } finally {
            dataSource.close()
        }
    }

    private fun rangeError(total: Long): Response = cors(
        newFixedLengthResponse(
            Response.Status.RANGE_NOT_SATISFIABLE,
            MIME_PLAINTEXT,
            "Invalid range",
        )
    ).apply { if (total >= 0) addHeader("Content-Range", "bytes */$total") }

    private fun cors(response: Response): Response = response.apply {
        addHeader("Access-Control-Allow-Origin", "*")
        addHeader("Access-Control-Allow-Headers", "Range")
        addHeader("Access-Control-Allow-Methods", "GET, HEAD, OPTIONS")
        addHeader("Access-Control-Expose-Headers", "Content-Range, Accept-Ranges, Content-Length")
    }

    companion object {
        private const val SOCKET_READ_TIMEOUT = 30000
        private const val WAKE_LOCK_TIMEOUT_MS = 30 * 60 * 1000L

        fun create(context: Context): CastStreamServer {
            val manager = context.getSystemService(ConnectivityManager::class.java)
            val address = manager.allNetworks.asSequence().filter { network ->
                val caps = manager.getNetworkCapabilities(network)
                caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true ||
                    caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true
            }.flatMap { manager.getLinkProperties(it)?.linkAddresses.orEmpty().asSequence() }
                .map { it.address }.filterIsInstance<Inet4Address>().firstOrNull { !it.isLoopbackAddress }
                ?.hostAddress ?: error("Connect your phone and Chromecast to the same Wi-Fi network")

            val server = CastStreamServer(context, address)
            try {
                server.start(SOCKET_READ_TIMEOUT, true)
                server.ensureLocksAcquired()
                return server
            } catch (error: Exception) {
                server.stop()
                throw error
            }
        }
    }
}
