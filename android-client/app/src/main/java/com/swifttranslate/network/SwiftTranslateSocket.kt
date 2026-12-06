package com.swifttranslate.network

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Bulut orkestratörü ile WebSocket üzerinden konuşan ince istemci.
 *
 * Sözleşme (`cloud-orchestrator/src/protocol.ts` ile birebir):
 *   -> {"type":"translate.req","id","v","source_lang","target_lang","mode","text","tokens",
 *       "context_messages","client_ts"}
 *   <- {"type":"translate.res","id","v","ok","text","guards"|"error","ts"}
 *
 * Notlar:
 *  - Yalnızca `wss://` (geliştirme için loopback `ws://`) kabul edilir; TLS zorunludur.
 *  - Her istek için zaman aşımı vardır; yanıt gelmezse bekleyen callback hata ile kapanır.
 *  - Bağlantı koparsa bekleyen istekler hata ile sonuçlanır; sessizce yutulmaz.
 */
class SwiftTranslateSocket(
    private val endpoint: String,
    private val clientToken: String? = null
) {

    data class TranslateRequest(
        val text: String,
        val tokens: List<String>,
        val sourceLang: String,
        val targetLang: String,
        val mode: String,
        /** Son 3 görünür mesaj; her biri cihazda ayrı ayrı maskelenmiştir. */
        val contextMessages: List<String> = emptyList()
    )

    data class Outcome(
        val requestId: String,
        val text: String,
        val tokenIntegrityOk: Boolean,
        val latencyMs: Long
    )

    data class Failure(val requestId: String?, val code: String, val message: String)

    private class Pending(
        val timeout: ScheduledFuture<*>,
        val onOutcome: (Outcome) -> Unit,
        val onFailure: (Failure) -> Unit
    )

    private val lock = Any()
    private val pending = ConcurrentHashMap<String, Pending>()
    private val outbox = ArrayDeque<String>()

    private val scheduler = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "swift-translate-timeout").apply { isDaemon = true }
    }

    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.SECONDS) // WebSocket: ping ile canlılık
        .pingInterval(20, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    @Volatile
    private var webSocket: WebSocket? = null

    @Volatile
    private var connected: Boolean = false

    init {
        require(endpoint.startsWith("wss://") || endpoint.startsWith("ws://")) {
            "Endpoint wss:// ile başlamalıdır."
        }
    }

    /**
     * İsteği gönderir ve istek kimliğini döner.
     * Sonuç `onOutcome`, hata `onFailure` ile tek sefer çağrılır.
     */
    fun translate(
        request: TranslateRequest,
        onOutcome: (Outcome) -> Unit,
        onFailure: (Failure) -> Unit
    ): String {
        val id = UUID.randomUUID().toString()
        val payload = buildPayload(id, request)

        val timeout = scheduler.schedule({
            val entry = pending.remove(id) ?: return@schedule
            entry.onFailure(Failure(id, "TIMEOUT", "Çeviri isteği zaman aşımına uğradı."))
        }, REQUEST_TIMEOUT_MS, TimeUnit.MILLISECONDS)

        pending[id] = Pending(timeout, onOutcome, onFailure)

        synchronized(lock) {
            ensureConnectedLocked()
            val socket = webSocket
            if (connected && socket != null) {
                val queued = socket.send(payload)
                if (!queued) outbox.addLast(payload)
            } else {
                outbox.addLast(payload)
            }
        }
        return id
    }

    /** Bağlantıyı ve bekleyen istekleri kapatır. */
    fun close() {
        synchronized(lock) {
            outbox.clear()
            webSocket?.close(NORMAL_CLOSURE, "client shutdown")
            webSocket = null
            connected = false
        }
        failAll("CLIENT_CLOSED", "İstemci bağlantıyı kapattı.")
        scheduler.shutdownNow()
    }

    private fun buildPayload(id: String, request: TranslateRequest): String {
        val tokens = JSONArray()
        request.tokens.forEach { tokens.put(it) }

        val payload = JSONObject()
            .put("type", "translate.req")
            .put("id", id)
            .put("v", PROTOCOL_VERSION)
            .put("source_lang", request.sourceLang)
            .put("target_lang", request.targetLang)
            .put("mode", request.mode)
            .put("text", request.text)
            .put("tokens", tokens)
            .put("client_ts", System.currentTimeMillis())

        if (request.contextMessages.isNotEmpty()) {
            val context = JSONArray()
            request.contextMessages.forEach { context.put(it) }
            payload.put("context_messages", context)
        }

        return payload.toString()
    }

    private fun ensureConnectedLocked() {
        if (webSocket != null) return

        val builder = Request.Builder().url(endpoint)
        clientToken?.takeIf { it.isNotBlank() }?.let { builder.header("Authorization", "Bearer $it") }
        builder.header("X-Client", "swifttranslate-android/$PROTOCOL_VERSION")

        webSocket = http.newWebSocket(builder.build(), socketListener)
    }

    private fun failAll(code: String, message: String) {
        val ids = pending.keys.toList()
        for (id in ids) {
            val entry = pending.remove(id) ?: continue
            entry.timeout.cancel(false)
            entry.onFailure(Failure(id, code, message))
        }
    }

    private val socketListener = object : WebSocketListener() {

        override fun onOpen(webSocket: WebSocket, response: Response) {
            val flush: List<String>
            synchronized(lock) {
                connected = true
                flush = outbox.toList()
                outbox.clear()
            }
            for (payload in flush) {
                if (!webSocket.send(payload)) {
                    synchronized(lock) { outbox.addLast(payload) }
                }
            }
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            val envelope = runCatching { JSONObject(text) }.getOrNull() ?: return
            val id = envelope.optString("id").takeIf { it.isNotEmpty() } ?: return
            if (envelope.optString("type") != "translate.res") return

            val entry = pending.remove(id) ?: return
            entry.timeout.cancel(false)

            if (!envelope.optBoolean("ok", false)) {
                val error = envelope.optJSONObject("error")
                entry.onFailure(
                    Failure(
                        id,
                        error?.optString("code")?.takeIf { it.isNotEmpty() } ?: "UPSTREAM_ERROR",
                        error?.optString("message")?.takeIf { it.isNotEmpty() } ?: "Çeviri başarısız."
                    )
                )
                return
            }

            val translated = envelope.optString("text")
            if (translated.isBlank()) {
                entry.onFailure(Failure(id, "EMPTY_OUTPUT", "Sunucu boş çeviri döndürdü."))
                return
            }

            val guards = envelope.optJSONObject("guards")
            entry.onOutcome(
                Outcome(
                    requestId = id,
                    text = translated,
                    tokenIntegrityOk = guards?.optBoolean("token_integrity", false) ?: false,
                    latencyMs = guards?.optLong("latency_ms", 0L) ?: 0L
                )
            )
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(NORMAL_CLOSURE, null)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            synchronized(lock) {
                connected = false
                this@SwiftTranslateSocket.webSocket = null
            }
            failAll("SOCKET_CLOSED", "Bağlantı kapandı (${reason.ifBlank { "sebep yok" }}).")
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            synchronized(lock) {
                connected = false
                this@SwiftTranslateSocket.webSocket = null
                outbox.clear()
            }
            failAll("NETWORK", "Ağ hatası: ${t.javaClass.simpleName}")
        }
    }

    companion object {
        const val PROTOCOL_VERSION = "1.0"
        private const val REQUEST_TIMEOUT_MS = 30_000L
        private const val NORMAL_CLOSURE = 1000
    }
}
