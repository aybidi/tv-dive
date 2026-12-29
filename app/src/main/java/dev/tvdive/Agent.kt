package dev.tvdive

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject

/** What came out of running one tool. */
class ToolOutcome(
    /** What to tell Claude about it. */
    val text: String,
    /** A picture of the screen for Claude, when the tool looked. */
    val jpeg: ByteArray? = null,
    /** Set for plain actions, for the summary shown to the user. */
    val result: ActionResult? = null
)

/** Runs the tools Claude calls. The real one is [BoxTools]; tests use a fake. */
interface ToolRunner {
    /** True for tools that read or operate the screen. After one of those, Claude gets another turn. */
    fun continues(name: String): Boolean

    fun run(call: ToolCall): ToolOutcome

    /** A few words for the status line while this tool runs. */
    fun describe(call: ToolCall): String
}

sealed class AgentOutcome {
    /** Claude has words for the user to read. */
    class Answer(val text: String) : AgentOutcome()

    /** The actions are done. [results] holds the plain actions that ran, which may be none. */
    class Finished(val results: List<ActionResult>) : AgentOutcome()

    class Problem(val text: String) : AgentOutcome()

    object Cancelled : AgentOutcome()
}

/**
 * One spoken command, from first request to finish.
 *
 * A simple command is a single exchange: Claude calls a tool or two and that is it.
 * With screen control on, Claude can also look and press. After those tools it gets the result
 * (with a picture) and another turn, until it says it is done or runs out of turns.
 *
 * No Android code in here, so it can be unit tested.
 */
class AgentLoop(private val thinker: Thinker, private val runner: ToolRunner, private val maxTurns: Int = MAX_TURNS) {

    /**
     * [cancelled] is asked between steps. [beginActing] is called once before the first tool runs and
     * may return false to stop (the user left while Claude was still thinking).
     * [firstLook] is what the screen showed when the user spoke, when screen control is on.
     */
    fun run(
        system: String,
        tools: JSONArray,
        said: String,
        cancelled: () -> Boolean,
        beginActing: () -> Boolean,
        firstLook: ToolOutcome? = null,
        onStatus: (String) -> Unit
    ): AgentOutcome {
        val messages = BrainProtocol.firstMessages(said, firstLook?.text, firstLook?.jpeg)
        val results = ArrayList<ActionResult>()
        var acting = false
        var turn = 0
        while (true) {
            if (cancelled()) return AgentOutcome.Cancelled
            val reply = thinker.send(system, messages, tools)
            if (cancelled()) return AgentOutcome.Cancelled
            if (!acting) {
                if (!beginActing()) return AgentOutcome.Cancelled
                acting = true
            }

            var goOn = false
            var done = false
            val toolResults = JSONArray()
            val answered = HashSet<String>()
            for (call in reply.calls) {
                if (cancelled()) return AgentOutcome.Cancelled
                answered.add(call.id)
                if (call.name == BrainProtocol.DONE) {
                    done = true
                    toolResults.put(toolResult(call.id, "ok", null))
                    continue
                }
                onStatus(runner.describe(call))
                val outcome = try {
                    runner.run(call)
                } catch (e: Exception) {
                    ToolOutcome("failed: " + (e.message ?: e.javaClass.simpleName))
                }
                if (outcome.result != null) results.add(outcome.result)
                if (runner.continues(call.name)) goOn = true
                toolResults.put(toolResult(call.id, outcome.text, outcome.jpeg))
            }

            if (reply.spoken) return AgentOutcome.Answer(reply.text)
            if (reply.calls.isEmpty()) {
                return AgentOutcome.Answer(reply.text.ifEmpty { "I'm not sure what to do with that." })
            }
            if (done || !goOn) return AgentOutcome.Finished(results)

            turn++
            if (turn >= maxTurns) return AgentOutcome.Problem("That took too many steps, so I stopped.")
            // Claude expects a result for every tool call it made, including any that were not run here.
            for (i in 0 until reply.content.length()) {
                val block = reply.content.optJSONObject(i) ?: continue
                if (block.optString("type", "") != "tool_use") continue
                val id = block.optString("id", "")
                if (id.isNotEmpty() && answered.add(id)) toolResults.put(toolResult(id, "ok", null))
            }
            messages.put(JSONObject().put("role", "assistant").put("content", reply.content))
            messages.put(JSONObject().put("role", "user").put("content", toolResults))
            // Claude's thinking is tied to the exact conversation it was produced in. Once a reply has
            // carried thinking, nothing before it may change, or the API turns the next request down.
            // So older pictures are only swapped out while no thinking is in play, which in practice
            // means Haiku, the one model that is asked not to think.
            if (!BrainProtocol.hasThinking(messages)) dropOldPictures(messages, PICTURES_KEPT)
            onStatus("Thinking...")
        }
    }

