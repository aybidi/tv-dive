package dev.tvdive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class YouTubeTest {
    private val sample = """
        {"contents":{"twoColumnSearchResultsRenderer":{"primaryContents":{"sectionListRenderer":{"contents":[
          {"itemSectionRenderer":{"contents":[
            {"channelRenderer":{"channelId":"UC1234567890"}},
            {"videoRenderer":{"videoId":"aaaaaaaaaaa","title":{"runs":[{"text":"Coke Studio "},{"text":"Pasoori"}]},
              "ownerText":{"runs":[{"text":"Coke Studio"}]},"lengthText":{"simpleText":"4:01"}}},
            {"videoRenderer":{"videoId":"bbbbbbbbbbb","title":{"simpleText":"ARY News Live"},
              "longBylineText":{"runs":[{"text":"ARY News"}]},
              "badges":[{"metadataBadgeRenderer":{"style":"BADGE_STYLE_TYPE_LIVE_NOW","label":"LIVE"}}]}},
            {"videoRenderer":{"videoId":"short"}},
            {"videoRenderer":{"videoId":"aaaaaaaaaaa","title":{"simpleText":"a repeat"}}},
            {"videoRenderer":{"videoId":"ccccccccc-_","title":{"simpleText":"Geo News"},
              "thumbnailOverlays":[{"thumbnailOverlayTimeStatusRenderer":{"style":"LIVE"}}]}}
          ]}}
        ]}}}}}
    """.trimIndent()

    @Test
    fun findsVideosInPageOrder() {
        val videos = YouTubeParse.parseResults(sample)
        assertEquals(3, videos.size)
        assertEquals("aaaaaaaaaaa", videos[0].id)
        assertEquals("Coke Studio Pasoori", videos[0].title)
        assertEquals("Coke Studio", videos[0].channel)
        assertFalse(videos[0].live)
        assertEquals("bbbbbbbbbbb", videos[1].id)
        assertEquals("ARY News Live", videos[1].title)
        assertEquals("ARY News", videos[1].channel)
        assertTrue(videos[1].live)
        assertEquals("ccccccccc-_", videos[2].id)
        assertTrue(videos[2].live)
    }

    @Test
    fun picksTheTopResultOrTheFirstLiveOne() {
        val videos = YouTubeParse.parseResults(sample)
        assertEquals("aaaaaaaaaaa", YouTubeParse.pick(videos, false)!!.id)
        assertEquals("bbbbbbbbbbb", YouTubeParse.pick(videos, true)!!.id)
        assertEquals("aaaaaaaaaaa", YouTubeParse.pick(videos.take(1), true)!!.id)
        assertNull(YouTubeParse.pick(emptyList(), false))
    }

    @Test
    fun copesWithUnreadableData() {
        assertEquals(0, YouTubeParse.parseResults("<html>Sorry</html>").size)
        assertEquals(0, YouTubeParse.parseResults("").size)
        assertEquals(0, YouTubeParse.parseResults("{}").size)
    }

    @Test
    fun pullsTheDataBlockOutOfAPage() {
        val html = "<html><script>var ytInitialData = {\"a\":{\"b\":\"} tricky \\\" {\"}," +
            "\"videoRenderer\":{\"videoId\":\"ddddddddddd\",\"title\":{\"simpleText\":\"T\"}}};</script>" +
            "<script>var other = {};</script></html>"
        val data = YouTubeParse.extractInitialData(html)
        assertNotNull(data)
        assertTrue(data!!.startsWith("{\"a\""))
        assertTrue(data.endsWith("}}"))
        val videos = YouTubeParse.parseResults(data)
        assertEquals(1, videos.size)
        assertEquals("ddddddddddd", videos[0].id)
        assertNull(YouTubeParse.extractInitialData("<html>no data here</html>"))
    }

    @Test
    fun checksVideoIds() {
        assertTrue(YouTubeParse.isVideoId("dQw4w9WgXcQ"))
        assertTrue(YouTubeParse.isVideoId("a-b_c-d_e-f"))
        assertFalse(YouTubeParse.isVideoId("tooshort"))
        assertFalse(YouTubeParse.isVideoId("has space!!"))
    }

    @Test
    fun buildsLinks() {
        assertEquals(
            "https://www.youtube.com/results?search_query=ary+news+live&sp=EgJAAQ%3D%3D",
            YouTube.resultsUrl("ary news live", "EgJAAQ==")
        )
        assertEquals("https://www.youtube.com/results?search_query=coke+studio", YouTube.resultsUrl("coke studio", null))
        assertEquals("https://www.youtube.com/watch?v=dQw4w9WgXcQ", YouTube.watchUrl("dQw4w9WgXcQ"))
    }
}
