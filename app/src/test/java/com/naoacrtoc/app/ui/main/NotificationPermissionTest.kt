package com.naoacrtoc.app.ui.main

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BO-065 通知权限四态回归锁。
 *
 * Android 13（API 33）起 `POST_NOTIFICATIONS` 是运行时权限；
 * `shouldShowRequestPermissionRationale` 在“从未请求”和“永久拒绝”两种情况下
 * 都返回 false，所以持久化“是否请求过”是区分两者的唯一依据。Android 12 及
 * 以下没有该运行时弹框，只能读取系统通知开关并引导到应用详情设置。
 */
class NotificationPermissionTest {

    @Test
    fun `granted requires effective notifications on android 13 plus`() {
        for (requested in listOf(false, true)) {
            for (rationale in listOf(false, true)) {
                assertEquals(
                    NotificationPermissionState.GRANTED,
                    NotificationPermission.classify(
                        runtimePermissionRequired = true,
                        permissionGranted = true,
                        notificationsEnabled = true,
                        requestedBefore = requested,
                        showRationale = rationale,
                    ),
                )
            }
        }
        // Android 12 and lower: no runtime permission, enabled system switch is enough.
        assertEquals(
            NotificationPermissionState.GRANTED,
            NotificationPermission.classify(
                runtimePermissionRequired = false,
                permissionGranted = true,
                notificationsEnabled = true,
                requestedBefore = false,
                showRationale = false,
            ),
        )
    }

    @Test
    fun `pre android 13 disabled notifications route to app settings`() {
        for (requested in listOf(false, true)) {
            for (rationale in listOf(false, true)) {
                assertEquals(
                    NotificationPermissionState.DENIED_PERMANENT,
                    NotificationPermission.classify(
                        runtimePermissionRequired = false,
                        permissionGranted = true,
                        notificationsEnabled = false,
                        requestedBefore = requested,
                        showRationale = rationale,
                    ),
                )
            }
        }
    }

    @Test
    fun `granted runtime permission with app notifications disabled is blocked`() {
        assertEquals(
            NotificationPermissionState.DENIED_PERMANENT,
            NotificationPermission.classify(
                runtimePermissionRequired = true,
                permissionGranted = true,
                notificationsEnabled = false,
                requestedBefore = true,
                showRationale = true,
            ),
        )
    }

    @Test
    fun `never requested is not a denial`() {
        assertEquals(
            NotificationPermissionState.NOT_REQUESTED,
            NotificationPermission.classify(
                runtimePermissionRequired = true,
                permissionGranted = false,
                notificationsEnabled = false,
                requestedBefore = false,
                showRationale = false,
            ),
        )
        // Stale rationale or visibility flags must not turn a first run into a denial.
        assertEquals(
            NotificationPermissionState.NOT_REQUESTED,
            NotificationPermission.classify(
                runtimePermissionRequired = true,
                permissionGranted = false,
                notificationsEnabled = true,
                requestedBefore = false,
                showRationale = true,
            ),
        )
    }

    @Test
    fun `soft denial can ask again`() {
        assertEquals(
            NotificationPermissionState.DENIED_CAN_ASK,
            NotificationPermission.classify(
                runtimePermissionRequired = true,
                permissionGranted = false,
                notificationsEnabled = false,
                requestedBefore = true,
                showRationale = true,
            ),
        )
    }

    @Test
    fun `permanent denial detected after request without rationale`() {
        assertEquals(
            NotificationPermissionState.DENIED_PERMANENT,
            NotificationPermission.classify(
                runtimePermissionRequired = true,
                permissionGranted = false,
                notificationsEnabled = false,
                requestedBefore = true,
                showRationale = false,
            ),
        )
    }

    @Test
    fun `only requestable states request the runtime prompt`() {
        assertTrue(NotificationPermission.canRequestRuntime(NotificationPermissionState.NOT_REQUESTED))
        assertTrue(NotificationPermission.canRequestRuntime(NotificationPermissionState.DENIED_CAN_ASK))
        assertFalse(NotificationPermission.canRequestRuntime(NotificationPermissionState.GRANTED))
        assertFalse(NotificationPermission.canRequestRuntime(NotificationPermissionState.DENIED_PERMANENT))
    }

    @Test
    fun `only blocked state routes to app settings`() {
        assertTrue(NotificationPermission.needsAppSettings(NotificationPermissionState.DENIED_PERMANENT))
        for (state in NotificationPermissionState.entries.filter {
            it != NotificationPermissionState.DENIED_PERMANENT
        }) {
            assertFalse(state.name, NotificationPermission.needsAppSettings(state))
        }
    }
}
