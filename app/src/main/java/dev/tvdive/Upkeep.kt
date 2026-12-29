package dev.tvdive

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import java.util.Calendar
import java.util.TimeZone
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Decides when a new version may install itself. Pure, so it can be unit tested.
 *
 * Installing restarts TV Dive, which takes a few seconds, so it waits for the night and for a quiet
 * moment. A box that sleeps through the night gets its update at the next quiet moment instead.
 */
object UpdatePlan {
    class Decision(val install: Boolean, val why: String)

    /** The night runs from 2:00 to 4:59 on the box's own clock. */
    const val NIGHT_FROM = 2
    const val NIGHT_UNTIL = 5

    /** Nobody has pressed the button for this long. */
    const val QUIET_MS = 30 * 60 * 1000L

    /** A version that has waited this long no longer waits for the night, only for a longer quiet moment. */
    const val OVERDUE_MS = 36 * 3600 * 1000L
    const val OVERDUE_QUIET_MS = 2 * 3600 * 1000L

    /** A version that did not install is not tried again before this long has passed. */
    const val RETRY_MS = 20 * 3600 * 1000L

    fun decide(
        wanted: Boolean,
        latest: String?,
        installed: String,
        hour: Int,
        now: Long,
        lastUseAt: Long,
        busy: Boolean,
        firstSeenAt: Long,
        triedVersion: String,
        triedAt: Long
    ): Decision {
        if (!wanted) return Decision(false, "automatic updates are off")
        if (latest == null) return Decision(false, "the newest version could not be looked up")
        if (!Versions.isNewer(latest, installed)) return Decision(false, "version $installed is the newest")
        if (busy) return Decision(false, "a command is running")
        if (triedVersion == latest && now - triedAt in 0 until RETRY_MS) {
            return Decision(false, "version $latest was tried a short while ago and did not go in")
        }
        // A clock that jumped backwards must not count as "nobody has used it for ages".
        val quietFor = if (lastUseAt <= 0L) Long.MAX_VALUE else (now - lastUseAt).coerceAtLeast(0L)
        val night = hour in NIGHT_FROM until NIGHT_UNTIL
        if (night && quietFor >= QUIET_MS) return Decision(true, "it is night and nobody is using the TV")
        val waited = if (firstSeenAt <= 0L) 0L else now - firstSeenAt
        if (waited >= OVERDUE_MS && quietFor >= OVERDUE_QUIET_MS) {
            return Decision(true, "version $latest has waited more than a day and nobody is using the TV")
        }
        return Decision(false, if (night) "someone used the TV a moment ago" else "version $latest is waiting for the night")
    }
}

/**
 * The housekeeping that runs by itself about once an hour: send reports that are still waiting,
 * check in once a day, and install a new version when the time is right.
 */