    companion object {
        const val MAX_TURNS = 20
        const val PICTURES_KEPT = 2

        fun toolResult(id: String, text: String, jpeg: ByteArray?): JSONObject {
            val content = JSONArray().put(JSONObject().put("type", "text").put("text", text))
            if (jpeg != null) content.put(BrainProtocol.imageBlock(jpeg))
            return JSONObject().put("type", "tool_result").put("tool_use_id", id).put("content", content)
        }

        /** Keeps the pictures of the newest [keep] turns and swaps older ones for a short note, to keep requests small. */
        fun dropOldPictures(messages: JSONArray, keep: Int) {
            var turnsWithPictures = 0
            for (m in messages.length() - 1 downTo 0) {
                val message = messages.optJSONObject(m) ?: continue
                val content = message.optJSONArray("content") ?: continue
                val drop = turnsWithPictures >= keep
                // A picture sits either straight in the message (the first one) or inside a tool result.
                var hasPicture = swapPictures(content, drop)
                for (r in 0 until content.length()) {
                    val inner = content.optJSONObject(r)?.optJSONArray("content") ?: continue
                    if (swapPictures(inner, drop)) hasPicture = true
                }
                if (hasPicture) turnsWithPictures++
            }
        }

        /** Returns true when [blocks] holds a picture. With [drop], each picture is swapped for a short note. */
        private fun swapPictures(blocks: JSONArray, drop: Boolean): Boolean {
            var found = false
            for (b in 0 until blocks.length()) {
                if (blocks.optJSONObject(b)?.optString("type", "") != "image") continue
                found = true
                if (drop) blocks.put(b, JSONObject().put("type", "text").put("text", "(An older picture was here.)"))
            }
            return found
        }
    }
}

/**
 * Decides which of the requested buttons are pressed in one go. Pure, so it can be unit tested.
 *
 * Arrows and back may come several at a time. OK is only ever pressed by itself, so that it lands on a
 * highlight that Claude has seen in a picture, never on wherever a run of arrows happened to end.
 */
object PressPlan {
    class Plan(val now: List<String>, val note: String)

    const val OK_HELD_BACK = "ok was NOT pressed. TV Dive presses ok only by itself. Check in this picture that the " +
        "highlight is on the right item, then call press with ok alone."

    const val REST_HELD_BACK = "Only ok was pressed. The buttons after it were left out, because ok may have changed the screen. " +
        "Read this picture before pressing more."

    fun of(buttons: List<String>, max: Int): Plan {
        val wanted = buttons.take(max)
        val okAt = wanted.indexOf("ok")
        return when {
            okAt < 0 || wanted.size == 1 -> Plan(wanted, "")
            okAt == 0 -> Plan(listOf("ok"), REST_HELD_BACK)
            else -> Plan(wanted.subList(0, okAt), OK_HELD_BACK)
        }
    }
}

/**
 * Keeps a short record of what was done in one command, for a report if it goes wrong.
 * Each line is the tool, what it was asked, and the first line of what came back.
 */
class StepLog(private val inner: ToolRunner, private val max: Int = 40) : ToolRunner {
    private val lines = ArrayList<String>()
    private var presses = 0

    override fun continues(name: String): Boolean = inner.continues(name)

    override fun describe(call: ToolCall): String = inner.describe(call)

