package dev.tvdive

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.URLDecoder
import java.util.Locale

/** One parsed HTTP request for the tiny setup server. */
class HttpRequest(
    val method: String,
    val path: String,
    val query: Map<String, String>,
    val headers: Map<String, String>,
    val body: ByteArray
) {
    fun form(): Map<String, String> = HttpParse.parseQuery(String(body, Charsets.UTF_8))
}

class HttpResponse(
    val code: Int,
    val contentType: String,
    val body: ByteArray,
    val extraHeaders: Map<String, String> = emptyMap()
) {
    fun toBytes(): ByteArray {
        val reason = when (code) {
            200 -> "OK"
            303 -> "See Other"
            400 -> "Bad Request"
            403 -> "Forbidden"
            404 -> "Not Found"
            500 -> "Internal Server Error"
            else -> "Status"
        }
        val sb = StringBuilder()
        sb.append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n")
        sb.append("Content-Type: ").append(contentType).append("\r\n")
        sb.append("Content-Length: ").append(body.size).append("\r\n")
        sb.append("Cache-Control: no-store\r\n")
        sb.append("Connection: close\r\n")
        for ((k, v) in extraHeaders) sb.append(k).append(": ").append(v).append("\r\n")
        sb.append("\r\n")
        return sb.toString().toByteArray(Charsets.ISO_8859_1) + body
    }
}

object HttpParse {
    private const val MAX_HEAD = 16 * 1024
    private const val MAX_BODY = 1024 * 1024

    /** Reads one request from the stream. Returns null when it is malformed or too large. */
    fun read(input: InputStream): HttpRequest? {
        val head = readHead(input) ?: return null
        val lines = head.split("\r\n")
        val first = lines[0].split(" ")
        if (first.size < 2) return null
        val method = first[0].uppercase(Locale.US)
        val target = first[1]
        val q = target.indexOf('?')
        val path = if (q >= 0) target.substring(0, q) else target
        val query = if (q >= 0) parseQuery(target.substring(q + 1)) else emptyMap()

        val headers = HashMap<String, String>()
        for (i in 1 until lines.size) {
            val line = lines[i]
            val colon = line.indexOf(':')
            if (colon > 0) {
                headers[line.substring(0, colon).trim().lowercase(Locale.US)] = line.substring(colon + 1).trim()
            }
        }

        val length = headers["content-length"]?.toIntOrNull() ?: 0
        if (length < 0 || length > MAX_BODY) return null
        val body = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val n = input.read(body, offset, length - offset)
            if (n < 0) break
            offset += n
        }
        if (offset < length) return null
        return HttpRequest(method, path, query, headers, body)
    }

    /** Reads up to the blank line that ends the headers. */
    private fun readHead(input: InputStream): String? {
        val buf = ByteArrayOutputStream()
        var matched = 0 // how much of "\r\n\r\n" we have seen in a row
        while (buf.size() < MAX_HEAD) {
            val b = input.read()
            if (b < 0) return null
            buf.write(b)
            val expected = if (matched == 0 || matched == 2) '\r'.code else '\n'.code
            matched = if (b == expected) matched + 1 else if (b == '\r'.code) 1 else 0
            if (matched == 4) {
                val bytes = buf.toByteArray()
                return String(bytes, 0, bytes.size - 4, Charsets.ISO_8859_1)
            }
        }
        return null
    }

    fun parseQuery(s: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (part in s.split("&")) {
            if (part.isEmpty()) continue
            val eq = part.indexOf('=')
            val key = if (eq >= 0) part.substring(0, eq) else part
            val value = if (eq >= 0) part.substring(eq + 1) else ""
            out[decode(key)] = decode(value)
        }
        return out
    }

    private fun decode(s: String): String = try {
        URLDecoder.decode(s, "UTF-8")
    } catch (e: Exception) {
        s
    }
}
