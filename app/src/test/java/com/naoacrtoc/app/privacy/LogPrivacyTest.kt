package com.naoacrtoc.app.privacy

import com.naoacrtoc.core.util.LogPrivacy
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LogPrivacyTest {

    private class SecretException(message: String) : RuntimeException(message)

    private class ExceptionWithAnExtremelyLongDiagnosticNameForTestingBounds(
        message: String,
    ) : RuntimeException(message)

    @Test
    fun `textMeta reports only length and never the content`() {
        assertEquals("len=0", LogPrivacy.textMeta(null))
        assertEquals("len=0", LogPrivacy.textMeta(""))
        assertEquals("len=5", LogPrivacy.textMeta("hello"))

        val transcript = "今天天气很好"
        val meta = LogPrivacy.textMeta(transcript)
        assertEquals("len=${transcript.length}", meta)
        assertFalse(meta.contains("天气"))

        // Kotlin length is UTF-16 code units; surrogate pairs must stay hidden.
        val withEmoji = "hi😀"
        assertEquals("len=${withEmoji.length}", LogPrivacy.textMeta(withEmoji))
        assertFalse(LogPrivacy.textMeta(withEmoji).contains("😀"))
    }

    @Test
    fun `errorCode keeps only a bounded class name and never the message`() {
        val secret = "Bearer super-secret /home/user/private"
        val code = LogPrivacy.errorCode(SecretException(secret))
        assertEquals("SecretException", code)
        assertFalse(code.contains("secret"))
        assertFalse(code.contains("Bearer"))
        assertFalse(code.contains("/home/"))

        assertEquals("IOException", LogPrivacy.errorCode(IOException(secret)))
        assertEquals("RuntimeException", LogPrivacy.errorCode(RuntimeException(secret)))
        assertEquals("Throwable", LogPrivacy.errorCode(null))

        val anonymous = object : RuntimeException(secret) {}
        val anonymousCode = LogPrivacy.errorCode(anonymous)
        assertTrue(anonymousCode.matches(Regex("[A-Za-z0-9_]{1,48}")))
        assertFalse(anonymousCode.contains("secret"))

        val longCode = LogPrivacy.errorCode(
            ExceptionWithAnExtremelyLongDiagnosticNameForTestingBounds(secret),
        )
        assertTrue(longCode.length <= 48)
        assertTrue(longCode.matches(Regex("[A-Za-z0-9_]{1,48}")))
        assertFalse(longCode.contains("secret"))
    }
}
