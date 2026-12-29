package dev.tvdive

import android.app.Activity
import android.content.Intent
import org.json.JSONObject

/**
 * Connects the phone page (served from a background thread) to whatever screen is open on the TV.
 * Starting other apps only works while our own screen is showing, so commands go through the open activity.
 */
object Hub {
    interface Listener {
        /** A command typed on the phone instead of spoken. */
        fun onTextCommand(text: String)

        /** Run one action directly, skipping speech and Claude. Returns a short result line. */
        fun onToolCommand(name: String, input: JSONObject): String

        fun onSettingsChanged()

        /** Android wants the user to confirm an update. Only a screen that is showing may open that question. */
        fun onConfirmUpdate(question: Intent)

        /** Close the voice panel and give the sound back to the app underneath, while actions are still running. */
        fun stepAside()
    }

    @Volatile
    var listener: Listener? = null

    /** TV Dive's own screen while it is showing. Other apps' screens are best started from it. */
    @Volatile
    var activity: Activity? = null

    /** Which microphone Android gave us last time, for the phone page and the log. */
    @Volatile
    var micInfo: String = "not tested yet"

    /** Result of the last key test: true works, false does not, null not tested yet. */
    @Volatile
    var claudeKeyOk: Boolean? = null

    @Volatile
    var sonioxKeyOk: Boolean? = null

    /** What the TV screen is doing right now (setup, listening, thinking, ...), for /status. */
    @Volatile
    var state: String = "closed"

    private val recentCommands = ArrayList<String>()

    /** A few earlier commands, so "louder" right after "play ARY News" makes sense to Claude. */
    @Synchronized
    fun remember(line: String) {
        recentCommands.add(line)
        while (recentCommands.size > 4) recentCommands.removeAt(0)
    }

    @Synchronized
    fun recent(): List<String> = ArrayList(recentCommands)
}
