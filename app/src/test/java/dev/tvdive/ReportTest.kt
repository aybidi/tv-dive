package dev.tvdive

import java.util.Base64
import java.util.TimeZone
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Reports and check-ins: how they are named, what goes into them, and what never does. */
class ReportTest {
    private val newYork = TimeZone.getTimeZone("America/New_York")

    /** Wed 30 Dec 2026, 21:14:03 in New York. */
    private val evening = 1798683243000L

    private val box = BoxInfo("0.2.19", "14", 34, "onn 4K Pro", "claude-sonnet-5-6", true)
    private val secrets = listOf("sk-ant-api03-REALKEY1234567890", "soniox-secret-key-123", "github_pat_11ABCDEFG0123456789_abcdef", "k7m2p9x4qz")

    @Test
    fun aReportIsNamedByItsLocalTimeAndKind() {
        val name = ReportFormat.name(evening, ReportFormat.ERROR, 0, newYork)
        assertEquals("2026-12_30-211403-error-aa", name)
        assertEquals("tv-dive/reports/2026-12/30-211403-error-aa", ReportFormat.remotePath(name))
        assertEquals("2026-12-30", ReportFormat.day(evening, newYork))
        assertEquals("2026-12-30T21:14:03-05:00", ReportFormat.stamp(evening, newYork))
        assertEquals("tv-dive/checkins/2026-12-30.json", ReportFormat.checkinPath("2026-12-30"))
    }

    @Test
    fun theSameMomentInAnotherZoneLandsOnItsOwnDay() {
        val karachi = TimeZone.getTimeZone("Asia/Karachi")
        assertEquals("2026-12-31", ReportFormat.day(evening, karachi))
        assertEquals("2026-12_31-071403-error-aa", ReportFormat.name(evening, ReportFormat.ERROR, 0, karachi))
    }

    @Test
    fun twoReportsInTheSameSecondGetDifferentNames() {
        val first = ReportFormat.name(evening, ReportFormat.ERROR, 41, newYork)
        val second = ReportFormat.name(evening, ReportFormat.ERROR, 42, newYork)
        assertFalse(first == second)
        // A negative number must not break the name either.
        assertTrue(ReportFormat.remotePath(ReportFormat.name(evening, ReportFormat.ERROR, -7, newYork)) != null)
    }

    @Test
    fun aKindWithAnUnderscoreStillMakesOneFolderAndOneFile() {
        val name = ReportFormat.name(evening, ReportFormat.GAVE_UP, 3, newYork)
        assertEquals("tv-dive/reports/2026-12/30-211403-gave-up-da", ReportFormat.remotePath(name))
    }

    @Test
    fun aNameThatIsNotOursGoesNowhere() {
        assertNull(ReportFormat.remotePath("notes"))
        assertNull(ReportFormat.remotePath("_x"))
        assertNull(ReportFormat.remotePath("x_"))
        assertNull(ReportFormat.remotePath("2026-12_../../README"))
        assertNull(ReportFormat.remotePath("../x_30-1-error-aa"))
        assertNull(ReportFormat.remotePath("2026-12_30 211403"))
    }

    @Test
    fun onlyRealFaultsCountAsProblems() {
        for (kind in listOf(ReportFormat.ERROR, ReportFormat.FAILED, ReportFormat.GAVE_UP, ReportFormat.CRASH, ReportFormat.UPDATE)) {
            assertTrue(kind, ReportFormat.isProblem(kind))
        }
        for (kind in listOf(ReportFormat.STOPPED, ReportFormat.UNSURE, ReportFormat.NOTE, ReportFormat.TEST)) {
            assertFalse(kind, ReportFormat.isProblem(kind))
        }
    }

    @Test
    fun savedKeysAreTakenOut() {
        val text = "Claude said 401 for sk-ant-api03-REALKEY1234567890, setup code k7m2p9x4qz, token github_pat_11ABCDEFG0123456789_abcdef"
        val clean = ReportFormat.scrub(text, secrets)
        for (secret in secrets) assertFalse(secret, clean.contains(secret))
        assertTrue(clean.contains("Claude said 401"))
        assertTrue(clean.contains(ReportFormat.REMOVED))
    }

