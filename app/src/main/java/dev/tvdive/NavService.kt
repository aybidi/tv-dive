package dev.tvdive

import android.accessibilityservice.AccessibilityService
import android.annotation.TargetApi
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.TextUtils
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.LinearLayout
import android.widget.TextView
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The limits on pressing buttons that hold whatever Claude asks for.
 * Claude is told the same rules, but these are checked in code. Pure, so it can be unit tested.
 */
object Blocked {
    const val REASON = "TV Dive does not press buttons in Settings, the Play Store, sign-in screens or system dialogs " +
        "(only back works there). Tell the user to do this part with the remote."

    const val PASSWORD_REASON = "This screen asks for a password or PIN. TV Dive never enters or confirms those. " +
        "Tell the user to do this part with the remote."

    const val RISKY_REASON = "TV Dive never presses OK on buying, renting, subscribing, paying, installing, deleting, " +
        "or signing in or out. Leave the highlight there and tell the user to press OK on the remote themselves."

    private val EXACT = setOf(
        "com.android.vending", // Play Store: buying and installing
        "com.google.android.gms", // Google sign-in and payment screens
        "com.android.systemui",
        "com.google.android.packageinstaller",
        "com.android.packageinstaller",
        "com.google.android.permissioncontroller",
        "com.android.permissioncontroller",
        "dev.tvdive"
    )

    /** True for apps where no button other than back is ever pressed. */
    fun isBlocked(pkg: String): Boolean {
        if (pkg.isEmpty()) return false
        if (EXACT.contains(pkg)) return true
        val name = pkg.lowercase()
        return name.endsWith(".settings") || name.contains(".settings.") || name.contains("tvsettings")
    }

    private val RISKY_WORDS = Regex(
        "\\b(buy|rent|purchase|subscribe|pay|payment|payments|checkout|place order|order now|free trial|start trial|upgrade|" +
            "install|uninstall|delete|sign in|sign out|log in|log out|add account|remove account)\\b",
        RegexOption.IGNORE_CASE
    )

    /** An amount of money, such as $3.99, Rs 250 or 4.99 USD. */
    private val MONEY = Regex(
        "([$£€₹]\\s?\\d)|(\\b(rs\\.?|pkr|usd|cad|gbp|eur)\\s?\\d)|(\\d\\s?(usd|pkr|cad|gbp|eur)\\b)",
        RegexOption.IGNORE_CASE
    )

    /** An amount with cents, the way a price is written: 3.99 but not 1,000,000. */
    private val CENTS = Regex("\\d[.,]\\d{2}(?!\\d)")

    private const val BUTTON_WORDS = 5
    private const val PRICE_TAG_LENGTH = 24

    /**
     * True when the words on the highlighted item say that pressing OK would spend money or change an account.
     *
     * A highlighted item often carries several pieces of text, joined here with " / ". Each piece is judged
     * by itself, and only short pieces count, because a button says "Buy" or "Rent $3.99" while a video
     * title such as "Don't buy this phone before watching" is just a title.
     */
    fun riskyLabel(label: String): Boolean {
        for (piece in label.split(" / ")) {
            val text = piece.trim()
            if (text.isEmpty()) continue
            val words = text.split(Regex("\\s+")).size
            if (words <= BUTTON_WORDS && RISKY_WORDS.containsMatchIn(text)) return true
            if (MONEY.containsMatchIn(text) && (text.length <= PRICE_TAG_LENGTH || CENTS.containsMatchIn(text))) return true
        }
        return false
    }
}

/** The remote buttons that screen control can press. */
object NavButtons {
    val ALL = setOf("up", "down", "left", "right", "ok", "back")
}

/** Turns the labels Android can read on screen into a short list for Claude. Pure, so it can be unit tested. */
object NavOutline {
    class Item(val label: String, val highlighted: Boolean)

    private const val MAX_LINES = 60
    private const val MAX_LABEL = 90

