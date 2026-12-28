package dev.tvdive

import android.content.Context
import java.io.BufferedInputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import org.json.JSONObject

/** Checks that the saved keys really work, so problems show up on the phone during setup. */
object KeyCheck {
    fun claude(brain: Brain): String = try {
        brain.ask("Say hello.", emptyList(), emptyList())
        OK_CLAUDE
    } catch (e: Exception) {
        "Claude problem: " + (e.message ?: "unknown")
    }

    /** Opens a real speech session, sends half a second of silence and sees whether Soniox accepts it. */
    fun soniox(http: OkHttpClient, key: String, model: String, languages: List<String>): String {
        val wasPlain = SonioxClient.plainSettings
        val first = sonioxOnce(http, key, model, languages)
        // If the session settings were refused, the client has switched to plain ones. Try those right away.
        if (!wasPlain && SonioxClient.plainSettings) return sonioxOnce(http, key, model, languages)
        return first
    }

    private fun sonioxOnce(http: OkHttpClient, key: String, model: String, languages: List<String>): String {
        val done = CountDownLatch(1)
        var problem: String? = null
        val client = SonioxClient(
            http, key, model, languages,
            object : SonioxClient.Listener {
                override fun onText(text: String) {}
                override fun onEndpoint() {}
                override fun onClosed(text: String, error: String?) {
                    problem = error
                    done.countDown()
                }
            }
        )
        client.start()
        client.sendAudio(ByteArray(Mic.RATE))
        client.end()
        if (!done.await(12, TimeUnit.SECONDS)) {
            client.cancel()
            return "Soniox did not answer in time."
        }
        val found = problem
        return if (found == null) OK_SONIOX else "Soniox problem: $found"
    }

    const val OK_CLAUDE = "Claude key works."
    const val OK_SONIOX = "Soniox key works."
}

/**
 * A very small web server on the home network for setup from a phone.
 * Every page needs the random code from the link shown on the TV.
 */
class SetupServer(private val ctx: Context, private val prefs: Prefs, private val http: OkHttpClient) {
    @Volatile
    var port: Int = 0
        private set

    private val pool: ExecutorService = Executors.newCachedThreadPool()

    /** For small lookups that must not hold up the phone page. */
    private val quickHttp: OkHttpClient = http.newBuilder().callTimeout(4, TimeUnit.SECONDS).build()

    /** A one-time message shown at the top of the next page load. */
    @Volatile
    private var flash: String? = null

    fun start() {
        var server: ServerSocket? = null
        for (candidate in FIRST_PORT until FIRST_PORT + 6) {
            try {
                val socket = ServerSocket()
                socket.reuseAddress = true
                socket.bind(InetSocketAddress(candidate))
                server = socket
                port = candidate
                break
            } catch (e: Exception) {
                AppLog.add("setup", "port $candidate is busy")
            }
        }
        val bound = server
        if (bound == null) {
            AppLog.add("setup", "could not open a port for the phone page")
            return
        }
        AppLog.add("setup", "phone page is on port $port")
        val thread = Thread({
            while (true) {
                val socket = try {
                    bound.accept()
                } catch (e: Exception) {
                    AppLog.add("setup", "server stopped: " + e.message)
                    break
                }
                pool.execute { handle(socket) }
            }
        }, "tvdive-setup-server")
        thread.isDaemon = true
        thread.start()
    }

    private fun handle(socket: Socket) {
        try {
            socket.soTimeout = 10000
            val request = HttpParse.read(BufferedInputStream(socket.getInputStream()))
            val response = if (request == null) {
                text(400, "Bad request")
            } else {
                try {
                    route(request)
                } catch (e: Exception) {
                    AppLog.add("setup", "error on " + request.path + ": " + e.message)
                    text(500, "Something went wrong on the TV: " + (e.message ?: e.javaClass.simpleName))
                }
            }
            val out = socket.getOutputStream()
            out.write(response.toBytes())
            out.flush()
        } catch (ignored: Exception) {
        } finally {
            try {
                socket.close()
            } catch (ignored: Exception) {
            }
        }
    }

