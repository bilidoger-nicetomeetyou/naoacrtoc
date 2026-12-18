package com.naoacrtoc.app.speech

import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class IncompleteDownloadCleanerTest {

    private lateinit var root: File
    private var outside: File? = null

    @Before
    fun setUp() {
        root = Files.createTempDirectory("clear-parts-test-").toFile()
    }

    @After
    fun tearDown() {
        root.deleteRecursively()
        outside?.deleteRecursively()
    }

    @Test
    fun `clears only current pack part files and keeps completed targets and unrelated files`() {
        val doneTarget = write("base/done.bin", byteArrayOf(1, 2, 3, 4))
        val donePart = write("base/done.bin.part", byteArrayOf(9, 9))
        val corruptTarget = write("base/target.bin", byteArrayOf(7, 7, 7))
        val targetPart = write("base/target.bin.part", byteArrayOf(8))
        val otherPackPart = write("llm/model.gguf.part", byteArrayOf(5, 5, 5))
        val userModel = write("custom/my-model.gguf", byteArrayOf(6, 6))
        val orphanModel = write("base/user-note.gguf", byteArrayOf(6))
        val manifest = write(".install-manifest", "modelSet=base\n".toByteArray())

        val outcome = clearDownloadParts(
            nowRunning = false,
            pack = pack(spec("base/done.bin"), spec("base/target.bin"), spec("base/missing.bin")),
            root = root,
        )

        assertEquals(ModelDownloads.ClearStatus.CLEARED, outcome.status)
        assertEquals(2, outcome.clearedFiles)
        assertEquals(3L, outcome.clearedBytes)
        assertTrue(outcome.clearedFiles > 0)
        assertFalse(donePart.exists())
        assertFalse(targetPart.exists())
        assertEquals(4, doneTarget.length())
        assertEquals(listOf<Byte>(1, 2, 3, 4), doneTarget.readBytes().toList())
        assertEquals(listOf<Byte>(7, 7, 7), corruptTarget.readBytes().toList())
        assertTrue(otherPackPart.isFile)
        assertEquals(listOf<Byte>(5, 5, 5), otherPackPart.readBytes().toList())
        assertTrue(userModel.isFile)
        assertTrue(orphanModel.isFile)
        assertTrue(manifest.isFile)
    }

    @Test
    fun `repeated clear is idempotent and empty pack reports nothing`() {
        val part = write("base/a.bin.part", byteArrayOf(1, 2))
        val specs = listOf(spec("base/a.bin"))

        val first = clearDownloadParts(false, pack(*specs.toTypedArray()), root)
        assertEquals(ModelDownloads.ClearStatus.CLEARED, first.status)
        assertEquals(1, first.clearedFiles)
        assertEquals(2L, first.clearedBytes)
        assertFalse(part.exists())

        val second = clearDownloadParts(false, pack(*specs.toTypedArray()), root)
        assertEquals(ModelDownloads.ClearStatus.NOTHING, second.status)
        assertEquals(0, second.clearedFiles)
        assertEquals(0L, second.clearedBytes)

        val empty = clearDownloadParts(false, pack(spec("base/never-downloaded.bin")), root)
        assertEquals(ModelDownloads.ClearStatus.NOTHING, empty.status)
        assertEquals(0, empty.clearedFiles)
        assertEquals(0L, empty.clearedBytes)
    }

    @Test
    fun `rejects traversal and absolute paths without touching outside files`() {
        outside = File(requireNotNull(root.parentFile), "${root.name}-outside").also { it.mkdirs() }
        val victimPart = File(outside, "victim.gguf.part").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val victimAbsolute = File(outside, "absolute.gguf").apply { writeBytes(byteArrayOf(4)) }
        val victimAbsolutePart = File(outside, "absolute.gguf.part").apply { writeBytes(byteArrayOf(5)) }

        val outcome = clearDownloadParts(
            nowRunning = false,
            pack = pack(
                spec("../${outside!!.name}/victim.gguf"),
                spec(victimAbsolute.absolutePath),
                spec("..\\${outside!!.name}\\victim.gguf"),
            ),
            root = root,
        )

        assertEquals(ModelDownloads.ClearStatus.NOTHING, outcome.status)
        assertEquals(0, outcome.clearedFiles)
        assertTrue(victimPart.isFile)
        assertEquals(listOf<Byte>(1, 2, 3), victimPart.readBytes().toList())
        assertTrue(victimAbsolute.isFile)
        assertTrue(victimAbsolutePart.isFile)
    }

    @Test
    fun `skips symlinks and non regular part entries without touching their targets`() {
        outside = File(requireNotNull(root.parentFile), "${root.name}-symlink-outside").also { it.mkdirs() }
        val outsideVictim = File(outside, "victim.bin").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val sym = File(root, "base/sym.bin.part")
        requireNotNull(sym.parentFile).mkdirs()
        Files.createSymbolicLink(sym.toPath(), outsideVictim.toPath())

        val dirPart = File(root, "base/dir.bin.part").apply { mkdirs() }
        val linkedDir = File(root, "linked").also {
            Files.createSymbolicLink(it.toPath(), outside!!.toPath())
        }
        val outsidePart = File(outside, "file.bin.part").apply { writeBytes(byteArrayOf(9)) }

        val outcome = clearDownloadParts(
            nowRunning = false,
            pack = pack(
                spec("base/sym.bin"),
                spec("base/dir.bin"),
                spec("linked/file.bin"),
            ),
            root = root,
        )

        assertEquals(ModelDownloads.ClearStatus.NOTHING, outcome.status)
        assertEquals(0, outcome.clearedFiles)
        assertEquals(0L, outcome.clearedBytes)
        assertTrue(Files.isSymbolicLink(sym.toPath()))
        assertEquals(listOf<Byte>(1, 2, 3), outsideVictim.readBytes().toList())
        assertTrue(dirPart.isDirectory)
        assertTrue(Files.isSymbolicLink(linkedDir.toPath()))
        assertTrue(outsidePart.isFile)
        assertEquals(listOf<Byte>(9), outsidePart.readBytes().toList())
    }

    @Test
    fun `running download refuses clear without touching parts`() {
        val part = write("base/a.bin.part", byteArrayOf(1, 2))
        val pack = pack(spec("base/a.bin"))

        val busy = clearDownloadParts(nowRunning = true, pack = pack, root = root)
        assertEquals(ModelDownloads.ClearStatus.BUSY, busy.status)
        assertEquals(0, busy.clearedFiles)
        assertTrue(part.isFile)

        val unavailable = clearDownloadParts(nowRunning = false, pack = null, root = root)
        assertEquals(ModelDownloads.ClearStatus.UNAVAILABLE, unavailable.status)
        assertTrue(part.isFile)

        val cleared = clearDownloadParts(nowRunning = false, pack = pack, root = root)
        assertEquals(ModelDownloads.ClearStatus.CLEARED, cleared.status)
        assertEquals(1, cleared.clearedFiles)
        assertFalse(part.exists())
    }

    private fun spec(path: String): ModelDownloader.Spec = ModelDownloader.Spec(
        relativePath = path,
        url = "https://example.invalid/${path.substringAfterLast('/')}",
        sha256 = "a".repeat(64),
        sizeBytes = 100L,
    )

    private fun pack(vararg specs: ModelDownloader.Spec): ModelCatalog.Pack = ModelCatalog.Pack(
        id = ModelCatalog.BASE_PACK,
        files = specs.toList(),
        totalBytes = specs.sumOf { it.sizeBytes },
    )

    private fun write(rel: String, bytes: ByteArray): File {
        val file = File(root, rel)
        requireNotNull(file.parentFile).mkdirs()
        file.writeBytes(bytes)
        return file
    }
}
