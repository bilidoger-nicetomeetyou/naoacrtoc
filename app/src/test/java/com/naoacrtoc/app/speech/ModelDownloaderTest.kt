package com.naoacrtoc.app.speech

import com.sun.net.httpserver.HttpExchange
import java.io.File
import java.net.ServerSocket
import java.nio.file.Files
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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

    @Test
    fun `rejects non positive size before network`() {
        val spec = ModelDownloader.Spec(
            relativePath = "llm/zero.gguf",
            url = "https://example.invalid/zero.gguf",
            sha256 = sha256Hex(byteArrayOf(1)),
            sizeBytes = 0,
        )

        val outcome = ModelDownloader.downloadBlocking(spec, root)

        assertTrue((outcome as ModelDownloader.Outcome.Failed).reason.contains("sizeBytes"))
        assertEquals(0, requests)
    }

    @Test
    fun `rejects malformed sha256 before network`() {
        val spec = ModelDownloader.Spec(
            relativePath = "llm/bad.gguf",
            url = "https://example.invalid/bad.gguf",
            sha256 = "abc",
            sizeBytes = 1,
        )

        val outcome = ModelDownloader.downloadBlocking(spec, root)

        assertTrue((outcome as ModelDownloader.Outcome.Failed).reason.contains("SHA-256"))
        assertEquals(0, requests)
    }

    @Test
    fun `rejects absolute paths before network`() {
        val spec = ModelDownloader.Spec(
            relativePath = "/tmp/escape.gguf",
            url = "https://example.invalid/escape.gguf",
            sha256 = sha256Hex(byteArrayOf(1)),
            sizeBytes = 1,
        )

        val outcome = ModelDownloader.downloadBlocking(spec, root)

        assertTrue((outcome as ModelDownloader.Outcome.Failed).reason.contains("越界"))
        assertEquals(0, requests)
    }

    @Test
    fun `allowHttp never opens non loopback hosts`() {
        val spec = ModelDownloader.Spec(
            relativePath = "llm/x.gguf",
            url = "http://example.com/x.gguf",
            sha256 = sha256Hex(byteArrayOf(1)),
            sizeBytes = 1,
        )

        val outcome = ModelDownloader.downloadBlocking(spec, root, allowHttp = true)

        assertTrue((outcome as ModelDownloader.Outcome.Failed).reason.contains("HTTPS"))
        assertEquals(0, requests)
    }

    @Test
    fun `corrupt existing target is not overwritten`() {
        val body = body(32 * 1024)
        val spec = spec(body, "https://example.invalid/model.gguf")
        val target = File(root, spec.relativePath)
        target.parentFile.mkdirs()
        target.writeBytes(ByteArray(8) { 1 })

        val outcome = ModelDownloader.downloadBlocking(spec, root)

        assertTrue((outcome as ModelDownloader.Outcome.Failed).reason.contains("目标文件已存在"))
        assertEquals(8L, target.length())
        assertEquals(0, requests)
    }

    @Test
    fun `http 500 is reported`() {
        val body = body(1024)
        val spec = spec(body, serveHandler { exchange -> respondStatus(exchange, 500) })

        val outcome = ModelDownloader.downloadBlocking(spec, root, allowHttp = true)

        assertTrue((outcome as ModelDownloader.Outcome.Failed).reason.contains("HTTP 500"))
    }

    @Test
    fun `http 416 is reported`() {
        val body = body(1024)
        val spec = spec(body, serveHandler { exchange -> respondStatus(exchange, 416) })

        val outcome = ModelDownloader.downloadBlocking(spec, root, allowHttp = true)

        assertTrue((outcome as ModelDownloader.Outcome.Failed).reason.contains("续传"))
    }

    @Test
    fun `206 without content range is rejected`() {
        val body = body(16 * 1024)
        val spec = spec(
            body,
            serveHandler { exchange ->
                exchange.sendResponseHeaders(206, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            },
        )
        seedPart(spec, body, body.size / 2)

        val outcome = ModelDownloader.downloadBlocking(spec, root, allowHttp = true)

        assertTrue((outcome as ModelDownloader.Outcome.Failed).reason.contains("Content-Range"))
    }

    @Test
    fun `206 with mismatched start is rejected`() {
        val body = body(16 * 1024)
        val spec = spec(
            body,
            serveHandler { exchange ->
                exchange.responseHeaders.add(
                    "Content-Range",
                    "bytes 0-${body.size - 1}/${body.size}",
                )
                exchange.sendResponseHeaders(206, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            },
        )
        seedPart(spec, body, body.size / 2)

        val outcome = ModelDownloader.downloadBlocking(spec, root, allowHttp = true)

        assertTrue((outcome as ModelDownloader.Outcome.Failed).reason.contains("续传位置不一致"))
    }

    @Test
    fun `declared content length mismatch is rejected`() {
        val body = body(16 * 1024)
        val spec = spec(
            body,
            serveHandler { exchange ->
                val declared = body.size - 1
                exchange.sendResponseHeaders(200, declared.toLong())
                exchange.responseBody.use { it.write(body, 0, declared) }
            },
        )

        val outcome = ModelDownloader.downloadBlocking(spec, root, allowHttp = true)

        assertTrue((outcome as ModelDownloader.Outcome.Failed).reason.contains("文件大小不一致"))
    }

    @Test
    fun `connection failure is reported`() {
        val port = ServerSocket(0).use { it.localPort }
        val spec = ModelDownloader.Spec(
            relativePath = "llm/net.gguf",
            url = "http://127.0.0.1:$port/model.bin",
            sha256 = sha256Hex(byteArrayOf(1)),
            sizeBytes = 1,
        )

        val outcome = ModelDownloader.downloadBlocking(spec, root, allowHttp = true)

        val failed = outcome as ModelDownloader.Outcome.Failed
        assertTrue(failed.reason.contains("下载失败"))
        assertTrue(failed.cause != null)
    }

    @Test
    fun `chunked interruption keeps part and resumes`() {
        val body = body(256 * 1024)
        val half = body.size / 2
        val spec = spec(
            body,
            serveHandler { exchange ->
                lastRange = exchange.requestHeaders.getFirst("Range")
                val start = rangeStart(exchange)
                if (start == 0) {
                    exchange.sendResponseHeaders(200, 0)
                    exchange.responseBody.use { it.write(body, 0, half) }
                } else {
                    exchange.responseHeaders.add(
                        "Content-Range",
                        "bytes $start-${body.size - 1}/${body.size}",
                    )
                    exchange.sendResponseHeaders(206, (body.size - start).toLong())
                    exchange.responseBody.use { it.write(body, start, body.size - start) }
                }
            },
        )
        val target = File(root, spec.relativePath)
        val part = File(target.parentFile, "${target.name}.part")

        val first = ModelDownloader.downloadBlocking(spec, root, allowHttp = true)
        assertTrue("expected interruption, got $first", first is ModelDownloader.Outcome.Failed)
        assertTrue(part.isFile)
        assertEquals(half.toLong(), part.length())

        val second = ModelDownloader.downloadBlocking(spec, root, allowHttp = true)
        assertTrue("expected success, got $second", second is ModelDownloader.Outcome.Success)
        assertEquals("bytes=$half-", lastRange)
        assertArrayEquals(body, target.readBytes())
        assertFalse(part.exists())
    }

    @Test
    fun `oversized part file is discarded`() {
        val body = body(64 * 1024)
        val spec = spec(body, serve(body))
        val target = File(root, spec.relativePath)
        target.parentFile.mkdirs()
        val part = File(target.parentFile, "${target.name}.part")
        part.writeBytes(ByteArray(body.size + 1))

        val outcome = ModelDownloader.downloadBlocking(spec, root, allowHttp = true)

        assertTrue("expected success, got $outcome", outcome is ModelDownloader.Outcome.Success)
        assertArrayEquals(body, target.readBytes())
        assertFalse(part.exists())
        assertNull(lastRange)
    }

    @Test
    fun `corrupt full size part is rebuilt`() {
        val body = body(64 * 1024)
        val spec = spec(body, serve(body))
        val target = File(root, spec.relativePath)
        target.parentFile.mkdirs()
        val part = File(target.parentFile, "${target.name}.part")
        part.writeBytes(ByteArray(body.size) { 7 })

        val outcome = ModelDownloader.downloadBlocking(spec, root, allowHttp = true)

        assertTrue("expected success, got $outcome", outcome is ModelDownloader.Outcome.Success)
        assertArrayEquals(body, target.readBytes())
        assertFalse(part.exists())
        assertNull(lastRange)
    }

    @Test
    fun `insufficient space is reported before network`() {
        val spec = ModelDownloader.Spec(
            relativePath = "llm/huge.gguf",
            url = "http://127.0.0.1:1/huge.gguf",
            sha256 = sha256Hex(byteArrayOf(1)),
            sizeBytes = Long.MAX_VALUE / 4,
        )

        val outcome = ModelDownloader.downloadBlocking(spec, root, allowHttp = true)

        assertTrue((outcome as ModelDownloader.Outcome.Failed).reason.contains("空间不足"))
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

    private fun seedPart(spec: ModelDownloader.Spec, body: ByteArray, length: Int) {
        val target = File(root, spec.relativePath)
        val parent = target.parentFile ?: error("no parent for ${target.path}")
        parent.mkdirs()
        File(parent, "${target.name}.part").writeBytes(body.copyOfRange(0, length))
    }

    private fun serveHandler(handler: (HttpExchange) -> Unit): String {
        val http = com.sun.net.httpserver.HttpServer.create(
            java.net.InetSocketAddress("127.0.0.1", 0),
            0,
        )
        http.createContext("/model.bin") { exchange ->
            requests++
            handler(exchange)
        }
        http.start()
        server = http
        return "http://127.0.0.1:${http.address.port}/model.bin"
    }

    private fun respondStatus(exchange: HttpExchange, code: Int) {
        exchange.sendResponseHeaders(code, -1)
        exchange.close()
    }

    private fun rangeStart(exchange: HttpExchange): Int =
        exchange.requestHeaders.getFirst("Range")
            ?.let { Regex("""bytes=(\d+)-""").find(it)?.groupValues?.get(1)?.toIntOrNull() }
            ?: 0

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
