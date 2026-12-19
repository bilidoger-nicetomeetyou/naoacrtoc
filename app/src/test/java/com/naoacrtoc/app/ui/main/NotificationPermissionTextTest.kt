package com.naoacrtoc.app.ui.main

import com.naoacrtoc.app.R
import org.junit.Assert.assertEquals
import org.junit.Test

/** BO-065：设置页通知权限行按四态给出不同状态与说明。 */
class NotificationPermissionTextTest {

    @Test
    fun `status text distinguishes all four states`() {
        assertEquals(
            R.string.settings_status_granted,
            notificationPermissionStatusRes(NotificationPermissionState.GRANTED),
        )
        assertEquals(
            R.string.settings_status_not_granted,
            notificationPermissionStatusRes(NotificationPermissionState.NOT_REQUESTED),
        )
        assertEquals(
            R.string.settings_status_denied,
            notificationPermissionStatusRes(NotificationPermissionState.DENIED_CAN_ASK),
        )
        assertEquals(
            R.string.settings_status_denied_permanent,
            notificationPermissionStatusRes(NotificationPermissionState.DENIED_PERMANENT),
        )
    }

    @Test
    fun `description text explains the next action per state`() {
        assertEquals(
            R.string.settings_notification_sub,
            notificationPermissionSubRes(NotificationPermissionState.GRANTED),
        )
        assertEquals(
            R.string.settings_notification_sub_not_requested,
            notificationPermissionSubRes(NotificationPermissionState.NOT_REQUESTED),
        )
        assertEquals(
            R.string.settings_notification_sub_denied,
            notificationPermissionSubRes(NotificationPermissionState.DENIED_CAN_ASK),
        )
        assertEquals(
            R.string.settings_notification_sub_blocked,
            notificationPermissionSubRes(NotificationPermissionState.DENIED_PERMANENT),
        )
    }
}
