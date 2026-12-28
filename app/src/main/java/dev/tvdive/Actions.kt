package dev.tvdive

import android.app.Activity
import android.app.SearchManager
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.provider.Settings
import android.view.KeyEvent
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient

/** What happened when an action ran. [opensSomething] is true when another app is now on screen. */
class ActionResult(val ok: Boolean, val message: String, val opensSomething: Boolean)

/**
 * Carries out Claude's tool calls on the TV.
 * Call [run] from a background thread: some actions use the network.
 *
 * [stepAside] must close the voice panel and give the sound back to the app underneath.
 */
class Actions(private val activity: Activity, private val http: OkHttpClient, private val stepAside: () -> Unit) {

    fun run(call: ToolCall): ActionResult {
        AppLog.add("action", call.name + " " + call.input.toString())
        val result = try {
            when (call.name) {
                "open_app" -> openApp(call.input.optString("app", ""))
                "play_youtube" -> playYouTube(call.input.optString("query", ""), call.input.optBoolean("live", false))
                "search_youtube" -> searchYouTube(call.input.optString("query", ""))
                "find_title" -> findTitle(call.input.optString("title", ""))
                "media" -> media(call.input.optString("action", ""))
                "volume" -> volume(call.input.optString("action", ""), call.input.optInt("steps", 3))
                "go_home" -> goHome()
                else -> ActionResult(false, "I don't know how to do \"" + call.name + "\" yet.", false)
            }
        } catch (e: Exception) {
            AppLog.add("action", "failed: " + e.javaClass.simpleName + ": " + e.message)
            ActionResult(false, "That did not work: " + (e.message ?: e.javaClass.simpleName), false)
        }
        AppLog.add("action", (if (result.ok) "ok: " else "failed: ") + result.message)
        return result
    }

