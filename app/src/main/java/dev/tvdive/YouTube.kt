package dev.tvdive

import android.content.Context
import android.content.Intent
import android.net.Uri
import java.io.IOException
import java.net.URLEncoder
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

class YtVideo(val id: String, val title: String, val channel: String, val live: Boolean)

/** Pure parsing of YouTube search data. No Android or network code, so it can be unit tested. */
object YouTubeParse {
    /** Collects every video in a YouTube search response, in page order. */
    fun parseResults(json: String): List<YtVideo> {
        val root = try {
            JSONTokener(json).nextValue()
        } catch (e: Exception) {
            return emptyList()
        }
        val out = ArrayList<YtVideo>()
        val seen = HashSet<String>()
        walk(root, out, seen, 0)
        return out
    }

    private fun walk(node: Any?, out: MutableList<YtVideo>, seen: MutableSet<String>, depth: Int) {
        if (depth > 40 || out.size >= 30) return
        if (node is JSONObject) {
            val video = node.optJSONObject("videoRenderer")
            if (video != null) {
                val parsed = toVideo(video)
                if (parsed != null && seen.add(parsed.id)) out.add(parsed)
            }
            val keys = node.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                if (key == "videoRenderer") continue
                walk(node.opt(key), out, seen, depth + 1)
            }
        } else if (node is JSONArray) {
            for (i in 0 until node.length()) walk(node.opt(i), out, seen, depth + 1)
        }
    }

    private fun toVideo(v: JSONObject): YtVideo? {
        val id = v.optString("videoId", "")
        if (!isVideoId(id)) return null
        val title = text(v.optJSONObject("title"))
        val channel = text(v.optJSONObject("ownerText")).ifEmpty { text(v.optJSONObject("longBylineText")) }
        return YtVideo(id, title, channel, isLive(v))
    }

    /** YouTube writes text either as {"simpleText": ...} or as {"runs": [{"text": ...}, ...]}. */
    private fun text(o: JSONObject?): String {
        if (o == null) return ""
        val simple = o.optString("simpleText", "")
        if (simple.isNotEmpty()) return simple
        val runs = o.optJSONArray("runs") ?: return ""
        val sb = StringBuilder()
        for (i in 0 until runs.length()) sb.append(runs.optJSONObject(i)?.optString("text", "") ?: "")
        return sb.toString()
    }

    private fun isLive(v: JSONObject): Boolean {
        val badges = v.optJSONArray("badges")
        if (badges != null) {
            for (i in 0 until badges.length()) {
                val badge = badges.optJSONObject(i)?.optJSONObject("metadataBadgeRenderer") ?: continue
                if (badge.optString("style", "").contains("LIVE")) return true
                if (badge.optString("label", "").equals("LIVE", ignoreCase = true)) return true
            }
        }
        val overlays = v.optJSONArray("thumbnailOverlays")
        if (overlays != null) {
            for (i in 0 until overlays.length()) {
                val status = overlays.optJSONObject(i)?.optJSONObject("thumbnailOverlayTimeStatusRenderer") ?: continue
                if (status.optString("style", "") == "LIVE") return true
            }
        }
        return false
    }

    fun isVideoId(id: String): Boolean {
        if (id.length != 11) return false
        for (ch in id) {
            val ok = (ch in 'a'..'z') || (ch in 'A'..'Z') || (ch in '0'..'9') || ch == '-' || ch == '_'
            if (!ok) return false
        }
        return true
    }

    /** Pulls the embedded data object out of a youtube.com results page. */
    fun extractInitialData(html: String): String? {
        val markers = listOf("var ytInitialData = ", "window[\"ytInitialData\"] = ", "ytInitialData = ")
        for (marker in markers) {
            val at = html.indexOf(marker)
            if (at < 0) continue
            val start = html.indexOf('{', at + marker.length - 1)
            if (start < 0) continue
            val end = matchingBrace(html, start)
            if (end > start) return html.substring(start, end + 1)
        }
        return null
    }

    /** Index of the brace that closes the one at [start], skipping braces inside strings. */
    private fun matchingBrace(s: String, start: Int): Int {
        var depth = 0
        var inString = false
        var i = start
        while (i < s.length) {
            val ch = s[i]
            if (inString) {
                if (ch == '\\') i++ else if (ch == '"') inString = false
            } else {
                if (ch == '"') inString = true
                else if (ch == '{') depth++
                else if (ch == '}') {
                    depth--
                    if (depth == 0) return i
                }
            }
            i++
        }
        return -1
    }

    /** First live video when a live stream was asked for, otherwise the top result. */
    fun pick(results: List<YtVideo>, wantLive: Boolean): YtVideo? {
        if (results.isEmpty()) return null
        if (wantLive) {
            val live = results.firstOrNull { it.live }
            if (live != null) return live
        }
        return results[0]
    }
}

