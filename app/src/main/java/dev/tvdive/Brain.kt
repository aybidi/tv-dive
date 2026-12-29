package dev.tvdive

import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/** One thing Claude decided to do on the TV. */
class ToolCall(val name: String, val input: JSONObject)

/** Claude's reply: actions to run, or text to show when there are none. */
class BrainResult(val calls: List<ToolCall>, val text: String)

class BrainException(message: String) : Exception(message)

/** Builds requests for the Claude API and reads its replies. Pure, so it can be unit tested. */
object BrainProtocol {
    const val URL = "https://api.anthropic.com/v1/messages"
    const val VERSION_CURRENT = "2026-10-21"
    const val VERSION_OLDER = "2023-06-01"

    fun systemPrompt(apps: List<String>, recent: List<String>, now: String): String {
        val sb = StringBuilder()
        sb.append(
            """
            You are TV Dive, the voice control for a Google TV box plugged into the user's TV at home.
            The user pressed a button on the remote and spoke. You receive a machine transcript of what they said. They speak Urdu, English, or a mix of both, so the transcript may be in Urdu script, in Roman Urdu or in English, and it may contain recognition mistakes. Work out what they most likely meant.

            How to reply:
            - Reply only by calling tools. Never write text outside a tool call, and never explain your reasoning. Anything outside a tool call is thrown away.
            - If they want something done on the TV, call the right tool. You may call several tools when the request has several parts, in the order they should happen.
            - If they ask a question or want to know something, call say with the answer: at most three short sentences, in the language they used. Write Urdu in Urdu script. No markdown, no lists.
            - If these tools cannot do what they asked (for example choosing a profile, or moving around inside an app), call say and tell them so in one short sentence. You cannot see the screen.
            - If you cannot tell what they want, call say with one short sentence that suggests how to say it.

            Choosing a tool:
            - They name one thing to watch or listen to ("... laga do", "... chalao", "play ..."): use play_youtube. That covers a song, a naat, a recitation, an episode, a news channel and so on. For a TV channel, or anything they want to watch live, set live to true.
            - They ask to see, show or find videos, in the plural or about a topic, person or channel ("... ki videos dekhao", "show me videos of ...", "... dhundo", "search ..."): use search_youtube, so they can choose from the results themselves. When you are unsure whether to play one video or show results, show results.
            - A film or series from a paid service such as Netflix, Prime Video or Disney+: use find_title, so the TV shows which app has it.
            - "Open ..." an app: use open_app, with the app's name exactly as written in the installed list when it is there.
            - Pause, resume, next, back, rewind, stop: use media. Louder, quieter, mute: use volume.
            - Write search queries the way a person would type them into YouTube. Channel and show names usually work best in English or Roman Urdu.
            """.trimIndent()
        )
        sb.append("\n\nApps installed on this TV: ")
        sb.append(if (apps.isEmpty()) "(unknown)" else apps.take(80).joinToString(", "))
        if (recent.isNotEmpty()) {
            sb.append("\n\nEarlier commands in this sitting, oldest first:\n")
            for (line in recent) sb.append("- ").append(line).append('\n')
        }
        sb.append("\n\nLocal time on the TV: ").append(now)
        return sb.toString()
    }