    override fun run(call: ToolCall): ToolOutcome {
        val outcome = inner.run(call)
        val first = outcome.text.lineSequence().firstOrNull().orEmpty().take(160)
        synchronized(lines) {
            if (call.name == BrainProtocol.PRESS) presses++
            if (lines.size < max) lines.add(call.name + " " + call.input.toString().take(120) + " -> " + first)
        }
        return outcome
    }

    fun steps(): List<String> = synchronized(lines) { ArrayList(lines) }

    /** How many times buttons were pressed. */
    fun presses(): Int = synchronized(lines) { presses }
}

/** Where a command's progress and result are shown: the voice panel, or the small overlay of screen control. */
interface AgentUi {
    fun status(text: String)
    fun answer(text: String)
    fun problem(text: String)
    fun finished(results: List<ActionResult>)
}

/** Starts other apps' screens from wherever TV Dive currently is: its own screen, or the screen-control service. */
object Launch {
    private val main = Handler(Looper.getMainLooper())

    fun start(app: Context, intent: Intent): Boolean {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Looper.myLooper() == Looper.getMainLooper()) return startNow(app, intent)
        val done = CountDownLatch(1)
        var ok = false
        main.post {
            ok = startNow(app, intent)
            done.countDown()
        }
        done.await(4, TimeUnit.SECONDS)
        return ok
    }

    private fun startNow(app: Context, intent: Intent): Boolean {
        // An open screen may always start another. The screen-control service may too. The bare app may be refused.
        val from: Context = Hub.activity ?: NavService.instance ?: app
        return try {
            from.startActivity(intent)
            true
        } catch (e: Exception) {
            AppLog.add("action", "could not start " + intent + ": " + e.message)
            false
        }
    }
}

/** The tools as they really run on the box. */
class BoxTools(private val app: App) : ToolRunner {
    private val actions = Actions(app, app.http, { intent -> Launch.start(app, intent) }, { Hub.listener?.stepAside() })

    /** The last picture taken for Claude, so the phone page can show what TV Dive saw. */
    @Volatile
    var lastPicture: ByteArray? = null
        private set

    @Volatile
    private var lastPictureAt = 0L

    /** False when the last picture shows a settings, store or sign-in screen. Those never go into a report. */
    @Volatile
    private var lastPictureShareable = false

    /** What the person said in the command that is running, so a note can carry their own words. */
    @Volatile
    var saying: String = ""

    /** The last picture, when it is newer than [maxAgeMs] and may go into a report. */
    fun lastSharedPicture(maxAgeMs: Long): ByteArray? {
        val age = System.currentTimeMillis() - lastPictureAt
        return if (lastPictureShareable && age in 0..maxAgeMs) lastPicture else null
    }

    @Volatile
    private var lastOpenedAt = 0L

    @Volatile
    private var stops = 0

    /** Called when the user stops a command, so a run of button presses ends at once instead of playing out. */
    fun stopPressing() {
        stops++
    }

    override fun continues(name: String): Boolean = name == BrainProtocol.LOOK || name == BrainProtocol.PRESS

    override fun describe(call: ToolCall): String = when (call.name) {
        BrainProtocol.LOOK -> "Looking at the screen..."
        BrainProtocol.PRESS -> "Pressing " + PressPlan.of(buttons(call.input), MAX_BUTTONS).now.joinToString(", ")
        "open_app" -> "Opening " + call.input.optString("app", "the app")
        "play_youtube" -> "Finding \"" + call.input.optString("query", "") + "\""
        "search_youtube" -> "Searching YouTube"
        "find_title" -> "Looking up \"" + call.input.optString("title", "") + "\""
        BrainProtocol.NOTE -> "Leaving a note for " + app.prefs.caretaker + "..."
        else -> "Working..."
    }

    override fun run(call: ToolCall): ToolOutcome = when (call.name) {
        BrainProtocol.LOOK -> look(call.input.optInt("wait_seconds", 0))
        BrainProtocol.PRESS -> press(buttons(call.input))
        BrainProtocol.NOTE -> leaveNote(call.input.optString("note", ""))
        else -> {
            val result = actions.run(call)
            if (result.opensSomething) lastOpenedAt = System.currentTimeMillis()
            if (result.ok && (call.name == "search_youtube" || call.name == "play_youtube")) {
                app.prefs.addPick(call.input.optString("query", ""))
            }
            ToolOutcome((if (result.ok) "ok: " else "failed: ") + result.message, null, result)
        }
    }

