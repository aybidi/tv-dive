package dev.tvdive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BrainTest {
    @Test
    fun haikuRequestTurnsThinkingOff() {
        val body = BrainProtocol.requestBody("claude-haiku-5-5", "system text", "YouTube kholo", true)
        assertEquals("claude-haiku-5-5", body.getString("model"))
        assertEquals("system text", body.getString("system"))
        assertEquals("disabled", body.getJSONObject("thinking").getString("type"))
        assertEquals("any", body.getJSONObject("tool_choice").getString("type"))
        assertFalse(body.has("output_config"))
        assertFalse(body.has("temperature"))
        assertTrue(body.getInt("max_tokens") > 0)
        val message = body.getJSONArray("messages").getJSONObject(0)
        assertEquals("user", message.getString("role"))
        assertTrue(message.getString("content").contains("YouTube kholo"))
        assertEquals(1, body.getJSONArray("messages").length())
    }

    @Test
    fun otherModelsAskForLowEffort() {
        val body = BrainProtocol.requestBody("claude-sonnet-5-6", "s", "pause", true)
        assertEquals("low", body.getJSONObject("output_config").getString("effort"))
        assertFalse(body.has("thinking"))
        assertFalse(body.has("tool_choice"))
    }

    @Test
    fun plainRequestHasNoSpeedSettings() {
        for (model in listOf("claude-haiku-5-5", "claude-sonnet-5-6")) {
            val body = BrainProtocol.requestBody(model, "s", "pause", false)
            assertFalse(body.has("thinking"))
            assertFalse(body.has("output_config"))
            assertFalse(body.has("tool_choice"))
        }
    }

    @Test
    fun toolsAreWellFormed() {
        val tools = BrainProtocol.tools()
        val names = ArrayList<String>()
        for (i in 0 until tools.length()) {
            val tool = tools.getJSONObject(i)
            names.add(tool.getString("name"))
            assertTrue(tool.getString("description").length > 10)
            val schema = tool.getJSONObject("input_schema")
            assertEquals("object", schema.getString("type"))
            val properties = schema.getJSONObject("properties")
            val required = schema.optJSONArray("required")
            if (required != null) {
                for (j in 0 until required.length()) assertTrue(properties.has(required.getString(j)))
            }
        }
        assertEquals(
            listOf("open_app", "play_youtube", "search_youtube", "find_title", "media", "volume", "go_home", "say"),
            names
        )
    }

    @Test
    fun readsToolCallsAndSkipsThinking() {
        val json = """
            {"id":"msg_1","type":"message","role":"assistant","model":"claude-haiku-5-5",
             "content":[
               {"type":"thinking","thinking":"The user wants ARY News.","signature":"x"},
               {"type":"text","text":""},
               {"type":"tool_use","id":"toolu_1","name":"play_youtube","input":{"query":"ARY News live","live":true}},
               {"type":"tool_use","id":"toolu_2","name":"volume","input":{"action":"up","steps":2}}
             ],
             "stop_reason":"tool_use","usage":{"input_tokens":900,"output_tokens":40}}
        """.trimIndent()
        val result = BrainProtocol.parseResponse(json)
        assertEquals(2, result.calls.size)
        assertEquals("play_youtube", result.calls[0].name)
        assertEquals("ARY News live", result.calls[0].input.getString("query"))
        assertTrue(result.calls[0].input.getBoolean("live"))
        assertEquals("volume", result.calls[1].name)
        assertEquals(2, result.calls[1].input.getInt("steps"))
        assertEquals("", result.text)
    }

    @Test
    fun readsAPlainAnswer() {
        val json = """{"content":[{"type":"text","text":" آج پیر ہے۔ "}],"stop_reason":"end_turn"}"""
        val result = BrainProtocol.parseResponse(json)
        assertEquals(0, result.calls.size)
        assertEquals("آج پیر ہے۔", result.text)
    }

    @Test
    fun wordsForTheScreenComeFromTheSayTool() {
        // What really happened on the TV: the model reasoned in English, then answered in Urdu.
        val json = """
            {"content":[
               {"type":"text","text":"The user says \"go to Abdullah's profile.\" There is no tool for switching profiles. I should answer in Urdu."},
               {"type":"tool_use","id":"t1","name":"say","input":{"text":"میں پروفائل تبدیل نہیں کر سکتا۔"}}
             ],"stop_reason":"tool_use"}
        """.trimIndent()
        val result = BrainProtocol.parseResponse(json)
        assertEquals(0, result.calls.size)
        assertEquals("میں پروفائل تبدیل نہیں کر سکتا۔", result.text)
    }

    @Test
    fun looseTextIsCutDownToItsLastParagraph() {
        val json = """{"content":[{"type":"text","text":"The user wants the day. I should answer in Urdu.\n\nآج منگل ہے۔"}]}"""
        val result = BrainProtocol.parseResponse(json)
        assertEquals(0, result.calls.size)
        assertEquals("آج منگل ہے۔", result.text)
        assertEquals("one line", BrainProtocol.lastParagraph("one line"))
        assertEquals("", BrainProtocol.lastParagraph("  \n "))
    }

    @Test
    fun actionsWinOverWords() {
        val json = """
            {"content":[
               {"type":"tool_use","id":"t1","name":"open_app","input":{"app":"YouTube"}},
               {"type":"tool_use","id":"t2","name":"say","input":{"text":"Opening YouTube"}}
             ]}
        """.trimIndent()
        val result = BrainProtocol.parseResponse(json)
        assertEquals(1, result.calls.size)
        assertEquals("open_app", result.calls[0].name)
    }

    @Test
    fun aToolCallWithoutInputStillWorks() {
        val result = BrainProtocol.parseResponse("""{"content":[{"type":"tool_use","id":"t","name":"go_home"}]}""")
        assertEquals("go_home", result.calls[0].name)
        assertEquals(0, result.calls[0].input.length())
    }

    @Test
    fun anUnreadableReplyIsAnError() {
        var message: String? = null
        try {
            BrainProtocol.parseResponse("<html>502 Bad Gateway</html>")
        } catch (e: BrainException) {
            message = e.message
        }
        assertTrue(message != null && message.contains("could not be read"))
    }

    @Test
    fun explainsErrorsInPlainWords() {
        assertTrue(BrainProtocol.errorMessage(401, "{}", "m").contains("API key"))
        val low = """{"type":"error","error":{"type":"invalid_request_error","message":"Your credit balance is too low."}}"""
        assertTrue(BrainProtocol.errorMessage(400, low, "m").contains("credit balance"))
        assertTrue(BrainProtocol.errorMessage(404, "{}", "claude-x").contains("claude-x"))
        assertTrue(BrainProtocol.errorMessage(529, "overloaded", "m").contains("trouble"))
        assertTrue(BrainProtocol.errorMessage(400, "not json", "m").startsWith("Claude rejected"))
        assertEquals("invalid_request_error: Your credit balance is too low.", BrainProtocol.errorDetail(low))
        assertEquals("", BrainProtocol.errorDetail("not json"))
    }

    @Test
    fun fallsBackThroughTheRequestStyles() {
        // Sign-in problems jump to the older header, then give up.
        assertEquals(2, BrainProtocol.nextAttempt(0, 401))
        assertEquals(2, BrainProtocol.nextAttempt(1, 403))
        assertNull(BrainProtocol.nextAttempt(2, 401))
        assertNull(BrainProtocol.nextAttempt(3, 401))
        // A rejected request walks down the list one step at a time.
        assertEquals(1, BrainProtocol.nextAttempt(0, 400))
        assertEquals(2, BrainProtocol.nextAttempt(1, 400))
        assertEquals(3, BrainProtocol.nextAttempt(2, 400))
        assertNull(BrainProtocol.nextAttempt(3, 400))
        // Nothing else is worth a retry in another style.
        assertNull(BrainProtocol.nextAttempt(0, 429))
        assertNull(BrainProtocol.nextAttempt(0, 500))
        assertNull(BrainProtocol.nextAttempt(0, 404))

        assertTrue(BrainProtocol.attemptUsesBearer(0) && BrainProtocol.attemptUsesBearer(1))
        assertFalse(BrainProtocol.attemptUsesBearer(2) || BrainProtocol.attemptUsesBearer(3))
        assertTrue(BrainProtocol.attemptHasExtras(0) && BrainProtocol.attemptHasExtras(2))
        assertFalse(BrainProtocol.attemptHasExtras(1) || BrainProtocol.attemptHasExtras(3))
    }

    @Test
    fun systemPromptCarriesTheAppsAndHistory() {
        val prompt = BrainProtocol.systemPrompt(
            listOf("Netflix", "YouTube"),
            listOf("\"play ARY News\" -> play_youtube"),
            "Monday 28 December 2026, 9:15 PM"
        )
        assertTrue(prompt.contains("Netflix, YouTube"))
        assertTrue(prompt.contains("play ARY News"))
        assertTrue(prompt.contains("Monday 28 December 2026"))
        assertTrue(prompt.contains("Urdu"))
        assertTrue(prompt.contains("ki videos dekhao"))
        assertTrue(prompt.contains("show results"))
        assertFalse(BrainProtocol.systemPrompt(emptyList(), emptyList(), "now").contains("Earlier commands"))
    }

    @Test
    fun levelMeterScale() {
        assertEquals(0, Mic.levelPercent(0.0))
        assertEquals(40, Mic.levelPercent(0.01))
        assertEquals(100, Mic.levelPercent(1.0))
    }
}
