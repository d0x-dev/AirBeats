/*
 * AirBeats - unified stream backend (JioSaavn + YouTube).
 * Mirrors iTune: YouTube via NewPipeExtractor StreamInfo, JioSaavn via api.php (v4) + DES decode.
 */
package com.darkxvenom.airbeats.backend

import android.util.Base64
import com.darkxvenom.airbeats.constants.AudioQuality
import com.darkxvenom.airbeats.innertube.NewPipeUtils
import com.darkxvenom.airbeats.innertube.YouTube
import com.darkxvenom.airbeats.innertube.models.YouTubeClient
import com.darkxvenom.airbeats.utils.StreamClientUtils
import kotlinx.coroutines.CancellationException
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.schabi.newpipe.extractor.MediaFormat
import org.schabi.newpipe.extractor.stream.AudioTrackType
import org.schabi.newpipe.extractor.stream.DeliveryMethod
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

object StreamBackend {
    data class Resolved(
        val url: String,
        val mimeType: String,
        val codec: String?,
        val bitrateBps: Int,
        val itag: Int,
        val contentLength: Long?,
        val expiresInSeconds: Int,
        val source: String,
    )

    private const val TAG = "StreamBackend"
    private const val TTL_MS = 20 * 60_000L
    private const val MAX_CACHE_ENTRIES = 150
    private val cache = ConcurrentHashMap<String, Pair<Long, Resolved>>()
    private val http by lazy {
        com.darkxvenom.airbeats.utils.SharedOkHttp.clientWithTimeouts(connectSeconds = 15, readSeconds = 20, writeSeconds = 20)
    }

    fun invalidate(id: String) { cache.keys.removeAll { it.startsWith("$id|") } }

    private fun pruneCacheIfNeeded(now: Long) {
        if (cache.size <= MAX_CACHE_ENTRIES) return
        cache.entries.removeIf { (now - it.value.first) >= TTL_MS }
        while (cache.size > MAX_CACHE_ENTRIES) {
            val oldestKey = cache.entries.minByOrNull { it.value.first }?.key ?: break
            cache.remove(oldestKey)
        }
    }

    /** One call for every provider: "JS:<id>" -> JioSaavn, anything else -> YouTube. */
    suspend fun resolve(
        id: String,
        quality: AudioQuality = AudioQuality.AUTO,
        avoidCodecs: Set<String> = emptySet(),
        force: Boolean = false,
    ): Result<Resolved> = withContext(Dispatchers.IO) {
        val key = "$id|$quality"
        val now = System.currentTimeMillis()
        if (!force) cache[key]?.let { (at, r) -> if (now - at < TTL_MS) return@withContext Result.success(r) }
        runCatching {
            if (id.startsWith("JS:")) saavn(id.removePrefix("JS:"))
            else youtube(id, quality, avoidCodecs)
        }.onSuccess {
            val resolvedAt = System.currentTimeMillis()
            cache[key] = resolvedAt to it
            pruneCacheIfNeeded(resolvedAt)
        }.onFailure { Log.e(TAG, "Stream resolve failed for $id: ${it.message}", it) }
    }

    // ── YouTube: NewPipeExtractor first (same as iTune), InnerTube direct-URL clients as fallback ──
    @Volatile private var newPipeBroken = false

    private suspend fun youtube(id: String, quality: AudioQuality, avoid: Set<String>): Resolved {
        if (!newPipeBroken) {
            try {
                return youtubeNewPipe(id, quality, avoid)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // NoSuchMethodError (URLDecoder.decode(String, Charset) on Android < 13 without R8 backport)
                // is permanent for this process: skip NewPipe from now on instead of paying for it every track.
                if (e is LinkageError) newPipeBroken = true
                Log.w(TAG, "NewPipe failed for $id (${e.javaClass.simpleName}: ${e.message}); using InnerTube fallback")
            }
        }
        return youtubeInnerTube(id, quality, avoid)
    }

