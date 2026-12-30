package dev.tvdive

import android.os.Build
import java.io.BufferedInputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.TimeZone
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
class SetupServer(private val app: App, private val prefs: Prefs, private val http: OkHttpClient) {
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
            "POST /nav" -> {
                nav(request.form()["on"] == "1")
                redirect(home)
            }
            "POST /stop" -> {
                app.agent.cancel()
                AppLog.add("setup", "stop was tapped on the phone")
                flash = "Stopped."
                redirect(home)
            }
            "GET /shot.jpg" -> {
                val picture = app.agent.tools.lastPicture
                if (picture == null) text(404, "TV Dive has not taken a picture yet.") else HttpResponse(200, "image/jpeg", picture)
            }
            "POST /reports" -> {
                reports(request.form())
                redirect(home)
            }
            "POST /reports_off" -> {
                prefs.reportsToken = ""
                app.reporter.forget()
                AppLog.add("setup", "reports were turned off on the phone")
                flash = "Reports are off. The token and anything that was still waiting have been removed from the box."
                redirect(home)
            }
            "POST /auto" -> {
                prefs.autoUpdate = request.form()["on"] == "1"
                AppLog.add("setup", "automatic updates turned " + (if (prefs.autoUpdate) "on" else "off") + " on the phone")
                flash = if (prefs.autoUpdate) "Automatic updates are on." else "Automatic updates are off."
                redirect(home)
            }
            // Only in test builds, for the emulator test. A released build answers "Not found".
            "POST /debug" -> if (BuildConfig.DEBUG) text(200, debug(request.form())) else text(404, "Not found")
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
        // Unlike the keys, an emptied notes box means the notes should go.
        form["notes"]?.let { prefs.notes = it }
        AppLog.add(
            "setup",
            "saved from phone: claude key " + (if (prefs.claudeKey.isEmpty()) "missing" else "set") +
                ", soniox key " + (if (prefs.sonioxKey.isEmpty()) "missing" else "set") +
                ", model " + prefs.claudeModel + ", languages " + prefs.languages + ", mic type " + prefs.micType +
                ", notes " + prefs.notes.length + " characters"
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
        val command = raw.trim().take(400)
        if (command.isEmpty()) {
            flash = "Type a command first."
            return
        }
        val listener = Hub.listener
        val nav = NavService.instance
        when {
            listener != null -> listener.onTextCommand(command)
            // With screen control on, a command can run without TV Dive's own screen being open.
            nav != null -> app.agent.start(command, nav.ui(command))
            else -> {
                flash = "Open TV Dive on the TV first, then send again."
                return
            }
        }
        flash = "Sent to the TV: $command"
    }

    private fun update() {
        // The first time, Android asks on the TV whether TV Dive may install apps, and only an open screen can show that.
        if (Hub.listener == null && !Updater.mayInstall(app)) {
            flash = "Open TV Dive on the TV first, then tap Update again."
            return
        }
        flash = if (Updater.mayInstall(app)) {
            "Getting the newest version. TV Dive closes for a moment while it goes in."
        } else {
            "Getting the newest version. Watch the TV, it will ask you to allow it."
        }
        pool.execute {
            val note = Updater.downloadAndInstall(app, http)
            AppLog.add("update", note)
            flash = note
        }
    }

    private fun act(name: String, input: String): String {
        val parsed = try {
            JSONObject(input)
        } catch (e: Exception) {
            return "failed: input is not JSON"
        }
        val listener = Hub.listener
        if (listener != null) return listener.onToolCommand(name, parsed)
        if (NavService.instance != null) return app.agent.runTool(name, parsed).text
        return "failed: open TV Dive on the TV first"
    }

    private fun reports(form: Map<String, String>) {
        form["reports_repo"]?.let { raw ->
            val repo = GitHubFiles.cleanRepo(raw)
            if (repo.isNotEmpty() && !GitHubFiles.validRepo(repo)) {
                flash = "The repo should look like yourname/family-app-reports. Nothing was changed."
                return
            }
            prefs.reportsRepo = repo
        }
        form["reports_token"]?.trim()?.takeIf { it.isNotEmpty() }?.let { prefs.reportsToken = it }
        form["caretaker"]?.trim()?.takeIf { it.isNotEmpty() }?.let { prefs.caretaker = it }
        if (BuildConfig.DEBUG) form["reports_api"]?.let { prefs.reportsApi = it }
        AppLog.add(
            "setup",
            "reports saved from phone: repo " + prefs.reportsRepo.ifEmpty { "missing" } +
                ", token " + (if (prefs.reportsToken.isEmpty()) "missing" else "set") + ", tell " + prefs.caretaker
        )
        if (!app.reporter.on()) {
            flash = "Saved. Reports stay off until both the repo and the token are filled in."
            return
        }
        val note = app.reporter.test()
        // The first check-in tries both keys, which takes a moment. It follows by itself.
        pool.execute { app.upkeep.run("phone") }
        flash = "Saved. Test report: $note"
    }