    fun format(items: List<Item>): String {
        val highlightedLabels = HashSet<String>()
        for (item in items) if (item.highlighted) highlightedLabels.add(clean(item.label))

        val lines = ArrayList<String>()
        val seen = HashSet<String>()
        for (item in items) {
            val label = clean(item.label)
            if (label.isEmpty() && !item.highlighted) continue
            // The same words often appear twice: once on a card and once on the text inside it.
            if (!item.highlighted && highlightedLabels.contains(label)) continue
            val line = (if (item.highlighted) "- HIGHLIGHT " else "- ") + label.ifEmpty { "(no label)" }
            if (!seen.add(line)) continue
            if (lines.size >= MAX_LINES) {
                lines.add("- (more not listed)")
                break
            }
            lines.add(line)
        }
        return lines.joinToString("\n")
    }

    private fun clean(label: String): String = label.replace('\n', ' ').replace(Regex("\\s+"), " ").trim().take(MAX_LABEL)
}

/** Turning screen control on and off from inside the app. Needs a permission that is granted once from a computer. */
object NavSetup {
    private const val WRITE_SECURE = "android.permission.WRITE_SECURE_SETTINGS"

    /** The one-time command, run from a computer. */
    const val GRANT_COMMAND = "adb shell pm grant dev.tvdive android.permission.WRITE_SECURE_SETTINGS"

    /**
     * Android 13 and newer hold back apps that were installed from a file, as TV Dive is, from
     * services like this one. This lifts that for TV Dive only.
     */
    const val UNRESTRICT_COMMAND = "adb shell appops set dev.tvdive ACCESS_RESTRICTED_SETTINGS allow"

    private fun component(ctx: Context): ComponentName = ComponentName(ctx, NavService::class.java)

    /** True once the one-time command has been run from a computer. */
    fun canSwitch(ctx: Context): Boolean = ctx.checkSelfPermission(WRITE_SECURE) == PackageManager.PERMISSION_GRANTED

    private fun enabledList(ctx: Context): MutableList<String> {
        val current = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: ""
        return current.split(":").filter { it.isNotBlank() }.toMutableList()
    }

    private fun isListed(ctx: Context, list: List<String>): Boolean =
        list.any { ComponentName.unflattenFromString(it) == component(ctx) }

    /** Returns null when it worked, or a short reason when it did not. */
    fun turnOn(ctx: Context): String? {
        if (!canSwitch(ctx)) return "The one-time command from a computer has not been run yet."
        return try {
            val list = enabledList(ctx)
            if (!isListed(ctx, list)) list.add(component(ctx).flattenToString())
            Settings.Secure.putString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, list.joinToString(":"))
            Settings.Secure.putInt(ctx.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
            AppLog.add("nav", "asked Android to turn screen control on")
            null
        } catch (e: Exception) {
            AppLog.add("nav", "could not turn screen control on: " + e.message)
            "Android refused: " + (e.message ?: e.javaClass.simpleName)
        }
    }

    fun turnOff(ctx: Context): String? {
        if (!canSwitch(ctx)) return "The one-time command from a computer has not been run yet."
        return try {
            val list = enabledList(ctx).filter { ComponentName.unflattenFromString(it) != component(ctx) }
            Settings.Secure.putString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, list.joinToString(":"))
            AppLog.add("nav", "asked Android to turn screen control off")
            null
        } catch (e: Exception) {
            AppLog.add("nav", "could not turn screen control off: " + e.message)
            "Android refused: " + (e.message ?: e.javaClass.simpleName)
        }
    }

    /** Android switches the service off after some events, such as a forced stop. Put it back if the user wants it on. */
    fun keepOn(app: App) {
        try {
            if (app.prefs.navWanted && canSwitch(app) && !isListed(app, enabledList(app))) {
                AppLog.add("nav", "screen control had been switched off, turning it back on")
                turnOn(app)
            }
        } catch (e: Exception) {
            AppLog.add("nav", "could not check screen control: " + e.message)
        }
    }
}

/**
 * Screen control. Android calls this kind of service an accessibility service: it may read what is on
 * screen, take a picture of it, and press remote buttons in whichever app is in front.
 *
 * It does nothing by itself. It only acts when a command needs it.
 */
class NavService : AccessibilityService() {
    private val main = Handler(Looper.getMainLooper())
    private val shotThread = Executors.newSingleThreadExecutor()

    private var panel: LinearLayout? = null
    private var statusView: TextView? = null
    private var detailView: TextView? = null
    private var hintView: TextView? = null
    private var hideTask: Runnable? = null