    /** Direct-URL clients (no signature cipher / JS player needed): one POST, fast start. */
    private suspend fun youtubeInnerTube(id: String, quality: AudioQuality, avoid: Set<String>): Resolved {
        var lastError: Throwable? = null
        for (client in listOf(YouTubeClient.IOS, YouTubeClient.ANDROID_VR_NO_AUTH)) {
            val resp = YouTube.player(id, client = client, setLogin = false)
                .onFailure { lastError = it }.getOrNull() ?: continue
            val audio = resp.streamingData?.adaptiveFormats.orEmpty().filter {
                it.isAudio && !it.url.isNullOrBlank() && it.signatureCipher == null && it.cipher == null
            }
            if (audio.isEmpty()) continue
            val noAvoid = audio.filter { f -> avoid.none { a -> f.mimeType.contains(a, true) } }
            val cands = noAvoid.ifEmpty { audio }
            fun bps(f: com.darkxvenom.airbeats.innertube.models.response.PlayerResponse.StreamingData.Format) =
                f.averageBitrate ?: f.bitrate
            val target = when (quality) {
                AudioQuality.LOW -> 70_000; AudioQuality.MEDIUM -> 128_000
                AudioQuality.HIGH, AudioQuality.AUTO -> null
            }
            val best = if (target == null) {
                cands.maxWith(compareBy({ bps(it) }, { if (it.mimeType.contains("mp4a")) 1 else 0 }))
            } else {
                cands.minWith(compareBy({ kotlin.math.abs(bps(it) - target) }, { if (it.mimeType.contains("mp4a")) 0 else 1 }))
            }
            val url = best.url!!
            val expire = url.toHttpUrlOrNull()?.queryParameter("expire")?.toLongOrNull()
            val ttl = resp.streamingData?.expiresInSeconds
                ?: expire?.let { (it - System.currentTimeMillis() / 1000).toInt() }?.takeIf { it > 60 } ?: 3 * 3600
            Log.d(TAG, "Resolved YouTube stream $id via ${client.clientName}: ${best.mimeType} @ ${bps(best)}")
            return Resolved(
                url = url,
                mimeType = best.mimeType.substringBefore(';').trim(),
                codec = best.mimeType.substringAfter("codecs=\"", "").substringBefore('"').ifBlank { null },
                bitrateBps = bps(best), itag = best.itag, contentLength = best.contentLength,
                expiresInSeconds = ttl, source = "YouTube",
            )
        }
        throw IllegalStateException("No YouTube audio stream for $id", lastError)
    }

    private fun youtubeNewPipe(id: String, quality: AudioQuality, avoid: Set<String>): Resolved {
        val info = NewPipeUtils.streamInfo(id)
        val all = info.audioStreams.orEmpty().filter {
            it.isUrl && !it.content.isNullOrBlank() &&
                it.audioTrackType != AudioTrackType.DUBBED && it.averageBitrate > 0
        }
        if (all.isEmpty()) {
            return youtubeMuxedFallback(id, info.videoStreams.orEmpty(), avoid)
        }
        val usable = all.filter { it.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP }.ifEmpty { all }
        val noAvoid = usable.filter { s -> avoid.none { a -> s.codec.orEmpty().contains(a, true) } }
        val cands = noAvoid.ifEmpty { usable }
        check(cands.isNotEmpty()) { "No audio streams for $id" }
        val target = when (quality) {
            AudioQuality.LOW -> 70_000; AudioQuality.MEDIUM -> 128_000
            AudioQuality.HIGH, AudioQuality.AUTO -> null
        }
        val best = if (target == null) {
            cands.maxWith(compareBy({ it.averageBitrate }, { if (it.format == MediaFormat.M4A) 1 else 0 }))
        } else {
            cands.minWith(compareBy({ kotlin.math.abs(it.averageBitrate * 1000 - target) }, { if (it.format == MediaFormat.M4A) 0 else 1 }))
        }
        val url = best.content
        val muxedStreams = info.videoStreams.orEmpty()
        val audioLength = runCatching { best.itagItem?.contentLength?.takeIf { it > 0 } }.getOrNull()
        if (muxedStreams.any { it.isUrl && !it.isVideoOnly && !it.content.isNullOrBlank() } &&
            streamHttpStatus(url, audioLength) == 403
        ) {
            Log.w(TAG, "Standalone YouTube audio is forbidden for $id; trying the muxed audio stream")
            return youtubeMuxedFallback(id, muxedStreams, avoid)
        }
        Log.d(TAG, "Resolved YouTube stream $id: ${best.format} @ ${best.averageBitrate} kbps")
        val mime = best.format?.mimeType ?: "audio/mp4"
        val expire = url.toHttpUrlOrNull()?.queryParameter("expire")?.toLongOrNull()
        val ttl = expire?.let { (it - System.currentTimeMillis() / 1000).toInt() }?.takeIf { it > 60 } ?: 5 * 3600
        return Resolved(
            url = url, mimeType = mime, codec = best.codec,
            bitrateBps = best.averageBitrate * 1000,
            itag = runCatching { best.itagItem?.id }.getOrNull() ?: 0,
            contentLength = runCatching { best.itagItem?.contentLength?.takeIf { it > 0 } }.getOrNull(),
            expiresInSeconds = ttl, source = "YouTube",
        )
    }

