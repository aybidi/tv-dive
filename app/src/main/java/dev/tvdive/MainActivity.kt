package dev.tvdive

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject

/**
 * The one screen of the app. It sits see-through on top of whatever was playing:
 * listen, show the words, ask Claude, do it, get out of the way.
 */
class MainActivity : Activity(), Hub.Listener {

    private enum class State { IDLE, SETUP, LISTENING, FINISHING, THINKING, DONE, ANSWER, ERROR }

    private lateinit var app: App
    private lateinit var prefs: Prefs
    private val ui = Handler(Looper.getMainLooper())

    private lateinit var setupPanel: View
    private lateinit var setupTitle: TextView
    private lateinit var setupSteps: TextView
    private lateinit var setupUrl: TextView
    private lateinit var setupKeys: TextView
    private lateinit var setupLevel: ProgressBar
    private lateinit var setupMic: TextView
    private lateinit var setupHint: TextView
    private lateinit var qr: ImageView
    private lateinit var voicePanel: View
    private lateinit var status: TextView
    private lateinit var transcript: TextView
    private lateinit var answer: TextView
    private lateinit var level: ProgressBar
    private lateinit var hint: TextView

    private var state = State.IDLE

    /** Goes up whenever a new round starts or the user cancels. Late callbacks from older rounds are ignored. */
    @Volatile
    private var session = 0

    /** True once the command has been passed to screen control, which carries on after this screen closes. */
    private var handedOver = false

    private var pendingLaunch = false
    private var askedPermission = false
    private var awaitingPermission = false
    private var micSilent = false
    private var heardText = ""
    private var mic: Mic? = null
    private var stt: SonioxClient? = null
    private var focusRequest: AudioFocusRequest? = null
    private val timers = ArrayList<Runnable>()