    private fun openApp(name: String): ActionResult {
        if (name.isBlank()) return ActionResult(false, "I did not catch which app to open.", false)
        val wanted = Apps.normalize(name)
        if (wanted == "settings" || wanted == "setting") {
            val ok = launch(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return if (ok) ActionResult(true, "Opening Settings", true) else ActionResult(false, "Settings did not open.", false)
        }
        val installed = Apps.installed(activity)
        val match = Apps.find(name, installed)
        if (match == null) {
            AppLog.add("action", "apps on this TV: " + installed.joinToString(", ") { it.label })
            return ActionResult(false, "I could not find an app called \"$name\" on this TV.", false)
        }
        val intent = Apps.launchIntent(activity, match.pkg)
            ?: return ActionResult(false, match.label + " cannot be opened from here.", false)
        return if (launch(intent)) {
            ActionResult(true, "Opening " + match.label, true)
        } else {
            ActionResult(false, match.label + " did not open.", false)
        }
    }

    private fun playYouTube(query: String, live: Boolean): ActionResult {
        if (query.isBlank()) return ActionResult(false, "I did not catch what to play.", false)
        val results = try {
            YouTube.search(http, query, live)
        } catch (e: Exception) {
            AppLog.add("youtube", "search failed: " + e.message)
            emptyList()
        }
        AppLog.add("youtube", "\"" + query + "\" live=" + live + " gave " + results.size + " videos")
        val pick = YouTubeParse.pick(results, live)
        if (pick == null) {
            // No direct match: show the results in the YouTube app so the user can choose.
            val ok = launch(YouTube.viewIntent(activity, YouTube.resultsUrl(query, null)))
            return if (ok) {
                ActionResult(true, "Showing YouTube results for \"$query\"", true)
            } else {
                ActionResult(false, "YouTube did not open. Is the YouTube app installed?", false)
            }
        }
        AppLog.add("youtube", "picked " + pick.id + " \"" + pick.title + "\" by " + pick.channel + (if (pick.live) " (live)" else ""))
        return if (launch(YouTube.viewIntent(activity, YouTube.watchUrl(pick.id)))) {
            ActionResult(true, "Playing: " + pick.title, true)
        } else {
            ActionResult(false, "YouTube did not open. Is the YouTube app installed?", false)
        }
    }

    private fun searchYouTube(query: String): ActionResult {
        if (query.isBlank()) return ActionResult(false, "I did not catch what to search for.", false)
        return if (launch(YouTube.viewIntent(activity, YouTube.resultsUrl(query, null)))) {
            ActionResult(true, "Searching YouTube for \"$query\"", true)
        } else {
            ActionResult(false, "YouTube did not open. Is the YouTube app installed?", false)
        }
    }

    private fun findTitle(title: String): ActionResult {
        if (title.isBlank()) return ActionResult(false, "I did not catch the title.", false)
        // Google TV's own search shows the title with the apps that have it.
        val search = Intent(SearchManager.INTENT_ACTION_GLOBAL_SEARCH)
            .putExtra(SearchManager.QUERY, title)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (search.resolveActivity(activity.packageManager) != null && launch(search)) {
            return ActionResult(true, "Looking up \"$title\"", true)
        }
        AppLog.add("action", "no TV search on this device, using YouTube")
        return searchYouTube(title)
    }

    private fun media(action: String): ActionResult {
        val (keyCode, label) = when (action) {
            "play" -> Pair(KeyEvent.KEYCODE_MEDIA_PLAY, "Playing")
            "pause" -> Pair(KeyEvent.KEYCODE_MEDIA_PAUSE, "Paused")
            "toggle" -> Pair(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, "Play / pause")
            "next" -> Pair(KeyEvent.KEYCODE_MEDIA_NEXT, "Next")
            "previous" -> Pair(KeyEvent.KEYCODE_MEDIA_PREVIOUS, "Previous")
            "rewind" -> Pair(KeyEvent.KEYCODE_MEDIA_REWIND, "Rewinding")
            "fast_forward" -> Pair(KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, "Skipping ahead")
            "stop" -> Pair(KeyEvent.KEYCODE_MEDIA_STOP, "Stopped")
            else -> return ActionResult(false, "I don't know the playback action \"$action\".", false)
        }
        val audio = activity.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        // While the voice panel is up, the player underneath is on hold: we took the sound, and some
        // apps also wait while they are covered. A player in that state may ignore a key, or undo it
        // when it gets the sound back. So: press pause once now (players that listen stay quiet), give
        // the screen and the sound back, let the player settle, then press the key for real.
        val stopping = action == "pause" || action == "stop"
        if (stopping) pressMediaKey(audio, keyCode)
        stepAside()
        Thread.sleep(SETTLE_MS)
        pressMediaKey(audio, keyCode)
        return ActionResult(true, label, true)
    }

    private fun pressMediaKey(audio: AudioManager, keyCode: Int) {
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
    }

    private fun volume(action: String, steps: Int): ActionResult {
        val audio = activity.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val stream = AudioManager.STREAM_MUSIC
        val count = steps.coerceIn(1, 10)
        val before = audio.getStreamVolume(stream)
        when (action) {
            "up" -> repeat(count) {
                audio.adjustStreamVolume(stream, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
                Thread.sleep(120)
            }
            "down" -> repeat(count) {
                audio.adjustStreamVolume(stream, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
                Thread.sleep(120)
            }
            "mute" -> audio.adjustStreamVolume(stream, AudioManager.ADJUST_MUTE, AudioManager.FLAG_SHOW_UI)
            "unmute" -> audio.adjustStreamVolume(stream, AudioManager.ADJUST_UNMUTE, AudioManager.FLAG_SHOW_UI)
            else -> return ActionResult(false, "I don't know the volume action \"$action\".", false)
        }
        AppLog.add(
            "action",
            "volume " + before + " -> " + audio.getStreamVolume(stream) + " of " + audio.getStreamMaxVolume(stream) +
                ", fixed=" + audio.isVolumeFixed
        )
        val label = when (action) {
            "up" -> "Volume up"
            "down" -> "Volume down"
            "mute" -> "Muted"
            else -> "Sound back on"
        }
        return ActionResult(true, label, false)
    }

    private fun goHome(): ActionResult {
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return if (launch(home)) ActionResult(true, "Going home", true) else ActionResult(false, "Home did not open.", false)
    }

    /** Starts another app's screen from the main thread and reports whether Android accepted it. */
    private fun launch(intent: Intent): Boolean {
        val done = CountDownLatch(1)
        var ok = false
        activity.runOnUiThread {
            try {
                activity.startActivity(intent)
                ok = true
            } catch (e: Exception) {
                AppLog.add("action", "could not start " + intent + ": " + e.message)
            } finally {
                done.countDown()
            }
        }
        done.await(4, TimeUnit.SECONDS)
        return ok
    }

    companion object {
        /** How long a player gets to come back to life before a media key is pressed. */
        private const val SETTLE_MS = 800L
    }
}
