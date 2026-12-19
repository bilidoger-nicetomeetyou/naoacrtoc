package com.naoacrtoc.app.privacy

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BO-067 C-3 静态隐私/权限审计：
 * - PetApp 安装未捕获异常 handler，标记写入 app 私有目录；
 * - 标记源码只保存 schema/UTC 时间/脱敏异常类名，不碰 message、stack、线程名、
 *   路径、外部存储或网络；
 * - 设置页提供诊断展示与清除；
 * - 清单仍为 8 项权限，不新增 READ_LOGS/WRITE_EXTERNAL_STORAGE；
 * - 崩溃报告与排障文档同步说明最小标记与不自动上传边界。
 */
class CrashMarkerSourceAuditTest {

    private val repoRoot = locateRepoRoot()

    @Test
    fun `pet app installs the marker handler with an app private file`() {
        val app = read("app/src/main/java/com/naoacrtoc/app/PetApp.kt")
        assertTrue(
            "PetApp must install the crash marker handler",
            app.contains("CrashMarkerStore.install(CrashMarkerStore.fileIn(filesDir))"),
        )
    }

    @Test
    fun `store source persists only the bounded marker`() {
        val source = stripComments(
            read("core/src/main/java/com/naoacrtoc/core/util/CrashMarkerStore.kt"),
        )

        for (forbidden in listOf(
            ".message",
            "printStackTrace",
            ".stackTrace",
            "getStackTrace",
            "thread.name",
            "getExternalFilesDir",
            "Environment.",
            "HttpURLConnection",
            "URL(",
            "Socket(",
            "READ_LOGS",
            "WRITE_EXTERNAL_STORAGE",
            "android.permission",
            "Context",
        )) {
            assertFalse("forbidden API/text in marker store: $forbidden", source.contains(forbidden))
        }
        for (required in listOf(
            "LogPrivacy.errorCode",
            "Thread.setDefaultUncaughtExceptionHandler",
            "previous.uncaughtException",
            "Instant.now",
            "MAX_FILE_BYTES",
        )) {
            assertTrue("marker store missing expected guard: $required", source.contains(required))
        }
    }

    @Test
    fun `settings exposes the marker and a clear action`() {
        val settings = read("app/src/main/java/com/naoacrtoc/app/ui/main/SettingsPage.kt")
        for (required in listOf(
            "settings_group_diagnostics",
            "settings_crash_marker_sub",
            "settings_crash_marker_clear",
            "CrashMarkerStore.read(",
            "CrashMarkerStore.clear(",
        )) {
            assertTrue("settings missing marker UI: $required", settings.contains(required))
        }
    }

    @Test
    fun `manifest keeps the eight permission allowlist and no logging permission`() {
        val manifest = read("app/src/main/AndroidManifest.xml")
        assertEquals(
            "permission count changed",
            8,
            Regex("<uses-permission\\b").findAll(manifest).count(),
        )
        assertFalse(manifest.contains("READ_LOGS"))
        assertFalse(manifest.contains("WRITE_EXTERNAL_STORAGE"))
    }

    @Test
    fun `crash docs describe the local marker and its privacy boundary`() {
        val crash = read("docs/crash-reporting.md").replace(Regex("\\s+"), " ")
        for (required in listOf(
            "filesDir/diagnostics/last-uncaught.txt",
            "Settings > Diagnostics",
            "UTC",
            "exception type",
            "never uploads",
            "Native crashes",
            "ANRs",
        )) {
            assertTrue("crash guide missing marker boundary: $required", crash.contains(required))
        }

        val troubleshooting = read("docs/TROUBLESHOOTING.md")
        assertTrue(
            "troubleshooting must link the local marker section",
            troubleshooting.contains("Local uncaught-exception marker"),
        )
        assertTrue(
            "troubleshooting must point at Settings > Diagnostics",
            troubleshooting.contains("Settings > Diagnostics"),
        )
    }

    private fun read(relative: String): String {
        val file = File(repoRoot, relative)
        assertTrue("missing source file $relative", file.isFile)
        return file.readText()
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