    /** What the small panel shows right now, for the phone page and tests. Empty when it is hidden. */
    @Volatile
    var panelText: String = ""
        private set

    @Volatile
    private var lastShotAt = 0L

    @Volatile
    private var lastShotCode = 0

    @Volatile
    private var lastPackage = ""

    @Volatile
    private var lastOtherPackage = ""

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        AppLog.add("nav", "screen control is on (Android " + Build.VERSION.RELEASE + ", API " + Build.VERSION.SDK_INT + ")")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        if (instance === this) instance = null
        main.post { removePanel() }
        AppLog.add("nav", "screen control is off")
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        removePanel()
        shotThread.shutdown()
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = event.packageName?.toString() ?: return
        if (pkg.isEmpty()) return
        lastPackage = pkg
        if (pkg != packageName && pkg != "com.android.systemui") lastOtherPackage = pkg
    }

    override fun onInterrupt() {
    }

    // ---- What is in front ----

    /** The packages of the app windows on screen, the one on top first. */
    private fun appWindowPackages(): List<String> = try {
        windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            .mapNotNull { it.root?.packageName?.toString() }
            .filter { it.isNotEmpty() }
    } catch (e: Exception) {
        emptyList()
    }

    /** The package of the app that would receive a button press right now. */
    fun frontPackage(): String {
        val active = try {
            rootInActiveWindow?.packageName?.toString()
        } catch (e: Exception) {
            null
        }
        if (!active.isNullOrEmpty()) return active
        return appWindowPackages().firstOrNull() ?: lastPackage
    }

    /** The app the user is looking at, skipping TV Dive's own voice panel when that is still closing. */
    fun appBehind(): String {
        val front = frontPackage()
        val pkg = if (front != packageName) {
            front
        } else {
            appWindowPackages().firstOrNull { it != packageName } ?: lastOtherPackage
        }
        return describe(pkg)
    }

    /** A readable name for the app in front, like "YouTube (com.google.android.youtube.tv)". */
    fun frontApp(): String = describe(frontPackage())

    private fun describe(pkg: String): String {
        if (pkg.isEmpty()) return ""
        val label = try {
            packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
        } catch (e: Exception) {
            ""
        }
        return if (label.isEmpty() || label == pkg) pkg else "$label ($pkg)"
    }

    /** Waits until TV Dive's own screen is out of the way. Returns false if it is still in front afterwards. */
    fun waitUntilClear(maxMs: Long): Boolean {
        val deadline = SystemClock.uptimeMillis() + maxMs
        var waited = false
        while (frontPackage() == packageName) {
            if (SystemClock.uptimeMillis() >= deadline) return false
            waited = true
            Thread.sleep(120)
        }
        // The panel fades out for a moment after it has let go of the remote.
        if (waited) Thread.sleep(CLOSING_MS)
        return true
    }

    // ---- Pressing ----

    /** Presses one remote button in the app in front. Returns false when Android does not support or accept it. */
    fun press(button: String): Boolean {
        return try {
            when (button) {
                "back" -> performGlobalAction(GLOBAL_ACTION_BACK)
                "up", "down", "left", "right", "ok" -> {
                    // Real remote button presses were added in Android 13. Older boxes move the highlight another way.
                    if (Build.VERSION.SDK_INT >= 33) performGlobalAction(dpadAction(button)) else pressByFocus(button)
                }
                else -> false
            }
        } catch (e: Exception) {
            AppLog.add("nav", "press $button failed: " + e.message)
            false
        }
    }

    @TargetApi(Build.VERSION_CODES.TIRAMISU)
    private fun dpadAction(button: String): Int = when (button) {
        "up" -> GLOBAL_ACTION_DPAD_UP
        "down" -> GLOBAL_ACTION_DPAD_DOWN
        "left" -> GLOBAL_ACTION_DPAD_LEFT
        "right" -> GLOBAL_ACTION_DPAD_RIGHT
        else -> GLOBAL_ACTION_DPAD_CENTER
    }

    /** For Android 12 and older: moves the highlight through the labels the app shares. Works in fewer apps. */
    private fun pressByFocus(button: String): Boolean {
        val focused = highlighted() ?: return false
        if (button == "ok") return focused.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        val direction = when (button) {
            "up" -> View.FOCUS_UP
            "down" -> View.FOCUS_DOWN
            "left" -> View.FOCUS_LEFT
            else -> View.FOCUS_RIGHT
        }
        val next = focused.focusSearch(direction) ?: return false
        return next.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
    }

    // ---- Reading ----

    /**
     * Android keeps its own copy of what apps show, and for a moment after a button press that copy
     * still says the old thing. Everything read here decides what gets pressed next, so the copy is
     * thrown away first and the app is asked again.
     */
    private fun root(): AccessibilityNodeInfo? = try {
        if (Build.VERSION.SDK_INT >= 33) clearCache()
        fresh(rootInActiveWindow)
    } catch (e: Exception) {
        null
    }

    /** Before Android 13 the copy cannot be thrown away as a whole, so each item is asked for again by itself. */
    private fun fresh(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null || Build.VERSION.SDK_INT >= 33) return node
        return try {
            if (node.refresh()) node else null
        } catch (e: Exception) {
            node
        }
    }

    private fun child(node: AccessibilityNodeInfo, index: Int): AccessibilityNodeInfo? = try {
        fresh(node.getChild(index))
    } catch (e: Exception) {
        null
    }

    private fun highlighted(): AccessibilityNodeInfo? = try {
        fresh(root()?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT))
    } catch (e: Exception) {
        null
    }

    /** The words on the highlighted item, or "" when the app does not share them. */
    fun highlightedLabel(): String {
        val node = highlighted() ?: return ""
        return try {
            val own = ownLabel(node)
            (listOf(own) + innerLabels(node, 6)).filter { it.isNotEmpty() }.distinct().joinToString(" / ")
        } catch (e: Exception) {
            ""
        }
    }

    /** True when the screen in front has a box for a password or PIN. */
    fun hasPasswordField(): Boolean {
        var seen = 0
        fun walk(node: AccessibilityNodeInfo?, depth: Int): Boolean {
            if (node == null || depth > 30 || seen > 600) return false
            seen++
            if (node.isPassword) return true
            for (i in 0 until node.childCount) {
                if (walk(child(node, i), depth + 1)) return true
            }
            return false
        }
        return try {
            walk(root(), 0)
        } catch (e: Exception) {
            false
        }
    }

    /** The labels Android can read in the app in front. Some TV apps, YouTube included, share almost none. */
    fun outline(): String {
        val root = root() ?: return ""
        val items = ArrayList<NavOutline.Item>()
        try {
            collect(root, items, 0)
        } catch (e: Exception) {
            AppLog.add("nav", "could not read the screen: " + e.message)
        }
        return NavOutline.format(items)
    }

    private fun collect(node: AccessibilityNodeInfo?, out: MutableList<NavOutline.Item>, depth: Int) {
        if (node == null || depth > 30 || out.size >= 400) return
        if (node.isVisibleToUser) {
            var label = ownLabel(node)
            val highlighted = node.isFocused
            // A highlighted card usually has no words of its own. Its words are on the items inside it.
            if (highlighted && label.isEmpty()) label = innerLabels(node, 3).joinToString(" / ")
            if (label.isNotEmpty() || highlighted) out.add(NavOutline.Item(label, highlighted))
        }
        for (i in 0 until node.childCount) collect(child(node, i), out, depth + 1)
    }

    private fun ownLabel(node: AccessibilityNodeInfo): String {
        val text = node.text?.toString()?.trim().orEmpty()
        return text.ifEmpty { node.contentDescription?.toString()?.trim().orEmpty() }
    }

    private fun innerLabels(node: AccessibilityNodeInfo, limit: Int): List<String> {
        val found = ArrayList<String>()
        fun walk(current: AccessibilityNodeInfo?, depth: Int) {
            if (current == null || depth > 6 || found.size >= limit) return
            for (i in 0 until current.childCount) {
                val inner = child(current, i) ?: continue
                val label = ownLabel(inner)
                if (label.isNotEmpty() && found.size < limit) found.add(label)
                walk(inner, depth + 1)
            }
        }
        walk(node, 0)
        return found
    }

    // ---- Seeing ----

    /**
     * A picture of the screen as a JPEG, or null when Android would not give one.
     * Blocking. TV Dive's own small panel is hidden for the moment of the picture.
     */
    fun screenshot(): ByteArray? {
        if (Build.VERSION.SDK_INT < 30) return null
        val wasShowing = setPanelShown(false)
        if (wasShowing) Thread.sleep(180)
        var bytes = capture()
        if (bytes == null && lastShotCode == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) {
            Thread.sleep(1100)
            bytes = capture()
        }
        if (wasShowing) setPanelShown(true)
        val size = bytes?.size ?: 0
        if (size > 0) AppLog.add("nav", "took a picture of the screen (" + (size / 1024) + " KB)")
        return bytes
    }

    @TargetApi(Build.VERSION_CODES.R)
    private fun capture(): ByteArray? {
        // Android refuses pictures taken too close together.
        val minGap = if (Build.VERSION.SDK_INT >= 34) 450L else 1100L
        val wait = minGap - (SystemClock.uptimeMillis() - lastShotAt)
        if (wait > 0) Thread.sleep(wait)

        val done = CountDownLatch(1)
        var bytes: ByteArray? = null
        lastShotCode = 0
        try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY, shotThread,
                object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                        try {
                            bytes = encode(result)
                        } catch (e: Throwable) {
                            AppLog.add("nav", "could not process the picture: " + e.message)
                        } finally {
                            done.countDown()
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        lastShotCode = errorCode
                        AppLog.add("nav", "Android would not take a picture (code $errorCode)")
                        done.countDown()
                    }
                }
            )
            if (!done.await(6, TimeUnit.SECONDS)) AppLog.add("nav", "the picture took too long")
        } catch (e: Exception) {
            AppLog.add("nav", "picture failed: " + e.message)
        }
        lastShotAt = SystemClock.uptimeMillis()
        return bytes
    }

    @TargetApi(Build.VERSION_CODES.R)
    private fun encode(result: AccessibilityService.ScreenshotResult): ByteArray? {
        val buffer = result.hardwareBuffer
        val hardware = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
        if (hardware == null) {
            buffer.close()
            return null
        }
        val plain = hardware.copy(Bitmap.Config.ARGB_8888, false)
        hardware.recycle()
        buffer.close()
        if (plain == null) return null
        val scale = minOf(1f, PICTURE_WIDTH / plain.width.toFloat())
        val sized = if (scale < 1f) {
            Bitmap.createScaledBitmap(plain, (plain.width * scale).toInt(), (plain.height * scale).toInt(), true)
        } else {
            plain
        }
        val stream = ByteArrayOutputStream()
        sized.compress(Bitmap.CompressFormat.JPEG, PICTURE_QUALITY, stream)
        if (sized !== plain) sized.recycle()
        plain.recycle()
        return stream.toByteArray()
    }

    // ---- The small panel shown over other apps ----

    /** Progress and results for one command, shown in the small panel. */
    fun ui(said: String): AgentUi = object : AgentUi {
        override fun status(text: String) {
            showPanel(text, said, problem = false, hideAfterMs = STUCK_MS, hint = STOP_HINT)
        }

        override fun answer(text: String) {
            val words = text.trim().split(Regex("\\s+")).size
            showPanel("TV Dive", text, problem = false, hideAfterMs = (5000L + words * 450L).coerceAtMost(30000L))
        }

        override fun problem(text: String) {
            AppLog.add("nav", "problem: $text")
            showPanel("Problem", text, problem = true, hideAfterMs = 10000L)
        }

        override fun finished(results: List<ActionResult>) {
            val failed = results.filter { !it.ok }
            if (failed.isNotEmpty()) {
                showPanel("Problem", failed.joinToString("\n") { it.message }, problem = true, hideAfterMs = 10000L)
            } else if (results.any { it.readable }) {
                // Something to read in full, such as "your note was taken". It stays up like an answer.
                answer(results.joinToString("\n") { it.message })
            } else {
                // What it chose to open or search for stays up a little longer than a plain "done".
                val opened = results.any { it.opensSomething }
                showPanel("Done", results.joinToString("\n") { it.message }.ifEmpty { said }, problem = false, hideAfterMs = if (opened) 4000L else 1800L)
            }
        }
    }

    fun showPanel(status: String, detail: String, problem: Boolean, hideAfterMs: Long, hint: String = "") {
        panelText = "$status | $detail"
        main.post {
            try {
                val box = ensurePanel()
                statusView?.text = status
                statusView?.setTextColor(if (problem) COLOR_PROBLEM else COLOR_STATUS)
                detailView?.text = detail
                detailView?.visibility = if (detail.isBlank()) View.GONE else View.VISIBLE
                hintView?.text = hint
                hintView?.visibility = if (hint.isBlank()) View.GONE else View.VISIBLE
                box.visibility = View.VISIBLE
                hideTask?.let { main.removeCallbacks(it) }
                val task = Runnable {
                    panel?.visibility = View.GONE
                    panelText = ""
                }
                hideTask = task
                main.postDelayed(task, hideAfterMs)
            } catch (e: Exception) {
                AppLog.add("nav", "could not show the panel: " + e.message)
            }
        }
    }

    fun hidePanel() {
        panelText = ""
        main.post {
            hideTask?.let { main.removeCallbacks(it) }
            hideTask = null
            panel?.visibility = View.GONE
        }
    }

    /** Shows or hides the panel right away and waits for it. Returns whether the panel was showing before. */
    private fun setPanelShown(shown: Boolean): Boolean {
        val done = CountDownLatch(1)
        var was = false
        main.post {
            val box = panel
            was = box != null && box.visibility == View.VISIBLE
            if (box != null) {
                if (!shown && was) box.visibility = View.INVISIBLE
                if (shown && box.visibility == View.INVISIBLE) box.visibility = View.VISIBLE
            }
            done.countDown()
        }
        done.await(1, TimeUnit.SECONDS)
        return was
    }

    private fun ensurePanel(): LinearLayout {
        panel?.let { return it }
        val density = resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density).toInt()

        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        box.setBackgroundResource(R.drawable.panel_bg)
        box.setPadding(dp(24), dp(12), dp(24), dp(12))

        val status = TextView(this)
        status.setTextColor(COLOR_STATUS)
        status.textSize = 14f
        status.typeface = Typeface.DEFAULT_BOLD
        box.addView(status)

        val detail = TextView(this)
        detail.setTextColor(Color.WHITE)
        detail.textSize = 20f
        detail.maxLines = 6
        detail.ellipsize = TextUtils.TruncateAt.END
        detail.textAlignment = View.TEXT_ALIGNMENT_TEXT_START
        detail.textDirection = View.TEXT_DIRECTION_FIRST_STRONG
        box.addView(detail)

        val hint = TextView(this)
        hint.setTextColor(COLOR_HINT)
        hint.textSize = 11f
        box.addView(hint)

        // Drawn above other apps, but it never takes the remote's attention away from them.
        val params = WindowManager.LayoutParams(
            dp(720),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        params.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        params.y = dp(30)
        (getSystemService(Context.WINDOW_SERVICE) as WindowManager).addView(box, params)

        panel = box
        statusView = status
        detailView = detail
        hintView = hint
        return box
    }

    private fun removePanel() {
        val box = panel ?: return
        panel = null
        statusView = null
        detailView = null
        hintView = null
        panelText = ""
        try {
            (getSystemService(Context.WINDOW_SERVICE) as WindowManager).removeView(box)
        } catch (ignored: Exception) {
        }
    }

    companion object {
        /** Set while Android has the service running. Null means screen control is off. */
        @Volatile
        var instance: NavService? = null
            private set

        const val STOP_HINT = "To stop: open TV Dive again"

        /** A status that has not changed for this long means something is stuck, so the panel goes away. */
        private const val STUCK_MS = 120000L

        private const val CLOSING_MS = 350L
        private const val PICTURE_WIDTH = 1280f
        private const val PICTURE_QUALITY = 62
        private const val COLOR_STATUS = 0xFF7FD4FF.toInt()
        private const val COLOR_PROBLEM = 0xFFFFB86B.toInt()
        private const val COLOR_HINT = 0xFF8F99A3.toInt()
    }
}
