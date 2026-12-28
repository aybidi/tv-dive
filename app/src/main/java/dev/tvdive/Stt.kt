package dev.tvdive

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject

/**
 * Turns Soniox real-time messages into a running transcript.
 * Final tokens are kept; non-final tokens are a preview that each new message replaces.
 * Kept free of Android and network code so it can be unit tested.
 */
class SttAccumulator {
    private val finals = StringBuilder()
    private var preview = ""

    /** True once the service decided the speaker has stopped (the special "<end>" token). */
    var endpoint = false
        private set
    var finished = false
        private set
    var error: String? = null
        private set
    var language: String? = null
        private set

    fun onMessage(json: String) {
        val message = try {
            JSONObject(json)
        } catch (e: Exception) {
            return
        }
        if (message.has("error_code") || message.has("error_message") || message.has("error_type")) {
            val type = message.optString("error_type", "")
            val text = message.optString("error_message", "")
            val joined = listOf(type, text).filter { it.isNotEmpty() }.joinToString(": ")
            error = joined.ifEmpty { "error " + message.optInt("error_code") }
            return
        }
        val tokens = message.optJSONArray("tokens")
        if (tokens != null) {
            val tail = StringBuilder()
            for (i in 0 until tokens.length()) {
                val token = tokens.optJSONObject(i) ?: continue
                val text = token.optString("text", "")
                if (text.isEmpty()) continue
                val isFinal = token.optBoolean("is_final", false)
                if (text.startsWith("<") && text.endsWith(">")) {
                    // Control tokens such as <end> are signals, not speech.
                    if (text == "<end>" && isFinal) endpoint = true
                    continue
                }
                val lang = token.optString("language", "")
                if (lang.isNotEmpty()) language = lang
                if (isFinal) finals.append(text) else tail.append(text)
            }
            preview = tail.toString()
        }
        if (message.optBoolean("finished", false)) finished = true
    }

    fun text(): String = (finals.toString() + preview).trim()
}

/** Streams microphone audio to Soniox and reports the transcript as it forms. */
class SonioxClient(
    private val http: OkHttpClient,
    private val apiKey: String,
    private val model: String,
    private val languages: List<String>,
    private val listener: Listener
) {
    /** Callbacks arrive on a network thread. */
    interface Listener {
        fun onText(text: String)
        fun onEndpoint()
        fun onClosed(text: String, error: String?)
    }

    private val lock = Any()
    private val accumulator = SttAccumulator()
    private val pending = ArrayList<ByteArray>()
    private var pendingBytes = 0
    private var socket: WebSocket? = null
    private var open = false
    private var endRequested = false
    private var closedNotified = false
    private var endpointNotified = false

    fun start() {
        // The key travels in the connection header. Soniox is retiring the older in-message key.
        val request = Request.Builder()
            .url(URL)
            .header("Authorization", "Bearer $apiKey")
            .build()
        AppLog.add("stt", "connecting, model=$model languages=$languages")
        socket = http.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                synchronized(lock) {
                    webSocket.send(config())
                    for (chunk in pending) webSocket.send(chunk.toByteString(0, chunk.size))
                    pending.clear()
                    pendingBytes = 0
                    open = true
                    if (endRequested) webSocket.send("")
                }
                AppLog.add("stt", "connected")
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                var current = ""
                var finished = false
                var failure: String? = null
                var reachedEndpoint = false
                synchronized(lock) {
                    accumulator.onMessage(text)
                    current = accumulator.text()
                    finished = accumulator.finished
                    failure = accumulator.error
                    if (accumulator.endpoint && !endpointNotified) {
                        endpointNotified = true
                        reachedEndpoint = true
                    }
                }
                val problem = failure
                if (problem != null) {
                    close(problem)
                    return
                }
                listener.onText(current)
                if (reachedEndpoint) listener.onEndpoint()
                if (finished) close(null)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                close(null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                close(null)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val code = response?.code ?: 0
                val message = when (code) {
                    401, 403 -> "the Soniox key was rejected ($code)"
                    0 -> t.message ?: t.javaClass.simpleName
                    else -> "HTTP $code from Soniox"
                }
                close(message)
            }
        })
    }

    fun sendAudio(chunk: ByteArray) {
        synchronized(lock) {
            if (closedNotified || endRequested) return
            val ws = socket
            if (open && ws != null) {
                ws.send(chunk.toByteString(0, chunk.size))
            } else if (pendingBytes < MAX_PENDING_BYTES) {
                // Not connected yet: keep the first few seconds so the start of the sentence is not lost.
                pending.add(chunk)
                pendingBytes += chunk.size
            }
        }
    }

    /** No more audio is coming. An empty text frame asks Soniox to finalize and finish. */
    fun end() {
        synchronized(lock) {
            if (endRequested) return
            endRequested = true
            if (open) socket?.send("")
        }
    }

    /** Drops the connection without reporting anything further. */
    fun cancel() {
        synchronized(lock) {
            closedNotified = true
        }
        try {
            socket?.cancel()
        } catch (ignored: Exception) {
        }
    }

    fun text(): String = synchronized(lock) { accumulator.text() }

    private fun close(error: String?) {
        var heard = ""
        synchronized(lock) {
            if (closedNotified) return
            closedNotified = true
            heard = accumulator.text()
        }
        try {
            socket?.close(1000, null)
        } catch (ignored: Exception) {
        }
        AppLog.add("stt", "closed, heard=\"" + heard + "\"" + (if (error != null) " error=$error" else ""))
        listener.onClosed(heard, error)
    }

    private fun config(): String {
        val o = JSONObject()
        o.put("model", model)
        o.put("audio_format", "pcm_s16le")
        o.put("sample_rate", Mic.RATE)
        o.put("num_channels", 1)
        if (languages.isNotEmpty()) o.put("language_hints", JSONArray(languages))
        o.put("enable_language_identification", true)
        o.put("enable_endpoint_detection", true)
        o.put("max_endpoint_delay_ms", 1200)
        return o.toString()
    }

    companion object {
        const val URL = "wss://stt-rt.soniox.com/transcribe-websocket"
        private const val MAX_PENDING_BYTES = Mic.RATE * 2 * 8 // eight seconds
    }
}