class Upkeep(private val app: App) {
    private val prefs get() = app.prefs
    private val lock = Any()
    private var running = false
    private var again = false
    private var lookedUpAt = 0L
    private val timer: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "tvdive-upkeep").apply { isDaemon = true }
    }

    /** What the last run did, for the phone page and the log. */
    @Volatile
    var lastNote: String = ""
        private set

    fun start() {
        // Two ways in, because either can be missing: the timer lives as long as the app does, and
        // Android's own scheduler starts the app again when it is not running.
        timer.scheduleWithFixedDelay({
            try {
                run("timer")
            } catch (error: Throwable) {
                // A timer that lets an error out is never called again.
                AppLog.add("upkeep", "the timer round failed: " + error)
            }
        }, FIRST_RUN_S, TIMER_S, TimeUnit.SECONDS)
        try {
            val scheduler = app.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
            if (scheduler.getPendingJob(JOB_ID) == null) {
                val job = JobInfo.Builder(JOB_ID, ComponentName(app, UpkeepJob::class.java))
                    .setPeriodic(JOB_PERIOD_MS)
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setPersisted(true)
                    .build()
                val result = scheduler.schedule(job)
                AppLog.add("upkeep", "asked Android to run the hourly upkeep: " + (if (result == JobScheduler.RESULT_SUCCESS) "ok" else "refused"))
            }
        } catch (e: Exception) {
            AppLog.add("upkeep", "could not schedule the hourly upkeep: " + e.message)
        }
    }

    /**
     * One round of housekeeping. Blocking, and safe to call from anywhere but the main thread.
     * [pretendHour] is for tests: it stands in for the hour on the clock.
     */
    fun run(why: String, pretendHour: Int? = null): String {
        synchronized(lock) {
            if (running) {
                // Whatever changed since the running round began gets a round of its own right after.
                again = true
                return "Upkeep is already running. It will go round once more."
            }
            running = true
        }
        var note: String
        try {
            do {
                note = round(why, pretendHour)
                val more = synchronized(lock) {
                    val wanted = again
                    again = false
                    if (!wanted) running = false
                    wanted
                }
            } while (more)
        } catch (error: Throwable) {
            // Whatever happened, the next round must be able to start.
            synchronized(lock) {
                running = false
                again = false
            }
            throw error
        }
        return note
    }

    private fun round(why: String, pretendHour: Int?): String {
        return try {
            val now = System.currentTimeMillis()
            val notes = ArrayList<String>()
            if (app.reporter.on()) {
                notes.add(app.reporter.flush())
                notes.add(checkIn(now))
            } else {
                notes.add("Reports are off.")
            }
            val hour = pretendHour ?: Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
            notes.add(update(now, hour, forced = pretendHour != null))
            val note = notes.filter { it.isNotEmpty() }.joinToString(" ")
            lastNote = note
            AppLog.add("upkeep", "$why: $note")
            note
        } catch (e: Exception) {
            val note = "Upkeep did not finish: " + (e.message ?: e.javaClass.simpleName)
            AppLog.add("upkeep", note)
            note
        }
    }

    // ---- The daily check-in ----

    private fun checkIn(now: Long): String {
        val zone = TimeZone.getDefault()
        val day = ReportFormat.day(now, zone)
        if (prefs.lastCheckinDay == day) return ""
        // Try both keys for real, so a key that ran out shows up here before someone needs the TV.
        val claude = if (prefs.claudeKey.isEmpty()) {
            "no key"
        } else {
            val answer = KeyCheck.claude(Brain(app.http, { prefs.claudeKey }, { prefs.claudeModel }))
            Hub.claudeKeyOk = answer == KeyCheck.OK_CLAUDE
            if (answer == KeyCheck.OK_CLAUDE) "ok" else answer
        }
        val soniox = if (prefs.sonioxKey.isEmpty()) {
            "no key"
        } else {
            val answer = KeyCheck.soniox(app.http, prefs.sonioxKey, prefs.sonioxModel, prefs.languageList())
            Hub.sonioxKeyOk = answer == KeyCheck.OK_SONIOX
            if (answer == KeyCheck.OK_SONIOX) "ok" else answer
        }
        val checkin = Checkin(
            timeMs = now,
            claude = claude,
            soniox = soniox,
            claudeKeySetMs = prefs.claudeKeySetAt,
            autoUpdate = prefs.autoUpdate,
            canInstall = Updater.mayInstall(app),
            updateNote = prefs.updateNote,
            previousVersion = prefs.previousVersion,
            updatedAtMs = prefs.updatedAt,
            listens = prefs.counted("listens"),
            commands = prefs.counted("commands"),
            problems = prefs.counted("problems"),
            stopped = prefs.counted("stopped"),
            notes = prefs.counted("notes"),
            dropped = prefs.counted("dropped"),
            lastUseMs = prefs.lastUseAt,
            waiting = app.reporter.waiting(),
            upHours = SystemClock.elapsedRealtime() / 3600000L
        )
        val json = ReportFormat.checkinJson(checkin, app.reporter.box(), zone, app.reporter.secrets())
        val result = app.reporter.putFile(ReportFormat.checkinPath(day), json.toString(2).toByteArray(Charsets.UTF_8), "TV Dive: check-in $day")
        if (!result.ok) return "The check-in for $day did not get through: " + result.note
        prefs.lastCheckinDay = day
        prefs.resetCounts()
        return "Checked in for $day."
    }

    // ---- Updating itself ----

    private fun update(now: Long, hour: Int, forced: Boolean): String {
        if (!prefs.autoUpdate) return "Automatic updates are off."
        // The lookup is cheap, but a few times a day is plenty.
        var latest: String? = prefs.latestSeen.ifEmpty { null }
        if (forced || latest == null || now - lookedUpAt >= LOOKUP_MS || now < lookedUpAt) {
            val found = Updater.latestVersion(app.http)
            if (found != null) {
                lookedUpAt = now
                latest = found
            }
        }
        if (latest != null && latest != prefs.latestSeen) {
            prefs.latestSeen = latest
            prefs.latestSeenAt = now
        }
        val plan = UpdatePlan.decide(
            prefs.autoUpdate, latest, BuildConfig.VERSION_NAME, hour, now, prefs.lastUseAt,
            app.agent.busy, prefs.latestSeenAt, prefs.updateTried, prefs.updateTriedAt
        )
        if (!plan.install || latest == null) return "No update now: " + plan.why + "."

        prefs.updateTried = latest
        prefs.updateTriedAt = now
        if (!Updater.mayInstall(app)) {
            val note = "Version $latest is ready, but Android has not been told yet that TV Dive may install updates. " +
                "Open TV Dive on the TV, tap Update on the phone page once, and say yes on the TV."
            prefs.updateNote = note
            app.reporter.problem(ReportFormat.UPDATE, "", note)
            return note
        }
        AppLog.add("update", "installing version $latest by itself: " + plan.why)
        prefs.updateNote = "Started installing version $latest by itself."
        val outcome = Updater.downloadAndInstall(app, app.http)
        if (outcome.startsWith(Updater.FAILED)) {
            prefs.updateNote = outcome
            app.reporter.problem(ReportFormat.UPDATE, "", outcome)
        }
        return outcome
    }

    companion object {
        const val JOB_ID = 7301
        private const val JOB_PERIOD_MS = 60 * 60 * 1000L
        private const val FIRST_RUN_S = 40L
        private const val TIMER_S = 30 * 60L
        private const val LOOKUP_MS = 3 * 3600 * 1000L
    }
}

/** Android's scheduler calls this about once an hour, also when TV Dive is not running. */
class UpkeepJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        val app = application as App
        Thread({
            try {
                app.upkeep.run("scheduler")
            } finally {
                jobFinished(params, false)
            }
        }, "tvdive-upkeep-job").start()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean = false
}

/**
 * Android sends this to TV Dive right after a new version of it went in. Receiving it starts the app,
 * which puts the hourly upkeep and screen control back in place without anyone opening TV Dive.
 */
class UpdatedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        AppLog.add("update", "Android says the new version is in: " + BuildConfig.VERSION_NAME)
    }
}