    @Test
    fun anythingShapedLikeAKeyIsTakenOutEvenIfItIsNotASavedOne() {
        val clean = ReportFormat.scrub("old key sk-ant-api03-SOMEOTHERKEY99 and ghp_abcdefghij0123456789 here", emptyList())
        assertFalse(clean.contains("SOMEOTHERKEY99"))
        assertFalse(clean.contains("ghp_abcdefghij"))
        assertTrue(clean.contains("old key"))
    }

    @Test
    fun shortOrEmptySecretsDoNotWipeOrdinaryWords() {
        assertEquals("the app on screen", ReportFormat.scrub("the app on screen", listOf("", "app")))
    }

    @Test
    fun aReportCarriesWhatWasSaidWhatWentWrongAndWhatWasDone() {
        val report = Report(
            ReportFormat.ERROR, evening,
            said = "meri liked videos par jana",
            detail = "Claude rejected the request. Invalid `signature` in `thinking` block.",
            steps = listOf("press {\"buttons\":[\"left\"]} -> Pressed: left.", "look {} -> App on screen: YouTube"),
            earlier = listOf("\"YouTube kholo\" -> Opening YouTube"),
            frontApp = "YouTube (com.google.android.youtube.tv)",
            screen = "- HIGHLIGHT Home\n- Library",
            jpeg = byteArrayOf(1, 2, 3)
        )
        val json = ReportFormat.json(report, box, "30-211403-error-aa.jpg", newYork, secrets)
        assertEquals("tv-dive", json.getString("app"))
        assertEquals("error", json.getString("kind"))
        assertEquals("2026-12-30T21:14:03-05:00", json.getString("time"))
        assertEquals("meri liked videos par jana", json.getString("said"))
        assertTrue(json.getString("detail").contains("signature"))
        assertEquals(2, json.getJSONArray("steps").length())
        assertEquals(1, json.getJSONArray("earlier").length())
        assertEquals("YouTube (com.google.android.youtube.tv)", json.getString("app_on_screen"))
        assertTrue(json.getString("screen_labels").contains("Library"))
        assertEquals("30-211403-error-aa.jpg", json.getString("picture"))
        assertEquals("0.2.19", json.getJSONObject("box").getString("version"))
        assertEquals("claude-sonnet-5-6", json.getJSONObject("box").getString("claude_model"))
        assertTrue(json.getJSONObject("box").getBoolean("screen_control"))
    }

    @Test
    fun aReportNeverCarriesAKeyWhereverItTurnsUp() {
        val key = "sk-ant-api03-REALKEY1234567890"
        val report = Report(
            ReportFormat.ERROR, evening,
            said = "key is $key",
            detail = "x-api-key $key was refused",
            steps = listOf("open_app {\"app\":\"$key\"} -> failed"),
            earlier = listOf("\"$key\" -> answered in words"),
            frontApp = key,
            screen = "- $key"
        )
        val text = ReportFormat.json(report, box, null, newYork, secrets).toString()
        assertFalse(text.contains("REALKEY"))
    }

    @Test
    fun emptyPartsAreLeftOutAndLongOnesAreCut() {
        val report = Report(ReportFormat.ERROR, evening, detail = "x".repeat(20000), steps = (1..100).map { "step $it" })
        val json = ReportFormat.json(report, box, null, newYork, secrets)
        assertFalse(json.has("said"))
        assertFalse(json.has("picture"))
        assertFalse(json.has("screen_labels"))
        assertEquals(4000, json.getString("detail").length)
        assertEquals(40, json.getJSONArray("steps").length())
    }

