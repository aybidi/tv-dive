package dev.tvdive

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The step-by-step loop, with a made-up Claude and made-up tools. */
class AgentTest {

    /** Plays back prepared replies and keeps a copy of every request it was sent. */
    private class ScriptedThinker(private val replies: List<String>) : Thinker {
        val requests = ArrayList<JSONArray>()

        override fun send(system: String, messages: JSONArray, tools: JSONArray): BrainReply {
            requests.add(JSONArray(messages.toString()))
            val index = minOf(requests.size - 1, replies.size - 1)
            return BrainProtocol.parseResponse(replies[index])
        }
    }

    /** Pretends to be the box: remembers what was run. */
    private class FakeTools : ToolRunner {
        val ran = ArrayList<String>()
        var failOn: String? = null

        override fun continues(name: String): Boolean = name == BrainProtocol.LOOK || name == BrainProtocol.PRESS

        override fun describe(call: ToolCall): String = "Doing " + call.name

        override fun run(call: ToolCall): ToolOutcome {
            ran.add(call.name + " " + call.input)
            if (call.name == failOn) throw IllegalStateException("it broke")
            return when (call.name) {
                BrainProtocol.LOOK, BrainProtocol.PRESS -> ToolOutcome("App on screen: YouTube", byteArrayOf(1, 2, 3))
                else -> ToolOutcome("ok: did " + call.name, null, ActionResult(true, "did " + call.name, true))
            }
        }
    }

    private fun reply(vararg blocks: String): String = """{"content":[${blocks.joinToString(",")}]}"""

    private fun use(id: String, name: String, input: String = "{}"): String =
        """{"type":"tool_use","id":"$id","name":"$name","input":$input}"""

    private fun run(
        thinker: Thinker,
        tools: ToolRunner,
        maxTurns: Int = AgentLoop.MAX_TURNS,
        cancelled: () -> Boolean = { false },
        beginActing: () -> Boolean = { true },
        statuses: MutableList<String> = ArrayList()
    ): AgentOutcome = AgentLoop(thinker, tools, maxTurns).run(
        "system", BrainProtocol.tools(true), "Abdullah ki profile", cancelled, beginActing
    ) { statuses.add(it) }

    @Test
    fun aSimpleCommandIsOneExchange() {
        val thinker = ScriptedThinker(listOf(reply(use("a", "open_app", """{"app":"YouTube"}"""))))
        val tools = FakeTools()
        val outcome = run(thinker, tools)
        assertTrue(outcome is AgentOutcome.Finished)
        assertEquals(1, (outcome as AgentOutcome.Finished).results.size)
        assertEquals(1, thinker.requests.size)
        assertEquals(1, tools.ran.size)
    }

    @Test
    fun wordsForTheUserEndTheCommand() {
        val thinker = ScriptedThinker(listOf(reply(use("a", "say", """{"text":"آج منگل ہے۔"}"""))))
        val outcome = run(thinker, FakeTools())
        assertTrue(outcome is AgentOutcome.Answer)
        assertEquals("آج منگل ہے۔", (outcome as AgentOutcome.Answer).text)
    }

    @Test
    fun aReplyWithNothingInItStillGivesTheUserSomething() {
        val outcome = run(ScriptedThinker(listOf("""{"content":[]}""")), FakeTools())
        assertTrue(outcome is AgentOutcome.Answer)
        assertTrue((outcome as AgentOutcome.Answer).text.isNotEmpty())
    }

    @Test
    fun lookThenPressThenDoneTakesThreeExchanges() {
        val thinker = ScriptedThinker(
            listOf(
                reply(use("t1", "look")),
                reply(use("t2", "press", """{"buttons":["right","ok"]}""")),
                reply(use("t3", "done"))
            )
        )
        val tools = FakeTools()
        val statuses = ArrayList<String>()
        val outcome = run(thinker, tools, statuses = statuses)
        assertTrue(outcome is AgentOutcome.Finished)
        assertEquals(3, thinker.requests.size)
        assertEquals(2, tools.ran.size)
        assertTrue(statuses.contains("Doing look"))
        assertTrue(statuses.contains("Thinking..."))

        // The second request carries Claude's own reply and the result of the look, with its picture.
        val second = thinker.requests[1]
        assertEquals(3, second.length())
        assertEquals("user", second.getJSONObject(0).getString("role"))
        val echoed = second.getJSONObject(1)
        assertEquals("assistant", echoed.getString("role"))
        assertEquals("t1", echoed.getJSONArray("content").getJSONObject(0).getString("id"))
        val result = second.getJSONObject(2)
        assertEquals("user", result.getString("role"))
        val block = result.getJSONArray("content").getJSONObject(0)
        assertEquals("tool_result", block.getString("type"))
        assertEquals("t1", block.getString("tool_use_id"))
        val inner = block.getJSONArray("content")
        assertEquals("text", inner.getJSONObject(0).getString("type"))
        assertEquals("image", inner.getJSONObject(1).getString("type"))
        assertEquals("image/jpeg", inner.getJSONObject(1).getJSONObject("source").getString("media_type"))
        assertEquals("AQID", inner.getJSONObject(1).getJSONObject("source").getString("data"))

        // The third request has grown by one more exchange.
        assertEquals(5, thinker.requests[2].length())
    }

