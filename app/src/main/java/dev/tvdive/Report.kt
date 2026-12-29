package dev.tvdive

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import org.json.JSONArray
import org.json.JSONObject

/** One thing that went wrong, as it is told to the person who looks after this TV helper. */
class Report(
    val kind: String,
    val timeMs: Long,
    /** What the person at the TV said, when the problem came out of a command. */
    val said: String = "",
    /** The error, or the note the person asked to pass on. */
    val detail: String = "",
    /** What TV Dive did in this command before the problem, in order. */
    val steps: List<String> = emptyList(),
    /** A few commands from just before, for context. */
    val earlier: List<String> = emptyList(),
    val frontApp: String = "",
    /** The labels the box could read on screen. */
    val screen: String = "",
    val jpeg: ByteArray? = null,
    /** Why there is no picture, when one was left out on purpose. */
    val pictureNote: String = ""
)

/** Facts about this box that go into every report and check-in. */
class BoxInfo(
    val version: String,
    val android: String,
    val sdk: Int,
    val device: String,
    val model: String,
    val screenControl: Boolean
)

/** The once-a-day "I am alive" message. It carries counts, never what anyone said. */
class Checkin(
    val timeMs: Long,
    /** "ok", "no key", or what the service answered. */
    val claude: String,
    val soniox: String,
    /** When the Claude key was last changed on the box, or 0 when that is not known. */
    val claudeKeySetMs: Long,
    val autoUpdate: Boolean,
    val canInstall: Boolean,
    val updateNote: String,
    val previousVersion: String,
    val updatedAtMs: Long,
    /** How often the button was pressed to speak. */
    val listens: Int,
    /** How many of those became a command for Claude. */
    val commands: Int,
    val problems: Int,
    val stopped: Int,
    val notes: Int,
    val dropped: Int,
    val lastUseMs: Long,
    val waiting: Int,
    val upHours: Long
)

/**
 * How reports and check-ins are named and written. Pure, so it can be unit tested.
 *
 * Everything lives under one folder per app, so other family apps can report to the same
 * private repo in the same way:
 *
 *   tv-dive/checkins/2026-12-30.json
 *   tv-dive/reports/2026-12/30-211403-error-k4.json  (and .jpg, the picture of the screen)
 */
object ReportFormat {
    const val APP = "tv-dive"
    const val FORMAT = 1

    const val ERROR = "error"
    const val FAILED = "failed"
    const val GAVE_UP = "gave_up"
    const val STOPPED = "stopped"

    /** A command that pressed its way around and then ended in words. It may have given up, or it may be fine. */
    const val UNSURE = "unsure"
    const val NOTE = "note"
    const val CRASH = "crash"
    const val UPDATE = "update"
    const val TEST = "test"

    const val REMOVED = "[removed]"
    private const val MAX_TEXT = 4000
    private const val MAX_LINE = 300
    private const val MAX_STEPS = 40
    private const val LETTERS = "abcdefghjkmnpqrstuvwxyz23456789"

    private val KEY_SHAPES = listOf(
        Regex("sk-ant-[A-Za-z0-9_\\-]{6,}"),
        Regex("github_pat_[A-Za-z0-9_]{10,}"),
        Regex("gh[pousr]_[A-Za-z0-9]{10,}")
    )

    /** True for the kinds that mean something is broken, as opposed to a change of mind, a note or a test. */
    fun isProblem(kind: String): Boolean =
        kind == ERROR || kind == FAILED || kind == GAVE_UP || kind == CRASH || kind == UPDATE

    private fun format(pattern: String, timeMs: Long, zone: TimeZone): String {
        val formatter = SimpleDateFormat(pattern, Locale.US)
        formatter.timeZone = zone
        return formatter.format(Date(timeMs))
    }

    /** Local time with its offset, like 2026-12-30T21:14:03-05:00. Empty for "never". */
    fun stamp(timeMs: Long, zone: TimeZone): String =
        if (timeMs <= 0L) "" else format("yyyy-MM-dd'T'HH:mm:ssXXX", timeMs, zone)

    fun day(timeMs: Long, zone: TimeZone): String = format("yyyy-MM-dd", timeMs, zone)

    /**
     * The name a report waits under on the box, like "2026-12_30-211403-error-k4".
     * The part before the underscore is the month folder it goes to, the rest is its file name.
     */
    fun name(timeMs: Long, kind: String, salt: Int, zone: TimeZone): String {
        val tidy = kind.lowercase(Locale.US).replace('_', '-').filter { it in 'a'..'z' || it == '-' }.ifEmpty { "report" }
        val a = LETTERS[Math.floorMod(salt, LETTERS.length)]
        val b = LETTERS[Math.floorMod(salt / LETTERS.length, LETTERS.length)]
        return format("yyyy-MM'_'dd-HHmmss", timeMs, zone) + "-" + tidy + "-" + a + b
    }

    /** Where a waiting report goes in the repo, without the file ending. Null when the name is not one of ours. */
    fun remotePath(name: String): String? {
        val cut = name.indexOf('_')
        if (cut <= 0 || cut >= name.length - 1) return null
        val folder = name.substring(0, cut)
        val file = name.substring(cut + 1)
        val safe = { s: String -> s.all { it in 'a'..'z' || it in '0'..'9' || it == '-' } }
        if (!safe(folder) || !safe(file)) return null
        return "$APP/reports/$folder/$file"
    }

