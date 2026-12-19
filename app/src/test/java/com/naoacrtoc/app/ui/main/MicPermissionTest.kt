package com.naoacrtoc.app.ui.main

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P-C3 麦克风权限四态回归锁。
 *
 * `shouldShowRequestPermissionRationale` 在“从未请求”和“永久拒绝”两种情况下
 * 都返回 false，所以持久化的“是否请求过”是区分两者的唯一依据。这里锁定
 * 纯分类逻辑，不依赖 Android 运行时。
 */
class MicPermissionTest {

    @Test
    fun `granted wins over request history and rationale`() {
        for (requested in listOf(false, true)) {
            for (rationale in listOf(false, true)) {
                assertEquals(
                    MicPermissionState.GRANTED,
                    MicPermission.classify(granted = true, requestedBefore = requested, showRationale = rationale),
                )
            }
        }
    }

    @Test
    fun `never requested is not a denial`() {
        assertEquals(
            MicPermissionState.NOT_REQUESTED,
            MicPermission.classify(granted = false, requestedBefore = false, showRationale = false),
        )
        // A stale rationale flag must not turn a first run into a denial.
        assertEquals(
            MicPermissionState.NOT_REQUESTED,
            MicPermission.classify(granted = false, requestedBefore = false, showRationale = true),
        )
    }

    @Test
    fun `soft denial can ask again`() {
        assertEquals(
            MicPermissionState.DENIED_CAN_ASK,
            MicPermission.classify(granted = false, requestedBefore = true, showRationale = true),
        )
    }

    @Test
    fun `permanent denial detected after request without rationale`() {
        assertEquals(
            MicPermissionState.DENIED_PERMANENT,
            MicPermission.classify(granted = false, requestedBefore = true, showRationale = false),
        )
    }

    @Test
    fun `only requestable states auto request`() {
        assertTrue(MicPermission.shouldAutoRequest(MicPermissionState.NOT_REQUESTED))
        assertTrue(MicPermission.shouldAutoRequest(MicPermissionState.DENIED_CAN_ASK))
        assertFalse(MicPermission.shouldAutoRequest(MicPermissionState.GRANTED))
        assertFalse(MicPermission.shouldAutoRequest(MicPermissionState.DENIED_PERMANENT))
    }

    @Test
    fun `only permanent denial routes to app settings`() {
        assertTrue(MicPermission.needsAppSettings(MicPermissionState.DENIED_PERMANENT))
        for (state in MicPermissionState.entries.filter { it != MicPermissionState.DENIED_PERMANENT }) {
            assertFalse(state.name, MicPermission.needsAppSettings(state))
        }
    }
}