    @Test
    fun pressAndDoneTogetherNeedNoSecondExchange() {
        val thinker = ScriptedThinker(listOf(reply(use("a", "press", """{"buttons":["down"]}"""), use("b", "done"))))
        val tools = FakeTools()
        val outcome = run(thinker, tools)
        assertTrue(outcome is AgentOutcome.Finished)
        assertEquals(1, thinker.requests.size)
        assertEquals(1, tools.ran.size)
        assertTrue((outcome as AgentOutcome.Finished).results.isEmpty())
    }

    @Test
    fun openingAnAppAndLookingCarriesOn() {
        val thinker = ScriptedThinker(
            listOf(
                reply(use("a", "open_app", """{"app":"YouTube"}"""), use("b", "look")),
                reply(use("c", "done"))
            )
        )
        val outcome = run(thinker, FakeTools())
        assertTrue(outcome is AgentOutcome.Finished)
        assertEquals(2, thinker.requests.size)
        assertEquals(1, (outcome as AgentOutcome.Finished).results.size)
        // Both tool calls of the first reply got a result.
        val results = thinker.requests[1].getJSONObject(2).getJSONArray("content")
        assertEquals(2, results.length())
        assertEquals("a", results.getJSONObject(0).getString("tool_use_id"))
        assertEquals("b", results.getJSONObject(1).getString("tool_use_id"))
    }

    @Test
    fun everyToolCallGetsAResultEvenOnesThatWereNotRun() {
        // A say call with no words in it is not run, but Claude still expects an answer to it.
        val thinker = ScriptedThinker(
            listOf(
                reply(use("s", "say", """{"text":"  "}"""), use("l", "look")),
                reply(use("d", "done"))
            )
        )
        run(thinker, FakeTools())
        val results = thinker.requests[1].getJSONObject(2).getJSONArray("content")
        val ids = HashSet<String>()
        for (i in 0 until results.length()) ids.add(results.getJSONObject(i).getString("tool_use_id"))
        assertEquals(setOf("s", "l"), ids)
    }

    @Test
    fun aToolThatBreaksIsReportedBackToClaude() {
        val thinker = ScriptedThinker(listOf(reply(use("a", "look")), reply(use("b", "done"))))
        val tools = FakeTools()
        tools.failOn = "look"
        val outcome = run(thinker, tools)
        assertTrue(outcome is AgentOutcome.Finished)
        val text = thinker.requests[1].getJSONObject(2).getJSONArray("content").getJSONObject(0)
            .getJSONArray("content").getJSONObject(0).getString("text")
        assertTrue(text.startsWith("failed: "))
    }

    @Test
    fun itStopsAfterTooManySteps() {
        val thinker = ScriptedThinker(listOf(reply(use("a", "press", """{"buttons":["down"]}"""))))
        val tools = FakeTools()
        val outcome = run(thinker, tools, maxTurns = 4)
        assertTrue(outcome is AgentOutcome.Problem)
        assertEquals(4, thinker.requests.size)
        assertEquals(4, tools.ran.size)
    }

    @Test
    fun stoppingBeforeAnythingRanRunsNothing() {
        val tools = FakeTools()
        val outcome = run(ScriptedThinker(listOf(reply(use("a", "open_app")))), tools, beginActing = { false })
        assertTrue(outcome is AgentOutcome.Cancelled)
        assertTrue(tools.ran.isEmpty())
    }

