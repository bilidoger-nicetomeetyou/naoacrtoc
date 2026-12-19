package com.naoacrtoc.app.ui.main

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P-C3 静态约束审计：
 * - “是否请求过”必须持久化，才能区分“从未请求”与“永久拒绝”；
 * - MainActivity 只在可请求态自动弹框，永久拒绝不再自动重拉，且不新增跨模块耦合；
 * - 设置页永久拒绝时走应用详情设置；
 * - PetService 使用独立的服务恢复文案；
 * - 不新增权限、不实现 POST_NOTIFICATIONS 运行时请求。
 */
class MicPermissionSourceAuditTest {

    private val repoRoot = locateRepoRoot()

    @Test
    fun `request history is persisted through prefs`() {
        val prefs = read("app/src/main/java/com/naoacrtoc/app/settings/Prefs.kt")
        assertTrue(prefs.contains("\"mic_permission_requested\""))
        assertTrue(prefs.contains("fun micPermissionRequested("))
        assertTrue(prefs.contains("fun setMicPermissionRequested("))

        val permission = read("app/src/main/java/com/naoacrtoc/app/ui/main/MicPermission.kt")
        assertTrue(permission.contains("Prefs.micPermissionRequested(context)"))
        assertTrue(permission.contains("Prefs.setMicPermissionRequested(context, true)"))
    }

    @Test
    fun `main activity never auto re-requests a permanent denial`() {
        val main = read("app/src/main/java/com/naoacrtoc/app/MainActivity.kt")
        assertTrue(main.contains("MicPermission.current(this)"))
        assertTrue(main.contains("MicPermission.shouldAutoRequest("))
        assertTrue(main.contains("MicPermission.markRequested(this)"))
        assertFalse(main.contains("import com.naoacrtoc.app.settings.Prefs"))
        // Exactly one launch site, inside the guarded ensureMicGranted().
        assertEquals(1, Regex("""micLauncher\.launch\(""").findAll(main).count())
    }

    @Test
    fun `settings page exposes a state specific action`() {
        val settings = read("app/src/main/java/com/naoacrtoc/app/ui/main/SettingsPage.kt")
        assertTrue(settings.contains("MicPermission.current(ctx)"))
        assertTrue(settings.contains("MicPermissionState.DENIED_PERMANENT"))
        assertTrue(settings.contains("Settings.ACTION_APPLICATION_DETAILS_SETTINGS"))
        assertTrue(settings.contains("MicPermission.markRequested(ctx)"))
        assertTrue(settings.contains("micPermissionStatusRes("))
        assertTrue(settings.contains("micPermissionSubRes("))
    }

    @Test
    fun `pet service uses its own recovery copy`() {
        val pet = read("app/src/main/java/com/naoacrtoc/app/pet/PetService.kt")
        assertTrue(pet.contains("R.string.pet_service_mic_recovery"))
        assertFalse(pet.contains("R.string.need_mic_permission"))
    }

    @Test
    fun `manifest permission set is unchanged and notifications are not requested at runtime`() {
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

        val runtimePostNotification = File(repoRoot, "app/src/main/java")
            .walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .filter { it.readText().contains("POST_NOTIFICATIONS") }
            .map { it.relativeTo(repoRoot).path }
            .toList()
        assertTrue(
            "POST_NOTIFICATIONS runtime request is out of scope: $runtimePostNotification",
            runtimePostNotification.isEmpty(),
        )
    }

    @Test
    fun `both locales define the new permission strings`() {
        val keys = listOf(
            "settings_status_denied",
            "settings_status_denied_permanent",
            "settings_mic_sub_denied",
            "settings_mic_sub_blocked",
            "pet_service_mic_recovery",
        )
        for (folder in listOf("values", "values-zh")) {
            val strings = read("app/src/main/res/$folder/strings.xml")
            for (key in keys) {
                assertTrue("$folder missing $key", strings.contains("name=\"$key\""))
            }
        }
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
