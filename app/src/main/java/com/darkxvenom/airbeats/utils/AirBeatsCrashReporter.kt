package com.darkxvenom.airbeats.utils

import android.content.Context
import android.os.Build
import com.darkxvenom.airbeats.App
import com.darkxvenom.airbeats.BuildConfig
import com.darkxvenom.airbeats.constants.AutoCrashReportKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import timber.log.Timber
import java.io.PrintWriter
import java.io.StringWriter
import java.util.concurrent.ConcurrentHashMap

object AirBeatsCrashReporter {

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    // 5-minute deduplication window for non-fatal exception reporting
    private const val DEDUP_WINDOW_MS = 5 * 60 * 1000L
    private val recentErrors = ConcurrentHashMap<String, Long>()

    private val client by lazy {
        SharedOkHttp.clientWithTimeouts(connectSeconds = 3, readSeconds = 3, writeSeconds = 3)
    }

    private fun isCrashReportingEnabled(): Boolean =
        runCatching { App.instance.dataStore.get(AutoCrashReportKey, true) }.getOrDefault(true)

    private fun redactSensitive(input: String): String {
        return input
            .replace(Regex("(?i)(authorization|cookie|set-cookie|x-goog-visitor-id|token|sp_dc|sapisid)\\s*[:=]\\s*[^\\s,;\"']+"), "$1=[REDACTED]")
            .replace(Regex("(?i)Bearer\\s+[A-Za-z0-9._-]+"), "Bearer [REDACTED]")
            .replace(Regex("(?i)([?&](?:auth|token|key|sig|cookie|email)=)[^&\\s]+"), "$1[REDACTED]")
            .replace(Regex("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}"), "[EMAIL_REDACTED]")
    }

    private fun isDuplicate(errorKey: String): Boolean {
        val now = System.currentTimeMillis()
        val lastReported = recentErrors[errorKey]
        if (lastReported != null && (now - lastReported) < DEDUP_WINDOW_MS) {
            return true
        }
        recentErrors[errorKey] = now
        if (recentErrors.size > 200) {
            recentErrors.entries.removeIf { (now - it.value) > DEDUP_WINDOW_MS }
        }
        return false
    }

    /**
     * Dispatches a fatal crash report exclusively when the user sees the crash logs screen (DebugActivity).
     * Non-fatal errors and backend stream logs are completely ignored.
     */
    fun sendCrashFromDebugScreen(
        stackTrace: String
    ) {
        if (!isCrashReportingEnabled()) return
        val lines = stackTrace.lines().map { it.trim() }.filter { it.isNotBlank() }
        val header = lines.firstOrNull() ?: "Fatal Crash"

        // Ignore CancellationExceptions if any
        if (header.contains("CancellationException", ignoreCase = true)) {
            return
        }

        val errorName = if (header.contains(":")) header.substringBefore(":").trim() else header
        val errorMessage = if (header.contains(":")) header.substringAfter(":").trim().ifBlank { "Fatal application crash" } else "Fatal application crash"

        val firstStackTraceLine = lines.getOrNull(1) ?: ""
        val errorKey = "$errorName:$errorMessage:$firstStackTraceLine"
        if (isDuplicate(errorKey)) {
            Timber.d("AirBeatsCrashReporter: Duplicate crash skipped ($errorKey)")
            return
        }

        CoroutineScope(Dispatchers.IO).launch {
            sendPayload(errorName, errorMessage, stackTrace)
        }
    }

    /**
     * Deprecated: Non-fatal backend errors and stream failures must NOT be sent to Telegram.
     */
    @Deprecated("Non-fatal backend errors must not be sent to Telegram")
    fun report(throwable: Throwable) {
        // Intentionally no-op to prevent backend stream/network errors from cluttering the Telegram crash topic
    }

    /**
     * Synchronously sends a fatal uncaught crash before the process terminates (legacy fallback).
     */
    fun sendCrashSync(
        context: Context?,
        throwable: Throwable,
        stackTrace: String? = null
    ) {
        if (!isCrashReportingEnabled()) return
        if (throwable is java.util.concurrent.CancellationException ||
            throwable is kotlinx.coroutines.CancellationException) {
            return
        }

        val trace = stackTrace ?: getStackTraceString(throwable)
        val firstLine = trace.lineSequence().firstOrNull()?.take(150) ?: throwable.javaClass.name
        val errorKey = "${throwable.javaClass.name}:${throwable.message}:$firstLine"
        if (isDuplicate(errorKey)) {
            Timber.d("AirBeatsCrashReporter: Duplicate fatal crash skipped")
            return
        }

        val targetUrl = getWebhookUrl()
        if (targetUrl.isBlank()) return

        val payload = buildJsonPayload(
            errorName = throwable.javaClass.name,
            errorMessage = throwable.message ?: "Fatal uncaught exception",
            stackTrace = trace
        )

        runCatching {
            val body = payload.toString().toRequestBody(jsonMediaType)
            val request = Request.Builder()
                .url(targetUrl)
                .post(body)
                .build()

            client.newCall(request).execute().use { response ->
                Timber.d("AirBeatsCrashReporter: Fatal crash sent with response code ${response.code}")
            }
        }.onFailure { e ->
            Timber.w(e, "AirBeatsCrashReporter: Failed to send fatal crash report to webhook")
        }
    }

    /**
     * Asynchronously sends crash report.
     */
    fun sendCrashAsync(
        errorName: String,
        errorMessage: String,
        stackTrace: String
    ) {
        sendCrashFromDebugScreen(stackTrace)
    }

    private fun sendPayload(
        errorName: String,
        errorMessage: String,
        stackTrace: String
    ) {
        val targetUrl = getWebhookUrl()
        if (targetUrl.isBlank()) return

        val payload = buildJsonPayload(errorName, errorMessage, stackTrace)
        runCatching {
            val body = payload.toString().toRequestBody(jsonMediaType)
            val request = Request.Builder()
                .url(targetUrl)
                .post(body)
                .build()

            client.newCall(request).execute().use { response ->
                Timber.d("AirBeatsCrashReporter: Report dispatched, code=${response.code}")
            }
        }.onFailure { e ->
            Timber.w(e, "AirBeatsCrashReporter: Failed to send report")
        }
    }

    private fun getWebhookUrl(): String {
        val configured = RemoteConfigManager.crashWebhookUrl.trim()
        if (configured.isNotBlank()) return configured

        val statsBase = RemoteConfigManager.statsBaseUrl.trim()
        if (statsBase.isNotBlank()) return "$statsBase/crash"

        return RemoteConfigManager.DEFAULT_CRASH_WEBHOOK_URL
    }

    private fun buildJsonPayload(
        errorName: String,
        errorMessage: String,
        stackTrace: String
    ): JSONObject {
        return JSONObject().apply {
            put("error", redactSensitive(errorName))
            put("message", redactSensitive(errorMessage))
            put("stack", redactSensitive(stackTrace).take(8000))
            put("version", BuildConfig.VERSION_NAME)
            put("versionCode", BuildConfig.VERSION_CODE.toString())
            put("device", "${Build.MANUFACTURER} ${Build.MODEL}")
            put("androidVersion", "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            put("timestamp", System.currentTimeMillis())
        }
    }

    private fun getStackTraceString(throwable: Throwable): String {
        val sw = StringWriter()
        val pw = PrintWriter(sw)
        throwable.printStackTrace(pw)
        pw.flush()
        return sw.toString()
    }
}
