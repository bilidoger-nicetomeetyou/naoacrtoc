package com.naoacrtoc.app.ui.main

import androidx.annotation.StringRes
import com.naoacrtoc.app.R

/** BO-065：设置页通知权限行的状态列文案（四态可区分）。 */
@StringRes
fun notificationPermissionStatusRes(state: NotificationPermissionState): Int = when (state) {
    NotificationPermissionState.GRANTED -> R.string.settings_status_granted
    NotificationPermissionState.NOT_REQUESTED -> R.string.settings_status_not_granted
    NotificationPermissionState.DENIED_CAN_ASK -> R.string.settings_status_denied
    NotificationPermissionState.DENIED_PERMANENT -> R.string.settings_status_denied_permanent
}

/** BO-065：设置页通知权限行的说明文案，按状态告诉用户下一步动作。 */
@StringRes
fun notificationPermissionSubRes(state: NotificationPermissionState): Int = when (state) {
    NotificationPermissionState.GRANTED -> R.string.settings_notification_sub
    NotificationPermissionState.NOT_REQUESTED -> R.string.settings_notification_sub_not_requested
    NotificationPermissionState.DENIED_CAN_ASK -> R.string.settings_notification_sub_denied
    NotificationPermissionState.DENIED_PERMANENT -> R.string.settings_notification_sub_blocked
}
