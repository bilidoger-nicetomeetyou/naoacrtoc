package com.naoacrtoc.app.speech

import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class DownloadRetryTest {

    private lateinit var root: File
    private var server: HttpServer? = null
    private var requests = 0
    private var lastRange: String? = null

    @Before
    fun setUp() {
        root = Files.createTempDirectory("download-retry-test-").toFile()
    }

    @After
    fun tearDown() {
        server?.stop(0)
        root.deleteRecursively()
    }

    @Test
    fun `retry policy is limited to transient kinds with fixed limits and backoff`() {
        val retryable = ModelDownloader.FailureKind.entries
            .filter { DownloadRetryPolicy.isRetryable(it) }
            .toSet()
        assertEquals(
            setOf(
                ModelDownloader.FailureKind.NETWORK,
                ModelDownloader.FailureKind.INCOMPLETE,
            ),
            retryable,
        )
        assertFalse(DownloadRetryPolicy.isRetryable(ModelDownloader.FailureKind.CANCELED))
        assertFalse(DownloadRetryPolicy.isRetryable(ModelDownloader.FailureKind.HTTP))
        assertFalse(DownloadRetryPolicy.isRetryable(ModelDownloader.FailureKind.CHECKSUM))
        assertFalse(DownloadRetryPolicy.isRetryable(ModelDownloader.FailureKind.INSUFFICIENT_SPACE))
        assertFalse(DownloadRetryPolicy.isRetryable(ModelDownloader.FailureKind.STORAGE))
        assertFalse(DownloadRetryPolicy.isRetryable(ModelDownloader.FailureKind.PROTOCOL))
        assertFalse(DownloadRetryPolicy.isRetryable(ModelDownloader.FailureKind.PATH_REJECTED))
        assertFalse(DownloadRetryPolicy.isRetryable(ModelDownloader.FailureKind.MANIFEST))
        assertFalse(DownloadRetryPolicy.isRetryable(ModelDownloader.FailureKind.IO))
        assertFalse(DownloadRetryPolicy.isRetryable(ModelDownloader.FailureKind.UNKNOWN))

        assertEquals(3, DownloadRetryPolicy.MAX_ATTEMPTS)
        assertEquals(2, DownloadRetryPolicy.MAX_RETRIES)
        assertEquals(1_000L, DownloadRetryPolicy.backoffMs(1))
        assertEquals(3_000L, DownloadRetryPolicy.backoffMs(2))
        assertEquals(0L, DownloadRetryPolicy.backoffMs(0))
        assertEquals(0L, DownloadRetryPolicy.backoffMs(3))

        val defaults = ModelDownloads.State()
        assertEquals(0, defaults.retryCount)
        assertEquals(DownloadRetryPolicy.MAX_RETRIES, defaults.maxRetries)
    }

    @Test
    fun `transient failures exhaust three attempts then return the last failure`() = runBlocking {
        val sleeps = mutableListOf<Long>()
        val retries = mutableListOf<Triple<Int, Long, ModelDownloader.FailureKind>>()
        var attempts = 0
        val outcome = downloadFileWithRetry(
            spec = plainSpec(),
            root = root,
            onRetry = { retry, delayMs, kind ->
                retries += Triple(retry, delayMs, kind)
            },
            sleep = { sleeps += it },
            download = { _, _, _ ->
                attempts++
                val kind = if (attempts == 1) {
                    ModelDownloader.FailureKind.NETWORK
                } else {
                    ModelDownloader.FailureKind.INCOMPLETE
                }
                ModelDownloader.Outcome.Failed(
                    kind = kind,
                    reason = "raw /private/path detail",
                    cause = IllegalStateException("secret stack detail"),
                )
            },
        )

        val failed = outcome as ModelDownloader.Outcome.Failed
        assertEquals(ModelDownloader.FailureKind.INCOMPLETE, failed.kind)
        assertEquals(3, attempts)
        assertEquals(listOf(1_000L, 3_000L), sleeps)
        assertEquals(
            listOf(
                Triple(1, 1_000L, ModelDownloader.FailureKind.NETWORK),
                Triple(2, 3_000L, ModelDownloader.FailureKind.INCOMPLETE),
            ),
            retries,
        )
    }

    @Test
    fun `transient failure can succeed on the third attempt`() = runBlocking {
        val sleeps = mutableListOf<Long>()
        var attempts = 0
        val outcome = downloadFileWithRetry(
            spec = plainSpec(),
            root = root,
            sleep = { sleeps += it },
            download = { _, _, _ ->
                attempts++
                when (attempts) {
                    1 -> ModelDownloader.Outcome.Failed(ModelDownloader.FailureKind.NETWORK, "offline")
                    2 -> ModelDownloader.Outcome.Failed(ModelDownloader.FailureKind.INCOMPLETE, "short read")
                    else -> ModelDownloader.Outcome.Success(File(root, "llm/model.gguf"), 1024)
                }
            },
        )

        assertTrue("expected success, got $outcome", outcome is ModelDownloader.Outcome.Success)
        assertEquals(3, attempts)
        assertEquals(listOf(1_000L, 3_000L), sleeps)
    }

    @Test
    fun `non retryable failures stop after one attempt`() = runBlocking {
        val nonRetryable = ModelDownloader.FailureKind.entries
            .filterNot { DownloadRetryPolicy.isRetryable(it) }
        assertTrue(nonRetryable.isNotEmpty())
        for (kind in nonRetryable) {
            var attempts = 0
            var sleeps = 0
            var retries = 0
            val outcome = downloadFileWithRetry(
                spec = plainSpec(),
                root = root,
                onRetry = { _, _, _ -> retries++ },
                sleep = { sleeps++ },
                download = { _, _, _ ->
                    attempts++
                    ModelDownloader.Outcome.Failed(kind, "limited reason")
                },
            )

            assertEquals(kind, (outcome as ModelDownloader.Outcome.Failed).kind)
            assertEquals("kind=$kind attempts", 1, attempts)
            assertEquals("kind=$kind sleeps", 0, sleeps)
            assertEquals("kind=$kind retries", 0, retries)
        }
    }

    @Test
    fun `cancellation during retry backoff propagates without another attempt`() = runBlocking {
        var attempts = 0
        var retryCallbacks = 0
        var caught: CancellationException? = null
        val enteredBackoff = CompletableDeferred<Long>()
        val job = launch {
            try {
                downloadFileWithRetry(
                    spec = plainSpec(),
                    root = root,
                    onRetry = { _, _, _ -> retryCallbacks++ },
                    sleep = { delayMs ->
                        enteredBackoff.complete(delayMs)
                        delay(60_000)
                    },
                    download = { _, _, _ ->
                        attempts++
                        ModelDownloader.Outcome.Failed(ModelDownloader.FailureKind.NETWORK, "offline")
                    },
                )
            } catch (e: CancellationException) {
                caught = e
                throw e
            }
        }

        assertEquals(1_000L, enteredBackoff.await())
        job.cancelAndJoin()
        assertTrue("cancellation was not propagated", caught is CancellationException)
        assertEquals(1, attempts)
        assertEquals(1, retryCallbacks)
    }

    @Test
    fun `transient interruption auto retries and resumes from the part file`() = runBlocking {
        val body = body(128 * 1024)
        val half = body.size / 2
        val spec = spec(body, startServer(body, transientFailures = 1))
        val delays = mutableListOf<Long>()
        val retriedKinds = mutableListOf<ModelDownloader.FailureKind>()

        val outcome = downloadFileWithRetry(
            spec = spec,
            root = root,
            onRetry = { _, delayMs, kind ->
                delays += delayMs
                retriedKinds += kind
            },
            sleep = {},
            download = { s, r, p ->
                ModelDownloader.downloadBlocking(s, r, p, allowHttp = true)
            },
        )

        assertTrue("expected success, got $outcome", outcome is ModelDownloader.Outcome.Success)
        assertEquals(2, requests)
        assertEquals(listOf(1_000L), delays)
        assertEquals(listOf(ModelDownloader.FailureKind.INCOMPLETE), retriedKinds)
        assertEquals("bytes=$half-", lastRange)
        assertArrayEquals(body, File(root, spec.relativePath).readBytes())
    }

    @Test
    fun `exhausted automatic retries keep part for manual retry and resume`() = runBlocking {
        val body = body(64 * 1024)
        val half = body.size / 2
        val spec = spec(body, startServer(body, transientFailures = 3))
        val delays = mutableListOf<Long>()

        val first = downloadFileWithRetry(
            spec = spec,
            root = root,
            onRetry = { _, delayMs, _ -> delays += delayMs },
            sleep = {},
            download = { s, r, p ->
                ModelDownloader.downloadBlocking(s, r, p, allowHttp = true)
            },
        )

        val failed = first as ModelDownloader.Outcome.Failed
        assertEquals(ModelDownloader.FailureKind.INCOMPLETE, failed.kind)
        assertEquals(listOf(1_000L, 3_000L), delays)
        assertEquals(3, requests)
        val target = File(root, spec.relativePath)
        val part = File(target.parentFile, "${target.name}.part")
        assertFalse(target.exists())
        assertTrue(part.isFile)
        assertEquals(half.toLong(), part.length())

        val second = downloadFileWithRetry(
            spec = spec,
            root = root,
            onRetry = { _, _, _ -> error("manual retry should not need an automatic retry") },
            sleep = { error("manual retry should not back off") },
            download = { s, r, p ->
                ModelDownloader.downloadBlocking(s, r, p, allowHttp = true)
            },
        )

        assertTrue("expected resumed success, got $second", second is ModelDownloader.Outcome.Success)
        assertEquals(4, requests)
        assertEquals("bytes=$half-", lastRange)
        assertArrayEquals(body, target.readBytes())
        assertFalse(part.exists())
    }

    private fun plainSpec(): ModelDownloader.Spec = ModelDownloader.Spec(
        relativePath = "llm/model.gguf",
        url = "https://example.invalid/model.gguf",
        sha256 = "0".repeat(64),
        sizeBytes = 1024,
    )

    private fun spec(body: ByteArray, url: String): ModelDownloader.Spec =
        ModelDownloader.Spec(
            relativePath = "llm/model.gguf",
            url = url,
            sha256 = sha256Hex(body),
            sizeBytes = body.size.toLong(),
        )

    private fun body(size: Int): ByteArray = ByteArray(size) { (it % 251).toByte() }

    private fun startServer(body: ByteArray, transientFailures: Int): String {
        var remainingFailures = transientFailures
        val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        http.createContext("/model.bin") { exchange ->
            requests++
            val range = exchange.requestHeaders.getFirst("Range")
            lastRange = range
            if (remainingFailures > 0) {
                remainingFailures--
                val half = body.size / 2
                exchange.sendResponseHeaders(200, 0)
                exchange.responseBody.use { it.write(body, 0, half) }
            } else {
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