    fun checkinPath(day: String): String = "$APP/checkins/$day.json"

    /** Takes the saved keys, and anything shaped like a key, out of text that is about to leave the box. */
    fun scrub(text: String, secrets: List<String>): String {
        var out = text
        for (secret in secrets) {
            if (secret.length >= 6) out = out.replace(secret, REMOVED)
        }
        for (shape in KEY_SHAPES) out = shape.replace(out, REMOVED)
        return out
    }

    private fun boxJson(box: BoxInfo): JSONObject = JSONObject()
        .put("version", box.version)
        .put("android", box.android)
        .put("sdk", box.sdk)
        .put("device", box.device)
        .put("claude_model", box.model)
        .put("screen_control", box.screenControl)

    /** [picture] is the file name of the picture that goes with the report, when there is one. */
    fun json(report: Report, box: BoxInfo, picture: String?, zone: TimeZone, secrets: List<String>): JSONObject {
        val clean = { s: String -> scrub(s, secrets).take(MAX_TEXT) }
        val line = { s: String -> scrub(s, secrets).take(MAX_LINE) }
        val out = JSONObject()
        out.put("format", FORMAT)
        out.put("app", APP)
        out.put("kind", report.kind)
        out.put("time", stamp(report.timeMs, zone))
        if (report.said.isNotEmpty()) out.put("said", clean(report.said))
        if (report.detail.isNotEmpty()) out.put("detail", clean(report.detail))
        if (report.steps.isNotEmpty()) out.put("steps", JSONArray(report.steps.take(MAX_STEPS).map(line)))
        if (report.earlier.isNotEmpty()) out.put("earlier", JSONArray(report.earlier.take(8).map(line)))
        if (report.frontApp.isNotEmpty()) out.put("app_on_screen", line(report.frontApp))
        if (report.screen.isNotEmpty()) out.put("screen_labels", clean(report.screen))
        if (picture != null) out.put("picture", picture)
        if (report.pictureNote.isNotEmpty()) out.put("picture_note", report.pictureNote)
        out.put("box", boxJson(box))
        return out
    }

    fun checkinJson(checkin: Checkin, box: BoxInfo, zone: TimeZone, secrets: List<String>): JSONObject {
        val line = { s: String -> scrub(s, secrets).take(MAX_LINE) }
        val out = JSONObject()
        out.put("format", FORMAT)
        out.put("app", APP)
        out.put("kind", "checkin")
        out.put("day", day(checkin.timeMs, zone))
        out.put("time", stamp(checkin.timeMs, zone))
        out.put("claude", line(checkin.claude))
        out.put("soniox", line(checkin.soniox))
        // Only the day. Empty when the key was put in before this was kept track of.
        out.put("claude_key_set", if (checkin.claudeKeySetMs <= 0L) "" else day(checkin.claudeKeySetMs, zone))
        out.put("auto_update", checkin.autoUpdate)
        out.put("can_install_updates", checkin.canInstall)
        if (checkin.updateNote.isNotEmpty()) out.put("update_note", line(checkin.updateNote))
        if (checkin.previousVersion.isNotEmpty()) {
            out.put("previous_version", checkin.previousVersion)
            out.put("updated_at", stamp(checkin.updatedAtMs, zone))
        }
        out.put(
            "since_last_checkin",
            JSONObject()
                .put("button_presses", checkin.listens)
                .put("commands", checkin.commands)
                .put("problems", checkin.problems)
                .put("stopped", checkin.stopped)
                .put("notes", checkin.notes)
                .put("reports_left_out", checkin.dropped)
        )
        out.put("last_use", stamp(checkin.lastUseMs, zone))
        out.put("reports_waiting", checkin.waiting)
        out.put("hours_since_restart", checkin.upHours)
        out.put("box", boxJson(box))
        return out
    }
}

/**
 * Keeps one stuck problem from sending the same report over and over. Pure, so it can be unit tested.
 * At most [perDay] reports a day, and the same problem only once in [sameWithinMs].
 */
class ReportGate(private val perDay: Int = 30, private val sameWithinMs: Long = 10 * 60 * 1000L) {
    private var day = ""
    private var count = 0
    private var lastKey = ""
    private var lastAt = 0L

    @Synchronized
    fun allow(today: String, key: String, now: Long): Boolean {
        if (today != day) {
            day = today
            count = 0
        }
        if (key == lastKey && now - lastAt in 0 until sameWithinMs) return false
        if (count >= perDay) return false
        count++
        lastKey = key
        lastAt = now
        return true
    }
}

/** What the TV shows after someone asks for a note to be left. Urdu first, because that is who reads it. */
object Notes {
    fun saved(name: String): String = "لکھ لیا ہے۔ $name کو بتا دیا جائے گا۔\nNoted. $name will be told."

    fun notSetUp(name: String): String =
        "یہ پیغام ابھی $name تک نہیں پہنچ سکتا۔\nThis cannot reach $name yet, because reports are not set up."
}
