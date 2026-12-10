package com.naoacrtoc.app.conversation

import com.naoacrtoc.core.pipeline.Turn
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
}
