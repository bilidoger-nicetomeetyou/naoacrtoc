package com.naoacrtoc.app.speech

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class SherpaAsrRouteTest {

    @Test
    fun `active route id is the sensevoice model`() {
        assertEquals("sherpa-sensevoice-small-int8", SherpaAsrEngine.ENGINE_ID)
    }

    @Test
    fun `rollback transducer keeps its own route id`() {
        assertEquals("sherpa-zipformer-zh-en-trans", SherpaAsrEngine.TRANSDUCER_ENGINE_ID)
        assertNotEquals(SherpaAsrEngine.ENGINE_ID, SherpaAsrEngine.TRANSDUCER_ENGINE_ID)
    }

    @Test
    fun `asr route registry only registers the active model`() {
        val entry = AppRouteRegistry.asrCandidates(File(".")).single()
        assertEquals(SherpaAsrEngine.ENGINE_ID, entry.engineId)
    }
}