    /** Test builds only. Lets the emulator test stand in for GitHub, for a new release and for the night. */
    private fun debug(form: Map<String, String>): String {
        form["latest"]?.let { Updater.testLatest = it.ifEmpty { null } }
        form["apk"]?.let { Updater.testApkUrl = it.ifEmpty { null } }
        form["reports_api"]?.let { prefs.reportsApi = it }
        if (form["quiet"] == "1") prefs.lastUseAt = 0L
        if (form["fresh_day"] == "1") prefs.lastCheckinDay = ""
        if (form["retry"] == "1") prefs.updateTried = ""
        form["was"]?.let { prefs.lastVersion = it }
        if (form["crash"] == "1") {
            Thread({ throw IllegalStateException("A crash made on purpose by the emulator test") }, "tvdive-test-crash").start()
            return "crashing"
        }
        if (form["show_note"] == "1") {
            // Puts the "your note was taken" words on the TV the way a real command would, to see how they look.
            val nav = NavService.instance ?: return "screen control is off"
            nav.ui("").finished(listOf(ActionResult(true, Notes.saved(prefs.caretaker), false, readable = true)))
            return "shown"
        }
        if (form["upkeep"] == "1") return app.upkeep.run("test", form["hour"]?.toIntOrNull())
        return "ok"
    }

    private fun nav(on: Boolean) {
        prefs.navWanted = on
        val problem = if (on) NavSetup.turnOn(app) else NavSetup.turnOff(app)
        if (problem != null) {
            flash = problem
            return
        }
        // Android connects or disconnects the service a moment after the setting changes.
        for (i in 0 until 30) {
            if ((NavService.instance != null) == on) break
            Thread.sleep(100)
        }
        val started = NavService.instance != null
        // Android 13 and newer take the setting from an app that was installed from a file, and then quietly
        // do not start the service. TV Dive cannot see that state, only that nothing started.
        prefs.navStuck = on && !started
        flash = when {
            !on -> "Screen control is off."
            started -> "Screen control is on."
            else -> "Android took the setting but did not start screen control. See the note under Screen control."
        }
    }

    private fun status(): JSONObject = JSONObject()
        .put("version", BuildConfig.VERSION_NAME)
        .put("claude_key", prefs.claudeKey.isNotEmpty())
        .put("soniox_key", prefs.sonioxKey.isNotEmpty())
        .put("claude_model", prefs.claudeModel)
        .put("languages", prefs.languages)
        .put("notes", prefs.notes.length)
        .put("mic", Hub.micInfo)
        .put("screen_open", Hub.listener != null)
        .put("state", Hub.state)
        .put("android", Build.VERSION.RELEASE)
        .put("sdk", Build.VERSION.SDK_INT)
        .put("nav", NavService.instance != null)
        .put("nav_can_switch", NavSetup.canSwitch(app))
        .put("nav_front", NavService.instance?.frontPackage() ?: "")
        .put("nav_panel", NavService.instance?.panelText ?: "")
        .put("busy", app.agent.busy)
        .put("debug", BuildConfig.DEBUG)
        .put("reports", app.reporter.on())
        .put("reports_waiting", app.reporter.waiting())
        .put("reports_note", app.reporter.lastNote)
        .put("checkin_day", prefs.lastCheckinDay)
        .put("auto_update", prefs.autoUpdate)
        .put("can_install", Updater.mayInstall(app))
        .put("update_note", prefs.updateNote)
        .put("previous_version", prefs.previousVersion)