    // ---- Lifecycle ----

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        app = application as App
        prefs = app.prefs
        setContentView(R.layout.activity_main)
        setupPanel = findViewById(R.id.setupPanel)
        setupTitle = findViewById(R.id.setupTitle)
        setupSteps = findViewById(R.id.setupSteps)
        setupUrl = findViewById(R.id.setupUrl)
        setupKeys = findViewById(R.id.setupKeys)
        setupLevel = findViewById(R.id.setupLevel)
        setupMic = findViewById(R.id.setupMic)
        setupHint = findViewById(R.id.setupHint)
        qr = findViewById(R.id.qr)
        voicePanel = findViewById(R.id.voicePanel)
        status = findViewById(R.id.status)
        transcript = findViewById(R.id.transcript)
        answer = findViewById(R.id.answer)
        level = findViewById(R.id.level)
        hint = findViewById(R.id.hint)
        pendingLaunch = true
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // The remote button was pressed again while this screen was already up.
        pendingLaunch = true
    }

    override fun onStart() {
        super.onStart()
        Hub.listener = this
        Hub.activity = this
        Hub.state = state.name.lowercase()
    }

    override fun onResume() {
        super.onResume()
        // Start here, not in onCreate: Android only lets an app record once its screen is in front.
        if (pendingLaunch) {
            pendingLaunch = false
            handleLaunch()
        }
    }

    override fun onStop() {
        super.onStop()
        if (Hub.listener === this) Hub.listener = null
        if (Hub.activity === this) Hub.activity = null
        Hub.state = "closed"
        // The permission question may cover this screen for a moment. Stay put so the answer can arrive.
        if (isChangingConfigurations || awaitingPermission) return
        // Something else is on screen now. Stop listening, and never linger as an invisible screen.
        // A command that is still waiting for Claude is dropped. One that is already acting carries on:
        // opening another app is exactly what hides this screen.
        if (!handedOver) app.agent.cancelUnlessActing()
        cancelWork()
        if (!isFinishing) finish()
    }

    override fun onDestroy() {
        super.onDestroy()
        cancelWork()
    }

    private fun handleLaunch() {
        // Pressing the button while screen control is still busy with the last command means: stop that.
        val nav = NavService.instance
        if (nav != null && state == State.IDLE) {
            if (app.agent.busy) AppLog.add("ui", "the button was pressed again, stopping the running command")
            app.agent.cancel()
            nav.hidePanel()
        }
        when {
            !prefs.hasKeys() -> showSetup()
            state == State.LISTENING -> finishUtterance()
            state == State.FINISHING || state == State.THINKING -> Unit
            else -> startListening()
        }
    }

    // ---- Setup screen ----

    private fun showSetup() {
        cancelWork()
        newSession()
        setState(State.SETUP)
        voicePanel.visibility = View.GONE
        setupPanel.visibility = View.VISIBLE
        refreshSetup()
        startMicCheck()
    }

    private fun refreshSetup() {
        setupTitle.text = "TV Dive setup  (version " + BuildConfig.VERSION_NAME + ")"
        val ip = Net.localIp()
        val port = app.server.port
        if (ip == null || port == 0) {
            setupSteps.text = "This box is not on Wi-Fi yet. Connect it in Settings, then open TV Dive again."
            setupUrl.text = ""
            qr.setImageBitmap(null)
        } else {
            val url = "http://" + ip + ":" + port + "/?t=" + prefs.token
            setupSteps.text = "1. On your phone, on the same Wi-Fi, scan the code or open this address:"
            setupUrl.text = url
            qr.setImageBitmap(Qr.make(url, 600))
        }
        setupKeys.text = "2. Paste your two keys there and tap Save.\n\n" +
            "Claude key: " + keyNote(prefs.claudeKey.isEmpty(), Hub.claudeKeyOk) + "\n" +
            "Soniox key: " + keyNote(prefs.sonioxKey.isEmpty(), Hub.sonioxKeyOk)
        setupHint.text = when {
            !prefs.hasKeys() -> "Waiting for the keys from your phone..."
            Hub.claudeKeyOk == false || Hub.sonioxKeyOk == false -> "A key does not work. Your phone shows why."
            else -> "Ready. Press OK on the remote, then speak."
        }
    }

    private fun keyNote(missing: Boolean, works: Boolean?): String = when {
        missing -> "missing"
        works == true -> "works"
        works == false -> "saved, but it does not work"
        else -> "saved"
    }

    /** Shows a live level bar so it is obvious whether the box can hear at all. */
    private fun startMicCheck() {
        if (!hasMicPermission()) {
            setupMic.text = "The microphone is not allowed yet."
            if (!askedPermission) {
                askedPermission = true
                awaitingPermission = true
                requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_FOR_SETUP)
            }
            return
        }
        stopMic()
        val mine = session
        setupMic.text = "Starting the microphone..."
        AppLog.add("mic", "inputs Android reports: " + MicInfo.inputs(this).joinToString(", ") { MicInfo.describe(it) }.ifEmpty { "none" })
        val recorder = Mic(
            this, prefs.micType, prefs.micSource, probe = true,
            onChunk = { },
            onLevel = { value -> ui.post { if (session == mine) setupLevel.progress = value } },
            onInfo = { info ->
                Hub.micInfo = info
                AppLog.add("mic", info)
                ui.post { if (session == mine) setupMic.text = "Mic: $info" }
            },
            onWorkingSource = { source -> rememberMicSource(source) },
            onError = { message ->
                AppLog.add("mic", message)
                ui.post { if (session == mine) setupMic.text = message }
            }
        )
        mic = recorder
        recorder.start()
    }

    // ---- Listening ----

    private fun startListening() {
        if (!hasMicPermission()) {
            awaitingPermission = true
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_FOR_LISTENING)
            return
        }
        cancelWork()
        val mine = newSession()
        setState(State.LISTENING)
        // Someone is at the TV. An update that is waiting holds off for a while.
        prefs.lastUseAt = System.currentTimeMillis()
        prefs.bump("listens")
        heardText = ""
        micSilent = false
        setupPanel.visibility = View.GONE
        voicePanel.visibility = View.VISIBLE
        showStatus("Listening...", problem = false)
        transcript.visibility = View.VISIBLE
        transcript.text = ""
        answer.text = ""
        answer.visibility = View.GONE
        level.visibility = View.VISIBLE
        level.progress = 0
        hint.text = "OK: done   Back: cancel"
        askOthersToPause()

        val client = SonioxClient(
            app.http, prefs.sonioxKey, prefs.sonioxModel, prefs.languageList(),
            object : SonioxClient.Listener {
                override fun onText(text: String) {
                    ui.post {
                        if (session == mine && state == State.LISTENING) {
                            heardText = text
                            transcript.text = text
                        }
                    }
                }

                override fun onEndpoint() {
                    // The speech service decided the sentence is over.
                    ui.post {
                        if (session == mine && state == State.LISTENING && heardText.isNotBlank()) {
                            utteranceDone(heardText)
                        }
                    }
                }

                override fun onClosed(text: String, error: String?) {
                    ui.post {
                        if (session != mine) return@post
                        if (state != State.LISTENING && state != State.FINISHING) return@post
                        if (error != null) {
                            app.reporter.problem(ReportFormat.ERROR, heardText, "Speech problem: $error")
                            showError("Speech problem: $error")
                        } else {
                            utteranceDone(text)
                        }
                    }
                }
            }
        )
        stt = client
        client.start()

        val recorder = Mic(
            this, prefs.micType, prefs.micSource, probe = false,
            onChunk = { chunk -> client.sendAudio(chunk) },
            onLevel = { value -> ui.post { if (session == mine) level.progress = value } },
            onInfo = { info ->
                Hub.micInfo = info
                AppLog.add("mic", info)
                if (info == Mic.SILENT_NOTE) {
                    ui.post {
                        if (session == mine && state == State.LISTENING) {
                            micSilent = true
                            hint.text = "The mic is sending silence. Check the mic switch on the box."
                        }
                    }
                }
            },
            onWorkingSource = { source -> rememberMicSource(source) },
            onError = { message ->
                AppLog.add("mic", message)
                ui.post {
                    if (session == mine) {
                        app.reporter.problem(ReportFormat.ERROR, "", "Microphone problem: $message")
                        showError(message)
                    }
                }
            }
        )
        mic = recorder
        recorder.start()

        after(NO_SPEECH_MS) {
            if (state == State.LISTENING && heardText.isBlank()) {
                // Hearing nothing is usually a button pressed by accident. A mic that only sends silence is a fault.
                if (micSilent) app.reporter.problem(ReportFormat.ERROR, "", "The microphone is sending silence.")
                showError(
                    if (micSilent) {
                        "The microphone is sending silence. Check the mic switch on the box, then press OK."
                    } else {
                        "I didn't hear anything. Press OK and try again."
                    }
                )
            }
        }
        after(MAX_LISTEN_MS) { finishUtterance() }
    }

    /** The user pressed OK (or time ran out): stop recording and wait briefly for the last words. */
    private fun finishUtterance() {
        if (state != State.LISTENING) return
        val mine = session
        setState(State.FINISHING)
        showStatus("One moment...", problem = false)
        stopMic()
        stt?.end()
        after(FINISH_WAIT_MS) {
            if (session == mine && state == State.FINISHING) utteranceDone(stt?.text() ?: heardText)
        }
    }

    private fun utteranceDone(text: String) {
        stopMic()
        stt?.cancel()
        stt = null
        val said = text.trim()
        AppLog.add("ui", "heard: \"$said\"")
        if (said.isEmpty()) {
            showError("I didn't catch that. Press OK and try again.")
            return
        }
        think(said)
    }

    // ---- Thinking and doing ----

    private fun think(said: String) {
        val mine = session
        val nav = NavService.instance
        if (nav != null) {
            // Screen control is on. It shows its own small panel and can press buttons in the app underneath,
            // which only works once this screen is out of the way.
            AppLog.add("ui", "passing the command to screen control")
            handedOver = true
            app.agent.start(said, nav.ui(said))
            letOthersResume()
            setState(State.DONE)
            finish()
            return
        }

        setState(State.THINKING)
        setupPanel.visibility = View.GONE
        voicePanel.visibility = View.VISIBLE
        showStatus("Thinking...", problem = false)
        transcript.visibility = View.VISIBLE
        transcript.text = said
        answer.visibility = View.GONE
        level.visibility = View.GONE
        hint.text = "Back: cancel"

        app.agent.start(said, object : AgentUi {
            override fun status(text: String) {
                ui.post { if (session == mine && state == State.THINKING) showStatus(text, problem = false) }
            }

            override fun answer(text: String) {
                ui.post { if (session == mine) showAnswer(text) }
            }

            override fun problem(text: String) {
                ui.post { if (session == mine) showError(text) }
            }

            override fun finished(results: List<ActionResult>) {
                ui.post { if (session == mine) showDone(results) }
            }
        })
    }

    private fun showDone(results: List<ActionResult>) {
        if (isFinishing) return
        val failed = results.filter { !it.ok }
        if (failed.isNotEmpty()) {
            showError(failed.joinToString("\n") { it.message })
            return
        }
        if (results.any { it.readable }) {
            // Something to read in full, such as "your note was taken". It stays up like an answer.
            showAnswer(results.joinToString("\n") { it.message })
            return
        }
        letOthersResume()
        setState(State.DONE)
        showStatus("Done", problem = false)
        hideEmptyTranscript()
        answer.visibility = View.VISIBLE
        answer.text = results.joinToString("\n") { it.message }
        level.visibility = View.GONE
        hint.text = ""
        val opens = results.any { it.opensSomething }
        if (opens) {
            // This panel has to get out of the other app's way quickly. A short note stays up a little
            // longer, so it is still clear what TV Dive chose to open or search for.
            try {
                Toast.makeText(applicationContext, results.joinToString("\n") { it.message }, Toast.LENGTH_LONG).show()
            } catch (e: Exception) {
                AppLog.add("ui", "could not show the note: " + e.message)
            }
        }
        after(if (opens) 700L else 1200L) { finish() }
    }

    private fun showAnswer(text: String) {
        if (isFinishing) return
        letOthersResume()
        setState(State.ANSWER)
        showStatus("TV Dive", problem = false)
        hideEmptyTranscript()
        answer.visibility = View.VISIBLE
        answer.text = text
        level.visibility = View.GONE
        hint.text = "OK: ask again   Back: close"
        val words = text.trim().split(Regex("\\s+")).size
        after((6000L + words * 450L).coerceAtMost(60000L)) { finish() }
    }

    private fun showError(message: String) {
        AppLog.add("ui", "problem: $message")
        if (isFinishing) return
        cancelWork()
        setState(State.ERROR)
        setupPanel.visibility = View.GONE
        voicePanel.visibility = View.VISIBLE
        showStatus("Problem", problem = true)
        hideEmptyTranscript()
        answer.visibility = View.VISIBLE
        answer.text = message
        level.visibility = View.GONE
        hint.text = "OK: try again   Up: setup   Back: close"
        after(30000L) { finish() }
    }

    // ---- Remote keys ----

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_BUTTON_A -> {
                if (event.repeatCount == 0) onOk()
                return true
            }
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_MENU -> {
                if (state != State.SETUP && state != State.THINKING && state != State.FINISHING) {
                    showSetup()
                    return true
                }
            }
            KeyEvent.KEYCODE_BACK -> {
                // Close on key-up, so the app underneath never sees half of this key press.
                event.startTracking()
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK && event.isTracking && !event.isCanceled) {
            close()
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    private fun onOk() {
        when (state) {
            State.SETUP -> {
                if (prefs.hasKeys()) startListening() else setupHint.text = "Add both keys from your phone first."
            }
            State.LISTENING -> finishUtterance()
            State.FINISHING, State.THINKING -> Unit
            else -> if (prefs.hasKeys()) startListening() else showSetup()
        }
    }

    private fun close() {
        newSession()
        app.agent.cancel()
        cancelWork()
        finish()
    }

    /**
     * Closes the panel and hands the sound back while Claude's actions are still running.
     * Media keys only work reliably on a player that is in front and not on hold.
     */
    override fun stepAside() {
        runOnUiThread {
            letOthersResume()
            if (!isFinishing) finish()
        }
    }

    // ---- Commands from the phone page ----

    override fun onTextCommand(text: String) {
        ui.post {
            if (isFinishing) return@post
            AppLog.add("ui", "typed on phone: \"$text\"")
            cancelWork()
            newSession()
            think(text)
        }
    }

    override fun onToolCommand(name: String, input: JSONObject): String {
        if (name == "show_text") {
            // For checking how words look on this TV, for example Urdu script.
            ui.post {
                if (isFinishing) return@post
                cancelWork()
                newSession()
                setupPanel.visibility = View.GONE
                voicePanel.visibility = View.VISIBLE
                transcript.text = input.optString("said", "")
                showAnswer(input.optString("text", ""))
            }
            return "ok: shown"
        }
        val outcome = app.agent.runTool(name, input)
        // Same as after a spoken command: once another app is opening, get out of its way.
        if (outcome.result?.opensSomething == true) ui.postDelayed({ if (!isFinishing) finish() }, 700)
        return outcome.text
    }

    override fun onSettingsChanged() {
        ui.post { if (state == State.SETUP) refreshSetup() }
    }

    override fun onConfirmUpdate(question: Intent) {
        ui.post {
            if (isFinishing) return@post
            try {
                startActivity(question)
            } catch (e: Exception) {
                AppLog.add("update", "could not show the question: " + e.message)
            }
        }
    }

    // ---- Helpers ----

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        awaitingPermission = false
        val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
        AppLog.add("ui", "microphone permission " + (if (granted) "granted" else "denied"))
        when (requestCode) {
            REQUEST_FOR_LISTENING -> {
                if (granted) {
                    startListening()
                } else {
                    showError("TV Dive needs the microphone. Allow it in Settings > Apps > TV Dive > Permissions.")
                }
            }
            REQUEST_FOR_SETUP -> if (state == State.SETUP) startMicCheck()
        }
    }

    private fun showStatus(text: String, problem: Boolean) {
        status.text = text
        status.setTextColor(if (problem) COLOR_PROBLEM else COLOR_STATUS)
    }

    /** Without words to show, the transcript line would leave an empty gap in the panel. */
    private fun hideEmptyTranscript() {
        transcript.visibility = if (transcript.text.isNullOrBlank()) View.GONE else View.VISIBLE
    }

    private fun hasMicPermission(): Boolean =
        checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun setState(next: State) {
        state = next
        Hub.state = next.name.lowercase()
        clearTimers()
    }

    private fun newSession(): Int {
        session++
        return session
    }

    /** Stops the microphone, the speech connection and any timers. Safe to call at any time. */
    private fun cancelWork() {
        clearTimers()
        stopMic()
        stt?.cancel()
        stt = null
        letOthersResume()
    }

    /** Called from the recording thread the first time a source delivers real sound. */
    private fun rememberMicSource(source: Int) {
        if (prefs.micSource != source) {
            prefs.micSource = source
            AppLog.add("mic", "real sound is coming from " + Mic.sourceName(source) + ", using it from now on")
        }
    }

    private fun stopMic() {
        mic?.stop(400)
        mic = null
    }

    private fun after(delayMs: Long, block: () -> Unit) {
        val task = Runnable { block() }
        timers.add(task)
        ui.postDelayed(task, delayMs)
    }

    private fun clearTimers() {
        for (task in timers) ui.removeCallbacks(task)
        timers.clear()
    }

    /** Asks other apps to go quiet while we listen, so the TV's own sound does not drown the voice. */
    private fun askOthersToPause() {
        try {
            val audio = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val attributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                .setAudioAttributes(attributes)
                .setOnAudioFocusChangeListener({ }, ui)
                .build()
            val granted = audio.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            focusRequest = request
            AppLog.add("ui", "asked other apps to pause: " + (if (granted) "yes" else "no"))
        } catch (e: Exception) {
            AppLog.add("ui", "audio focus failed: " + e.message)
        }
    }

    private fun letOthersResume() {
        val request = focusRequest ?: return
        focusRequest = null
        try {
            (getSystemService(Context.AUDIO_SERVICE) as AudioManager).abandonAudioFocusRequest(request)
        } catch (ignored: Exception) {
        }
    }

    companion object {
        private const val REQUEST_FOR_LISTENING = 1
        private const val REQUEST_FOR_SETUP = 2
        private const val NO_SPEECH_MS = 9000L
        private const val MAX_LISTEN_MS = 25000L
        private const val FINISH_WAIT_MS = 3000L
        private const val COLOR_STATUS = 0xFF7FD4FF.toInt()
        private const val COLOR_PROBLEM = 0xFFFFB86B.toInt()
    }
}