    @Test
    fun aLeftOutPictureSaysWhy() {
        val report = Report(ReportFormat.FAILED, evening, said = "x", detail = "y", pictureNote = "left out: a settings screen was in front")
        val json = ReportFormat.json(report, box, null, newYork, secrets)
        assertFalse(json.has("picture"))
        assertTrue(json.getString("picture_note").contains("left out"))
    }

    @Test
    fun aCheckInCarriesCountsAndTheStateOfTheBoxButNoWords() {
        val checkin = Checkin(
            timeMs = evening, claude = "ok", soniox = "Soniox problem: the key was refused",
            claudeKeySetMs = evening - 30 * 3600000L,
            autoUpdate = true, canInstall = false, updateNote = "Updated from version 0.2.18 to 0.2.19.",
            previousVersion = "0.2.18", updatedAtMs = evening - 3600000L,
            listens = 17, commands = 14, problems = 2, stopped = 1, notes = 1, dropped = 0,
            lastUseMs = evening - 600000L, waiting = 3, upHours = 31
        )
        val json = ReportFormat.checkinJson(checkin, box, newYork, secrets)
        assertEquals("checkin", json.getString("kind"))
        assertEquals("2026-12-30", json.getString("day"))
        assertEquals("ok", json.getString("claude"))
        assertTrue(json.getString("soniox").contains("refused"))
        assertEquals("2026-12-29", json.getString("claude_key_set"))
        assertTrue(json.getBoolean("auto_update"))
        assertFalse(json.getBoolean("can_install_updates"))
        assertEquals("0.2.18", json.getString("previous_version"))
        assertEquals("2026-12-30T20:14:03-05:00", json.getString("updated_at"))
        val counts = json.getJSONObject("since_last_checkin")
        assertEquals(17, counts.getInt("button_presses"))
        assertEquals(14, counts.getInt("commands"))
        assertEquals(2, counts.getInt("problems"))
        assertEquals(1, counts.getInt("stopped"))
        assertEquals(1, counts.getInt("notes"))
        assertEquals("2026-12-30T21:04:03-05:00", json.getString("last_use"))
        assertEquals(3, json.getInt("reports_waiting"))
        assertEquals(31L, json.getLong("hours_since_restart"))
        assertEquals("0.2.19", json.getJSONObject("box").getString("version"))
        assertFalse(json.has("said"))
    }

    @Test
    fun aBoxThatWasNeverUsedOrUpdatedSaysSoPlainly() {
        val checkin = Checkin(evening, "ok", "ok", 0L, true, true, "", "", 0L, 0, 0, 0, 0, 0, 0, 0L, 0, 2)
        val json = ReportFormat.checkinJson(checkin, box, newYork, secrets)
        assertEquals("", json.getString("last_use"))
        assertEquals("", json.getString("claude_key_set"))
        assertFalse(json.has("previous_version"))
        assertFalse(json.has("update_note"))
    }

    // ---- Not sending the same thing over and over ----

    @Test
    fun theSameProblemIsOnlyReportedOnceInTenMinutes() {
        val gate = ReportGate()
        assertTrue(gate.allow("2026-12-30", "error|key refused", 1000L))
        assertFalse(gate.allow("2026-12-30", "error|key refused", 60_000L))
        assertTrue(gate.allow("2026-12-30", "error|something else", 61_000L))
        assertTrue(gate.allow("2026-12-30", "error|key refused", 62_000L))
        assertTrue(gate.allow("2026-12-30", "error|key refused", 62_000L + 10 * 60 * 1000L))
    }

    @Test
    fun thereIsALimitForOneDayAndANewDayStartsAgain() {
        val gate = ReportGate(perDay = 3)
        for (i in 1..3) assertTrue(gate.allow("2026-12-30", "error|$i", i * 1000L))
        assertFalse(gate.allow("2026-12-30", "error|4", 4000L))
        assertFalse(gate.allow("2026-12-30", "error|5", 5000L))
        assertTrue(gate.allow("2026-12-31", "error|6", 6000L))
    }

    // ---- GitHub ----

