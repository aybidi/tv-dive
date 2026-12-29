package dev.tvdive

import android.content.Context
import android.content.SharedPreferences
import java.security.SecureRandom

/** Settings kept in the app's private storage on the box. */
class Prefs(ctx: Context) {
    private val sp: SharedPreferences = ctx.getSharedPreferences("tvdive", Context.MODE_PRIVATE)

    var claudeKey: String
        get() = sp.getString("claude_key", "") ?: ""
        set(v) {
            val key = v.trim()
            val edit = sp.edit().putString("claude_key", key)
            // Keys can be made to expire. Knowing when this one was put in tells whether an old one was replaced.
            if (key != claudeKey) edit.putLong("claude_key_set_at", System.currentTimeMillis())
            edit.apply()
        }

    /** When the Claude key was last changed on this box, or 0 when that was before this was kept track of. */
    val claudeKeySetAt: Long
        get() = sp.getLong("claude_key_set_at", 0L)

    var sonioxKey: String
        get() = sp.getString("soniox_key", "") ?: ""
        set(v) {
            sp.edit().putString("soniox_key", v.trim()).apply()
        }

    var claudeModel: String
        get() = (sp.getString("claude_model", "") ?: "").ifEmpty { DEFAULT_CLAUDE_MODEL }
        set(v) {
            sp.edit().putString("claude_model", v.trim()).apply()
        }

    var sonioxModel: String
        get() = (sp.getString("soniox_model", "") ?: "").ifEmpty { DEFAULT_SONIOX_MODEL }
        set(v) {
            sp.edit().putString("soniox_model", v.trim()).apply()
        }

    /** Comma-separated language codes given to the speech service as hints, e.g. "ur,en". */
    var languages: String
        get() = (sp.getString("languages", "") ?: "").ifEmpty { DEFAULT_LANGUAGES }
        set(v) {
            sp.edit().putString("languages", v.trim()).apply()
        }

    /** Preferred microphone as an AudioDeviceInfo type number. 0 means let Android pick. */
    var micType: Int
        get() = sp.getInt("mic_type", 0)
        set(v) {
            sp.edit().putInt("mic_type", v).apply()
        }

    /** The Android recording source that last delivered real sound, or -1 when not known yet. */
    var micSource: Int
        get() = sp.getInt("mic_source", -1)
        set(v) {
            sp.edit().putInt("mic_source", v).apply()
        }

    /** What the people in this home like, in their own words. Claude uses it to choose for open-ended requests. */
    var notes: String
        get() = sp.getString("notes", "") ?: ""
        set(v) {
            sp.edit().putString("notes", v.trim().take(MAX_NOTES)).apply()
        }

    /** The last few things searched for or played, oldest first, so open-ended requests do not repeat them. */
    fun picks(): List<String> = (sp.getString("picks", "") ?: "").split("\n").filter { it.isNotBlank() }

    fun addPick(query: String) {
        sp.edit().putString("picks", Picks.add(picks(), query).joinToString("\n")).apply()
    }

    /** True once the user has turned screen control on, so it is put back if Android switches it off. */
    var navWanted: Boolean
        get() = sp.getBoolean("nav_wanted", false)
        set(v) {
            sp.edit().putBoolean("nav_wanted", v).apply()
        }

    /** True after Android took the setting but did not start screen control. The phone page then says what to do. */
    var navStuck: Boolean
        get() = sp.getBoolean("nav_stuck", false)
        set(v) {
            sp.edit().putBoolean("nav_stuck", v).apply()
        }

    // ---- Reports: telling the person who looks after this box when something goes wrong ----

    /** The private GitHub repo that reports go to, as "owner/name". Empty means reports are off. */
    var reportsRepo: String
        get() = sp.getString("reports_repo", "") ?: ""
        set(v) {
            sp.edit().putString("reports_repo", v.trim()).apply()
        }

    /** A GitHub token that may write to that one repo. Like the other keys, it stays on the box. */
    var reportsToken: String
        get() = sp.getString("reports_token", "") ?: ""
        set(v) {
            sp.edit().putString("reports_token", v.trim()).apply()
        }

    /** Who gets told. The person at the TV may ask for a note to be left for them by this name. */
    var caretaker: String
        get() = (sp.getString("caretaker", "") ?: "").ifEmpty { DEFAULT_CARETAKER }
        set(v) {
            sp.edit().putString("caretaker", v.replace('\n', ' ').trim().take(MAX_NAME)).apply()
        }

    /** The local day of the last check-in that reached GitHub, like 2026-12-30. */
    var lastCheckinDay: String
        get() = sp.getString("checkin_day", "") ?: ""
        set(v) {
            sp.edit().putString("checkin_day", v).apply()
        }