    /**
     * Passes a note on to the person who looks after this box, with a picture of the screen.
     * The answer is in fixed words, so the TV never claims more than what really happened.
     */
    private fun leaveNote(note: String): ToolOutcome {
        val name = app.prefs.caretaker
        val taken = app.reporter.problem(
            ReportFormat.NOTE, saying, note.ifBlank { "(no words were given)" }, picture = Reporter.Picture.FRESH
        )
        val result = if (taken) {
            ActionResult(true, Notes.saved(name), false, readable = true)
        } else {
            ActionResult(false, Notes.notSetUp(name), false, readable = true)
        }
        return ToolOutcome((if (result.ok) "ok: " else "failed: ") + result.message, null, result)
    }

    /** What the screen shows as a command starts, for Claude's first turn. Null when screen control is off. */
    fun firstLook(): ToolOutcome? {
        val nav = NavService.instance ?: return null
        // The voice panel is on its way out. Wait for it, so the picture shows the app and not the panel.
        nav.waitUntilClear(OWN_SCREEN_WAIT_MS)
        return observe(nav, "")
    }

    private fun buttons(input: JSONObject): List<String> {
        val array = input.optJSONArray("buttons") ?: return emptyList()
        val out = ArrayList<String>()
        for (i in 0 until array.length()) out.add(array.optString(i, "").lowercase())
        return out
    }

    private fun look(waitSeconds: Int): ToolOutcome {
        val nav = NavService.instance ?: return ToolOutcome("failed: screen control is off")
        // An app that was only just opened needs a moment to draw its first screen.
        val sinceOpen = System.currentTimeMillis() - lastOpenedAt
        if (sinceOpen in 0 until OPEN_SETTLE_MS) Thread.sleep(OPEN_SETTLE_MS - sinceOpen)
        if (waitSeconds > 0) Thread.sleep(waitSeconds.coerceIn(0, 5) * 1000L)
        // The voice panel may still be closing. Its picture is of no use to anyone.
        nav.waitUntilClear(OWN_SCREEN_WAIT_MS)
        return observe(nav, "")
    }

    private fun press(buttons: List<String>): ToolOutcome {
        val nav = NavService.instance ?: return ToolOutcome("failed: screen control is off")
        if (buttons.isEmpty()) return ToolOutcome("failed: no buttons were given")
        for (button in buttons) {
            if (!NavButtons.ALL.contains(button)) {
                return ToolOutcome("failed: there is no \"$button\" button. Use up, down, left, right, ok or back.")
            }
        }
        if (!nav.waitUntilClear(OWN_SCREEN_WAIT_MS)) {
            return ToolOutcome("failed: TV Dive's own screen is open, so there is no app behind it to press buttons in.")
        }
        val plan = PressPlan.of(buttons, MAX_BUTTONS)
        val pressed = ArrayList<String>()
        val stopsAtStart = stops
        for (button in plan.now) {
            if (stops != stopsAtStart) return ToolOutcome("failed: the user stopped this. Pressed before stopping: " + pressed.joinToString(", ") + ".")
            // Checked before every press, because the press before may have changed what is in front.
            val refusal = refusal(nav, button)
            if (refusal != null) {
                AppLog.add("nav", "refused to press " + button + " in " + nav.frontPackage())
                val before = if (pressed.isEmpty()) "" else " Pressed before stopping: " + pressed.joinToString(", ") + "."
                return observe(nav, "failed: $refusal$before\n")
            }
            if (!nav.press(button)) {
                val before = if (pressed.isEmpty()) "" else " Pressed before that: " + pressed.joinToString(", ") + "."
                return observe(nav, "failed: the box did not accept the $button button.$before\n")
            }
            pressed.add(button)
            Thread.sleep(if (button == "ok" || button == "back") AFTER_OK_MS else AFTER_ARROW_MS)
        }
        AppLog.add("nav", "pressed " + pressed.joinToString(", ") + " in " + nav.frontPackage() + (if (plan.note.isEmpty()) "" else " (held some back)"))
        return observe(nav, "Pressed: " + pressed.joinToString(", ") + ".\n" + (if (plan.note.isEmpty()) "" else plan.note + "\n"))
    }