    private fun page(token: String): String {
        val sb = StringBuilder()
        sb.append("<!doctype html><html lang=\"en\"><head><meta charset=\"utf-8\">")
        sb.append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">")
        sb.append("<title>TV Dive setup</title><style>")
        sb.append("body{font-family:-apple-system,system-ui,sans-serif;margin:0 auto;padding:18px;max-width:560px;background:#0f1419;color:#e6e9ec}")
        sb.append("h1{font-size:24px;margin:6px 0 2px}h2{font-size:18px;margin:30px 0 4px}")
        sb.append("label{display:block;margin:16px 0 6px;font-size:15px;color:#b6c0ca}")
        sb.append("input,select,textarea{width:100%;box-sizing:border-box;padding:13px;border-radius:10px;border:1px solid #33404d;background:#18212b;color:#fff;font-size:16px}")
        sb.append("textarea{font-family:inherit;line-height:1.4}")
        sb.append("button{margin-top:18px;width:100%;padding:15px;border:0;border-radius:10px;background:#2f8fed;color:#fff;font-size:17px;font-weight:600}")
        sb.append(".ok{color:#6fdc8c}.no{color:#ffb86b}.note{font-size:14px;color:#8f99a3;line-height:1.45}.note.no{color:#ffb86b}")
        sb.append(".msg{background:#16324a;padding:13px;border-radius:10px;margin:14px 0;line-height:1.45}a{color:#7fd4ff}")
        sb.append("button.quiet{background:#2a3644}ol.note{padding-left:20px}ol.note li{margin:8px 0}")
        sb.append("pre{background:#18212b;border:1px solid #33404d;border-radius:10px;padding:12px;font-size:13px;overflow-x:auto;line-height:1.7}")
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
        sb.append("<p class=\"note\">Sonnet finds its way around inside apps better. Haiku is faster for simple commands.</p>")
        sb.append("<label>Languages you will speak (codes with commas)</label>")
        sb.append("<input name=\"languages\" autocapitalize=\"off\" value=\"").append(esc(prefs.languages)).append("\">")
        sb.append("<label>Microphone</label><select name=\"mic_type\">")
        val chosen = prefs.micType
        sb.append("<option value=\"0\"").append(if (chosen == 0) " selected" else "").append(">Automatic</option>")
        val seen = HashSet<Int>()
        for (device in MicInfo.inputs(app)) {
            if (!seen.add(device.type)) continue
            sb.append("<option value=\"").append(device.type).append("\"")
            if (device.type == chosen) sb.append(" selected")
            sb.append(">").append(esc(MicInfo.describe(device))).append("</option>")
        }
        sb.append("</select>")
        sb.append("<p class=\"note\">Last used: ").append(esc(Hub.micInfo)).append("</p>")
        sb.append("<label>What your family likes to watch</label>")
        sb.append("<textarea name=\"notes\" rows=\"5\" dir=\"auto\" maxlength=\"").append(Prefs.MAX_NOTES).append("\" ")
        sb.append("placeholder=\"Abdullah: new travel destinations, new dishes to cook&#10;Ammi: ...\">")
        sb.append(esc(prefs.notes)).append("</textarea>")
        sb.append("<p class=\"note\">Claude reads this when you ask for something open-ended, like &quot;kuch acha lagao&quot;. ")
        sb.append("One line per person works well. It is sent to Claude with each command, along with the last ")
        sb.append("ten things searched for or played on this TV.</p>")
        sb.append("<button type=\"submit\">Save and test keys</button></form>")

        sb.append("<h2>Try a command</h2>")
        sb.append("<p class=\"note\">Type what you would say. ")
        sb.append(if (NavService.instance != null) "With screen control on, TV Dive does not need to be open on the TV." else "TV Dive must be open on the TV.")
        sb.append("</p>")
        sb.append("<form method=\"post\" action=\"/say?t=").append(token).append("\">")
        sb.append("<input name=\"text\" dir=\"auto\" placeholder=\"YouTube kholo\">")
        sb.append("<button type=\"submit\">Send to TV</button></form>")

        screenControlSection(sb, token)

        reportsSection(sb, token)
        updateSection(sb, token)