    @Test
    fun aRepoIsAnOwnerAndAName() {
        assertTrue(GitHubFiles.validRepo("aybidi/family-app-reports"))
        assertTrue(GitHubFiles.validRepo("a/b.c_d-e"))
        for (bad in listOf("", "aybidi", "aybidi/", "/reports", "aybidi/family app", "a/b/c", "-x/y", "a/b?x=1", "../x")) {
            assertFalse(bad, GitHubFiles.validRepo(bad))
        }
    }

    @Test
    fun aPastedAddressIsTidiedIntoOwnerAndName() {
        assertEquals("aybidi/family-app-reports", GitHubFiles.cleanRepo(" https://github.com/aybidi/family-app-reports/ "))
        assertEquals("aybidi/family-app-reports", GitHubFiles.cleanRepo("github.com/aybidi/family-app-reports.git"))
        assertEquals("aybidi/family-app-reports", GitHubFiles.cleanRepo("aybidi/family-app-reports"))
        assertEquals("", GitHubFiles.cleanRepo("   "))
    }

    @Test
    fun theRequestGoesToTheContentsAddressWithTheFileInBase64() {
        assertEquals(
            "https://api.github.com/repos/aybidi/family-app-reports/contents/tv-dive/checkins/2026-12-30.json",
            GitHubFiles.url(GitHubFiles.API, "aybidi/family-app-reports", "tv-dive/checkins/2026-12-30.json")
        )
        assertEquals("http://10.0.2.2:8099/repos/a/b/contents/x.json", GitHubFiles.url("http://10.0.2.2:8099/", "a/b", "x.json"))
        val body = JSONObject(GitHubFiles.body("TV Dive: check-in", "اردو and bytes".toByteArray(Charsets.UTF_8)))
        assertEquals("TV Dive: check-in", body.getString("message"))
        assertEquals("اردو and bytes", String(Base64.getDecoder().decode(body.getString("content")), Charsets.UTF_8))
    }

    @Test
    fun aFileThatIsAlreadyThereCountsAsSaved() {
        val answer = "{\"message\":\"Invalid request.\\n\\n\\\"sha\\\" wasn't supplied.\",\"status\":\"422\"}"
        assertTrue(GitHubFiles.alreadyThere(422, answer))
        assertFalse(GitHubFiles.alreadyThere(422, "{\"message\":\"path contains a malformed path component\"}"))
        assertFalse(GitHubFiles.alreadyThere(404, answer))
    }

    @Test
    fun gitHubsAnswersAreExplainedInPlainWords() {
        val repo = "aybidi/family-app-reports"
        assertTrue(GitHubFiles.explain(401, "{\"message\":\"Bad credentials\"}", repo).contains("did not accept the token"))
        assertTrue(GitHubFiles.explain(404, "{\"message\":\"Not Found\"}", repo).contains("cannot find the repo $repo"))
        assertTrue(GitHubFiles.explain(403, "{\"message\":\"Resource not accessible by personal access token\"}", repo).contains("Contents: Read and write"))
        assertTrue(GitHubFiles.explain(403, "{\"message\":\"API rate limit exceeded for user\"}", repo).contains("try again later"))
        assertTrue(GitHubFiles.explain(409, "{\"message\":\"is at 123 but expected 456\"}", repo).contains("try again"))
        assertEquals("GitHub answered 500: Server Error", GitHubFiles.explain(500, "{\"message\":\"Server Error\"}", repo))
        assertEquals("GitHub answered 502.", GitHubFiles.explain(502, "<html>bad gateway</html>", repo))
        assertTrue(GitHubFiles.explain(409, "{\"message\":\"Git Repository is empty.\"}", repo).contains("Add a README"))
    }

    @Test
    fun aRefusalOfOneFileIsToldApartFromARefusalOfEverything() {
        for (code in listOf(400, 409, 413, 422)) assertTrue("$code", GitHubFiles.aboutThisFile(code))
        // A bad token, a missing repo, a rate limit, a server fault or no connection would stop every file the same way.
        for (code in listOf(0, 401, 403, 404, 429, 500, 502, 503)) assertFalse("$code", GitHubFiles.aboutThisFile(code))
    }

