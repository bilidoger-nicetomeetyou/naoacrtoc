package com.naoacrtoc.app.speech

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 静态约束锁（BO-063 P-C2）：
 * - 深检仅由设置页手动入口触发，不在启动/下载/安装流程自动运行；
 * - 校验源码只读，不调用删除/改名/写入/网络 API，也不记录路径/文本/异常原文。
 */
class ModelIntegritySourceAuditTest {

    private val repoRoot: File = locateRepoRoot()

    @Test
    fun `manual verification is only triggered from settings`() {
        val callers = mutableListOf<String>()
        for (relative in listOf("app/src/main/java", "core/src/main/java")) {
            val root = File(repoRoot, relative)
            assertTrue("missing source dir $root", root.isDirectory)
            root.walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .forEach { file ->
                    if (file.readText().contains("ModelIntegrityChecker.start(")) {
                        callers += file.relativeTo(repoRoot).invariantSeparatorsPath
                    }
                }
        }
        assertEquals(setOf("app/src/main/java/com/naoacrtoc/app/ui/main/SettingsPage.kt"), callers.toSet())
    }

    @Test
    fun `checker source is read-only offline and logs only bounded counts`() {
        val source = File(
            repoRoot,
            "app/src/main/java/com/naoacrtoc/app/speech/ModelIntegrityChecker.kt",
        )
        assertTrue("ModelIntegrityChecker.kt missing", source.isFile)
        val code = stripComments(source.readText())

        for (forbidden in listOf(
            ".delete(",
            ".renameTo(",
            ".mkdirs(",
            ".createNewFile(",
            ".writeText(",
            ".writeBytes(",
            ".outputStream(",
            ".setLastModified(",
            "Files.delete",
            "Files.move",
            "Files.write",
            "Files.newOutputStream",
            "HttpURLConnection",
            "URL(",
            "Socket(",
            ".message",
            ".absolutePath",
            ".canonicalPath",
        )) {
            assertFalse("forbidden API/text in checker: $forbidden", code.contains(forbidden))
        }
        for (required in listOf(
            "DownloadSupport.resolveInside",
            "DownloadSupport.sha256",
            "LogPrivacy.errorCode",
            "Log.i(",
            "guardIntegrityCheck",
        )) {
            assertTrue("checker missing expected guard: $required", code.contains(required))
        }
        val lower = code.lowercase()
        assertFalse(lower.contains("android.permission"))
        assertFalse(lower.contains("http://"))
        assertFalse(lower.contains("https://"))
    }

    private fun stripComments(source: String): String =
        source.lineSequence()
            .filterNot { line ->
                val t = line.trimStart()
                t.startsWith("//") || t.startsWith("/*") || t.startsWith("*")
            }
            .joinToString("\n")

    private fun locateRepoRoot(): File {
        var dir: File? = File(".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").isFile && File(dir, "app/src/main").isDirectory) {
                return dir
            }
            dir = dir.parentFile
        }
        error("cannot locate repository root from ${File(".").absolutePath}")
    }
}
