package dev.tvdive

import java.util.Base64
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/**
 * Saves files into a GitHub repo through GitHub's own API ("create or update file contents").
 * This is how reports leave the box: into a private repo, with a token that may only write to that repo.
 * The parts that build and read text are pure, so they can be unit tested.
 */
object GitHubFiles {
    const val API = "https://api.github.com"
    private val REPO = Regex("[A-Za-z0-9][A-Za-z0-9-]{0,38}/[A-Za-z0-9._-]{1,100}")

    class Result(val ok: Boolean, val code: Int, val note: String)

    /** True for "owner/name". */
    fun validRepo(repo: String): Boolean = REPO.matches(repo)

    /** Accepts what people paste: a full address, a slash at the end, or ".git". */
    fun cleanRepo(raw: String): String {
        var s = raw.trim()
        for (prefix in listOf("https://", "http://", "www.", "github.com/")) s = s.removePrefix(prefix)
        return s.trimEnd('/').removeSuffix(".git")
    }

    fun url(api: String, repo: String, path: String): String = api.trimEnd('/') + "/repos/" + repo + "/contents/" + path

    fun body(message: String, bytes: ByteArray): String =
        JSONObject().put("message", message).put("content", Base64.getEncoder().encodeToString(bytes)).toString()

    /**
     * GitHub turns a file down when it is already there and the request did not say which version it replaces.
     * For a report that is as good as saved: it got there on an earlier try whose answer was lost.
     */
    fun alreadyThere(code: Int, body: String): Boolean = code == 422 && body.contains("sha")

    /**
     * True when GitHub's answer is about the one file that was sent, not about the token, the repo or
     * the connection. Then other files may still get through.
     */
    fun aboutThisFile(code: Int): Boolean = code == 400 || code == 409 || code == 413 || code == 422

    /** GitHub's answer in plain words, for the phone page. */
    fun explain(code: Int, body: String, repo: String): String {
        val message = try {
            JSONObject(body).optString("message", "")
        } catch (e: Exception) {
            ""
        }
        val said = message.replace('\n', ' ').take(160)
        return when {
            code == 401 -> "GitHub did not accept the token. It may be mistyped, or it has expired."
            code == 403 && said.contains("rate limit", ignoreCase = true) ->
                "GitHub is holding requests back for a while. TV Dive will try again later."
            code == 403 -> "The token may not write to $repo. Give it the permission Contents: Read and write."
            code == 404 ->
                "GitHub cannot find the repo $repo with this token. Check the name, and that the token was given access to this repo."
            said.contains("repository is empty", ignoreCase = true) ->
                "The repo $repo is completely empty. Add a README to it on GitHub, then try again."
            code == 409 -> "GitHub was busy with another change. TV Dive will try again."
            else -> "GitHub answered " + code + (if (said.isEmpty()) "." else ": $said")
        }
    }

    /** Saves one new file. Blocking. Never throws. */
    fun put(http: OkHttpClient, api: String, repo: String, token: String, path: String, bytes: ByteArray, message: String): Result {
        var last = Result(false, 0, "not tried")
        // A second try covers the case where GitHub was in the middle of the commit before this one.
        for (attempt in 0 until 2) {
            last = putOnce(http, api, repo, token, path, bytes, message)
            if (last.ok || last.code != 409) return last
            Thread.sleep(1500)
        }
        return last
    }

    private fun putOnce(http: OkHttpClient, api: String, repo: String, token: String, path: String, bytes: ByteArray, message: String): Result {
        return try {
            val request = Request.Builder()
                .url(url(api, repo, path))
                .header("Authorization", "Bearer $token")
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", "2022-11-28")
                .header("User-Agent", "tv-dive")
                .put(body(message, bytes).toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
            http.newCall(request).execute().use { response ->
                val text = response.body?.string() ?: ""
                when {
                    response.isSuccessful -> Result(true, response.code, "saved")
                    alreadyThere(response.code, text) -> Result(true, response.code, "already there")
                    else -> Result(false, response.code, explain(response.code, text, repo))
                }
            }
        } catch (e: Exception) {
            Result(false, 0, "GitHub could not be reached: " + (e.message ?: e.javaClass.simpleName))
        }
    }
}
