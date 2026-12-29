package dev.tvdive

import android.os.Build
import android.util.Log
import java.io.File
import java.util.TimeZone
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Tells the person who looks after this box when something goes wrong.
 *
 * A report holds what was said, what went wrong, what TV Dive did, and a picture of the TV screen.
 * It is written to the box first and then sent to a private GitHub repo, so a report made while the
 * internet is down still arrives later. While reports are off, nothing is written and nothing is sent.
 */
class Reporter(private val app: App) {

    /** Where the picture in a report comes from. */
    enum class Picture {
        /** No picture. The only choice that is safe on the main thread. */
        NONE,

        /** Take one now. */
        FRESH,

        /** The last one TV Dive took for Claude, which shows what Claude was looking at. */
        LAST
    }

    private class Shot(val jpeg: ByteArray?, val frontApp: String, val labels: String, val note: String)

    private val worker: ExecutorService = Executors.newSingleThreadExecutor { task ->
        Thread(task, "tvdive-reports").apply { isDaemon = true }
    }
    private val dir = File(app.filesDir, "outbox")
    private val gate = ReportGate()

    /** How often each waiting report has been turned down by GitHub for a reason of its own. */
    private val tries = HashMap<String, Int>()
    private val salt = AtomicInteger((System.nanoTime() and 0xffff).toInt())

    /** How the last try to send went, in plain words, for the phone page. */
    @Volatile
    var lastNote: String = ""
        private set

    @Volatile
    var lastSentAt: Long = 0L
        private set

    /** True once a repo and a token have been given. */
    fun on(): Boolean = GitHubFiles.validRepo(app.prefs.reportsRepo) && app.prefs.reportsToken.isNotEmpty()

    /** How many reports are written down but not sent yet. */
    fun waiting(): Int = waitingFiles().size

    fun box(): BoxInfo = BoxInfo(
        BuildConfig.VERSION_NAME,
        Build.VERSION.RELEASE ?: "",
        Build.VERSION.SDK_INT,
        ((Build.MANUFACTURER ?: "") + " " + (Build.MODEL ?: "")).trim(),
        app.prefs.claudeModel,
        NavService.instance != null
    )

    /** Everything that must never leave the box. Reports are cleaned of these before they are written. */
    fun secrets(): List<String> =
        listOf(app.prefs.claudeKey, app.prefs.sonioxKey, app.prefs.reportsToken, app.prefs.token)

    private fun api(): String {
        val other = app.prefs.reportsApi
        return if (BuildConfig.DEBUG && other.isNotEmpty()) other else GitHubFiles.API
    }

    /**
     * Something went wrong. It is counted for the next check-in, and when reports are on it is written
     * down and sent. Returns true when the report was taken.
     *
     * Never throws. With [picture] FRESH this takes about half a second and must not run on the main thread.
     */
    fun problem(
        kind: String,
        said: String,
        detail: String,
        steps: List<String> = emptyList(),
        picture: Picture = Picture.NONE
    ): Boolean {
        try {
            when {
                kind == ReportFormat.STOPPED -> app.prefs.bump("stopped")
                kind == ReportFormat.NOTE -> app.prefs.bump("notes")
                ReportFormat.isProblem(kind) -> app.prefs.bump("problems")
            }
            if (!on()) {
                AppLog.add("report", "$kind: not sent, reports are off")
                return false
            }
            val now = System.currentTimeMillis()
            val zone = TimeZone.getDefault()
            if (!gate.allow(ReportFormat.day(now, zone), kind + "|" + detail.take(200), now)) {
                app.prefs.bump("dropped")
                AppLog.add("report", "$kind: left out, it was only just reported or today's limit is reached")
                // The first one is on its way, so as far as the person at the TV is concerned it is taken care of.
                return true
            }
            val shot = shoot(picture)
            val report = Report(kind, now, said, detail, steps, Hub.recent(), shot.frontApp, shot.labels, shot.jpeg, shot.note)
            worker.execute {
                try {
                    store(report, zone)
                    flush()
                } catch (e: Exception) {
                    AppLog.add("report", "could not save a report: " + e.message)
                }
            }
            return true
        } catch (e: Exception) {
            AppLog.add("report", "could not report: " + e.message)
            return false
        }
    }

