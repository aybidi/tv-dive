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

    /** True once the user has turned screen control on, so it is put back if Android switches it off. */
    var navWanted: Boolean
        get() = sp.getBoolean("nav_wanted", false)
        set(v) {
            sp.edit().putBoolean("nav_wanted", v).apply()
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
    }
}
