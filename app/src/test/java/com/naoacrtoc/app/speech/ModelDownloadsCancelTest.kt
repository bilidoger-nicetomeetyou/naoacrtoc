package com.naoacrtoc.app.speech

import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ModelDownloadsCancelTest {

    private lateinit var root: File
    private lateinit var scope: CoroutineScope

    @Before
    fun setUp() {
        root = Files.createTempDirectory("download-cancel-test-").toFile()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    }

    @After
    fun tearDown() {
        scope.cancel()
        root.deleteRecursively()
    }

    @Test
    fun `cancel resets state idempotently and preserves completed and part files`() = runBlocking {
        val body1 = body(1024, 1)
        val body2 = body(2048, 2)
        val body3 = body(512, 3)
        val spec1 = spec("tts/a.bin", body1)
        val spec2 = spec("tts/b.bin", body2)
        val spec3 = spec("tts/c.bin", body3)
        val pack = pack("base", spec1, spec2, spec3)

        val target1 = write(root, spec1.relativePath, body1)
        val partial = body2.copyOfRange(0, 700)
        val part2 = write(root, "${spec2.relativePath}.part", partial)
        val startedSecond = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        var thirdCalls = 0
        var markInstalledCalls = 0
        val flow = MutableStateFlow(ModelDownloads.State())
        val controller = DownloadTaskController(scope, flow)
        val finished = CompletableDeferred<Unit>()

        val launched = controller.start(
            initialState = ModelDownloads.State(
                running = true,
                packId = "base",
                totalBytes = pack.totalBytes,
                filesTotal = pack.files.size,
            ),
        ) {
            try {
                downloadPackFiles(
                    packId = pack.id,
                    pack = pack,
                    root = root,
                    getState = { flow.value },
                    setState = { controller.updateState(it) },
                    checkActive = { currentCoroutineContext().ensureActive() },
                    markInstalled = {
                        markInstalledCalls++
                        true
                    },
                    downloadFile = { spec, modelRoot, onProgress, _ ->
                        when (spec.relativePath) {
                            spec1.relativePath -> ModelDownloader.Outcome.AlreadyPresent(
                                File(modelRoot, spec.relativePath),
                            )
                            spec2.relativePath -> {
                                assertArrayEquals(partial, part2.readBytes())
                                onProgress(partial.size.toLong(), body2.size.toLong())
                                startedSecond.complete(Unit)
                                gate.await()
                                error("canceled file must not continue")
                            }
                            spec3.relativePath -> {
                                thirdCalls++
                                write(modelRoot, spec.relativePath, body3)
                                ModelDownloader.Outcome.Success(
                                    File(modelRoot, spec.relativePath),
                                    body3.size.toLong(),
                                )
                            }
                            else -> error("unexpected model file")
                        }
                    },
                    logWarning = {},
                    logInfo = {},
                )
            } finally {
                finished.complete(Unit)
            }
        }

        assertTrue(launched)
        withTimeout(5_000) { startedSecond.await() }
        assertTrue(flow.value.running)
        assertEquals(spec2.relativePath, flow.value.currentPath)

        assertTrue(controller.cancel())
        val canceledState = flow.value
        assertFalse(canceledState.running)
        assertNull(canceledState.currentPath)
        assertFalse(canceledState.finished)
        assertEquals(ModelDownloader.FailureKind.CANCELED.code, canceledState.error)
        assertEquals(1, canceledState.filesDone)
        assertEquals("base", canceledState.packId)

        assertFalse(controller.cancel())
        assertEquals(canceledState, flow.value)

        withTimeout(5_000) { finished.await() }
        awaitIdle(controller)
        assertEquals(canceledState, flow.value)
        assertArrayEquals(body1, target1.readBytes())
        assertArrayEquals(partial, part2.readBytes())
        assertEquals(0, thirdCalls)
        assertEquals(0, markInstalledCalls)
        assertFalse(File(root, spec2.relativePath).exists())
        assertFalse(File(root, spec3.relativePath).exists())

        val retried = CompletableDeferred<Unit>()
        var resumedFromPart = 0
        var calls = mutableListOf<String>()
        assertTrue(
            controller.start(
                initialState = ModelDownloads.State(
                    running = true,
                    packId = "base",
                    totalBytes = pack.totalBytes,
                    filesTotal = pack.files.size,
                ),
            ) {
                try {
                    downloadPackFiles(
                        packId = pack.id,
                        pack = pack,
                        root = root,
                        getState = { flow.value },
                        setState = { controller.updateState(it) },
                        checkActive = { currentCoroutineContext().ensureActive() },
                        markInstalled = {
                            markInstalledCalls++
                            true
                        },
                        downloadFile = { spec, modelRoot, onProgress, _ ->
                            calls += spec.relativePath
                            when (spec.relativePath) {
                                spec1.relativePath -> {
                                    assertArrayEquals(body1, target1.readBytes())
                                    ModelDownloader.Outcome.AlreadyPresent(
                                        File(modelRoot, spec.relativePath),
                                    )
                                }
                                spec2.relativePath -> {
                                    val part = File(modelRoot, "${spec.relativePath}.part")
                                    assertTrue(part.isFile)
                                    assertArrayEquals(partial, part.readBytes())
                                    resumedFromPart++
                                    part.appendBytes(body2.copyOfRange(partial.size, body2.size))
                                    val target = File(modelRoot, spec.relativePath)
                                    assertTrue(part.renameTo(target))
                                    onProgress(body2.size.toLong(), body2.size.toLong())
                                    ModelDownloader.Outcome.Success(target, body2.size.toLong())
                                }
                                spec3.relativePath -> {
                                    write(modelRoot, spec.relativePath, body3)
                                    ModelDownloader.Outcome.Success(
                                        File(modelRoot, spec.relativePath),
                                        body3.size.toLong(),
                                    )
                                }
                                else -> error("unexpected model file")
                            }
                        },
                        logWarning = {},
                        logInfo = {},
                    )
                } finally {
                    retried.complete(Unit)
                }
            },
        )

        withTimeout(5_000) { retried.await() }
        awaitIdle(controller)
        assertTrue(flow.value.finished)
        assertFalse(flow.value.running)
        assertNull(flow.value.currentPath)
        assertNull(flow.value.error)
        assertEquals(3, flow.value.filesDone)
        assertEquals(1, markInstalledCalls)
        assertEquals(1, resumedFromPart)
        assertEquals(
            listOf(spec1.relativePath, spec2.relativePath, spec3.relativePath),
            calls,
        )
        assertArrayEquals(body1, target1.readBytes())
        assertArrayEquals(body2, File(root, spec2.relativePath).readBytes())
        assertArrayEquals(body3, File(root, spec3.relativePath).readBytes())
        assertFalse(File(root, "${spec2.relativePath}.part").exists())
    }

    @Test
    fun `cancel during retry backoff stops retries and next file and preserves part`() = runBlocking {
        val body1 = body(1024, 4)
        val body2 = body(512, 5)
        val spec1 = spec("llm/a.gguf", body1)
        val spec2 = spec("llm/b.gguf", body2)
        val pack = pack("llm", spec1, spec2)
        val flow = MutableStateFlow(ModelDownloads.State())
        val controller = DownloadTaskController(scope, flow)
        val enteredBackoff = CompletableDeferred<Unit>()
        val finished = CompletableDeferred<Unit>()
        var attempts = 0
        var nextFileCalls = 0

        assertTrue(
            controller.start(
                initialState = ModelDownloads.State(
                    running = true,
                    packId = "llm",
                    totalBytes = pack.totalBytes,
                    filesTotal = pack.files.size,
                ),
            ) {
                try {
                    downloadPackFiles(
                        packId = pack.id,
                        pack = pack,
                        root = root,
                        getState = { flow.value },
                        setState = { controller.updateState(it) },
                        checkActive = { currentCoroutineContext().ensureActive() },
                        markInstalled = { true },
                        downloadFile = { spec, modelRoot, onProgress, onRetry ->
                            if (spec.relativePath == spec2.relativePath) {
                                nextFileCalls++
                                error("next file must not start after cancel")
                            }
                            downloadFileWithRetry(
                                spec = spec,
                                root = modelRoot,
                                onProgress = onProgress,
                                onRetry = { retry, delayMs, kind ->
                                    onRetry(retry, delayMs, kind)
                                    enteredBackoff.complete(Unit)
                                },
                                sleep = {
                                    enteredBackoff.complete(Unit)
                                    delay(60_000)
                                },
                                download = { item, modelRoot2, progress ->
                                    attempts++
                                    val part = File(
                                        modelRoot2,
                                        "${item.relativePath}.part",
                                    )
                                    part.parentFile?.mkdirs()
                                    part.appendBytes(body1.copyOfRange(0, 100))
                                    progress(100, body1.size.toLong())
                                    ModelDownloader.Outcome.Failed(
                                        ModelDownloader.FailureKind.NETWORK,
                                        "offline",
                                    )
                                },
                            )
                        },
                        logWarning = {},
                        logInfo = {},
                    )
                } finally {
                    finished.complete(Unit)
                }
            },
        )

        withTimeout(5_000) { enteredBackoff.await() }
        assertEquals(1, attempts)
        assertEquals(1, flow.value.retryCount)
        assertTrue(controller.cancel())
        withTimeout(5_000) { finished.await() }
        awaitIdle(controller)

        assertEquals(1, attempts)
        assertEquals(0, nextFileCalls)
        assertFalse(flow.value.running)
        assertFalse(flow.value.finished)
        assertNull(flow.value.currentPath)
        assertEquals(ModelDownloader.FailureKind.CANCELED.code, flow.value.error)
        val part = File(root, "${spec1.relativePath}.part")
        assertTrue(part.isFile)
        assertEquals(100L, part.length())

        val retried = CompletableDeferred<Unit>()
        var manualAttempts = 0
        var retries = 0
        assertTrue(
            controller.start(
                initialState = ModelDownloads.State(
                    running = true,
                    packId = "llm",
                    totalBytes = pack.totalBytes,
                    filesTotal = pack.files.size,
                ),
            ) {
                try {
                    downloadPackFiles(
                        packId = pack.id,
                        pack = pack,
                        root = root,
                        getState = { flow.value },
                        setState = { controller.updateState(it) },
                        checkActive = { currentCoroutineContext().ensureActive() },
                        markInstalled = { true },
                        downloadFile = { spec, modelRoot, onProgress, onRetry ->
                            downloadFileWithRetry(
                                spec = spec,
                                root = modelRoot,
                                onProgress = onProgress,
                                onRetry = { retry, delayMs, kind ->
                                    retries++
                                    onRetry(retry, delayMs, kind)
                                },
                                sleep = { error("manual retry must not back off") },
                                download = { item, modelRoot2, progress ->
                                    manualAttempts++
                                    val target = File(modelRoot2, item.relativePath)
                                    target.parentFile?.mkdirs()
                                    if (item.relativePath == spec1.relativePath) {
                                        val existingPart = File(
                                            modelRoot2,
                                            "${item.relativePath}.part",
                                        )
                                        assertTrue(existingPart.isFile)
                                        val existing = existingPart.readBytes()
                                        assertEquals(100, existing.size)
                                        existingPart.appendBytes(
                                            body1.copyOfRange(existing.size, body1.size),
                                        )
                                        assertTrue(existingPart.renameTo(target))
                                    } else {
                                        target.writeBytes(body2)
                                    }
                                    progress(item.sizeBytes, item.sizeBytes)
                                    ModelDownloader.Outcome.Success(
                                        target,
                                        item.sizeBytes,
                                    )
                                },
                            )
                        },
                        logWarning = {},
                        logInfo = {},
                    )
                } finally {
                    retried.complete(Unit)
                }
            },
        )

        withTimeout(5_000) { retried.await() }
        awaitIdle(controller)
        assertEquals(0, retries)
        assertEquals(2, manualAttempts)
        assertTrue(flow.value.finished)
        assertFalse(flow.value.running)
        assertNull(flow.value.error)
        assertEquals(2, flow.value.filesDone)
        assertArrayEquals(body1, File(root, spec1.relativePath).readBytes())
        assertArrayEquals(body2, File(root, spec2.relativePath).readBytes())
        assertFalse(File(root, "${spec1.relativePath}.part").exists())
    }

    @Test
    fun `cancel without active task is a no-op and keeps terminal state`() {
        val terminal = ModelDownloads.State(
            packId = "base",
            error = null,
            finished = true,
        )
        val flow = MutableStateFlow(terminal)
        val controller = DownloadTaskController(scope, flow)

        assertFalse(controller.isBusy())
        assertFalse(controller.cancel())
        assertEquals(terminal, flow.value)
        assertTrue(controller.updateState(terminal.copy(packId = "changed")) == false)
        assertEquals(terminal, flow.value)
    }

    @Test
    fun `object cancel is a no-op without an active task`() {
        val before = ModelDownloads.state.value
        assertFalse(ModelDownloads.cancel())
        assertEquals(before, ModelDownloads.state.value)
        assertFalse(ModelDownloads.cancel())
        assertEquals(before, ModelDownloads.state.value)
    }

    @Test
    fun `cancel log message carries only stable code and bounded counts`() {
        assertEquals(
            "模型下载已取消：pack=base code=canceled filesDone=1/3",
            downloadCancelLogMessage("base", 1, 3),
        )
        assertEquals(
            "模型下载已取消：pack=unknown code=canceled filesDone=0/0",
            downloadCancelLogMessage(null, 0, 0),
        )
    }

    private suspend fun awaitIdle(controller: DownloadTaskController) {
        withTimeout(5_000) {
            while (controller.isBusy()) delay(1)
        }
    }

    private fun spec(path: String, bytes: ByteArray): ModelDownloader.Spec =
        ModelDownloader.Spec(
            relativePath = path,
            url = "https://example.invalid/model",
            sha256 = sha256Hex(bytes),
            sizeBytes = bytes.size.toLong(),
        )

    private fun pack(id: String, vararg specs: ModelDownloader.Spec): ModelCatalog.Pack =
        ModelCatalog.Pack(
            id = id,
            files = specs.toList(),
            totalBytes = specs.sumOf { it.sizeBytes },
        )

    private fun body(size: Int, seed: Int): ByteArray =
        ByteArray(size) { ((it + seed) % 251).toByte() }

    private fun write(root: File, relativePath: String, bytes: ByteArray): File {
        val file = File(root, relativePath)
        file.parentFile?.mkdirs()
        file.writeBytes(bytes)
        return file
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}