    /** Why this button must not be pressed right now, or null when it may be. These limits hold whatever Claude asks. */
    private fun refusal(nav: NavService, button: String): String? {
        if (button == "back") return null
        if (Blocked.isBlocked(nav.frontPackage())) return Blocked.REASON
        if (button == "ok") {
            if (nav.hasPasswordField()) return Blocked.PASSWORD_REASON
            val label = nav.highlightedLabel()
            if (Blocked.riskyLabel(label)) return "The highlighted item says \"" + label.take(70) + "\". " + Blocked.RISKY_REASON
        }
        return null
    }

    /** What the screen shows now: the app, the labels the box can read, and a picture. */
    private fun observe(nav: NavService, note: String): ToolOutcome {
        val outline = nav.outline()
        val jpeg = nav.screenshot()
        if (jpeg != null) {
            lastPicture = jpeg
            lastPictureAt = System.currentTimeMillis()
            lastPictureShareable = !Blocked.isBlocked(nav.frontPackage()) && !nav.hasPasswordField()
        }
        val sb = StringBuilder(note)
        sb.append("App on screen: ").append(nav.frontApp()).append('\n')
        if (outline.isEmpty()) {
            sb.append("The box cannot read any labels in this app, so go by the picture.")
        } else {
            sb.append("Labels the box can read (HIGHLIGHT marks the highlighted item):\n").append(outline)
        }
        if (jpeg == null) sb.append("\nNo picture could be taken this time.")
        return ToolOutcome(sb.toString(), jpeg)
    }

    companion object {
        private const val MAX_BUTTONS = 8
        private const val AFTER_ARROW_MS = 350L
        private const val AFTER_OK_MS = 1100L
        private const val OPEN_SETTLE_MS = 3000L
        private const val OWN_SCREEN_WAIT_MS = 2500L
    }
}

/** Runs spoken commands one at a time, for as long as the app lives. Not tied to any one screen. */
class Agent(private val app: App) {
    private val worker: ExecutorService = Executors.newSingleThreadExecutor()
    private val brain = Brain(app.http, { app.prefs.claudeKey }, { app.prefs.claudeModel })
    val tools = BoxTools(app)

    private val lock = Any()
    private var runId = 0

    /** True once the current command has started pressing or opening things. */
    @Volatile
    var acting = false
        private set

    @Volatile
    var busy = false
        private set

    fun start(said: String, ui: AgentUi) {
        val mine = synchronized(lock) { ++runId }
        worker.execute { runOne(mine, said, ui) }
    }

    /** Stops the current command as soon as it reaches its next step. */
    fun cancel() {
        synchronized(lock) { runId++ }
        brain.abort()
        tools.stopPressing()
        NavService.instance?.hidePanel()
    }

    /** Stops a command that is still waiting for Claude. One that is already acting carries on. */
    fun cancelUnlessActing() {
        val stopped = synchronized(lock) {
            if (acting) {
                false
            } else {
                runId++
                true
            }
        }
        if (stopped) brain.abort()
    }

    /** Runs one tool directly, without Claude. For the phone page and tests. */
    fun runTool(name: String, input: JSONObject): ToolOutcome {
        tools.saying = ""
        return tools.run(ToolCall(name, input))
    }

    private fun current(mine: Int): Boolean = synchronized(lock) { runId == mine }

    companion object {
        /** A command that pressed buttons this many times and then only talked may have given up. */
        private const val PRESSES_BEFORE_WORDS = 3

        /** How much of a problem is kept among the earlier commands that Claude and a report get to see. */
        private const val REMEMBERED_PROBLEM = 100
    }

