package com.naoacrtoc.app.speech

import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class DownloadSupportTest {

    private lateinit var root: File

    @Before
    fun setUp() {
        root = Files.createTempDirectory("download-support-test-").toFile()
    }

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    @Test
    fun `sha256 matches known vector`() {
        val file = File(root, "abc.bin")
        file.writeBytes("abc".toByteArray())
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            DownloadSupport.sha256(file),
        )
    }

    @Test
    fun `resolveInside accepts nested path`() {
        val file = DownloadSupport.resolveInside(root, "llm/model.gguf")
        assertEquals(File(root.canonicalFile, "llm/model.gguf"), file)
    }

    @Test
    fun `resolveInside rejects traversal and absolute paths`() {
        assertNull(DownloadSupport.resolveInside(root, "../escape.gguf"))
        assertNull(DownloadSupport.resolveInside(root, "llm/../../escape.gguf"))
        assertNull(DownloadSupport.resolveInside(root, "/etc/passwd"))
        assertNull(DownloadSupport.resolveInside(root, "llm//model.gguf"))
        assertNull(DownloadSupport.resolveInside(root, "."))
        assertNull(DownloadSupport.resolveInside(root, ""))
    }

    @Test
    fun `content range parser accepts standard forms`() {
        assertEquals(100L, DownloadSupport.contentRangeStart("bytes 100-199/200"))
        assertEquals(0L, DownloadSupport.contentRangeStart("bytes 0-0/1"))
        assertEquals(5L, DownloadSupport.contentRangeStart("bytes 5-9/*"))
        assertNull(DownloadSupport.contentRangeStart("bytes */200"))
        assertNull(DownloadSupport.contentRangeStart("100-199/200"))
        assertNull(DownloadSupport.contentRangeStart(null))
    }

    @Test
    fun `sha256 format validation`() {
        assertTrue(DownloadSupport.isSha256("a".repeat(64)))
        assertTrue(DownloadSupport.isSha256("0123456789abcdef".repeat(4)))
        assertFalse(DownloadSupport.isSha256("a".repeat(63)))
        assertFalse(DownloadSupport.isSha256("g".repeat(64)))
    }

    @Test
    fun `bytesNeeded never goes negative`() {
        assertEquals(60L, DownloadSupport.bytesNeeded(100, 40))
        assertEquals(0L, DownloadSupport.bytesNeeded(100, 100))
        assertEquals(0L, DownloadSupport.bytesNeeded(100, 120))
    }
}