    @Test
    fun stoppingPartWayEndsTheLoop() {
        val thinker = ScriptedThinker(listOf(reply(use("a", "look"))))
        val tools = FakeTools()
        val outcome = run(thinker, tools, cancelled = { tools.ran.size >= 2 })
        assertTrue(outcome is AgentOutcome.Cancelled)
        assertEquals(2, tools.ran.size)
    }

    @Test
    fun wordsAlongsideAnActionRunTheActionFirst() {
        val thinker = ScriptedThinker(
            listOf(reply(use("a", "volume", """{"action":"up"}"""), use("b", "say", """{"text":"Louder now."}""")))
        )
        val tools = FakeTools()
        val outcome = run(thinker, tools)
        assertTrue(outcome is AgentOutcome.Answer)
        assertEquals(1, tools.ran.size)
        assertEquals(1, thinker.requests.size)
    }

    @Test
    fun onlyTheNewestPicturesAreKept() {
        val messages = JSONArray()
        messages.put(JSONObject().put("role", "user").put("content", "Transcript"))
        for (i in 1..4) {
            messages.put(JSONObject().put("role", "assistant").put("content", JSONArray().put(JSONObject().put("type", "tool_use").put("id", "t$i"))))
            messages.put(JSONObject().put("role", "user").put("content", JSONArray().put(AgentLoop.toolResult("t$i", "screen $i", byteArrayOf(9)))))
        }
        AgentLoop.dropOldPictures(messages, 2)
        val kinds = ArrayList<String>()
        for (m in 0 until messages.length()) {
            val content = messages.getJSONObject(m).optJSONArray("content") ?: continue
            for (r in 0 until content.length()) {
                val inner = content.getJSONObject(r).optJSONArray("content") ?: continue
                kinds.add(inner.getJSONObject(1).getString("type"))
                // The words that came with each picture always stay.
                assertEquals("text", inner.getJSONObject(0).getString("type"))
                assertTrue(inner.getJSONObject(0).getString("text").startsWith("screen "))
            }
        }
        assertEquals(listOf("text", "text", "image", "image"), kinds)
    }

    @Test
    fun theScreenAtTheStartGoesWithTheRequest() {
        val thinker = ScriptedThinker(listOf(reply(use("a", "press", """{"buttons":["right"]}""")), reply(use("b", "done"))))
        val first = ToolOutcome("App on screen: YouTube", byteArrayOf(1, 2, 3))
        AgentLoop(thinker, FakeTools()).run("system", BrainProtocol.tools(true), "Abdullah ki profile", { false }, { true }, first) { }
        val content = thinker.requests[0].getJSONObject(0).getJSONArray("content")
        assertEquals(3, content.length())
        assertTrue(content.getJSONObject(0).getString("text").contains("Abdullah ki profile"))
        assertTrue(content.getJSONObject(1).getString("text").contains("App on screen: YouTube"))
        assertEquals("image", content.getJSONObject(2).getString("type"))
        assertEquals("AQID", content.getJSONObject(2).getJSONObject("source").getString("data"))
    }

    @Test
    fun withoutScreenControlTheRequestIsJustTheWords() {
        val thinker = ScriptedThinker(listOf(reply(use("a", "go_home"))))
        run(thinker, FakeTools())
        val first = thinker.requests[0].getJSONObject(0)
        assertTrue(first.get("content") is String)
        assertFalse(first.toString().contains("image"))
    }

    @Test
    fun theFirstPictureIsDroppedOnceNewerOnesExist() {
        val messages = BrainProtocol.firstMessages("go", "App on screen: Home", byteArrayOf(7))
        for (i in 1..2) {
            messages.put(JSONObject().put("role", "assistant").put("content", JSONArray().put(JSONObject().put("type", "tool_use").put("id", "t$i"))))
            messages.put(JSONObject().put("role", "user").put("content", JSONArray().put(AgentLoop.toolResult("t$i", "screen $i", byteArrayOf(9)))))
        }
        AgentLoop.dropOldPictures(messages, 2)
        val first = messages.getJSONObject(0).getJSONArray("content")
        assertEquals("text", first.getJSONObject(2).getString("type"))
        assertTrue(first.getJSONObject(1).getString("text").contains("App on screen: Home"))
        assertTrue(messages.getJSONObject(2).toString().contains("\"image\""))
        assertTrue(messages.getJSONObject(4).toString().contains("\"image\""))
    }