    private fun route(request: HttpRequest): HttpResponse {
        val given = request.query["t"] ?: ""
        val token = prefs.token
        if (!MessageDigest.isEqual(given.toByteArray(), token.toByteArray())) {
            return text(403, "Open the link shown on the TV. It has a code in it that this address is missing.")
        }
        val home = "/?t=$token"
        return when (request.method + " " + request.path) {
            "GET /" -> html(page(token))
            "GET /log" -> text(200, AppLog.dump())
            "GET /status" -> HttpResponse(200, "application/json; charset=utf-8", status().toString().toByteArray())
            "POST /save" -> {
                save(request.form())
                redirect(home)
            }
            "POST /say" -> {
                say(request.form()["text"] ?: "")
                redirect(home)
            }
            "POST /update" -> {
                update()
                redirect(home)
            }
            "POST /act" -> {
                val form = request.form()
                text(200, act(form["name"] ?: "", form["input"] ?: "{}"))
            }
            else -> text(404, "Not found")
        }
    }

    private fun save(form: Map<String, String>) {
        form["claude_key"]?.trim()?.takeIf { it.isNotEmpty() }?.let { prefs.claudeKey = it }
        form["soniox_key"]?.trim()?.takeIf { it.isNotEmpty() }?.let { prefs.sonioxKey = it }
        form["claude_model"]?.trim()?.takeIf { it.isNotEmpty() && it.length <= 80 }?.let { prefs.claudeModel = it }
        form["languages"]?.let { raw ->
            val cleaned = raw.lowercase().split(",")
                .map { part -> part.trim().filter { it in 'a'..'z' || it == '-' } }
                .filter { it.length in 2..8 }
                .take(6)
                .joinToString(",")
            if (cleaned.isNotEmpty()) prefs.languages = cleaned
        }
        form["mic_type"]?.toIntOrNull()?.let { prefs.micType = it }
        AppLog.add(
            "setup",
            "saved from phone: claude key " + (if (prefs.claudeKey.isEmpty()) "missing" else "set") +
                ", soniox key " + (if (prefs.sonioxKey.isEmpty()) "missing" else "set") +
                ", model " + prefs.claudeModel + ", languages " + prefs.languages + ", mic type " + prefs.micType
        )
        Hub.claudeKeyOk = null
        Hub.sonioxKeyOk = null
        Hub.listener?.onSettingsChanged()

        // Try both keys at once so the phone gets an answer within a few seconds.
        val notes = ArrayList<String>()
        notes.add("Saved.")
        val claude = if (prefs.claudeKey.isEmpty()) null else pool.submit(Callable { KeyCheck.claude(Brain(http, { prefs.claudeKey }, { prefs.claudeModel })) })
        val soniox = if (prefs.sonioxKey.isEmpty()) null else pool.submit(Callable { KeyCheck.soniox(http, prefs.sonioxKey, prefs.sonioxModel, prefs.languageList()) })
        if (claude != null) {
            val note = waitFor(claude)
            Hub.claudeKeyOk = note == KeyCheck.OK_CLAUDE
            notes.add(note)
        } else {
            notes.add("The Claude key is still missing.")
        }
        if (soniox != null) {
            val note = waitFor(soniox)
            Hub.sonioxKeyOk = note == KeyCheck.OK_SONIOX
            notes.add(note)
        } else {
            notes.add("The Soniox key is still missing.")
        }
        AppLog.add("setup", notes.joinToString(" "))
        flash = notes.joinToString(" ")
        Hub.listener?.onSettingsChanged()
    }

    private fun waitFor(check: java.util.concurrent.Future<String>): String = try {
        check.get(40, TimeUnit.SECONDS)
    } catch (e: Exception) {
        "A key check did not finish."
    }

    private fun say(raw: String) {
        val command = raw.trim()
        if (command.isEmpty()) {
            flash = "Type a command first."
            return
        }
        val listener = Hub.listener
        if (listener == null) {
            flash = "Open TV Dive on the TV first, then send again."
            return
        }
        listener.onTextCommand(command.take(400))
        flash = "Sent to the TV: " + command.take(400)
    }

