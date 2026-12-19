package com.naoacrtoc.app.conversation

import com.naoacrtoc.core.pipeline.Turn
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatArchiveTest {

    @Test
    fun `render uses the labels supplied by the ui`() {
        val text = ChatArchive.render(
            listOf(
                Turn(Turn.Role.USER, "hello"),
                Turn(Turn.Role.ASSISTANT, "meow"),
            ),
            title = "History",
            exportedAtPrefix = "Exported at: ",
            userLabel = "Me",
            petLabel = "Pet",
        )

        assertTrue(text.startsWith("History\n"))
        assertTrue(text.contains("Exported at: "))
        assertTrue(text.contains("Me: hello"))
        assertTrue(text.contains("Pet: meow"))
        assertFalse(text.contains("我"))
        assertFalse(text.contains("宠"))
    }

    @Test
    fun `default labels are english`() {
        val text = ChatArchive.render(listOf(Turn(Turn.Role.USER, "hi")))

        assertTrue(text.startsWith("naoacrtoc chat history\n"))
        assertTrue(text.contains("Me: hi"))
    }

    @Test
    fun `api 29 and newer use media store while older versions use the system picker`() {
        assertTrue(ChatArchive.usesSystemPicker(26))
        assertTrue(ChatArchive.usesSystemPicker(28))
        assertFalse(ChatArchive.usesSystemPicker(29))
        assertFalse(ChatArchive.usesSystemPicker(36))
    }

    @Test
    fun `utf8 writer preserves chinese labels and newlines`() {
        val out = ByteArrayOutputStream()
        val text = "History\nExported at: now\n\n我: 你好\nPet: meow\n"

        ChatArchive.writeUtf8(out, text)

        assertEquals(text, out.toString("UTF-8"))
        assertTrue(out.toByteArray().contentEquals(text.toByteArray(Charsets.UTF_8)))
    }
}
