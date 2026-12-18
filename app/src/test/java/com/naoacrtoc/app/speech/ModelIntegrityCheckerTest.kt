package com.naoacrtoc.app.speech

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

class ModelIntegrityCheckerTest {

    private lateinit var root: File
    private var outside: File? = null

    @Before
    fun setUp() {
        root = Files.createTempDirectory("integrity-check-").toFile()
    }

    @After
    fun tearDown() {
        root.deleteRecursively()
        outside?.deleteRecursively()
    }

    @Test
    fun `all matching files pass and remain untouched`() {
        val speech = write("base/asr/model.bin", "hello".toByteArray())
        val voices = write("base/tts/voices.bin", "world!".toByteArray())
        val specs = listOf(
            spec("base/asr/model.bin", "hello".toByteArray()),
            spec("base/tts/voices.bin", "world!".toByteArray()),
        )
        val before = snapshot(root)

        val outcome = ModelIntegrityChecker.verify(root, specs)

        assertEquals(ModelIntegrityChecker.Outcome(checked = 2, passed = 2), outcome)
        assertTrue(outcome.clean)
        assertFalse(outcome.hasIssues)
        assertFalse(outcome.nothingToCheck)
        assertEquals(before, snapshot(root))
        assertEquals("hello", speech.readText())
        assertEquals("world!", voices.readText())
    }

    @Test
    fun `missing file is counted without creating or changing files`() {
        val before = snapshot(root)

        val outcome = ModelIntegrityChecker.verify(
            root,
            listOf(spec("base/asr/missing.onnx", "missing".toByteArray())),
        )

        assertEquals(ModelIntegrityChecker.Outcome(checked = 1, missing = 1), outcome)
        assertTrue(outcome.hasIssues)
        assertFalse(File(root, "base/asr/missing.onnx").exists())
        assertEquals(before, snapshot(root))
    }

    @Test
    fun `size mismatch is reported before hashing and file is untouched`() {
        write("base/tts/voices.bin", byteArrayOf(1, 2, 3))
        var hashCalls = 0
        val before = snapshot(root)

        val outcome = ModelIntegrityChecker.verify(
            root,
            listOf(spec("base/tts/voices.bin", byteArrayOf(1, 2, 3, 4))),
        ) {
            hashCalls++
            "not-used"
        }

        assertEquals(ModelIntegrityChecker.Outcome(checked = 1, sizeMismatch = 1), outcome)
        assertEquals(0, hashCalls)
        assertEquals(before, snapshot(root))
    }

    @Test
    fun `same-size corrupted file reports hash mismatch and stays unchanged`() {
        val file = write("llm/model.gguf", "evil".toByteArray())
        val before = snapshot(root)

        val outcome = ModelIntegrityChecker.verify(
            root,
            listOf(spec("llm/model.gguf", "good".toByteArray())),
        )

        assertEquals(ModelIntegrityChecker.Outcome(checked = 1, hashMismatch = 1), outcome)
        assertFalse(outcome.clean)
        assertEquals("evil", file.readText())
        assertEquals(before, snapshot(root))
    }

    @Test
    fun `cooperative cancellation stops before hashing and leaves files untouched`() {
        val file = write("base/asr/model.onnx", "data".toByteArray())
        val before = snapshot(root)
        var activeChecks = 0
        var hashCalls = 0
        var canceled = false

        try {
            ModelIntegrityChecker.verify(
                root,
                listOf(
                    spec("base/asr/model.onnx", "data".toByteArray()),
                    spec("base/asr/second.onnx", "more".toByteArray()),
                ),
                checkActive = {
                    activeChecks++
                    if (activeChecks == 1) throw CancellationException("cancel")
                },
                sha256 = {
                    hashCalls++
                    DownloadSupport.sha256(it)
                },
            )
            fail("cancellation must propagate")
        } catch (_: CancellationException) {
            canceled = true
        }

        assertTrue(canceled)
        assertEquals(1, activeChecks)
        assertEquals(0, hashCalls)
        assertEquals("data", file.readText())
        assertEquals(before, snapshot(root))
    }

