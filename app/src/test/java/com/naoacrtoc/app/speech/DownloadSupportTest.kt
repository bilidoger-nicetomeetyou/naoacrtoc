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

    @Test
    fun `requiredBytes saturates instead of overflowing`() {
        assertEquals(30L, DownloadSupport.requiredBytes(10, 20))
        assertEquals(0L, DownloadSupport.requiredBytes(0, 20))
        assertEquals(10L, DownloadSupport.requiredBytes(10, 0))
        assertEquals(10L, DownloadSupport.requiredBytes(10, -5))
        assertEquals(Long.MAX_VALUE, DownloadSupport.requiredBytes(Long.MAX_VALUE, 1))
        assertEquals(Long.MAX_VALUE, DownloadSupport.requiredBytes(Long.MAX_VALUE - 5, 10))
        assertEquals(Long.MAX_VALUE, DownloadSupport.requiredBytes(10, Long.MAX_VALUE))
    }

    @Test
    fun `hasEnoughSpace handles unknown free space and margin`() {
        assertTrue(DownloadSupport.hasEnoughSpace(0, 100))
        assertTrue(DownloadSupport.hasEnoughSpace(-1, 100))
        assertTrue(DownloadSupport.hasEnoughSpace(150, 100, 50))
        assertFalse(DownloadSupport.hasEnoughSpace(149, 100, 50))
        assertTrue(DownloadSupport.hasEnoughSpace(50, 0, 50))

        val need = 1024L
        val margin = ModelDownloader.SPACE_MARGIN_BYTES
        assertTrue(DownloadSupport.hasEnoughSpace(need + margin, need))
        assertFalse(DownloadSupport.hasEnoughSpace(need + margin - 1, need))
        assertFalse(DownloadSupport.hasEnoughSpace(1024, Long.MAX_VALUE, 1))
    }

    @Test
    fun `packBytesNeeded counts verified files zero and resumes part files`() {
        val doneBytes = ByteArray(32) { 1 }
        val done = File(root, "llm/done.gguf")
        requireNotNull(done.parentFile).mkdirs()
        done.writeBytes(doneBytes)

        val partTotal = 100
        val part = File(root, "llm/part.gguf.part")
        part.writeBytes(ByteArray(40) { 2 })

        val corrupt = File(root, "llm/corrupt.gguf")
        corrupt.writeBytes(ByteArray(7) { 3 })

        val oversizedPart = File(root, "llm/oversized.gguf.part")
        oversizedPart.writeBytes(ByteArray(60) { 4 })

        val specs = listOf(
            spec("llm/done.gguf", doneBytes),
            spec("llm/part.gguf", ByteArray(partTotal) { 5 }),
            spec("llm/corrupt.gguf", ByteArray(50) { 6 }),
            spec("../escape.gguf", ByteArray(30) { 7 }),
            spec("llm/oversized.gguf", ByteArray(40) { 8 }),
        )

        // done 计 0；part 剩 60；corrupt 计 50；越界路径计完整 30；超长 .part 计 40。
        assertEquals(180L, DownloadSupport.packBytesNeeded(root, specs))
    }

    @Test
    fun `packBytesNeeded saturates huge manifests`() {
        val specs = listOf(
            ModelDownloader.Spec(
                relativePath = "llm/a.gguf",
                url = "https://example.invalid/a.gguf",
                sha256 = "a".repeat(64),
                sizeBytes = Long.MAX_VALUE,
            ),
            ModelDownloader.Spec(
                relativePath = "llm/b.gguf",
                url = "https://example.invalid/b.gguf",
                sha256 = "b".repeat(64),
                sizeBytes = Long.MAX_VALUE,
            ),
        )
        assertEquals(Long.MAX_VALUE, DownloadSupport.packBytesNeeded(root, specs))
    }

    private fun spec(relativePath: String, body: ByteArray): ModelDownloader.Spec {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(body)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        return ModelDownloader.Spec(
            relativePath = relativePath,
            url = "https://example.invalid/${relativePath.substringAfterLast('/')}",
            sha256 = digest,
            sizeBytes = body.size.toLong(),
        )
    }
}
