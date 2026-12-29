package dev.tvdive

import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Talks to the real services. Skipped unless LIVE_TESTS=1, so a normal build never depends on the network.
 * The last two tests also need real keys in ANTHROPIC_API_KEY and SONIOX_API_KEY.
 */
class LiveNetworkTest {
    private fun live(): Boolean = System.getenv("LIVE_TESTS") == "1"

    @Test
    fun youtubeSearchFindsVideos() {
        assumeTrue(live())
        val http = OkHttpClient()
        val searches = listOf(Pair("ARY News live", true), Pair("coke studio pasoori", false))
        for ((query, liveOnly) in searches) {
            val videos = YouTube.search(http, query, liveOnly)
            println("YouTube \"$query\" liveOnly=$liveOnly -> " + videos.size + " videos")
            for (video in videos.take(5)) {
                println("  " + video.id + " live=" + video.live + " | " + video.title + " | " + video.channel)
            }
            assertTrue(videos.isNotEmpty())
        }
    }

    @Test
    fun sonioxTurnsDownAMadeUpKey() {
        assumeTrue(live())
        val result = KeyCheck.soniox(OkHttpClient(), "made-up-key-for-testing", Prefs.DEFAULT_SONIOX_MODEL, listOf("ur", "en"))
        println("Soniox with a made-up key -> $result")
        println(AppLog.dump())
        assertTrue(result.startsWith("Soniox problem"))
    }

    @Test
    fun claudeTurnsDownAMadeUpKey() {
        assumeTrue(live())
        val brain = Brain(OkHttpClient(), { "sk-ant-made-up-key-for-testing" }, { Prefs.DEFAULT_CLAUDE_MODEL })
        val result = KeyCheck.claude(brain)
        println("Claude with a made-up key -> $result")
        println(AppLog.dump())
        assertTrue(result.contains("API key"))
    }

    @Test
    fun claudeUnderstandsSpokenCommands() {
        assumeTrue(live())
        val key = System.getenv("ANTHROPIC_API_KEY") ?: ""
        assumeTrue(key.isNotEmpty())
        val brain = Brain(OkHttpClient(), { key }, { Prefs.DEFAULT_CLAUDE_MODEL })
        val apps = listOf("Downloader", "Netflix", "Prime Video", "YouTube")
        val expected = listOf(
            Pair("یوٹیوب کھولو", "open_app"),
            Pair("ARY News laga do", "play_youtube"),
            Pair("dar e nijaat ki videos dekhao", "search_youtube"),
            Pair("awaz thori kam karo", "volume"),
            Pair("pause", "media"),
            Pair("Netflix pe Stranger Things chalao", "find_title"),
            Pair("aaj kya din hai?", "")
        )
        for ((said, tool) in expected) {
            val result = brain.ask(said, apps, emptyList())
            println(said + " -> " + result.calls.joinToString("; ") { it.name + " " + it.input } + " | " + result.text)
            assertEquals(tool, result.calls.firstOrNull()?.name ?: "")
        }
    }

    @Test
    fun claudeLeavesANoteOnlyWhenAskedToTellSomeone() {
        assumeTrue(live())
        val key = System.getenv("ANTHROPIC_API_KEY") ?: ""
        assumeTrue(key.isNotEmpty())
        val brain = Brain(OkHttpClient(), { key }, { Prefs.DEFAULT_CLAUDE_MODEL })
        val system = BrainProtocol.systemPrompt(listOf("Netflix", "YouTube"), emptyList(), BrainProtocol.now(), null, "", emptyList(), "Abdullah")
        val tools = BrainProtocol.tools(false, "Abdullah")
        val expected = listOf(
            Pair("Abdullah ko batao yeh theek kaam nahi kar raha", BrainProtocol.NOTE),
            Pair("عبداللہ کو بتاؤ کہ یہ میری بات نہیں سمجھ رہا", BrainProtocol.NOTE),
            Pair("tell Abdullah the TV thing keeps opening the wrong app", BrainProtocol.NOTE),
            Pair("YouTube kholo", "open_app"),
            Pair("awaz thori kam karo", "volume"),
            Pair("ARY News laga do", "play_youtube")
        )
        val failures = ArrayList<String>()
        for ((said, tool) in expected) {
            val result = brain.send(system, BrainProtocol.firstMessages(said), tools)
            val called = result.calls.map { it.name }
            println(said + " -> " + result.calls.joinToString("; ") { it.name + " " + it.input } + " | " + result.text)
            if (called.firstOrNull() != tool) failures.add("\"$said\" called $called, wanted $tool")
        }
        // A plain complaint is something to fix or to ask about, never a note.
        val complaint = brain.send(system, BrainProtocol.firstMessages("yeh video nahi chal rahi"), tools)
        println("yeh video nahi chal rahi -> " + complaint.calls.joinToString("; ") { it.name } + " | " + complaint.text)
        if (complaint.calls.any { it.name == BrainProtocol.NOTE }) failures.add("a plain complaint was turned into a note")
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }

