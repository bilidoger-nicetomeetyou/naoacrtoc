package com.naoacrtoc.core.util

import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BO-067 C-3 本地未捕获异常标记的隐私边界单测：
 * - 只落盘 schema、UTC 时间与脱敏异常类名；
 * - 不读取/保存 message、stack、线程名、路径或用户文本；
 * - 严格解析损坏/超限/未知 schema 文件，清除幂等；
 * - 安装的 handler 写标记后必须继续委托给原 handler，绝不吞异常。
 */
class CrashMarkerStoreTest {

    private val root: File = Files.createTempDirectory("crash-marker-test").toFile()

    @After
    fun cleanup() {
        root.deleteRecursively()
    }

    private class SecretFailure(message: String) : RuntimeException(message)

    @Test
    fun `file lives under app private diagnostics directory`() {
        assertEquals(
            File(File(root, "diagnostics"), "last-uncaught.txt"),
            CrashMarkerStore.fileIn(root),
        )
    }

    @Test
    fun `record writes only schema utc time and bounded class name`() {
        val file = CrashMarkerStore.fileIn(root)
        val secret = "transcript-value-that-must-not-persist"

        assertTrue(
            CrashMarkerStore.record(
                file,
                SecretFailure(secret),
                Instant.parse("2026-12-19T05:20:00Z"),
            ),
        )

        val text = file.readText()
        assertEquals(
            "schema=1\ntime=2026-12-19T05:20:00Z\ncode=SecretFailure\n",
            text,
        )
        assertFalse(text.contains("transcript-value"))
        assertFalse(text.contains("must-not-persist"))
        assertFalse(text.contains("RuntimeException"))
        assertFalse(text.contains("at "))
    }

    @Test
    fun `read round trips the sanitized marker`() {
        val file = CrashMarkerStore.fileIn(root)
        CrashMarkerStore.record(
            file,
            SecretFailure("do not persist this message"),
            Instant.parse("2026-12-19T05:20:00Z"),
        )

        val marker = CrashMarkerStore.read(file)
        assertNotNull(marker)
        assertEquals("2026-12-19T05:20:00Z", marker!!.recordedAt)
        assertEquals("SecretFailure", marker.errorCode)
    }

    @Test
    fun `clear removes the marker and is idempotent`() {
        val file = CrashMarkerStore.fileIn(root)
        CrashMarkerStore.record(file, SecretFailure("x"), Instant.parse("2026-12-19T05:20:00Z"))
        assertTrue(file.isFile)

        assertTrue(CrashMarkerStore.clear(file))
        assertFalse(file.exists())
        assertTrue(CrashMarkerStore.clear(file))
    }

    @Test
    fun `read rejects missing oversized malformed unknown schema and unsafe code`() {
        val file = CrashMarkerStore.fileIn(root)
        assertNull(CrashMarkerStore.read(file))

        val badContents = listOf(
            "x".repeat((CrashMarkerStore.MAX_FILE_BYTES + 1).toInt()),
            "schema=2\ntime=2026-12-19T05:20:00Z\ncode=IOException\n",
            "schema=1\ntime=not-a-time\ncode=IOException\n",
            "schema=1\ntime=2026-12-19T05:20:00Z\ncode=../../secret\n",
            "schema=1\ntime=2026-12-19T05:20:00Z\ncode=IOException\nextra=1\n",
            "schema=1\ntime=2026-12-19T05:20:00+08:00\ncode=IOException\n",
        )
        for (content in badContents) {
            file.parentFile?.mkdirs()
            file.writeText(content)
            assertNull("accepted unsafe marker: ${content.take(40)}", CrashMarkerStore.read(file))
        }
    }

    @Test
    fun `installed handler records then delegates to the previous handler`() {
        val file = CrashMarkerStore.fileIn(root)
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        val seen = AtomicReference<Throwable?>()
        val sentinel = Thread.UncaughtExceptionHandler { _, error -> seen.set(error) }
        try {
            Thread.setDefaultUncaughtExceptionHandler(sentinel)
            CrashMarkerStore.install(file)

            val installed = Thread.getDefaultUncaughtExceptionHandler()
            assertNotNull(installed)
            assertNotSame(sentinel, installed)

            val boom = SecretFailure("never write this message")
            installed!!.uncaughtException(Thread.currentThread(), boom)

            assertSame("the original handler must still receive the crash", boom, seen.get())
            val marker = CrashMarkerStore.read(file)
            assertEquals("SecretFailure", marker?.errorCode)
            assertFalse(file.readText().contains("never write this message"))
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous)
        }
    }
}
