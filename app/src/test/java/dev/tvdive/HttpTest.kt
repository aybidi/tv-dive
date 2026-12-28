package dev.tvdive

import java.io.ByteArrayInputStream
import java.net.URLEncoder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HttpTest {
    private fun read(raw: ByteArray): HttpRequest? = HttpParse.read(ByteArrayInputStream(raw))

    @Test
    fun parsesGetWithQuery() {
        val raw = "GET /log?t=abc123&x=a%20b+c HTTP/1.1\r\nHost: 192.168.1.5:8765\r\nUser-Agent: test\r\n\r\n"
        val request = read(raw.toByteArray())
        assertNotNull(request)
        assertEquals("GET", request!!.method)
        assertEquals("/log", request.path)
        assertEquals("abc123", request.query["t"])
        assertEquals("a b c", request.query["x"])
        assertEquals("192.168.1.5:8765", request.headers["host"])
        assertEquals(0, request.body.size)
    }

    @Test
    fun parsesPostedFormWithUrduAndSymbols() {
        val body = "text=" + URLEncoder.encode("یوٹیوب کھولو", "UTF-8") + "&claude_key=sk-ant-1%2B2%3D&empty="
        val bytes = body.toByteArray(Charsets.UTF_8)
        val head = "POST /say?t=tok HTTP/1.1\r\nContent-Type: application/x-www-form-urlencoded\r\nContent-Length: " +
            bytes.size + "\r\n\r\n"
        val request = read(head.toByteArray() + bytes)
        assertNotNull(request)
        assertEquals("POST", request!!.method)
        assertEquals("/say", request.path)
        assertEquals("tok", request.query["t"])
        val form = request.form()
        assertEquals("یوٹیوب کھولو", form["text"])
        assertEquals("sk-ant-1+2=", form["claude_key"])
        assertEquals("", form["empty"])
    }

    @Test
    fun rejectsABodyThatIsCutShort() {
        val raw = "POST /save HTTP/1.1\r\nContent-Length: 50\r\n\r\nshort"
        assertNull(read(raw.toByteArray()))
    }

    @Test
    fun rejectsSomethingThatIsNotHttp() {
        assertNull(read("hello".toByteArray()))
        assertNull(read(ByteArray(0)))
    }

    @Test
    fun rejectsAHugeBody() {
        val raw = "POST /save HTTP/1.1\r\nContent-Length: 99999999\r\n\r\n"
        assertNull(read(raw.toByteArray()))
    }

    @Test
    fun writesARedirect() {
        val response = HttpResponse(303, "text/plain; charset=utf-8", ByteArray(0), mapOf("Location" to "/?t=x"))
        val text = String(response.toBytes(), Charsets.ISO_8859_1)
        assertTrue(text.startsWith("HTTP/1.1 303 See Other\r\n"))
        assertTrue(text.contains("Location: /?t=x\r\n"))
        assertTrue(text.contains("Content-Length: 0\r\n"))
        assertTrue(text.endsWith("\r\n\r\n"))
    }

    @Test
    fun writesABodyWithItsLength() {
        val body = "سلام".toByteArray(Charsets.UTF_8)
        val bytes = HttpResponse(200, "text/plain; charset=utf-8", body).toBytes()
        val text = String(bytes, Charsets.ISO_8859_1)
        assertTrue(text.startsWith("HTTP/1.1 200 OK\r\n"))
        assertTrue(text.contains("Content-Length: " + body.size + "\r\n"))
        assertEquals("سلام", String(bytes, bytes.size - body.size, body.size, Charsets.UTF_8))
    }

    @Test
    fun escapesHtml() {
        assertEquals("&lt;a href=&quot;x&quot;&gt;&amp;&#39;", SetupServer.esc("<a href=\"x\">&'"))
    }
}
