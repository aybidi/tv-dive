package dev.tvdive

import android.content.Context
import android.content.Intent

class AppEntry(val label: String, val pkg: String)

/** Finds and opens the apps installed on the box. */
object Apps {
    /** Common spoken names mapped to the package names those apps use on Android TV. */
    private val ALIASES: Map<String, List<String>> = mapOf(
        "youtube" to listOf("com.google.android.youtube.tv"),
        "youtubemusic" to listOf("com.google.android.youtube.tvmusic"),
        "youtubetv" to listOf("com.google.android.youtube.tvunplugged"),
        "netflix" to listOf("com.netflix.ninja"),
        "primevideo" to listOf("com.amazon.amazonvideo.livingroom"),
        "amazonprime" to listOf("com.amazon.amazonvideo.livingroom"),
        "prime" to listOf("com.amazon.amazonvideo.livingroom"),
        "disney" to listOf("com.disney.disneyplus"),
        "disneyplus" to listOf("com.disney.disneyplus"),
        "hulu" to listOf("com.hulu.livingroomplus"),
        "max" to listOf("com.wbd.stream", "com.hbo.hbonow"),
        "hbo" to listOf("com.wbd.stream", "com.hbo.hbonow"),
        "hbomax" to listOf("com.wbd.stream", "com.hbo.hbonow"),
        "spotify" to listOf("com.spotify.tv.android"),
        "appletv" to listOf("com.apple.atve.androidtv.appletv"),
        "plex" to listOf("com.plexapp.android"),
        "peacock" to listOf("com.peacocktv.peacockandroid"),
        "paramount" to listOf("com.cbs.ott"),
        "paramountplus" to listOf("com.cbs.ott"),
        "tubi" to listOf("com.tubitv"),
        "plutotv" to listOf("tv.pluto.android"),
        "pluto" to listOf("tv.pluto.android"),
        "playstore" to listOf("com.android.vending"),
        "googleplay" to listOf("com.android.vending")
    )

    /** Apps that show up on the TV home screen (plus phone-style launcher apps), sorted by name. */
    fun installed(ctx: Context): List<AppEntry> {
        val pm = ctx.packageManager
        val found = LinkedHashMap<String, AppEntry>()
        val categories = listOf(Intent.CATEGORY_LEANBACK_LAUNCHER, Intent.CATEGORY_LAUNCHER)
        for (category in categories) {
            val intent = Intent(Intent.ACTION_MAIN).addCategory(category)
            val infos = try {
                pm.queryIntentActivities(intent, 0)
            } catch (e: Exception) {
                emptyList()
            }
            for (info in infos) {
                val pkg = info.activityInfo?.packageName ?: continue
                if (pkg == ctx.packageName || found.containsKey(pkg)) continue
                val label = try {
                    info.loadLabel(pm).toString()
                } catch (e: Exception) {
                    pkg
                }
                found[pkg] = AppEntry(label.trim().ifEmpty { pkg }, pkg)
            }
        }
        return found.values.sortedBy { it.label.lowercase() }
    }

    fun launchIntent(ctx: Context, pkg: String): Intent? {
        val pm = ctx.packageManager
        val intent = pm.getLeanbackLaunchIntentForPackage(pkg) ?: pm.getLaunchIntentForPackage(pkg) ?: return null
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return intent
    }

    /** Lowercase letters and digits only, in any script: "Prime Video!" becomes "primevideo". */
    fun normalize(s: String): String {
        val sb = StringBuilder()
        for (ch in s.lowercase()) {
            if (Character.isLetterOrDigit(ch)) sb.append(ch)
        }
        return sb.toString()
    }

    /** Best match for a spoken app name, or null when nothing is close enough. */
    fun find(query: String, apps: List<AppEntry>): AppEntry? {
        val q = normalize(query)
        if (q.isEmpty()) return null
        // People often say "the Netflix app". Try the name both with and without that last word.
        val shorter = if (q.endsWith("app") && q.length > 5) q.substring(0, q.length - 3) else null

        var best: AppEntry? = null
        var bestScore = 0
        for (app in apps) {
            var score = score(q, app)
            if (shorter != null) score = maxOf(score, score(shorter, app) - 1)
            if (score > bestScore || (score == bestScore && score > 0 && best != null && app.label.length < best.label.length)) {
                best = app
                bestScore = score
            }
        }
        return if (bestScore > 0) best else null
    }

    private fun score(q: String, app: AppEntry): Int {
        val label = normalize(app.label)
        if (label == q) return 100
        val aliasPackages = ALIASES[q]
        if (aliasPackages != null && aliasPackages.contains(app.pkg)) return 95
        if (label.isEmpty()) return 0
        if (q.length >= 3 && label.startsWith(q)) return 80
        if (label.length >= 3 && q.startsWith(label)) return 75
        if (q.length >= 4 && label.contains(q)) return 60
        if (label.length >= 4 && q.contains(label)) return 55
        if (q.length >= 4 && normalize(app.pkg).contains(q)) return 50
        val allowed = if (q.length >= 8) 2 else if (q.length >= 5) 1 else 0
        if (allowed > 0 && editDistance(q, label) <= allowed) return 40
        return 0
    }

    fun editDistance(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        var previous = IntArray(b.length + 1) { it }
        var current = IntArray(b.length + 1)
        for (i in 1..a.length) {
            current[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                current[j] = minOf(previous[j] + 1, current[j - 1] + 1, previous[j - 1] + cost)
            }
            val swap = previous
            previous = current
            current = swap
        }
        return previous[b.length]
    }
}