        sb.append("<p style=\"margin-top:30px\"><a href=\"/log?t=").append(token).append("\">Show the log</a></p>")
        sb.append("</body></html>")
        return sb.toString()
    }

    private fun reportsSection(sb: StringBuilder, token: String) {
        val on = app.reporter.on()
        val name = prefs.caretaker
        sb.append("<h2>Reports</h2>")
        sb.append("<p class=\"note\">When something goes wrong, TV Dive can save what was said, the error, what it did and a picture ")
        sb.append("of the TV screen to a private GitHub repo, and check in there once a day. Pictures of Settings, the Play Store ")
        sb.append("and sign-in screens are never sent. Nothing is saved or sent until both boxes below are filled in.</p>")
        sb.append("<p>Status: ").append(if (on) "<b class=\"ok\">On</b>" else "<b class=\"no\">Off</b>").append("</p>")
        if (on) {
            val zone = TimeZone.getDefault()
            sb.append("<p class=\"note\">Last check-in: ").append(esc(prefs.lastCheckinDay.ifEmpty { "none yet" }))
            sb.append(". Waiting to be sent: ").append(app.reporter.waiting()).append(".")
            if (app.reporter.lastSentAt > 0) {
                sb.append(" Last report sent: ").append(esc(ReportFormat.stamp(app.reporter.lastSentAt, zone).replace('T', ' ').take(16))).append(".")
            }
            if (app.reporter.lastNote.isNotEmpty()) sb.append("<br>").append(esc(app.reporter.lastNote))
            sb.append("</p>")
        }
        sb.append("<form method=\"post\" action=\"/reports?t=").append(token).append("\">")
        sb.append("<label>Private GitHub repo ").append(badge(GitHubFiles.validRepo(prefs.reportsRepo))).append("</label>")
        sb.append("<input name=\"reports_repo\" autocapitalize=\"off\" autocorrect=\"off\" spellcheck=\"false\" ")
        sb.append("placeholder=\"yourname/family-app-reports\" value=\"").append(esc(prefs.reportsRepo)).append("\">")
        sb.append("<label>GitHub token for that repo ").append(badge(prefs.reportsToken.isNotEmpty())).append("</label>")
        sb.append("<input name=\"reports_token\" type=\"password\" autocomplete=\"off\" autocapitalize=\"off\" spellcheck=\"false\" placeholder=\"github_pat_...\">")
        sb.append("<p class=\"note\">Use a fine-grained token that can reach only that repo, with the permission ")
        sb.append("Contents: Read and write. It is kept on the TV box only. Leave the box empty to keep the saved token.</p>")
        sb.append("<label>Who looks after this TV</label>")
        sb.append("<input name=\"caretaker\" dir=\"auto\" maxlength=\"").append(Prefs.MAX_NAME).append("\" value=\"").append(esc(name)).append("\">")
        sb.append("<p class=\"note\">With reports on, saying &quot;").append(esc(name))
        sb.append(" ko batao, yeh theek kaam nahi kar raha&quot; leaves a note for this person.</p>")
        sb.append("<button type=\"submit\">Save and send a test report</button></form>")
        if (on) {
            sb.append("<form method=\"post\" action=\"/reports_off?t=").append(token).append("\">")
            sb.append("<button type=\"submit\" class=\"quiet\">Turn off reports</button></form>")
        }
    }

    private fun updateSection(sb: StringBuilder, token: String) {
        sb.append("<h2>Update</h2>")
        val latest = Updater.latestVersion(quickHttp)
        val installed = BuildConfig.VERSION_NAME
        val versionNote = when {
            latest == null -> "The TV has version $installed. The newest version could not be looked up right now."
            Versions.isNewer(latest, installed) -> "The TV has version $installed. Version $latest is ready."
            else -> "The TV has version $installed, which is the newest."
        }
        sb.append("<p class=\"note\">").append(esc(versionNote)).append("</p>")
        val may = Updater.mayInstall(app)
        if (prefs.autoUpdate) {
            sb.append("<p>Automatic updates: <b class=\"ok\">On</b></p>")
            sb.append("<p class=\"note\">A new version installs by itself at night, when nobody is using the TV.</p>")
        } else {
            sb.append("<p>Automatic updates: <b class=\"no\">Off</b></p>")
        }
        if (!may) {
            sb.append("<p class=\"note no\">Android has not been told yet that TV Dive may install updates, so it cannot update ")
            sb.append("by itself. Do this once: open TV Dive on the TV, tap the button below, and say yes on the TV.</p>")
        }
        if (prefs.updateNote.isNotEmpty()) sb.append("<p class=\"note\">Last: ").append(esc(prefs.updateNote)).append("</p>")
        sb.append("<form method=\"post\" action=\"/update?t=").append(token).append("\">")
        sb.append("<button type=\"submit\">Update the TV app now</button></form>")
        sb.append("<form method=\"post\" action=\"/auto?t=").append(token).append("\">")
        sb.append("<input type=\"hidden\" name=\"on\" value=\"").append(if (prefs.autoUpdate) "0" else "1").append("\">")
        sb.append("<button type=\"submit\" class=\"quiet\">")
        sb.append(if (prefs.autoUpdate) "Turn off automatic updates" else "Turn on automatic updates").append("</button></form>")
    }

    private fun screenControlSection(sb: StringBuilder, token: String) {
        val on = NavService.instance != null
        sb.append("<h2>Screen control</h2>")
        sb.append("<p class=\"note\">Lets TV Dive look at the TV screen and press remote buttons inside apps, for things like ")
        sb.append("picking a profile. While it is on, a command sends a picture of the TV screen to Claude. ")
        sb.append("It never presses OK on buying, paying, installing, deleting or signing in, and it stays out of Settings and the Play Store.</p>")
        sb.append("<p>Status: ").append(if (on) "<b class=\"ok\">On</b>" else "<b class=\"no\">Off</b>")
        sb.append(" <span class=\"note\">(this box runs Android ").append(esc(Build.VERSION.RELEASE)).append(")</span></p>")
        if (Build.VERSION.SDK_INT < 33) {
            sb.append("<p class=\"note no\">Pressing buttons in every app needs Android 13 or newer. Update the box first: ")
            sb.append("Settings, System, About, System update.</p>")
        }
        if (on) {
            sb.append("<form method=\"post\" action=\"/stop?t=").append(token).append("\">")
            sb.append("<button type=\"submit\">Stop the current command</button></form>")
            sb.append("<form method=\"post\" action=\"/nav?t=").append(token).append("\"><input type=\"hidden\" name=\"on\" value=\"0\">")
            sb.append("<button type=\"submit\" class=\"quiet\">Turn off screen control</button></form>")
            if (app.agent.tools.lastPicture != null) {
                sb.append("<p><a href=\"/shot.jpg?t=").append(token).append("\">See the last picture TV Dive took</a></p>")
            }
            return
        }
        val ip = Net.localIp() ?: "BOX-ADDRESS"
        if (NavSetup.canSwitch(app)) {
            if (prefs.navStuck) {
                // The first command has been run. The second one most likely has not.
                sb.append("<p class=\"note no\">Android took the setting but did not start screen control. That happens when this ")
                sb.append("command has not been run from the computer yet. Run it, then tap Turn on again:</p>")
                sb.append("<pre>").append(esc(NavSetup.UNRESTRICT_COMMAND)).append("</pre>")
            }
            sb.append("<form method=\"post\" action=\"/nav?t=").append(token).append("\"><input type=\"hidden\" name=\"on\" value=\"1\">")
            sb.append("<button type=\"submit\">Turn on screen control</button></form>")
            return
        }
        sb.append("<p class=\"note\">It needs a one-time step from a computer on the same Wi-Fi.</p>")
        sb.append("<ol class=\"note\">")
        sb.append("<li>On the TV: Settings, System, About. Go down to <b>Android TV OS build</b> and press OK 7 times.</li>")
        sb.append("<li>On the TV: Settings, System, Developer options, <b>Wireless debugging</b>. Turn it on, then open ")
        sb.append("<b>Pair device with pairing code</b> and leave that on screen.</li>")
        sb.append("<li>On the computer: download <b>SDK Platform-Tools</b> from developer.android.com, unzip it, open a terminal ")
        sb.append("in that folder and run these. Use the port numbers and the code that the TV shows.</li>")
        sb.append("</ol>")
        sb.append("<pre>adb pair ").append(esc(ip)).append(":PAIRING-PORT\n")
        sb.append("adb connect ").append(esc(ip)).append(":PORT\n")
        sb.append(esc(NavSetup.GRANT_COMMAND)).append("\n")
        sb.append(esc(NavSetup.UNRESTRICT_COMMAND)).append("</pre>")
        sb.append("<p class=\"note\">Then reload this page and tap Turn on. After that, turn Wireless debugging off again on the TV.</p>")
        sb.append("<p class=\"note\">No Wireless debugging in the list? Turn on USB debugging instead, skip the pair line, and use ")
        sb.append("<b>adb connect ").append(esc(ip)).append(":5555</b>. On a Mac or in PowerShell, type ./adb instead of adb.</p>")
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