    /** Writes a crash down before the app dies. It is sent the next time the app runs. */
    fun watchForCrashes() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                if (on()) {
                    val trace = Log.getStackTraceString(error).lineSequence().take(40).joinToString("\n")
                    val report = Report(
                        ReportFormat.CRASH, System.currentTimeMillis(),
                        detail = "TV Dive crashed on the thread \"" + thread.name + "\":\n" + trace,
                        earlier = Hub.recent()
                    )
                    store(report, TimeZone.getDefault())
                }
            } catch (ignored: Throwable) {
            }
            previous?.uncaughtException(thread, error)
        }
    }

    /** For the button on the phone page: sends a test report now and says how it went. Blocking. */
    fun test(): String {
        if (!on()) return "Fill in the repo and the token first."
        return try {
            val shot = shoot(Picture.FRESH)
            val report = Report(
                ReportFormat.TEST, System.currentTimeMillis(),
                detail = "A test from the phone page. Nothing is wrong.",
                frontApp = shot.frontApp, screen = shot.labels, jpeg = shot.jpeg, pictureNote = shot.note
            )
            store(report, TimeZone.getDefault())
            flush()
        } catch (e: Exception) {
            "The test did not work: " + (e.message ?: e.javaClass.simpleName)
        }
    }

    /** Saves one file in the reports repo. Blocking. */
    fun putFile(path: String, bytes: ByteArray, message: String): GitHubFiles.Result =
        GitHubFiles.put(app.http, api(), app.prefs.reportsRepo, app.prefs.reportsToken, path, bytes, message)

    /** Sends what is waiting, oldest first. Blocking. Returns how it went, in plain words. */
    @Synchronized
    fun flush(): String {
        if (!on()) return "Reports are off."
        var sent = 0
        for (words in waitingFiles()) {
            val name = words.name.removeSuffix(".json")
            val remote = ReportFormat.remotePath(name)
            val picture = File(dir, "$name.jpg")
            if (remote == null) {
                words.delete()
                picture.delete()
                continue
            }
            // The picture goes first, so the words never point at a picture that is not there.
            var result = if (picture.exists()) {
                putFile("$remote.jpg", picture.readBytes(), "TV Dive: picture for a report")
            } else {
                null
            }
            if (result == null || result.ok) {
                picture.delete()
                result = putFile("$remote.json", words.readBytes(), "TV Dive: " + name.substringAfter('_'))
            }
            if (result.ok) {
                words.delete()
                tries.remove(name)
                sent++
                continue
            }
            if (!GitHubFiles.aboutThisFile(result.code)) return failed(result, sent)
            // GitHub has something against this one file. The ones behind it must not wait for it forever.
            val count = (tries[name] ?: 0) + 1
            tries[name] = count
            AppLog.add("report", "GitHub turned one report down (try $count): " + result.note)
            if (count >= MAX_TRIES) {
                words.delete()
                picture.delete()
                tries.remove(name)
                app.prefs.bump("dropped")
            }
        }
        cleanUp()
        if (sent > 0) lastSentAt = System.currentTimeMillis()
        val note = when (sent) {
            0 -> "Nothing is waiting to be sent."
            1 -> "Sent 1 report to " + app.prefs.reportsRepo + "."
            else -> "Sent $sent reports to " + app.prefs.reportsRepo + "."
        }
        // Getting to the end means everything that was waiting has gone, so an older complaint no longer holds.
        lastNote = note
        if (sent > 0) AppLog.add("report", note)
        return note
    }

    private fun failed(result: GitHubFiles.Result, sent: Int): String {
        val left = waiting()
        val note = result.note + " " + (if (left == 1) "1 report is" else "$left reports are") + " waiting on the box."
        lastNote = note
        AppLog.add("report", "sending stopped after $sent: " + result.note)
        return note
    }

    /** Throws away everything that is waiting. For when reports are turned off. */
    @Synchronized
    fun forget() {
        for (file in dir.listFiles() ?: emptyArray()) file.delete()
        lastNote = ""
    }

    // ---- On the box ----

    private fun waitingFiles(): List<File> =
        (dir.listFiles() ?: emptyArray()).filter { it.isFile && it.name.endsWith(".json") }.sortedBy { it.name }

    private fun store(report: Report, zone: TimeZone) {
        dir.mkdirs()
        val name = ReportFormat.name(report.timeMs, report.kind, salt.incrementAndGet(), zone)
        val jpeg = report.jpeg
        val pictureName = if (jpeg != null) name.substringAfter('_') + ".jpg" else null
        val json = ReportFormat.json(report, box(), pictureName, zone, secrets())
        if (jpeg != null) File(dir, "$name.jpg").writeBytes(jpeg)
        // The words are written last. A picture without its words is never sent.
        File(dir, "$name.json").writeText(json.toString(2))
        AppLog.add("report", "wrote down a report: " + report.kind + (if (jpeg != null) ", with a picture" else ""))
        // If nothing can be sent for a long time, the oldest reports make room for newer ones.
        val waiting = waitingFiles()
        for (old in waiting.take((waiting.size - MAX_WAITING).coerceAtLeast(0))) {
            old.delete()
            File(dir, old.name.removeSuffix(".json") + ".jpg").delete()
            app.prefs.bump("dropped")
        }
    }

    /** Removes pictures whose words never got written. */
    private fun cleanUp() {
        val cutoff = System.currentTimeMillis() - 24 * 3600 * 1000L
        for (file in dir.listFiles() ?: emptyArray()) {
            if (!file.name.endsWith(".jpg") || file.lastModified() > cutoff) continue
            if (!File(dir, file.name.removeSuffix(".jpg") + ".json").exists()) file.delete()
        }
    }

    // ---- The picture ----

    private fun shoot(picture: Picture): Shot {
        val nav = NavService.instance
            ?: return Shot(null, "", "", if (picture == Picture.NONE) "" else "screen control is off, so there is no picture")
        return try {
            // The app the person is looking at, even while TV Dive's own panel is still in front of it.
            val front = nav.appBehind()
            if (picture == Picture.NONE) return Shot(null, front, "", "")
            // Whether an older picture may be sent was decided when it was taken.
            val last = app.agent.tools.lastSharedPicture(LAST_PICTURE_MS)
            if (picture == Picture.LAST) {
                val note = if (last == null) "there was no recent picture that may be sent" else "the last picture TV Dive took for Claude"
                return Shot(last, front, "", note)
            }
            // Screens that may show an account, a card or a sign-in code are never sent anywhere.
            if (Blocked.isBlocked(nav.frontPackage()) || nav.hasPasswordField()) {
                return Shot(null, front, "", "left out: a settings, store, sign-in or TV Dive screen was in front")
            }
            val labels = nav.outline()
            // A picture taken for Claude a moment ago shows the same screen. Taking another would only make
            // the person wait and the small panel flicker.
            val fresh = app.agent.tools.lastSharedPicture(JUST_NOW_MS) ?: nav.screenshot()
            when {
                fresh != null -> Shot(fresh, front, labels, "")
                last != null -> Shot(last, front, labels, "Android would not take a picture, so this is the last one TV Dive took for Claude")
                else -> Shot(null, front, labels, "Android would not take a picture")
            }
        } catch (e: Exception) {
            Shot(null, "", "", "the picture did not work: " + (e.message ?: e.javaClass.simpleName))
        }
    }

    companion object {
        private const val MAX_WAITING = 40
        private const val MAX_TRIES = 3
        private const val LAST_PICTURE_MS = 2 * 60 * 1000L
        private const val JUST_NOW_MS = 8 * 1000L
    }
}
