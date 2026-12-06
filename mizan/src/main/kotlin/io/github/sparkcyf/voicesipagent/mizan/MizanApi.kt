package io.github.sparkcyf.voicesipagent.mizan

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Control plane for one enrolled device. Every request is signed with the device
 * secret and a single-use nonce; the Worker derives the tenant from the device row.
 */
class MizanApi(
    val credentials: MizanCredentials,
    private val apiClient: OkHttpClient = defaultApiClient(),
    private val wsClient: OkHttpClient = defaultWebSocketClient(),
    private val clockSeconds: () -> Long = { System.currentTimeMillis() / 1000 },
) {
    data class Ticket(
        val sessionId: String,
        val token: String,
        val endToken: String,
        val origin: String,
        val wsPath: String,
        val tenantSlug: String,
        val expiresIn: Int,
    )

    sealed class ReserveResult {
        data class Ok(val ticket: Ticket) : ReserveResult()
        data class Failed(val reason: String, val retryable: Boolean) : ReserveResult()
    }

    fun reserveCall(): ReserveResult {
        val body = JSONObject().toString()
        val response = post("/api/voice/device/call", body) ?: return ReserveResult.Failed("network unavailable", true)
        response.use { r ->
            val text = runCatching { r.body?.string().orEmpty() }.getOrDefault("")
            if (!r.isSuccessful) {
                val retryable = r.code >= 500
                return ReserveResult.Failed("HTTP ${r.code}", retryable)
            }
            return runCatching {
                val json = JSONObject(text)
                ReserveResult.Ok(Ticket(
                    sessionId = json.getString("sessionId"),
                    token = json.getString("token"),
                    endToken = json.getString("endToken"),
                    origin = json.getString("origin"),
                    wsPath = json.getString("wsPath"),
                    tenantSlug = json.getString("tenantSlug"),
                    expiresIn = json.optInt("expiresIn", 60),
                ))
            }.getOrElse { ReserveResult.Failed("invalid reservation response", false) }
        }
    }

    fun endCall(sessionId: String): Boolean {
        val body = JSONObject().put("sessionId", sessionId).toString()
        val response = post("/api/voice/device/end", body) ?: return false
        return response.use { it.isSuccessful }
    }

    fun heartbeat(
        activeCall: Boolean,
        appVersion: String,
        androidSdk: Int,
        shizuku: String,
        audioReady: Boolean,
        networkQuality: String,
        batteryOptimized: Boolean,
        liveTransfer: Boolean = false,
        callbackRequest: Boolean = true,
    ): HeartbeatResult? {
        val body = JSONObject()
            .put("appVersion", appVersion)
            .put("androidSdk", androidSdk)
            .put("shizuku", shizuku)
            .put("audioReady", audioReady)
            .put("networkQuality", networkQuality)
            .put("batteryOptimized", batteryOptimized)
            .put("activeCall", activeCall)
            .put("capabilities", JSONObject().put("liveTransfer", liveTransfer).put("callbackRequest", callbackRequest))
            .toString()
        val response = post("/api/voice/device/heartbeat", body) ?: return null
        return response.use { r ->
            if (!r.isSuccessful) null else runCatching {
                val json = JSONObject(r.body?.string().orEmpty())
                HeartbeatResult(
                    tenantSlug = json.optString("tenantSlug"),
                    activeSessionId = if (json.isNull("activeSessionId")) null else json.optString("activeSessionId"),
                    heartbeatIntervalSeconds = json.optInt("heartbeatIntervalSeconds", 30),
                )
            }.getOrNull()
        }
    }

    fun event(eventId: String, type: String, sessionId: String? = null, outcome: String? = null, detail: String? = null): Boolean {
        val json = JSONObject().put("eventId", eventId).put("type", type)
        sessionId?.let { json.put("sessionId", it) }
        outcome?.let { json.put("outcome", it.take(48)) }
        detail?.let { json.put("detail", sanitize(it)) }
        val response = post("/api/voice/device/event", json.toString()) ?: return false
        return response.use { it.isSuccessful }
    }

    fun openSocket(ticket: Ticket, listener: okhttp3.WebSocketListener): WebSocket? {
        val base = runCatching { credentials.serverUrl.toHttpUrl() }.getOrNull() ?: return null
        val url = base.resolve(ticket.wsPath) ?: return null
        if (url.scheme != "https" || url.host != base.host || url.port != base.port ||
            !url.encodedPath.startsWith("/agents/mizan-voice-agent/")) return null
        val request = Request.Builder()
            .url(url)
            .header("Origin", ticket.origin)
            .header("User-Agent", "MizanMobileGateway")
            .build()
        return wsClient.newWebSocket(request, listener)
    }

    private fun post(path: String, body: String): Response? {
        return runCatching {
            val url = (credentials.serverUrl.trimEnd('/') + path).toHttpUrl()
            val bytes = body.toByteArray(Charsets.UTF_8)
            val timestamp = clockSeconds()
            val nonce = MizanSigner.newNonce()
            val signature = MizanSigner.sign(credentials.secret, "POST", url.encodedPath, timestamp, nonce, bytes)
            val request = Request.Builder()
                .url(url)
                .header("Content-Type", "application/json; charset=utf-8")
                .header("Authorization", "Bearer ${credentials.secret}")
                .header("X-Mizan-Device-Id", credentials.deviceId)
                .header("X-Mizan-Timestamp", timestamp.toString())
                .header("X-Mizan-Nonce", nonce)
                .header("X-Mizan-Signature", signature)
                .post(bytes.toRequestBody(JSON))
                .build()
            apiClient.newCall(request).execute()
        }.getOrNull()
    }

    private fun sanitize(value: String): String = value
        .replace(Regex("\\+?\\d[\\d\\s()-]{6,}\\d"), "[number]")
        .replace(Regex("[A-Z0-9._%+-]+@[A-Z0-9.-]+\\.[A-Z]{2,}", RegexOption.IGNORE_CASE), "[email]")
        .replace(Regex("\\s+"), " ")
        .trim()
        .take(160)

    data class HeartbeatResult(
        val tenantSlug: String,
        val activeSessionId: String?,
        val heartbeatIntervalSeconds: Int,
    )

    companion object {
        private val JSON = "application/json; charset=utf-8".toMediaType()

        fun defaultApiClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .writeTimeout(12, TimeUnit.SECONDS)
            .callTimeout(6, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .build()

        fun defaultWebSocketClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .build()
    }
}