    private fun runOne(mine: Int, said: String, ui: AgentUi) {
        if (!current(mine)) return
        busy = true
        acting = false
        val log = StepLog(tools)
        val reporter = app.reporter
        try {
            app.prefs.bump("commands")
            app.prefs.lastUseAt = System.currentTimeMillis()
            tools.saying = said
            val nav = NavService.instance
            val labels = Apps.installed(app).map { it.label }
            val caretaker = if (reporter.on()) app.prefs.caretaker else ""
            val system = BrainProtocol.systemPrompt(
                labels, Hub.recent(), BrainProtocol.now(), nav?.appBehind(), app.prefs.notes, app.prefs.picks(), caretaker
            )
            ui.status("Thinking...")
            val firstLook = if (nav != null) tools.firstLook() else null
            if (!current(mine)) return
            val outcome = AgentLoop(brain, log).run(
                system, BrainProtocol.tools(nav != null, caretaker), said,
                cancelled = { !current(mine) },
                beginActing = {
                    synchronized(lock) {
                        if (runId == mine) acting = true
                        runId == mine
                    }
                },
                firstLook = firstLook,
                onStatus = { text -> if (current(mine)) ui.status(text) }
            )
            // A report takes its picture before the result goes up on screen, so the picture shows the app.
            when (outcome) {
                is AgentOutcome.Answer -> {
                    if (log.presses() >= PRESSES_BEFORE_WORDS) {
                        reporter.problem(
                            ReportFormat.UNSURE, said,
                            "After pressing buttons " + log.presses() + " times, TV Dive ended by saying: " + outcome.text,
                            log.steps(), Reporter.Picture.FRESH
                        )
                    }
                    Hub.remember("\"$said\" -> answered in words")
                    if (current(mine)) ui.answer(outcome.text)
                }
                is AgentOutcome.Finished -> {
                    val failed = outcome.results.filter { !it.ok }
                    if (failed.isNotEmpty()) {
                        reporter.problem(
                            ReportFormat.FAILED, said, failed.joinToString("; ") { it.message }, log.steps(), Reporter.Picture.FRESH
                        )
                    }
                    val did = outcome.results.joinToString("; ") { it.message }.ifEmpty { "used the remote on screen" }
                    Hub.remember("\"$said\" -> $did")
                    if (current(mine)) ui.finished(outcome.results)
                }
                is AgentOutcome.Problem -> {
                    reporter.problem(ReportFormat.GAVE_UP, said, outcome.text, log.steps(), Reporter.Picture.FRESH)
                    Hub.remember("\"$said\" -> problem: " + outcome.text.take(REMEMBERED_PROBLEM))
                    if (current(mine)) ui.problem(outcome.text)
                }
                is AgentOutcome.Cancelled -> {
                    AppLog.add("agent", "stopped: \"$said\"")
                    // Stopping a command that was already pressing buttons often means it was doing the wrong thing.
                    val steps = log.steps()
                    if (acting && steps.isNotEmpty()) {
                        reporter.problem(
                            ReportFormat.STOPPED, said, "The person stopped this after " + steps.size + " steps.",
                            steps, Reporter.Picture.LAST
                        )
                    }
                }
            }
        } catch (e: BrainException) {
            val text = e.message ?: "Claude had a problem."
            if (current(mine)) {
                reporter.problem(ReportFormat.ERROR, said, text, log.steps(), Reporter.Picture.FRESH)
                // Remembered after the report, so the report's "earlier" holds what came before this command.
                Hub.remember("\"$said\" -> problem: " + text.take(REMEMBERED_PROBLEM))
                ui.problem(text)
            }
        } catch (e: Exception) {
            AppLog.add("agent", "unexpected: " + e.javaClass.simpleName + ": " + e.message)
            val text = "Something went wrong: " + (e.message ?: e.javaClass.simpleName)
            if (current(mine)) {
                reporter.problem(ReportFormat.ERROR, said, text, log.steps(), Reporter.Picture.FRESH)
                Hub.remember("\"$said\" -> problem: " + text.take(REMEMBERED_PROBLEM))
                ui.problem(text)
            }
        } finally {
            acting = false
            busy = false
        }
    }
}
