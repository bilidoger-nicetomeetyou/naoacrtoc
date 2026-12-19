package com.naoacrtoc.app.ui.main

import androidx.annotation.StringRes
import com.naoacrtoc.app.R

/** P-C3：设置页权限行的状态列文案（四态可区分）。 */
@StringRes
fun micPermissionStatusRes(state: MicPermissionState): Int = when (state) {
    MicPermissionState.GRANTED -> R.string.settings_status_granted
    MicPermissionState.NOT_REQUESTED -> R.string.settings_status_not_granted
    MicPermissionState.DENIED_CAN_ASK -> R.string.settings_status_denied
    MicPermissionState.DENIED_PERMANENT -> R.string.settings_status_denied_permanent
}

/** P-C3：设置页权限行的说明文案，按状态告诉用户下一步动作。 */
@StringRes
fun micPermissionSubRes(state: MicPermissionState): Int = when (state) {
    MicPermissionState.GRANTED -> R.string.settings_mic_sub
    MicPermissionState.NOT_REQUESTED -> R.string.settings_mic_sub
    MicPermissionState.DENIED_CAN_ASK -> R.string.settings_mic_sub_denied
    MicPermissionState.DENIED_PERMANENT -> R.string.settings_mic_sub_blocked
}
