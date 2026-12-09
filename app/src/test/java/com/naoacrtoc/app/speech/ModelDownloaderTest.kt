package com.naoacrtoc.app.speech

import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ModelDownloaderTest {

    private lateinit var root: File
    private var requests = 0
    private var lastRange: String? = null
    private var server: com.sun.net.httpserver.HttpServer? = null

    @Before
    fun setUp() {
        root = Files.createTempDirectory("model-downloader-test-").toFile()
    }

    @After
    fun tearDown() {
        server?.stop(0)
        root.deleteRecursively()
    }

    @Test
    fun `downloads verifies and promotes`() {
        val body = body(2 * 1024 * 1024 + 123)
        val spec = spec(body, serve(body))

        val outcome = ModelDownloader.downloadBlocking(spec, root, allowHttp = true)

        assertTrue("expected success, got $outcome", outcome is ModelDownloader.Outcome.Success)
        val target = File(root, spec.relativePath)
        assertArrayEquals(body, target.readBytes())
        assertFalse(File(target.parentFile, "${target.name}.part").exists())
        assertEquals(1, requests)
    }

    @Test
    fun `resumes from part file with Range`() {
        val body = body(1024 * 1024 + 321)
        val spec = spec(body, serve(body))
        val target = File(root, spec.relativePath)
        target.parentFile.mkdirs()
        val part = File(target.parentFile, "${target.name}.part")
        val half = body.size / 2
        part.writeBytes(body.copyOfRange(0, half))

        val outcome = ModelDownloader.downloadBlocking(spec, root, allowHttp = true)

        assertTrue("expected success, got $outcome", outcome is ModelDownloader.Outcome.Success)
        assertEquals("bytes=$half-", lastRange)
        assertArrayEquals(body, target.readBytes())
        assertFalse(part.exists())
    }

    @Test
    fun `checksum mismatch removes part file`() {
        val body = body(128 * 1024)
        val spec = ModelDownloader.Spec(
            relativePath = "llm/bad.gguf",
            url = serve(body),
            sha256 = sha256Hex("different".toByteArray()),
            sizeBytes = body.size.toLong(),
        )

        val outcome = ModelDownloader.downloadBlocking(spec, root, allowHttp = true)

        assertTrue("expected failure, got $outcome", outcome is ModelDownloader.Outcome.Failed)
        val target = File(root, spec.relativePath)
        assertFalse(target.exists())
        assertFalse(File(target.parentFile, "${target.name}.part").exists())
    }

    @Test
    fun `already present file avoids network`() {
        val body = body(64 * 1024)
        val spec = ModelDownloader.Spec(
            relativePath = "llm/existing.gguf",
            url = "https://example.invalid/existing.gguf",
            sha256 = sha256Hex(body),
            sizeBytes = body.size.toLong(),
        )
        val target = File(root, spec.relativePath)
        target.parentFile.mkdirs()
        target.writeBytes(body)

        val outcome = ModelDownloader.downloadBlocking(spec, root)

        assertTrue("expected already present, got $outcome", outcome is ModelDownloader.Outcome.AlreadyPresent)
        assertEquals(0, requests)
    }

    @Test
    fun `public entry rejects plain http`() {
        val spec = ModelDownloader.Spec(
            relativePath = "llm/x.gguf",
            url = "http://127.0.0.1:1/x.gguf",
            sha256 = sha256Hex(byteArrayOf(1)),
            sizeBytes = 1,
        )

        val outcome = runBlocking { ModelDownloader.download(spec, root) }

        assertTrue("expected failure, got $outcome", outcome is ModelDownloader.Outcome.Failed)
        assertTrue((outcome as ModelDownloader.Outcome.Failed).reason.contains("HTTPS"))
        assertEquals(0, requests)
    }

    @Test
    fun `path traversal is rejected before network`() {
        val spec = ModelDownloader.Spec(
            relativePath = "../escape.gguf",
            url = "https://example.invalid/escape.gguf",
            sha256 = sha256Hex(byteArrayOf(1)),
            sizeBytes = 1,
        )

        val outcome = runBlocking { ModelDownloader.download(spec, root) }

        assertTrue("expected failure, got $outcome", outcome is ModelDownloader.Outcome.Failed)
        assertTrue((outcome as ModelDownloader.Outcome.Failed).reason.contains("越界"))
        assertEquals(0, requests)
    }

    private fun spec(body: ByteArray, url: String): ModelDownloader.Spec =
        ModelDownloader.Spec(
            relativePath = "llm/model.gguf",
            url = url,
            sha256 = sha256Hex(body),
            sizeBytes = body.size.toLong(),
        )

    private fun body(size: Int): ByteArray = ByteArray(size) { (it % 251).toByte() }

    private fun serve(body: ByteArray): String {
        val http = com.sun.net.httpserver.HttpServer.create(
            java.net.InetSocketAddress("127.0.0.1", 0),
            0,
        )
        http.createContext("/model.bin") { exchange ->
            requests++
            val range = exchange.requestHeaders.getFirst("Range")
            lastRange = range
            val start = range
                ?.let { Regex("""bytes=(\d+)-""").find(it)?.groupValues?.get(1)?.toIntOrNull() }
                ?: 0
            if (start > 0) {
                exchange.responseHeaders.add(
                    "Content-Range",
                    "bytes $start-${body.size - 1}/${body.size}",
                )
                exchange.sendResponseHeaders(206, (body.size - start).toLong())
            } else {
                exchange.sendResponseHeaders(200, body.size.toLong())
            }
            exchange.responseBody.use { it.write(body, start, body.size - start) }
        }
        http.start()
        server = http
        return "http://127.0.0.1:${http.address.port}/model.bin"
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}