    private fun update() {
        if (Hub.listener == null) {
            flash = "Open TV Dive on the TV first, then tap Update again."
            return
        }
        flash = "Getting the newest version. Watch the TV, it may ask you to confirm."
        pool.execute {
            val note = Updater.downloadAndInstall(ctx, http)
            AppLog.add("update", note)
            flash = note
        }
    }

    private fun act(name: String, input: String): String {
        val listener = Hub.listener ?: return "failed: open TV Dive on the TV first"
        val parsed = try {
            JSONObject(input)
        } catch (e: Exception) {
            return "failed: input is not JSON"
        }
        return listener.onToolCommand(name, parsed)
    }

    private fun status(): JSONObject = JSONObject()
        .put("version", BuildConfig.VERSION_NAME)
        .put("claude_key", prefs.claudeKey.isNotEmpty())
        .put("soniox_key", prefs.sonioxKey.isNotEmpty())
        .put("claude_model", prefs.claudeModel)
        .put("languages", prefs.languages)
        .put("mic", Hub.micInfo)
        .put("screen_open", Hub.listener != null)
        .put("state", Hub.state)

    private fun page(token: String): String {
        val sb = StringBuilder()
        sb.append("<!doctype html><html lang=\"en\"><head><meta charset=\"utf-8\">")
        sb.append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">")
        sb.append("<title>TV Dive setup</title><style>")
        sb.append("body{font-family:-apple-system,system-ui,sans-serif;margin:0 auto;padding:18px;max-width:560px;background:#0f1419;color:#e6e9ec}")
        sb.append("h1{font-size:24px;margin:6px 0 2px}h2{font-size:18px;margin:30px 0 4px}")
        sb.append("label{display:block;margin:16px 0 6px;font-size:15px;color:#b6c0ca}")
        sb.append("input,select{width:100%;box-sizing:border-box;padding:13px;border-radius:10px;border:1px solid #33404d;background:#18212b;color:#fff;font-size:16px}")
        sb.append("button{margin-top:18px;width:100%;padding:15px;border:0;border-radius:10px;background:#2f8fed;color:#fff;font-size:17px;font-weight:600}")
        sb.append(".ok{color:#6fdc8c}.no{color:#ffb86b}.note{font-size:14px;color:#8f99a3;line-height:1.45}")
        sb.append(".msg{background:#16324a;padding:13px;border-radius:10px;margin:14px 0;line-height:1.45}a{color:#7fd4ff}")
        sb.append("</style></head><body>")
        sb.append("<h1>TV Dive</h1><p class=\"note\">Version ").append(esc(BuildConfig.VERSION_NAME)).append("</p>")

        val message = flash
        flash = null
        if (message != null) sb.append("<div class=\"msg\">").append(esc(message)).append("</div>")

        sb.append("<form method=\"post\" action=\"/save?t=").append(token).append("\">")
        sb.append("<h2>Keys</h2>")
        sb.append("<p class=\"note\">They are kept on the TV box only. Leave a box empty to keep the key that is already saved.</p>")
        sb.append("<label>Claude API key ").append(badge(prefs.claudeKey.isNotEmpty())).append("</label>")
        sb.append("<input name=\"claude_key\" type=\"password\" autocomplete=\"off\" autocapitalize=\"off\" spellcheck=\"false\" placeholder=\"sk-ant-...\">")
        sb.append("<label>Soniox API key ").append(badge(prefs.sonioxKey.isNotEmpty())).append("</label>")
        sb.append("<input name=\"soniox_key\" type=\"password\" autocomplete=\"off\" autocapitalize=\"off\" spellcheck=\"false\" placeholder=\"From console.soniox.com\">")

