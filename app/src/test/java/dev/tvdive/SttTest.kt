package dev.tvdive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SttTest {
    @Test
    fun keepsFinalTokensAndReplacesThePreview() {
        val acc = SttAccumulator()
        acc.onMessage(
            """{"tokens":[{"text":"You","is_final":true,"language":"en"},{"text":"Tube","is_final":true},{"text":" kho","is_final":false}]}"""
        )
        assertEquals("YouTube kho", acc.text())
        acc.onMessage("""{"tokens":[{"text":" kholo","is_final":true,"language":"ur"}]}""")
        assertEquals("YouTube kholo", acc.text())
        assertFalse(acc.endpoint)
        assertFalse(acc.finished)
        assertNull(acc.error)
        assertEquals("ur", acc.language)
    }

    @Test
    fun joinsUrduTokens() {
        val acc = SttAccumulator()
        acc.onMessage("""{"tokens":[{"text":"یوٹیوب","is_final":true},{"text":" کھولو","is_final":true}]}""")
        assertEquals("یوٹیوب کھولو", acc.text())
    }

    @Test
    fun endTokenMarksTheEndpointAndIsNotSpeech() {
        val acc = SttAccumulator()
        acc.onMessage("""{"tokens":[{"text":"Pause","is_final":true},{"text":"<end>","is_final":true}]}""")
        assertTrue(acc.endpoint)
        assertEquals("Pause", acc.text())
    }

    @Test
    fun aPreviewEndTokenIsNotAnEndpointYet() {
        val acc = SttAccumulator()
        acc.onMessage("""{"tokens":[{"text":"Pause","is_final":false},{"text":"<end>","is_final":false}]}""")
        assertFalse(acc.endpoint)
        assertEquals("Pause", acc.text())
    }

    @Test
    fun readsTheFinishedFlag() {
        val acc = SttAccumulator()
        acc.onMessage("""{"tokens":[],"final_audio_proc_ms":500,"total_audio_proc_ms":500,"finished":true}""")
        assertTrue(acc.finished)
        assertEquals("", acc.text())
    }

    @Test
    fun reportsErrors() {
        val acc = SttAccumulator()
        acc.onMessage("""{"error_code":400,"error_type":"invalid_request","error_message":"Unknown field.","request_id":"abc"}""")
        assertEquals("invalid_request: Unknown field.", acc.error)
        assertEquals(400, acc.errorCode)
    }

    @Test
    fun explainsARefusedKeyInPlainWords() {
        val byCode = SttAccumulator()
        byCode.onMessage("""{"error_code":401,"error_message":"Incorrect API key provided."}""")
        assertTrue(byCode.error!!.contains("did not accept the API key"))
        val byType = SttAccumulator()
        byType.onMessage("""{"error_type":"unauthenticated","error_message":"Incorrect API key provided."}""")
        assertTrue(byType.error!!.contains("did not accept the API key"))
    }

    @Test
    fun ignoresGarbage() {
        val acc = SttAccumulator()
        acc.onMessage("not json at all")
        acc.onMessage("")
        assertEquals("", acc.text())
        assertNull(acc.error)
    }
}