/** Looks up videos without an API key and builds the links that open the YouTube app on the TV. */
object YouTube {
    const val TV_PACKAGE = "com.google.android.youtube.tv"

    private const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    private const val CLIENT_VERSION = "2.20250108.01.00"

    // YouTube's own filter codes for the search page.
    private const val FILTER_VIDEOS = "EgIQAQ=="
    private const val FILTER_LIVE = "EgJAAQ=="

    /** Searches YouTube. Tries the data endpoint first, then the normal results page. */
    fun search(http: OkHttpClient, query: String, liveOnly: Boolean): List<YtVideo> {
        var problem: Exception? = null
        try {
            val viaApi = YouTubeParse.parseResults(fetchApi(http, query, liveOnly))
            if (viaApi.isNotEmpty()) return viaApi
            AppLog.add("youtube", "data endpoint gave no videos, trying the results page")
        } catch (e: Exception) {
            problem = e
            AppLog.add("youtube", "data endpoint failed: " + e.message)
        }
        try {
            val html = fetchPage(http, query, liveOnly)
            val data = YouTubeParse.extractInitialData(html)
            if (data == null) {
                AppLog.add("youtube", "results page had no data block (" + html.length + " chars)")
                return emptyList()
            }
            return YouTubeParse.parseResults(data)
        } catch (e: Exception) {
            AppLog.add("youtube", "results page failed: " + e.message)
            throw IOException("YouTube search failed: " + (problem?.message ?: e.message))
        }
    }

    private fun fetchApi(http: OkHttpClient, query: String, liveOnly: Boolean): String {
        val client = JSONObject()
            .put("clientName", "WEB")
            .put("clientVersion", CLIENT_VERSION)
            .put("hl", "en")
            .put("gl", "US")
        val body = JSONObject()
            .put("context", JSONObject().put("client", client))
            .put("query", query)
            .put("params", if (liveOnly) FILTER_LIVE else FILTER_VIDEOS)
        val request = Request.Builder()
            .url("https://www.youtube.com/youtubei/v1/search?prettyPrint=false")
            .header("User-Agent", USER_AGENT)
            .header("Accept-Language", "en-US,en;q=0.9")
            .header("Origin", "https://www.youtube.com")
            .header("X-YouTube-Client-Name", "1")
            .header("X-YouTube-Client-Version", CLIENT_VERSION)
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()
        http.newCall(request).execute().use { response ->
            val text = response.body?.string() ?: ""
            if (!response.isSuccessful) throw IOException("HTTP " + response.code)
            return text
        }
    }

    private fun fetchPage(http: OkHttpClient, query: String, liveOnly: Boolean): String {
        val request = Request.Builder()
            .url(resultsUrl(query, if (liveOnly) FILTER_LIVE else FILTER_VIDEOS))
            .header("User-Agent", USER_AGENT)
            .header("Accept-Language", "en-US,en;q=0.9")
            .header("Cookie", "SOCS=CAI; CONSENT=YES+1")
            .get()
            .build()
        http.newCall(request).execute().use { response ->
            val text = response.body?.string() ?: ""
            if (!response.isSuccessful) throw IOException("HTTP " + response.code)
            return text
        }
    }

    fun resultsUrl(query: String, filter: String?): String {
        val base = "https://www.youtube.com/results?search_query=" + URLEncoder.encode(query, "UTF-8")
        return if (filter == null) base else base + "&sp=" + URLEncoder.encode(filter, "UTF-8")
    }

    fun watchUrl(id: String): String = "https://www.youtube.com/watch?v=$id"

    fun isInstalled(ctx: Context): Boolean = try {
        ctx.packageManager.getPackageInfo(TV_PACKAGE, 0)
        true
    } catch (e: Exception) {
        false
    }

    /** Opens [url] in the YouTube TV app when it is installed, otherwise in whatever can show it. */
    fun viewIntent(ctx: Context, url: String): Intent {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
        if (isInstalled(ctx)) intent.setPackage(TV_PACKAGE)
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return intent
    }
}
