package com.naoacrtoc.app.speech

import java.io.File
import java.net.ServerSocket
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ModelDownloaderFailureKindTest {

    private lateinit var root: File

    @Before
    fun setUp() {
        root = Files.createTempDirectory("model-failure-kind-test-").toFile()
    }

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    @Test
    fun `validation failures use stable kinds without leaking paths`() {
        val zero = ModelDownloader.Spec(
            relativePath = "llm/zero.gguf",
            url = "https://example.invalid/zero.gguf",
            sha256 = "a".repeat(64),
            sizeBytes = 0,
        )
        val zeroOutcome = ModelDownloader.downloadBlocking(zero, root) as ModelDownloader.Outcome.Failed
        assertEquals(ModelDownloader.FailureKind.INVALID_SPEC, zeroOutcome.kind)
        assertFalse(zeroOutcome.reason.contains(root.absolutePath))

        val badSha = ModelDownloader.Spec(
            relativePath = "llm/bad.gguf",
            url = "https://example.invalid/bad.gguf",
            sha256 = "not-a-sha",
            sizeBytes = 1,
        )
        val shaOutcome = ModelDownloader.downloadBlocking(badSha, root) as ModelDownloader.Outcome.Failed
        assertEquals(ModelDownloader.FailureKind.INVALID_SPEC, shaOutcome.kind)

        val http = ModelDownloader.Spec(
            relativePath = "llm/plain.gguf",
            url = "http://example.invalid/plain.gguf",
            sha256 = "a".repeat(64),
            sizeBytes = 1,
        )
        val httpOutcome = ModelDownloader.downloadBlocking(http, root) as ModelDownloader.Outcome.Failed
        assertEquals(ModelDownloader.FailureKind.HTTPS_REQUIRED, httpOutcome.kind)
    }

    @Test
    fun `path rejection omits requested path and root`() {
        val secretName = "secret-user-file.gguf"
        val spec = ModelDownloader.Spec(
            relativePath = "../$secretName",
            url = "https://example.invalid/$secretName",
            sha256 = "a".repeat(64),
            sizeBytes = 1,
        )

        val failed = ModelDownloader.downloadBlocking(spec, root) as ModelDownloader.Outcome.Failed

        assertEquals(ModelDownloader.FailureKind.PATH_REJECTED, failed.kind)
        assertFalse(failed.reason.contains(secretName))
        assertFalse(failed.reason.contains(root.absolutePath))
    }

    @Test
    fun `existing corrupt target kind omits filename and path`() {
        val spec = ModelDownloader.Spec(
            relativePath = "llm/private-name.gguf",
            url = "https://example.invalid/private-name.gguf",
            sha256 = "a".repeat(64),
            sizeBytes = 4,
        )
        val target = File(root, spec.relativePath)
        requireNotNull(target.parentFile).mkdirs()
        target.writeBytes(byteArrayOf(1, 2, 3, 4))

        val failed = ModelDownloader.downloadBlocking(spec, root) as ModelDownloader.Outcome.Failed

        assertEquals(ModelDownloader.FailureKind.TARGET_EXISTS, failed.kind)
        assertFalse(failed.reason.contains("private-name"))
        assertFalse(failed.reason.contains(root.absolutePath))
    }

    @Test
    fun `connection failure kind hides exception class and message`() {
        val port = ServerSocket(0).use { it.localPort }
        val spec = ModelDownloader.Spec(
            relativePath = "llm/net.gguf",
            url = "http://127.0.0.1:$port/model.bin",
            sha256 = "a".repeat(64),
            sizeBytes = 1,
        )

        val failed = ModelDownloader.downloadBlocking(
            spec,
            root,
            allowHttp = true,
        ) as ModelDownloader.Outcome.Failed

        assertEquals(ModelDownloader.FailureKind.NETWORK, failed.kind)
        assertEquals("下载失败", failed.reason)
        assertFalse(failed.reason.contains("Exception"))
        assertFalse(failed.reason.contains(root.absolutePath))
        assertTrue(failed.cause != null)
    }

    @Test
    fun `http error kind keeps status only`() {
        val server = com.sun.net.httpserver.HttpServer.create(
            java.net.InetSocketAddress("127.0.0.1", 0),
            0,
        )
        try {
            server.createContext("/model.bin") { exchange ->
                exchange.sendResponseHeaders(503, -1)
                exchange.close()
            }
            server.start()
            val spec = ModelDownloader.Spec(
                relativePath = "llm/model.gguf",
                url = "http://127.0.0.1:${server.address.port}/model.bin",
                sha256 = "a".repeat(64),
                sizeBytes = 10,
            )

            val failed = ModelDownloader.downloadBlocking(
                spec,
                root,
                allowHttp = true,
            ) as ModelDownloader.Outcome.Failed

            assertEquals(ModelDownloader.FailureKind.HTTP, failed.kind)
            assertEquals("HTTP 503", failed.reason)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `failure kind codes are stable and round trip`() {
        val kinds = ModelDownloader.FailureKind.entries
        assertEquals(kinds.size, kinds.map { it.code }.toSet().size)
        for (kind in kinds) {
            assertEquals(kind, ModelDownloader.FailureKind.fromCode(kind.code))
            assertTrue(kind.code.matches(Regex("[a-z_]+")))
        }
        assertEquals(
            ModelDownloader.FailureKind.UNKNOWN,
            ModelDownloader.FailureKind.fromCode(null),
        )
        assertEquals(
            ModelDownloader.FailureKind.UNKNOWN,
            ModelDownloader.FailureKind.fromCode("raw /absolute/path"),
        )
    }
}
