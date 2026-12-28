package dev.tvdive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AppsTest {
    private val apps = listOf(
        AppEntry("YouTube", "com.google.android.youtube.tv"),
        AppEntry("YouTube Music", "com.google.android.youtube.tvmusic"),
        AppEntry("Netflix", "com.netflix.ninja"),
        AppEntry("Prime Video", "com.amazon.amazonvideo.livingroom"),
        AppEntry("Disney+", "com.disney.disneyplus"),
        AppEntry("Max", "com.wbd.stream"),
        AppEntry("Downloader", "com.esaba.downloader")
    )

    private fun found(query: String): String? = Apps.find(query, apps)?.label

    @Test
    fun exactNameWinsOverLongerNames() {
        assertEquals("YouTube", found("YouTube"))
        assertEquals("YouTube", found("youtube"))
        assertEquals("YouTube Music", found("youtube music"))
        assertEquals("Max", found("max"))
    }

    @Test
    fun understandsCommonSpokenNames() {
        assertEquals("Prime Video", found("amazon prime"))
        assertEquals("Prime Video", found("Prime"))
        assertEquals("Disney+", found("disney plus"))
        assertEquals("Max", found("HBO"))
        assertEquals("Netflix", found("netflix app"))
    }

    @Test
    fun forgivesSmallMistakes() {
        assertEquals("Netflix", found("netflx"))
        assertEquals("Downloader", found("downloadr"))
    }

    @Test
    fun returnsNothingWhenTheAppIsNotThere() {
        assertNull(found("spotify"))
        assertNull(found(""))
        assertNull(found("   "))
        assertNull(found("xy"))
    }

    @Test
    fun normalizesNames() {
        assertEquals("primevideo", Apps.normalize("Prime Video!"))
        assertEquals("disney", Apps.normalize("Disney+"))
        assertEquals("یوٹیوب", Apps.normalize("یوٹیوب"))
    }

    @Test
    fun comparesVersions() {
        assertEquals(true, Versions.isNewer("0.1.10", "0.1.9"))
        assertEquals(true, Versions.isNewer("v0.2.0", "0.1.99"))
        assertEquals(true, Versions.isNewer("1.0", "0.9.9"))
        assertEquals(false, Versions.isNewer("0.1.9", "0.1.9"))
        assertEquals(false, Versions.isNewer("0.1.8", "0.1.9"))
        assertEquals(false, Versions.isNewer("0.1", "0.1.0"))
        assertEquals(false, Versions.isNewer("nightly", "0.1.9"))
        assertEquals(false, Versions.isNewer("0.1.9", "0.1-dev"))
    }

    @Test
    fun countsEdits() {
        assertEquals(3, Apps.editDistance("kitten", "sitting"))
        assertEquals(0, Apps.editDistance("same", "same"))
        assertEquals(4, Apps.editDistance("", "four"))
    }
}