    /** When someone last used TV Dive: pressed the button or sent a command. Updates wait for a quiet moment. */
    var lastUseAt: Long
        get() = sp.getLong("last_use_at", 0L)
        set(v) {
            sp.edit().putLong("last_use_at", v).apply()
        }

    /** Adds one to a count that goes into the next check-in: listens, commands, problems, stopped, notes, dropped. */
    @Synchronized
    fun bump(counter: String) {
        sp.edit().putInt("n_$counter", sp.getInt("n_$counter", 0) + 1).apply()
    }

    fun counted(counter: String): Int = sp.getInt("n_$counter", 0)

    @Synchronized
    fun resetCounts() {
        val edit = sp.edit()
        for (counter in COUNTERS) edit.remove("n_$counter")
        edit.apply()
    }

    // ---- Updates ----

    /** True when new versions should install themselves at night. */
    var autoUpdate: Boolean
        get() = sp.getBoolean("auto_update", true)
        set(v) {
            sp.edit().putBoolean("auto_update", v).apply()
        }

    /** The newest released version this box has seen, and when it first saw it. */
    var latestSeen: String
        get() = sp.getString("latest_seen", "") ?: ""
        set(v) {
            sp.edit().putString("latest_seen", v).apply()
        }

    var latestSeenAt: Long
        get() = sp.getLong("latest_seen_at", 0L)
        set(v) {
            sp.edit().putLong("latest_seen_at", v).apply()
        }

    /** The version an automatic update was last tried for, and when, so a failing one is not tried all night. */
    var updateTried: String
        get() = sp.getString("update_tried", "") ?: ""
        set(v) {
            sp.edit().putString("update_tried", v).apply()
        }

    var updateTriedAt: Long
        get() = sp.getLong("update_tried_at", 0L)
        set(v) {
            sp.edit().putLong("update_tried_at", v).apply()
        }

    /** The last thing that happened with updates, in plain words, for the phone page and the check-in. */
    var updateNote: String
        get() = sp.getString("update_note", "") ?: ""
        set(v) {
            sp.edit().putString("update_note", v.take(300)).apply()
        }

    /** The version that ran last time the app started, to notice that an update went in. */
    var lastVersion: String
        get() = sp.getString("last_version", "") ?: ""
        set(v) {
            sp.edit().putString("last_version", v).apply()
        }

    var previousVersion: String
        get() = sp.getString("previous_version", "") ?: ""
        set(v) {
            sp.edit().putString("previous_version", v).apply()
        }

    var updatedAt: Long
        get() = sp.getLong("updated_at", 0L)
        set(v) {
            sp.edit().putLong("updated_at", v).apply()
        }

    /** Test builds only: another address to send reports to instead of GitHub's. */
    var reportsApi: String
        get() = sp.getString("reports_api", "") ?: ""
        set(v) {
            sp.edit().putString("reports_api", v.trim()).apply()
        }

    /** Random secret in the setup link, so only someone who can see the TV screen can open the phone page. */
    val token: String
        @Synchronized get() {
            val saved = sp.getString("token", "") ?: ""
            if (saved.isNotEmpty()) return saved
            val alphabet = "abcdefghjkmnpqrstuvwxyz23456789"
            val random = SecureRandom()
            val sb = StringBuilder()
            for (i in 0 until 10) sb.append(alphabet[random.nextInt(alphabet.length)])
            val fresh = sb.toString()
            sp.edit().putString("token", fresh).commit()
            return fresh
        }

    fun languageList(): List<String> =
        languages.split(",").map { it.trim() }.filter { it.isNotEmpty() }

    fun hasKeys(): Boolean = claudeKey.isNotEmpty() && sonioxKey.isNotEmpty()

    companion object {
        const val DEFAULT_CLAUDE_MODEL = "claude-haiku-5-5"
        const val DEFAULT_SONIOX_MODEL = "stt-rt-v6"
        const val DEFAULT_LANGUAGES = "ur,en"
        const val MAX_NOTES = 800
        const val DEFAULT_CARETAKER = "Abdullah"
        const val MAX_NAME = 30
        val COUNTERS = listOf("listens", "commands", "problems", "stopped", "notes", "dropped")
    }
}

/** The short list of what was searched for or played lately. Pure, so it can be unit tested. */
object Picks {
    const val MAX = 10

    fun add(current: List<String>, query: String): List<String> {
        val clean = query.replace('\n', ' ').trim().take(80)
        if (clean.isEmpty()) return current
        // Asking for the same thing again moves it to the end instead of listing it twice.
        return (current.filter { !it.equals(clean, ignoreCase = true) } + clean).takeLast(MAX)
    }
}