    /** Probe only when a muxed fallback exists, so ordinary tracks keep the fast path. */
    private fun streamHttpStatus(url: String, contentLength: Long?): Int? = runCatching {
        val profile = StreamClientUtils.resolveRequestProfile(url)
        val request = Request.Builder().url(url)
            .header("Range", "bytes=0-${contentLength?.takeIf { it > 0 }?.minus(1) ?: ""}")
            .apply {
                StreamClientUtils.applyRequestProfile(this, profile)
            }
            .build()
        http.newCall(request).execute().use { it.code }
    }.getOrNull()

    /**
     * Some child-directed videos expose only a muxed 360p stream through the
     * extractor's SABR fallback client. ExoPlayer can extract its audio track;
     * use this when no standalone audio exists or YouTube rejects it with 403.
     */
    private fun youtubeMuxedFallback(
        id: String,
        streams: List<org.schabi.newpipe.extractor.stream.VideoStream>,
        avoid: Set<String>,
    ): Resolved {
        val muxed = streams.filter {
            it.isUrl && !it.content.isNullOrBlank() && !it.isVideoOnly && it.bitrate > 0 &&
                it.format?.mimeType?.startsWith("video/") == true
        }
        val usable = muxed.filter { stream -> avoid.none { codec -> stream.codec.orEmpty().contains(codec, true) } }
            .ifEmpty { muxed }
        val stream = usable.minByOrNull { it.bitrate }
            ?: throw IllegalStateException("No standalone audio or muxed audio stream for $id")
        val url = stream.content
        val expire = url.toHttpUrlOrNull()?.queryParameter("expire")?.toLongOrNull()
        val ttl = expire?.let { (it - System.currentTimeMillis() / 1000).toInt() }
            ?.takeIf { it > 60 } ?: 5 * 3600
        Log.d(TAG, "Resolved YouTube muxed audio fallback for $id: ${stream.resolution}")
        return Resolved(
            url = url,
            mimeType = stream.format?.mimeType ?: "video/mp4",
            codec = null,
            bitrateBps = stream.bitrate,
            itag = stream.itag,
            contentLength = runCatching { stream.itagItem?.contentLength?.takeIf { it > 0 } }.getOrNull(),
            expiresInSeconds = ttl,
            source = "YouTube",
        )
    }

    // ── JioSaavn (api.php v4 + DES, same as iTune) ──────────────────────────
    /** Plain URL lookup for a JioSaavn id (no "JS:" prefix). */
    fun saavnStreamUrl(id: String): String? = runCatching { saavn(id.removePrefix("JS:")).url }.getOrNull()

    private fun saavn(id: String): Resolved {
        val url = "https://www.jiosaavn.com/api.php".toHttpUrl().newBuilder()
            .addQueryParameter("__call", "song.getDetails").addQueryParameter("pids", id)
            .addQueryParameter("_format", "json").addQueryParameter("_marker", "0")
            .addQueryParameter("api_version", "4").addQueryParameter("ctx", "android").build()
        val req = Request.Builder().url(url)
            .header("Accept", "application/json")
            .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36")
            .header("Accept-Language", "en-IN,en;q=0.9").header("Cookie", "explicit_content=1").build()
        val body = http.newCall(req).execute().use { check(it.isSuccessful) { "JioSaavn HTTP ${it.code}" }; it.body!!.string() }
        val root = JSONObject(body)
        val song = root.optJSONArray("songs")?.optJSONObject(0) ?: root.optJSONObject(id)
            ?: root.keys().asSequence().mapNotNull { root.optJSONObject(it) }.firstOrNull()
            ?: error("Song details missing for $id")
        val more = song.optJSONObject("more_info") ?: song
        val enc = more.optString("encrypted_media_url").ifBlank { error("No media url") }
        var stream = decrypt(enc).ifBlank { error("Decrypt failed") }
        var kbps = 160
        Regex("_(48|96|160|320)\\.(mp4|aac|mp3)(?=[?#]|$)", RegexOption.IGNORE_CASE).find(stream)?.let { m ->
            kbps = m.groupValues[1].toInt()
            if (more.optString("320kbps").equals("true", true)) {
                stream = stream.replaceRange(m.range, "_320.${m.groupValues[2]}"); kbps = 320
            }
        }
        return Resolved(stream, "audio/mp4", "mp4a.40.2", kbps * 1000, 0, null, 3600, "JioSaavn")
    }

    private fun decrypt(enc: String): String = runCatching {
        val key = SecretKeySpec("38346591".toByteArray(Charsets.UTF_8), "DES")
        val c = Cipher.getInstance("DES/ECB/PKCS5Padding").apply { init(Cipher.DECRYPT_MODE, key) }
        String(c.doFinal(Base64.decode(enc, Base64.DEFAULT)), Charsets.UTF_8).trim()
    }.getOrDefault("")
}