    fun tools(): JSONArray {
        val tools = JSONArray()
        tools.put(
            tool(
                "open_app",
                "Open an app that is installed on the TV.",
                JSONObject().put("app", string("The app's name, exactly as in the installed list when it is there.")),
                listOf("app")
            )
        )
        tools.put(
            tool(
                "play_youtube",
                "Find one thing on YouTube and start playing the best match straight away. Use when they ask to play or " +
                    "put on something specific: a song, a naat, a recitation, an episode, or a TV channel that streams on YouTube.",
                JSONObject()
                    .put("query", string("What to search for, as a person would type it into YouTube."))
                    .put(
                        "live",
                        JSONObject().put("type", "boolean")
                            .put("description", "True when they want a live stream, such as a live news channel or a live match.")
                    ),
                listOf("query")
            )
        )
        tools.put(
            tool(
                "search_youtube",
                "Open YouTube's search results so the user can pick with the remote. Use when they ask to see, show, find " +
                    "or search videos (for example \"... ki videos dekhao\"), when they name a topic, person or channel rather " +
                    "than one video, or when the request is too vague to choose one video.",
                JSONObject().put("query", string("What to search for.")),
                listOf("query")
            )
        )
        tools.put(
            tool(
                "find_title",
                "Look up a film or series with the TV's own search, which shows the apps that have it. " +
                    "Use for titles on Netflix, Prime Video, Disney+ and similar services.",
                JSONObject().put("title", string("The film or series name, in English when it has an English name.")),
                listOf("title")
            )
        )
        tools.put(
            tool(
                "media",
                "Control whatever is playing right now.",
                JSONObject().put(
                    "action",
                    JSONObject().put("type", "string")
                        .put("enum", JSONArray(listOf("play", "pause", "toggle", "next", "previous", "rewind", "fast_forward", "stop")))
                ),
                listOf("action")
            )
        )
        tools.put(
            tool(
                "volume",
                "Change the volume or mute the sound.",
                JSONObject()
                    .put(
                        "action",
                        JSONObject().put("type", "string").put("enum", JSONArray(listOf("up", "down", "mute", "unmute")))
                    )
                    .put(
                        "steps",
                        JSONObject().put("type", "integer")
                            .put("description", "How many steps for up or down, 1 to 10. Use 2 for a little and 5 for a lot.")
                    ),
                listOf("action")
            )
        )
        tools.put(tool("go_home", "Go to the TV's home screen.", JSONObject(), emptyList()))
        tools.put(
            tool(
                SAY,
                "Show a short message on the TV for the user to read. This is the only way to talk to the user: " +
                    "use it to answer a question, or to say briefly that something cannot be done.",
                JSONObject().put("text", string("The words to show. At most three short sentences, in the user's language.")),
                listOf("text")
            )
        )
        return tools
    }

    /** The tool Claude uses to put words on the screen. Its text is shown, never run as an action. */
    const val SAY = "say"

    private fun string(description: String): JSONObject =
        JSONObject().put("type", "string").put("description", description)

    private fun tool(name: String, description: String, properties: JSONObject, required: List<String>): JSONObject {
        val schema = JSONObject().put("type", "object").put("properties", properties)
        if (required.isNotEmpty()) schema.put("required", JSONArray(required))
        return JSONObject().put("name", name).put("description", description).put("input_schema", schema)
    }

    /**
     * [withExtras] adds the settings that keep replies fast (no extended thinking on Haiku, low effort elsewhere).
     * If the API rejects them, the caller retries without.
     */
    fun requestBody(model: String, system: String, userText: String, withExtras: Boolean): JSONObject {
        val haiku = model.contains("haiku")
        val body = JSONObject()
        body.put("model", model)
        body.put("max_tokens", if (haiku) 700 else 2000)
        body.put("system", system)
        body.put("tools", tools())
        body.put(
            "messages",
            JSONArray().put(JSONObject().put("role", "user").put("content", "Transcript of what was said:\n$userText"))
        )
        if (withExtras) {
            if (haiku) {
                body.put("thinking", JSONObject().put("type", "disabled"))
                // With thinking off, the reply can be forced to be tool calls only, so no stray text reaches the TV.
                body.put("tool_choice", JSONObject().put("type", "any"))
            } else {
                body.put("output_config", JSONObject().put("effort", "low"))
            }
        }
        return body
    }

    fun parseResponse(json: String): BrainResult {
        val root = try {
            JSONObject(json)
        } catch (e: Exception) {
            throw BrainException("Claude sent a reply that could not be read.")
        }
        val content = root.optJSONArray("content") ?: JSONArray()
        val calls = ArrayList<ToolCall>()
        val said = ArrayList<String>()
        val loose = StringBuilder()
        for (i in 0 until content.length()) {
            val block = content.optJSONObject(i) ?: continue
            when (block.optString("type", "")) {
                "text" -> loose.append(block.optString("text", ""))
                "tool_use" -> {
                    val name = block.optString("name", "")
                    val input = block.optJSONObject("input") ?: JSONObject()
                    if (name == SAY) {
                        val words = input.optString("text", "").trim()
                        if (words.isNotEmpty()) said.add(words)
                    } else if (name.isNotEmpty()) {
                        calls.add(ToolCall(name, input))
                    }
                }
            }
        }
        // Words meant for the screen come through the say tool. Text outside tool calls is usually the
        // model thinking aloud, so it is only used when there is nothing else, and then only its last paragraph.
        val text = if (said.isNotEmpty()) said.joinToString(" ") else lastParagraph(loose.toString())
        return BrainResult(calls, text)
    }

    fun lastParagraph(text: String): String {
        val paragraphs = text.trim().split(Regex("\\n\\s*\\n")).map { it.trim() }.filter { it.isNotEmpty() }
        return paragraphs.lastOrNull() ?: ""
    }

