package com.naoacrtoc.app.conversation

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P-C4 静态约束审计（API 26-28 聊天导出）：
 * - 旧系统导出不写公共目录、不依赖未声明的存储权限，而是走系统文件选择器；
 * - API 29+ 继续使用 MediaStore 直接保存到 Documents/naoacrtoc；
 * - 清单 8 项权限 allowlist 不变，不新增存储权限；
 * - 导出界面只调用一次选择器 launch，失败日志仅记错误码。
 */
class ChatArchiveSourceAuditTest {

    private val repoRoot = locateRepoRoot()

    @Test
    fun `legacy public storage path is removed`() {
        val archive = read("app/src/main/java/com/naoacrtoc/app/conversation/ChatArchive.kt")

        assertFalse(archive.contains("getExternalStoragePublicDirectory"))
        assertFalse(archive.contains("WRITE_EXTERNAL_STORAGE"))
        assertTrue(archive.contains("Build.VERSION_CODES.Q"))
        assertTrue(archive.contains("fun usesSystemPicker("))
        assertTrue(archive.contains("fun writeText(context: Context, uri: Uri, text: String)"))
        assertTrue(archive.contains("fun writeUtf8("))
        assertTrue(archive.contains("MediaStore.Files.getContentUri"))
        assertTrue(archive.contains("openOutputStream(uri)"))
    }

    @Test
    fun `chat page opens the system picker only below api 29`() {
        val page = read("app/src/main/java/com/naoacrtoc/app/ui/main/ChatPage.kt")

        assertTrue(page.contains("rememberLauncherForActivityResult("))
        assertTrue(page.contains("""ActivityResultContracts.CreateDocument("text/plain")"""))
        assertTrue(page.contains("ChatArchive.usesSystemPicker()"))
        assertTrue(page.contains("ChatArchive.writeText(ctx, uri,"))
        assertTrue(page.contains("legacySaveLauncher.launch(name)"))
        assertEquals(
            "system picker must have a single launch site",
            1,
            Regex("""legacySaveLauncher\.launch\(""").findAll(page).count(),
        )
        assertFalse(page.contains("WRITE_EXTERNAL_STORAGE"))
        assertFalse(page.contains("requestPermissions"))
        assertFalse(page.contains("getExternalStoragePublicDirectory"))
    }

    @Test
    fun `manifest keeps the eight permissions and adds no storage permission`() {
        val manifest = read("app/src/main/AndroidManifest.xml")
        val permissions = Regex("""<uses-permission[^>]*android:name="([^"]+)"""")
            .findAll(manifest)
            .map { it.groupValues[1] }
            .toList()

        assertEquals(8, permissions.size)
        assertEquals(
            setOf(
                "android.permission.SYSTEM_ALERT_WINDOW",
                "android.permission.RECORD_AUDIO",
                "android.permission.FOREGROUND_SERVICE",
                "android.permission.FOREGROUND_SERVICE_MICROPHONE",
                "android.permission.FOREGROUND_SERVICE_SPECIAL_USE",
                "android.permission.POST_NOTIFICATIONS",
                "android.permission.INTERNET",
                "android.permission.READ_EXTERNAL_STORAGE",
            ),
            permissions.toSet(),
        )
        assertFalse(manifest.contains("WRITE_EXTERNAL_STORAGE"))
    }

    @Test
    fun `both locales define the generalized export strings`() {
        for (folder in listOf("values", "values-zh")) {
            val strings = read("app/src/main/res/$folder/strings.xml")
            for (key in listOf("chat_save_history", "chat_saved_picked", "chat_saved")) {
                assertTrue("$folder missing $key", strings.contains("name=\"$key\""))
            }
            assertFalse("$folder still has old label key", strings.contains("name=\"chat_save_to_documents\""))
        }
    }

    @Test
    fun `troubleshooting documents the legacy picker path`() {
        val docs = read("docs/TROUBLESHOOTING.md")
        assertTrue(docs.contains("## 11. Export chat history"))
        assertTrue(docs.contains("system file picker"))
        assertTrue(docs.contains("does not request"))
        assertTrue(docs.contains("WRITE_EXTERNAL_STORAGE"))
    }

    private fun read(relative: String): String {
        val file = File(repoRoot, relative)
        assertTrue("missing $relative", file.isFile)
        return file.readText()
    }

    private fun locateRepoRoot(): File {
        var dir: File? = File(".").absoluteFile
        repeat(5) {
            val candidate = dir ?: return@repeat
            if (File(candidate, "settings.gradle.kts").isFile &&
                File(candidate, "app/src/main/java").isDirectory &&
                File(candidate, "core/src/main/java").isDirectory
            ) {
                return candidate
            }
            dir = candidate.parentFile
        }
        error("cannot locate repo root from ${File(".").absolutePath}")
    }
}
