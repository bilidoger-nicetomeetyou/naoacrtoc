package com.naoacrtoc.app.ui.main

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BO-065 静态约束审计：
 * - “是否请求过”必须通过 Prefs 持久化，才能区分“从未请求”与“永久拒绝”；
 * - Android 13+ 才请求 `POST_NOTIFICATIONS`，Android 12 及以下读取系统通知开关；
 * - 请求只发生在设置页用户点击后，MainActivity 与 PetService 不自动请求、不被阻断；
 * - 永久拒绝/系统通知关闭时打开应用详情设置；
 * - 清单 8 项权限 allowlist 不变，不新增权限、SDK、依赖、网络或上传。
 */
class NotificationPermissionSourceAuditTest {

    private val repoRoot = locateRepoRoot()

    @Test
    fun `request history is persisted through prefs`() {
        val prefs = read("app/src/main/java/com/naoacrtoc/app/settings/Prefs.kt")
        assertTrue(prefs.contains("\"notification_permission_requested\""))
        assertTrue(prefs.contains("fun notificationPermissionRequested("))
        assertTrue(prefs.contains("fun setNotificationPermissionRequested("))

        val permission = read("app/src/main/java/com/naoacrtoc/app/ui/main/NotificationPermission.kt")
        assertTrue(permission.contains("Prefs.notificationPermissionRequested(context)"))
        assertTrue(permission.contains("Prefs.setNotificationPermissionRequested(context, true)"))
    }

    @Test
    fun `runtime permission and system notification visibility are version gated`() {
        val permission = read("app/src/main/java/com/naoacrtoc/app/ui/main/NotificationPermission.kt")
        assertTrue(permission.contains("Manifest.permission.POST_NOTIFICATIONS"))
        assertTrue(permission.contains("Build.VERSION_CODES.TIRAMISU"))
        assertTrue(permission.contains("NotificationManagerCompat.from(context).areNotificationsEnabled()"))
        assertTrue(permission.contains("ActivityCompat.shouldShowRequestPermissionRationale("))
    }

    @Test
    fun `settings page exposes state specific action without auto prompting`() {
        val settings = read("app/src/main/java/com/naoacrtoc/app/ui/main/SettingsPage.kt")
        assertTrue(settings.contains("NotificationPermission.current(ctx)"))
        assertTrue(settings.contains("NotificationPermissionState.DENIED_PERMANENT"))
        assertTrue(settings.contains("NotificationPermission.markRequested(ctx)"))
        assertTrue(settings.contains("notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)"))
        assertTrue(settings.contains("Build.VERSION_CODES.TIRAMISU"))
        assertTrue(settings.contains("Settings.ACTION_APPLICATION_DETAILS_SETTINGS"))
        assertTrue(settings.contains("notificationPermissionStatusRes("))
        assertTrue(settings.contains("notificationPermissionSubRes("))
        assertEquals(
            "notification prompt must have a single user-triggered launch site",
            1,
            Regex("""notificationLauncher\.launch\(""").findAll(settings).count(),
        )

        val main = read("app/src/main/java/com/naoacrtoc/app/MainActivity.kt")
        assertFalse(main.contains("POST_NOTIFICATIONS"))
        assertFalse(main.contains("NotificationPermission"))
        val pet = read("app/src/main/java/com/naoacrtoc/app/pet/PetService.kt")
        assertFalse(pet.contains("POST_NOTIFICATIONS"))
        assertFalse(pet.contains("NotificationPermission"))
    }

    @Test
    fun `runtime notification permission references are confined to helper and settings`() {
        val allowed = setOf(
            "app/src/main/java/com/naoacrtoc/app/ui/main/NotificationPermission.kt",
            "app/src/main/java/com/naoacrtoc/app/ui/main/SettingsPage.kt",
        )
        val references = File(repoRoot, "app/src/main/java")
            .walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .filter { it.readText().contains("Manifest.permission.POST_NOTIFICATIONS") }
            .map { it.relativeTo(repoRoot).path }
            .toList()
        assertEquals(allowed, references.toSet())
    }

    @Test
    fun `both locales define the notification strings`() {
        val keys = listOf(
            "settings_notification_title",
            "settings_notification_sub",
            "settings_notification_sub_not_requested",
            "settings_notification_sub_denied",
            "settings_notification_sub_blocked",
            "settings_notification_granted",
        )
        for (folder in listOf("values", "values-zh")) {
            val strings = read("app/src/main/res/$folder/strings.xml")
            for (key in keys) {
                assertTrue("$folder missing $key", strings.contains("name=\"$key\""))
            }
        }
    }

    @Test
    fun `troubleshooting documents notification permission behavior`() {
        val docs = read("docs/TROUBLESHOOTING.md")
        assertTrue(docs.contains("## 10. Notification permission"))
        assertTrue(docs.contains("POST_NOTIFICATIONS"))
        assertTrue(docs.contains("Android 13"))
        assertTrue(docs.contains("does not block"))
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