    // ---- The note left for the person who looks after the box ----

    @Test
    fun theNoteAnswerNamesThePersonAndStartsInUrdu() {
        val saved = Notes.saved("Abdullah")
        assertTrue(saved.contains("Abdullah"))
        assertTrue(saved.first() in '\u0600'..'\u06FF')
        assertTrue(Notes.notSetUp("Abdullah").contains("not set up"))
    }

    @Test
    fun theNoteToolOnlyExistsWhenThereIsSomeoneToTell() {
        fun names(caretaker: String): List<String> {
            val tools = BrainProtocol.tools(true, caretaker)
            return (0 until tools.length()).map { tools.getJSONObject(it).getString("name") }
        }
        assertFalse(names("").contains(BrainProtocol.NOTE))
        assertFalse(names("  ").contains(BrainProtocol.NOTE))
        val with = names("Abdullah")
        assertTrue(with.contains(BrainProtocol.NOTE))
        // The say tool stays last, as before.
        assertEquals(BrainProtocol.SAY, with.last())
        val tools = BrainProtocol.tools(false, "Abdullah")
        val note = (0 until tools.length()).map { tools.getJSONObject(it) }.first { it.getString("name") == BrainProtocol.NOTE }
        assertTrue(note.getString("description").contains("Abdullah"))
        assertEquals("note", note.getJSONObject("input_schema").getJSONArray("required").getString(0))
    }

    @Test
    fun claudeIsOnlyToldAboutNotesWhenThereIsSomeoneToTell() {
        val without = BrainProtocol.systemPrompt(listOf("YouTube"), emptyList(), "now")
        assertFalse(without.contains(BrainProtocol.NOTE))
        val with = BrainProtocol.systemPrompt(listOf("YouTube"), emptyList(), "now", null, "", emptyList(), "Abdullah")
        assertTrue(with.contains(BrainProtocol.NOTE))
        assertTrue(with.contains("Abdullah ko batao"))
        assertTrue(with.contains("Only do this when they ask for Abdullah to be told"))
        // It is one of the "Choosing a tool" lines, before the part about the screen.
        assertTrue(with.indexOf(BrainProtocol.NOTE) < with.indexOf("You cannot see the screen"))
    }

    // ---- What was done in a command ----

    private class OneTool : ToolRunner {
        override fun continues(name: String): Boolean = name == BrainProtocol.PRESS

        override fun describe(call: ToolCall): String = "Doing " + call.name

        override fun run(call: ToolCall): ToolOutcome =
            ToolOutcome("Pressed: down.\nApp on screen: YouTube\nLabels the box can read:\n- Home", byteArrayOf(1))
    }

    @Test
    fun theStepLogKeepsOneShortLinePerStepAndCountsPresses() {
        val log = StepLog(OneTool(), max = 3)
        assertEquals(0, log.presses())
        assertTrue(log.steps().isEmpty())
        val outcome = log.run(ToolCall(BrainProtocol.PRESS, JSONObject().put("buttons", listOf("down")), "t1"))
        assertTrue(outcome.text.contains("Labels the box can read"))
        log.run(ToolCall("open_app", JSONObject().put("app", "YouTube"), "t2"))
        for (i in 0 until 5) log.run(ToolCall(BrainProtocol.PRESS, JSONObject().put("buttons", listOf("ok")), "t$i"))
        val steps = log.steps()
        assertEquals(3, steps.size)
        assertTrue(steps[0].startsWith("press "))
        assertTrue(steps[0].endsWith("-> Pressed: down."))
        assertFalse(steps[0].contains("Labels"))
        assertTrue(steps[1].startsWith("open_app "))
        assertEquals(6, log.presses())
        assertTrue(log.continues(BrainProtocol.PRESS))
        assertEquals("Doing look", log.describe(ToolCall(BrainProtocol.LOOK, JSONObject(), "")))
    }
}