    @Test
    fun `directory in place of model file is counted as unreadable`() {
        val dir = File(root, "base/asr/model.onnx").apply { mkdirs() }
        val before = snapshot(root)

        val outcome = ModelIntegrityChecker.verify(
            root,
            listOf(spec("base/asr/model.onnx", "data".toByteArray())),
        )

        assertEquals(ModelIntegrityChecker.Outcome(checked = 1, unreadable = 1), outcome)
        assertTrue(dir.isDirectory)
        assertEquals(before, snapshot(root))
    }

    @Test
    fun `hashing exception is counted as unreadable and does not escape or mutate`() {
        val file = write("base/asr/model.onnx", "data".toByteArray())
        var hashCalls = 0
        val before = snapshot(root)

        val outcome = ModelIntegrityChecker.verify(
            root,
            listOf(spec("base/asr/model.onnx", "data".toByteArray())),
        ) {
            hashCalls++
            throw IOException("simulated read failure")
        }

        assertEquals(ModelIntegrityChecker.Outcome(checked = 1, unreadable = 1), outcome)
        assertEquals(1, hashCalls)
        assertEquals("data", file.readText())
        assertEquals(before, snapshot(root))
    }

    @Test
    fun `path traversal and absolute paths are rejected without reading outside files`() {
        outside = File(requireNotNull(root.parentFile), "${root.name}-outside").also { it.mkdirs() }
        val outsideDir = requireNotNull(outside)
        val victim = File(outsideDir, "victim.gguf").apply { writeBytes("abcd".toByteArray()) }
        val beforeRoot = snapshot(root)
        val beforeOutside = snapshot(outsideDir)
        var hashCalls = 0

        val outcome = ModelIntegrityChecker.verify(
            root,
            listOf(
                spec("../${outsideDir.name}/victim.gguf", "abcd".toByteArray()),
                spec(victim.absolutePath, "abcd".toByteArray()),
                spec("..\\${outsideDir.name}\\victim.gguf", "abcd".toByteArray()),
            ),
        ) {
            hashCalls++
            throw AssertionError("must not hash rejected path")
        }

        assertEquals(ModelIntegrityChecker.Outcome(checked = 3, unreadable = 3), outcome)
        assertEquals(0, hashCalls)
        assertEquals(beforeRoot, snapshot(root))
        assertEquals(beforeOutside, snapshot(outsideDir))
        assertTrue(victim.isFile)
    }

    @Test
    fun `installed specs follow base install record and optional llm presence`() {
        val baseSpec = spec("base/asr/model.onnx", "base".toByteArray())
        val llmSpec = spec("llm/model.gguf", "llm".toByteArray())
        val packs = mapOf(
            ModelCatalog.BASE_PACK to pack(ModelCatalog.BASE_PACK, baseSpec),
            ModelCatalog.LLM_PACK to pack(ModelCatalog.LLM_PACK, llmSpec),
        )

        assertFalse(ModelInstaller.hasBaseInstallRecord(root))
        assertTrue(ModelIntegrityChecker.installedSpecs(root, packs).isEmpty())

        val manifest = File(root, ".install-manifest").apply {
            parentFile?.mkdirs()
            writeText("modelSet=base\n")
        }
        assertTrue(ModelInstaller.hasBaseInstallRecord(root))
        assertEquals(listOf(baseSpec), ModelIntegrityChecker.installedSpecs(root, packs))

        // 仅当可选 LLM 条目存在时才检查；即使长度异常也纳入以便报告大小不符。
        val llmFile = File(root, "llm/model.gguf").apply {
            parentFile?.mkdirs()
            writeBytes(byteArrayOf(1))
        }
        assertTrue(ModelIntegrityChecker.llmEntryPresent(root, packs.getValue(ModelCatalog.LLM_PACK)))
        assertEquals(
            listOf(baseSpec, llmSpec),
            ModelIntegrityChecker.installedSpecs(root, packs),
        )

        assertTrue(manifest.delete())
        assertEquals(listOf(llmSpec), ModelIntegrityChecker.installedSpecs(root, packs))
        assertTrue(llmFile.isFile)
    }