        sb.append("<h2>Options</h2>")
        sb.append("<label>Claude model</label><select name=\"claude_model\">")
        val current = prefs.claudeModel
        val models = ArrayList(MODELS)
        if (models.none { it.first == current }) models.add(Pair(current, current))
        for ((id, label) in models) {
            sb.append("<option value=\"").append(esc(id)).append("\"")
            if (id == current) sb.append(" selected")
            sb.append(">").append(esc(label)).append("</option>")
        }
        sb.append("</select>")
        sb.append("<label>Languages you will speak (codes with commas)</label>")
        sb.append("<input name=\"languages\" autocapitalize=\"off\" value=\"").append(esc(prefs.languages)).append("\">")
        sb.append("<label>Microphone</label><select name=\"mic_type\">")
        val chosen = prefs.micType
        sb.append("<option value=\"0\"").append(if (chosen == 0) " selected" else "").append(">Automatic</option>")
        val seen = HashSet<Int>()
        for (device in MicInfo.inputs(ctx)) {
            if (!seen.add(device.type)) continue
            sb.append("<option value=\"").append(device.type).append("\"")
            if (device.type == chosen) sb.append(" selected")
            sb.append(">").append(esc(MicInfo.describe(device))).append("</option>")
        }
        sb.append("</select>")
        sb.append("<p class=\"note\">Last used: ").append(esc(Hub.micInfo)).append("</p>")
        sb.append("<button type=\"submit\">Save and test keys</button></form>")

        sb.append("<h2>Try a command</h2>")
        sb.append("<p class=\"note\">Type what you would say. TV Dive must be open on the TV.</p>")
        sb.append("<form method=\"post\" action=\"/say?t=").append(token).append("\">")
        sb.append("<input name=\"text\" dir=\"auto\" placeholder=\"YouTube kholo\">")
        sb.append("<button type=\"submit\">Send to TV</button></form>")

        sb.append("<h2>Update</h2>")
        val latest = Updater.latestVersion(quickHttp)
        val installed = BuildConfig.VERSION_NAME
        val versionNote = when {
            latest == null -> "The TV has version $installed. The newest version could not be looked up right now."
            Versions.isNewer(latest, installed) -> "The TV has version $installed. Version $latest is ready."
            else -> "The TV has version $installed, which is the newest."
        }
        sb.append("<p class=\"note\">").append(esc(versionNote)).append(" TV Dive must be open on the TV.</p>")
        sb.append("<form method=\"post\" action=\"/update?t=").append(token).append("\">")
        sb.append("<button type=\"submit\">Update the TV app</button></form>")

        sb.append("<p style=\"margin-top:30px\"><a href=\"/log?t=").append(token).append("\">Show the log</a></p>")
        sb.append("</body></html>")
        return sb.toString()
    }

    private fun badge(saved: Boolean): String =
        if (saved) "<span class=\"ok\">(saved)</span>" else "<span class=\"no\">(missing)</span>"

    private fun html(body: String): HttpResponse =
        HttpResponse(200, "text/html; charset=utf-8", body.toByteArray(Charsets.UTF_8))

    private fun text(code: Int, body: String): HttpResponse =
        HttpResponse(code, "text/plain; charset=utf-8", body.toByteArray(Charsets.UTF_8))

    private fun redirect(location: String): HttpResponse =
        HttpResponse(303, "text/plain; charset=utf-8", ByteArray(0), mapOf("Location" to location))

    companion object {
        const val FIRST_PORT = 8765

        private val MODELS: List<Pair<String, String>> = listOf(
            Pair("claude-haiku-5-5", "Haiku 5.5 (fastest)"),
            Pair("claude-sonnet-5-6", "Sonnet 5.6 (smarter, slower)"),
            Pair("claude-opus-5-6", "Opus 5.6 (smartest, slowest)")
        )

        fun esc(s: String): String {
            val sb = StringBuilder(s.length + 16)
            for (ch in s) {
                when (ch) {
                    '&' -> sb.append("&amp;")
                    '<' -> sb.append("&lt;")
                    '>' -> sb.append("&gt;")
                    '"' -> sb.append("&quot;")
                    '\'' -> sb.append("&#39;")
                    else -> sb.append(ch)
                }
            }
            return sb.toString()
        }
    }
}
