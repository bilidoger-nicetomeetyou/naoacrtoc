package com.naoacrtoc.app.ui.main

import com.naoacrtoc.app.R
import org.junit.Assert.assertEquals
import org.junit.Test

/** P-C3：设置页权限行按四态给出不同状态与说明。 */
class MicPermissionTextTest {

    @Test
    fun `status text distinguishes all four states`() {
        assertEquals(R.string.settings_status_granted, micPermissionStatusRes(MicPermissionState.GRANTED))
        assertEquals(R.string.settings_status_not_granted, micPermissionStatusRes(MicPermissionState.NOT_REQUESTED))
        assertEquals(R.string.settings_status_denied, micPermissionStatusRes(MicPermissionState.DENIED_CAN_ASK))
        assertEquals(
            R.string.settings_status_denied_permanent,
            micPermissionStatusRes(MicPermissionState.DENIED_PERMANENT),
        )
    }

    @Test
    fun `description text explains the next action per state`() {
        assertEquals(R.string.settings_mic_sub, micPermissionSubRes(MicPermissionState.GRANTED))
        assertEquals(R.string.settings_mic_sub, micPermissionSubRes(MicPermissionState.NOT_REQUESTED))
        assertEquals(R.string.settings_mic_sub_denied, micPermissionSubRes(MicPermissionState.DENIED_CAN_ASK))
        assertEquals(R.string.settings_mic_sub_blocked, micPermissionSubRes(MicPermissionState.DENIED_PERMANENT))
    }
}