    /**
     * Behaves like the real API in one respect: every reply carries thinking, and a later request is
     * turned down if anything before that thinking is no longer what it was.
     */
    private class BindingThinker(private val steps: Int) : Thinker {
        private val bound = ArrayList<Pair<Int, String>>()
        var requests = 0
        var lastMessages = JSONArray()

        override fun send(system: String, messages: JSONArray, tools: JSONArray): BrainReply {
            requests++
            for ((length, before) in bound) {
                if (before(messages, length) != before) {
                    throw BrainException("Invalid `signature` in `thinking` block. The block is bound to a different conversation.")
                }
            }
            bound.add(Pair(messages.length(), before(messages, messages.length())))
            lastMessages = JSONArray(messages.toString())
            val tool = if (requests > steps) {
                """{"type":"tool_use","id":"d$requests","name":"done","input":{}}"""
            } else {
                """{"type":"tool_use","id":"p$requests","name":"press","input":{"buttons":["left"]}}"""
            }
            return BrainProtocol.parseResponse("""{"content":[{"type":"thinking","thinking":"hm","signature":"s$requests"},$tool]}""")
        }

        private fun before(messages: JSONArray, length: Int): String {
            val sb = StringBuilder()
            for (i in 0 until length) sb.append(messages.get(i).toString()).append('\n')
            return sb.toString()
        }
    }

    @Test
    fun aLongJobWithAThinkingModelRunsToTheEnd() {
        // The real failure: after two steps the oldest picture was swapped out, which changed the
        // conversation that the first reply's thinking was tied to, and the API rejected the third request.
        val thinker = BindingThinker(steps = 7)
        val first = ToolOutcome("App on screen: YouTube", byteArrayOf(1, 2, 3))
        val outcome = AgentLoop(thinker, FakeTools()).run("system", BrainProtocol.tools(true), "meri liked videos par jana", { false }, { true }, first) { }
        assertTrue(outcome is AgentOutcome.Finished)
        assertEquals(8, thinker.requests)
        // Nothing was taken out along the way: the first picture and all seven later ones are still there.
        val text = thinker.lastMessages.toString()
        assertEquals(8, text.split("\"type\":\"image\"").size - 1)
        assertFalse(text.contains("An older picture was here"))
    }

    @Test
    fun withoutThinkingOlderPicturesAreStillSwappedOut() {
        val thinker = ScriptedThinker(listOf(reply(use("a", "look")), reply(use("b", "look")), reply(use("c", "look")), reply(use("d", "done"))))
        val first = ToolOutcome("App on screen: YouTube", byteArrayOf(1, 2, 3))
        AgentLoop(thinker, FakeTools()).run("system", BrainProtocol.tools(true), "dekho", { false }, { true }, first) { }
        val last = thinker.requests.last().toString()
        assertEquals(2, last.split("\"type\":\"image\"").size - 1)
        assertTrue(last.contains("An older picture was here"))
    }

    @Test
    fun okIsOnlyEverPressedByItself() {
        fun plan(vararg buttons: String) = PressPlan.of(buttons.toList(), 8)
        assertEquals(listOf("down", "down"), plan("down", "down").now)
        assertEquals("", plan("down", "down").note)
        assertEquals(listOf("ok"), plan("ok").now)
        assertEquals("", plan("ok").note)
        assertEquals(listOf("back"), plan("back").now)

        val arrowsThenOk = plan("down", "right", "ok")
        assertEquals(listOf("down", "right"), arrowsThenOk.now)
        assertEquals(PressPlan.OK_HELD_BACK, arrowsThenOk.note)

        val okThenArrows = plan("ok", "down", "ok")
        assertEquals(listOf("ok"), okThenArrows.now)
        assertEquals(PressPlan.REST_HELD_BACK, okThenArrows.note)

        assertEquals(listOf("down"), plan("down", "ok", "down", "ok").now)
        assertEquals(8, PressPlan.of(List(12) { "left" }, 8).now.size)
        // ok hiding beyond the limit is cut off with the rest.
        assertEquals(8, PressPlan.of(List(8) { "left" } + "ok", 8).now.size)
        assertEquals("", PressPlan.of(List(8) { "left" } + "ok", 8).note)
        assertTrue(PressPlan.of(emptyList(), 8).now.isEmpty())
    }

    @Test
    fun aResultWithoutAPictureIsTextOnly() {
        val block = AgentLoop.toolResult("x", "ok", null)
        assertEquals(1, block.getJSONArray("content").length())
        assertFalse(block.toString().contains("image"))
    }
}
