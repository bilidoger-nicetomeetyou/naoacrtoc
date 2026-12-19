package com.naoacrtoc.app.ui.main

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.naoacrtoc.app.settings.Prefs

/**
 * 麦克风权限四态（P-C3）。
 *
 * `shouldShowRequestPermissionRationale` 在“从未请求”和“永久拒绝（含 Android 11+
 * 连续两次拒绝）”两种情况下都返回 false；因此必须持久化“是否请求过”才能区分：
 *
 * | granted | requestedBefore | rationale | 状态 |
 * |---|---|---|---|
 * | true  | *    | *     | [MicPermissionState.GRANTED] |
 * | false | false | *     | [MicPermissionState.NOT_REQUESTED] |
 * | false | true  | true  | [MicPermissionState.DENIED_CAN_ASK] |
 * | false | true  | false | [MicPermissionState.DENIED_PERMANENT] |
 *
 * 纯分类函数不依赖 Android 运行时，JVM 单测锁定；`current()` 只读系统与持久化状态。
 */
enum class MicPermissionState {
    GRANTED,
    NOT_REQUESTED,
    DENIED_CAN_ASK,
    DENIED_PERMANENT,
}

object MicPermission {

    /** 纯分类逻辑：`requestedBefore` 为持久化的“是否发起过系统授权请求”。 */
    fun classify(
        granted: Boolean,
        requestedBefore: Boolean,
        showRationale: Boolean,
    ): MicPermissionState = when {
        granted -> MicPermissionState.GRANTED
        !requestedBefore -> MicPermissionState.NOT_REQUESTED
        showRationale -> MicPermissionState.DENIED_CAN_ASK
        else -> MicPermissionState.DENIED_PERMANENT
    }

    /** 读取当前状态（只读，不弹框），并读取持久化的“是否请求过”。 */
    fun current(context: Context): MicPermissionState =
        current(context, Prefs.micPermissionRequested(context))

    /**
     * 读取当前状态（只读，不弹框）。
     *
     * 找不到 Activity 时无法查询 rationale；此时若“请求过”则按可再问处理，
     * 避免把未知环境误判为永久拒绝。
     */
    fun current(context: Context, requestedBefore: Boolean): MicPermissionState {
        val granted = ContextCompat.checkSelfPermission(
            context, Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        val activity = context.findActivity()
        val rationale = activity != null &&
            ActivityCompat.shouldShowRequestPermissionRationale(
                activity, Manifest.permission.RECORD_AUDIO,
            )
        val safeRationale = rationale || (requestedBefore && activity == null)
        return classify(granted, requestedBefore, safeRationale)
    }

    /** 在发起系统授权请求前持久化记录，用于后续区分首次与永久拒绝。 */
    fun markRequested(context: Context) {
        Prefs.setMicPermissionRequested(context, true)
    }

    /** 只有“从未请求”和“可再次请求”允许自动弹框；永久拒绝必须走应用详情设置。 */
    fun shouldAutoRequest(state: MicPermissionState): Boolean =
        state == MicPermissionState.NOT_REQUESTED || state == MicPermissionState.DENIED_CAN_ASK

    /** 永久拒绝时设置页应打开应用详情设置，而不是再次弹框。 */
    fun needsAppSettings(state: MicPermissionState): Boolean =
        state == MicPermissionState.DENIED_PERMANENT

    private fun Context.findActivity(): Activity? {
        var ctx: Context = this
        while (ctx is ContextWrapper) {
            if (ctx is Activity) return ctx
            ctx = ctx.baseContext
        }
        return null
    }
}