    /*
     * The request can be sent in four styles, from the newest to the most conservative:
     *   0: Authorization header, current API version, with the speed settings
     *   1: the same without the speed settings
     *   2: x-api-key header, older API version, with the speed settings
     *   3: the same without the speed settings
     * A style that fails with "bad request" or "not signed in" hands over to a later one.
     */
    fun attemptUsesBearer(attempt: Int): Boolean = attempt <= 1

    fun attemptHasExtras(attempt: Int): Boolean = attempt == 0 || attempt == 2

    /** Which style to try after [attempt] failed with HTTP [code], or null to give up. */
    fun nextAttempt(attempt: Int, code: Int): Int? = when {
        code == 401 || code == 403 -> if (attempt <= 1) 2 else null
        code == 400 -> if (attempt < 3) attempt + 1 else null
        else -> null
    }

    /** What the API itself said went wrong, or "" when the reply is not in its usual error format. */
    fun errorDetail(body: String): String = try {
        val error = JSONObject(body).optJSONObject("error")
        if (error == null) "" else (error.optString("type", "") + ": " + error.optString("message", "")).take(260)
    } catch (e: Exception) {
        ""
    }

    /** A short, plain message for the TV screen. Never includes the key. */
    fun errorMessage(code: Int, body: String, model: String): String {
        val detail = try {
            JSONObject(body).optJSONObject("error")?.optString("message", "") ?: ""
        } catch (e: Exception) {
            ""
        }.take(220)
        return when {
            code == 401 || code == 403 -> "Claude did not accept the API key. Check it on the setup page."
            code == 404 -> "Claude does not know the model \"$model\". Pick another one on the setup page."
            code == 429 -> "This Claude key is being used too fast or is out of credit. $detail".trim()
            code == 400 -> "Claude rejected the request. $detail".trim()
            code >= 500 -> "Claude is having trouble right now ($code). Try again in a moment."
            else -> "Claude error $code. $detail".trim()
        }
    }
}

/** Sends the spoken command to Claude and returns what to do. Blocking: call it off the main thread. */
class Brain(http: OkHttpClient, private val key: () -> String, private val model: () -> String) {
    private val client: OkHttpClient = http.newBuilder().callTimeout(30, TimeUnit.SECONDS).build()

    fun ask(userText: String, apps: List<String>, recent: List<String>): BrainResult {
        val apiKey = key()
        if (apiKey.isEmpty()) throw BrainException("The Claude key is missing. Add it on the setup page.")
        val modelName = model()
        val now = SimpleDateFormat("EEEE d MMMM yyyy, h:mm a", Locale.US).format(Date())
        val system = BrainProtocol.systemPrompt(apps, recent, now)

        var attempt = remembered
        var message = "Claude could not be reached."
        while (true) {
            val body = BrainProtocol.requestBody(modelName, system, userText, BrainProtocol.attemptHasExtras(attempt))
            val started = System.currentTimeMillis()
            val code: Int
            val text: String
            try {
                val reply = post(apiKey, BrainProtocol.attemptUsesBearer(attempt), body.toString())
                code = reply.first
                text = reply.second
            } catch (e: IOException) {
                AppLog.add("claude", "network error: " + e.message)
                throw BrainException("Could not reach Claude. Check the internet connection.")
            }
            AppLog.add(
                "claude",
                "HTTP " + code + " in " + (System.currentTimeMillis() - started) + " ms, model=" + modelName + ", style " + attempt
            )
            if (code == 200) {
                remembered = attempt
                return BrainProtocol.parseResponse(text)
            }
            message = BrainProtocol.errorMessage(code, text, modelName)
            AppLog.add("claude", "the API said: " + BrainProtocol.errorDetail(text).ifEmpty { text.take(200) })
            attempt = BrainProtocol.nextAttempt(attempt, code) ?: break
        }
        throw BrainException(message)
    }

    private fun post(apiKey: String, bearer: Boolean, json: String): Pair<Int, String> {
        val builder = Request.Builder().url(BrainProtocol.URL)
        if (bearer) {
            builder.header("Authorization", "Bearer $apiKey").header("anthropic-version", BrainProtocol.VERSION_CURRENT)
        } else {
            builder.header("x-api-key", apiKey).header("anthropic-version", BrainProtocol.VERSION_OLDER)
        }
        builder.post(json.toRequestBody(JSON))
        client.newCall(builder.build()).execute().use { response ->
            return Pair(response.code, response.body?.string() ?: "")
        }
    }

    companion object {
        private val JSON = "application/json".toMediaType()

        /** The request style that worked last time, so later commands skip the trial and error. */
        @Volatile
        private var remembered: Int = 0
    }
}