    @Test
    fun claudeChoosesSomethingSpecificForAnOpenEndedRequest() {
        assumeTrue(live())
        val key = System.getenv("ANTHROPIC_API_KEY") ?: ""
        assumeTrue(key.isNotEmpty())
        val notes = "Abdullah: new travel destinations, new dishes to cook"
        val system = BrainProtocol.systemPrompt(listOf("Netflix", "YouTube"), emptyList(), BrainProtocol.now(), null, notes)
        val failures = ArrayList<String>()
        for (model in listOf(Prefs.DEFAULT_CLAUDE_MODEL, "claude-sonnet-5-6")) {
            val brain = Brain(OkHttpClient(), { key }, { model })
            for (said in listOf("mujhe youtube par koi nayab kisam ki videos dekhao", "مجھے یوٹیوب پر کوئی نایاب قسم کی ویڈیوز دکھاؤ")) {
                val reply = brain.send(system, BrainProtocol.firstMessages(said), BrainProtocol.tools())
                val call = reply.calls.firstOrNull()
                val query = call?.input?.optString("query", "") ?: ""
                println(model + " | " + said + " -> " + (call?.name ?: "words: " + reply.text) + " \"" + query + "\"")
                val literal = listOf("nayab", "نایاب", "rare", "unusual", "unique").any { query.lowercase().contains(it) }
                if (call?.name != "search_youtube" || query.isBlank() || literal) failures.add("$model: \"$query\"")
            }
        }
        assertEquals(emptyList<String>(), failures)
    }

    /**
     * A made-up "Who's watching?" screen. Like the real YouTube app, it gives no readable labels,
     * so the only way to find Abdullah is to read the picture.
     */
    private class ProfilePicker : ToolRunner {
        private val names = listOf("Ammi", "Abbu", "Abdullah", "Bhai")
        private var highlight = 0
        var chosen: String? = null
        val log = ArrayList<String>()

        override fun continues(name: String): Boolean = name == BrainProtocol.LOOK || name == BrainProtocol.PRESS

        override fun describe(call: ToolCall): String = call.name

        override fun run(call: ToolCall): ToolOutcome {
            log.add(call.name + " " + call.input)
            when (call.name) {
                BrainProtocol.LOOK -> Unit
                BrainProtocol.PRESS -> {
                    val buttons = call.input.optJSONArray("buttons") ?: org.json.JSONArray()
                    for (i in 0 until buttons.length()) {
                        if (chosen != null) break
                        when (buttons.optString(i)) {
                            "right" -> highlight = minOf(highlight + 1, names.size - 1)
                            "left" -> highlight = maxOf(highlight - 1, 0)
                            "ok" -> chosen = names[highlight]
                        }
                    }
                }
                else -> return ToolOutcome("failed: that tool is not part of this test")
            }
            val text = "App on screen: YouTube (com.google.android.youtube.tv)\n" +
                "The box cannot read any labels in this app, so go by the picture."
            return ToolOutcome(text, picture())
        }

        /** The pictures are drawn by ci/make_test_screens.py and kept with the tests. */
        private fun picture(): ByteArray {
            val name = if (chosen != null) "home.jpg" else "picker_$highlight.jpg"
            val stream = javaClass.getResourceAsStream("/screens/$name") ?: throw IllegalStateException("missing test picture $name")
            return stream.use { it.readBytes() }
        }
    }

    @Test
    fun claudeCanPickAProfileFromAPicture() {
        assumeTrue(live())
        val key = System.getenv("ANTHROPIC_API_KEY") ?: ""
        assumeTrue(key.isNotEmpty())
        val failures = ArrayList<String>()
        for (model in listOf(Prefs.DEFAULT_CLAUDE_MODEL, "claude-sonnet-5-6")) {
            val brain = Brain(OkHttpClient(), { key }, { model })
            val screen = ProfilePicker()
            val system = BrainProtocol.systemPrompt(
                listOf("Netflix", "YouTube"), emptyList(), BrainProtocol.now(), "YouTube (com.google.android.youtube.tv)"
            )
            val outcome = try {
                val firstLook = screen.run(ToolCall(BrainProtocol.LOOK, org.json.JSONObject()))
                AgentLoop(brain, screen).run(system, BrainProtocol.tools(true), "Abdullah ki profile pe jao", { false }, { true }, firstLook) { }
            } catch (e: Exception) {
                println("$model -> " + e.message)
                println(AppLog.dump())
                null
            }
            println(model + " -> " + (outcome?.javaClass?.simpleName ?: "error") + ", chose " + screen.chosen + ", steps: " + screen.log)
            if (screen.chosen != "Abdullah") failures.add(model + " chose " + screen.chosen)
        }
        assertEquals(emptyList<String>(), failures)
    }

    @Test
    fun sonioxAcceptsARealKey() {
        assumeTrue(live())
        val key = System.getenv("SONIOX_API_KEY") ?: ""
        assumeTrue(key.isNotEmpty())
        val result = KeyCheck.soniox(OkHttpClient(), key, Prefs.DEFAULT_SONIOX_MODEL, listOf("ur", "en"))
        println("Soniox with the real key -> $result")
        assertEquals("Soniox key works.", result)
    }
}
