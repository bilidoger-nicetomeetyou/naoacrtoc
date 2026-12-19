package com.naoacrtoc.app.speech

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BO-068 静态约束审计：
 * - 下载任务控制器只跟踪一个 Job，取消幂等且只复位状态，不触碰模型文件；
 * - 取消入口在首启页与设置页均存在且满足 48dp 触控目标；
 * - 取消提示/重试走既有本地化资源与有限日志代码/计数；
 * - 不新增权限、依赖、网络、上传或遥测。
 */
class ModelDownloadsCancelSourceAuditTest {

    private val repoRoot = locateRepoRoot()

    @Test
    fun `controller tracks one job and cancels idempotently`() {
        val source = stripComments(read("app/src/main/java/com/naoacrtoc/app/speech/DownloadTaskController.kt"))
        for (required in listOf(
            "private var activeJob: Job?",
            "private var cancelRequested = false",
            "fun start(",
            "fun cancel(): Boolean",
            "if (cancelRequested || !current.isActive) return false",
            "cancelRequested = true",
            "running = false",
            "currentPath = null",
            "error = ModelDownloader.FailureKind.CANCELED.code",
            "finished = false",
            "job.cancel()",
            "return true",
            "fun updateState(",
            "fun isBusy(): Boolean",
        )) {
            assertTrue("controller missing: $required", source.contains(required))
        }
        for (forbidden in listOf(
            ".delete(",
            "deleteRecursively",
            "File(",
            "clearPartialDownloads",
            "HttpURLConnection",
            "URL(",
            "Socket(",
            "Log.",
            ".message",
            ".stackTrace",
            "android.permission",
            "upload",
        )) {
            assertFalse("forbidden in controller: $forbidden", source.contains(forbidden))
        }
    }

    @Test
    fun `model downloads cancel path keeps files and logs bounded counters`() {
        val source = stripComments(read("app/src/main/java/com/naoacrtoc/app/speech/ModelDownloads.kt"))
        for (required in listOf(
            "private val controller = DownloadTaskController(scope, _state)",
            "fun cancel(): Boolean",
            "val cancelled = controller.cancel()",
            "downloadCancelLogMessage(snapshot.packId, snapshot.filesDone, snapshot.filesTotal)",
            "controller.updateState(",
            "controller.isBusy()",
            "downloadPackFiles(",
            "checkActive()",
            "ModelDownloader.FailureKind.CANCELED.code",
            "internal fun downloadCancelLogMessage(",
        )) {
            assertTrue("ModelDownloads missing: $required", source.contains(required))
        }
        assertEquals(
            "only the pre-existing mismatched-target delete may remain",
            1,
            Regex("""\.delete\(""").findAll(source).count(),
        )
        assertTrue(source.contains("target.delete()"))
        assertFalse("ModelDownloads must not touch .part files", source.contains(".part"))
        for (forbidden in listOf(
            "deleteRecursively",
            "Files.delete",
            "HttpURLConnection",
            "URL(",
            "Socket(",
            "android.permission",
            ".message",
            ".stackTrace",
            "upload",
        )) {
            assertFalse("forbidden in ModelDownloads: $forbidden", source.contains(forbidden))
        }
    }

    @Test
    fun `first run and settings surfaces expose cancel and retry with 48dp target`() {
        val setup = read("app/src/main/java/com/naoacrtoc/app/ui/main/ModelSetupPage.kt")
        for (required in listOf(
            "ModelDownloads.cancel()",
            "download_cancel_button",
            "heightIn(min = 48.dp)",
            "downloadErrorMessageRes(state.error)",
            "setup_retry",
            "ModelDownloads.start(ctx, ModelCatalog.BASE_PACK)",
        )) {
            assertTrue("ModelSetupPage missing: $required", setup.contains(required))
        }
        assertEquals(
            "first-run cancel action should appear once",
            1,
            Regex("""ModelDownloads\.cancel\(\)""").findAll(setup).count(),
        )

        val settings = read("app/src/main/java/com/naoacrtoc/app/ui/main/SettingsPage.kt")
        for (required in listOf(
            "ModelDownloads.cancel()",
            "download_cancel_button",
            "heightIn(min = 48.dp)",
            "downloadErrorMessageRes(code)",
            "setup_retry",
            "ModelDownloads.start(ctx)",
            "download_clear_partial_button",
        )) {
            assertTrue("SettingsPage missing: $required", settings.contains(required))
        }
        assertEquals(
            "settings cancel action should appear once",
            1,
            Regex("""ModelDownloads\.cancel\(\)""").findAll(settings).count(),
        )
    }

    @Test
    fun `cancel and retry copy is present in both locales`() {
        for (folder in listOf("values", "values-zh")) {
            val xml = read("app/src/main/res/$folder/strings.xml")
            for (key in listOf(
                "download_cancel_button",
                "download_error_canceled",
                "download_error_network",
                "setup_retry",
            )) {
                assertTrue("$folder missing $key", xml.contains("name=\"$key\""))
            }
        }
        assertTrue(
            read("app/src/main/res/values/strings.xml")
                .contains("<string name=\"download_cancel_button\">Cancel download</string>"),
        )
        assertTrue(
            read("app/src/main/res/values-zh/strings.xml")
                .contains("<string name=\"download_cancel_button\">取消下载</string>"),
        )
    }

    @Test
    fun `manifest permission allowlist and no new network upload surface`() {
        val manifest = read("app/src/main/AndroidManifest.xml")
        assertEquals(
            "permission count changed",
            8,
            Regex("<uses-permission\\b").findAll(manifest).count(),
        )
        assertFalse(manifest.contains("READ_LOGS"))
        assertFalse(manifest.contains("WRITE_EXTERNAL_STORAGE"))

        val gradle = read("app/build.gradle.kts")
        for (forbidden in listOf(
            "firebase",
            "crashlytics",
            "telemetry",
            "sentry",
            "amplitude",
            "mixpanel",
        )) {
            assertFalse("unexpected SDK in app build: $forbidden", gradle.lowercase().contains(forbidden))
        }
    }

    @Test
    fun `troubleshooting documents in-app cancel and resume semantics`() {
        val docs = read("docs/TROUBLESHOOTING.md").replace(Regex("\\s+"), " ")
        for (required in listOf(
            "Cancel download",
            "canceled",
            ".part",
            "does not delete",
            "resume",
            "no further automatic retry",
            "Completed files are kept",
            "Settings > Optional LLM",
        )) {
            assertTrue("troubleshooting missing: $required", docs.contains(required))
        }
    }

    private fun read(relative: String): String {
        val file = File(repoRoot, relative)
        assertTrue("missing $relative", file.isFile)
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