    @Test
    fun `guard allows a fresh attempt after a canceled run`() = runBlocking {
        var state = ModelIntegrityChecker.State(running = true)
        var canceled = false
        try {
            guardIntegrityCheck(
                getState = { state },
                setState = { state = it },
            ) {
                throw CancellationException("cancel")
            }
        } catch (_: CancellationException) {
            canceled = true
        }

        assertTrue(canceled)
        assertFalse(state.running)
        assertNull(state.outcome)
        assertEquals(ModelIntegrityChecker.CheckError.CANCELED, state.error)

        guardIntegrityCheck(
            getState = { state },
            setState = { state = it },
        ) {
            state = ModelIntegrityChecker.State(
                running = false,
                outcome = ModelIntegrityChecker.Outcome(checked = 1, passed = 1),
            )
        }
        assertFalse(state.running)
        assertNull(state.error)
        assertEquals(ModelIntegrityChecker.Outcome(checked = 1, passed = 1), state.outcome)
    }

    @Test
    fun `unexpected exception resets running state and records unknown error`() = runBlocking {
        var state = ModelIntegrityChecker.State(running = true)
        var unexpected = 0
        var cancelled = 0

        guardIntegrityCheck(
            getState = { state },
            setState = { state = it },
            onCancelled = { cancelled++ },
            onUnexpected = { unexpected++ },
        ) {
            throw IllegalStateException("raw /absolute/path secret")
        }

        assertFalse(state.running)
        assertNull(state.outcome)
        assertEquals(ModelIntegrityChecker.CheckError.UNKNOWN, state.error)
        assertEquals(1, unexpected)
        assertEquals(0, cancelled)
    }

    @Test
    fun `cancellation resets running state records canceled and rethrows`() = runBlocking {
        var state = ModelIntegrityChecker.State(running = true)
        var unexpected = 0
        var cancelled = 0
        var rethrown: Throwable? = null

        try {
            guardIntegrityCheck(
                getState = { state },
                setState = { state = it },
                onCancelled = { cancelled++ },
                onUnexpected = { unexpected++ },
            ) {
                throw CancellationException("cancel")
            }
            fail("cancellation must be rethrown")
        } catch (e: CancellationException) {
            rethrown = e
        }

        assertTrue(rethrown is CancellationException)
        assertFalse(state.running)
        assertNull(state.outcome)
        assertEquals(ModelIntegrityChecker.CheckError.CANCELED, state.error)
        assertEquals(1, cancelled)
        assertEquals(0, unexpected)
    }

    @Test
    fun `completed state is not overwritten by guard finally`() = runBlocking {
        var state = ModelIntegrityChecker.State(running = true)
        val done = ModelIntegrityChecker.State(
            running = false,
            outcome = ModelIntegrityChecker.Outcome(checked = 2, passed = 2),
        )

        guardIntegrityCheck(
            getState = { state },
            setState = { state = it },
        ) {
            state = done
        }

        assertEquals(done, state)
    }

    @Test
    fun `normal return with stuck running state is repaired in guard finally`() = runBlocking {
        var state = ModelIntegrityChecker.State(running = true)

        guardIntegrityCheck(
            getState = { state },
            setState = { state = it },
        ) {
            // returns without clearing running
        }

        assertFalse(state.running)
        assertNull(state.outcome)
        assertNull(state.error)
    }

    private fun spec(relativePath: String, bytes: ByteArray): ModelDownloader.Spec =
        ModelDownloader.Spec(
            relativePath = relativePath,
            url = "https://example.invalid/${relativePath.substringAfterLast('/')}",
            sha256 = sha256(bytes),
            sizeBytes = bytes.size.toLong(),
        )

    private fun pack(id: String, vararg specs: ModelDownloader.Spec): ModelCatalog.Pack =
        ModelCatalog.Pack(
            id = id,
            files = specs.toList(),
            totalBytes = specs.sumOf { it.sizeBytes },
        )

    private fun write(relativePath: String, bytes: ByteArray): File {
        val file = File(root, relativePath)
        requireNotNull(file.parentFile).mkdirs()
        file.writeBytes(bytes)
        return file
    }

    private fun snapshot(dir: File): Map<String, List<Byte>> =
        dir.walkTopDown()
            .filter { it.isFile }
            .associate { it.relativeTo(dir).invariantSeparatorsPath to it.readBytes().toList() }
            .toSortedMap()

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
