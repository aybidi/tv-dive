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
            sp.edit().putString("claude_key", v.trim()).apply()
        }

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
