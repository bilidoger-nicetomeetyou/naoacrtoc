package com.naoacrtoc.app.ui.main

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.naoacrtoc.app.settings.Prefs

/**
 * 通知权限四态（BO-065 / BO-055 P-1）。
 *
 * Android 13（API 33）起 `POST_NOTIFICATIONS` 是运行时权限；Android 12 及以下
 * 没有该运行时弹框，只能读取系统通知开关并引导到应用详情设置。
 * `shouldShowRequestPermissionRationale` 在“从未请求”和“永久拒绝”两种情况下
 * 都返回 false，因此必须持久化“是否请求过”才能区分：
 *
 * | runtime required | permission | notifications enabled | requested | rationale | state |
 * |---|---|---|---|---|---|
 * | false | * | true | * | * | [NotificationPermissionState.GRANTED] |
 * | true | true | true | * | * | [NotificationPermissionState.GRANTED] |
 * | false | * | false | * | * | [NotificationPermissionState.DENIED_PERMANENT] |
 * | true | true | false | * | * | [NotificationPermissionState.DENIED_PERMANENT] |
 * | true | false | * | false | * | [NotificationPermissionState.NOT_REQUESTED] |
 * | true | false | * | true | true | [NotificationPermissionState.DENIED_CAN_ASK] |
 * | true | false | * | true | false | [NotificationPermissionState.DENIED_PERMANENT] |
 *
 * 官方依据：
 * - https://developer.android.com/develop/ui/compose/notifications/notification-permission
 * - https://developer.android.com/reference/androidx/core/app/NotificationManagerCompat#areNotificationsEnabled()
 *
 * 通知是可选增强：关闭或拒绝不影响桌宠主流程与 PetService 前台服务；
 * `current()` 只读状态，运行时请求只在设置页用户点击后发起。
 */
enum class NotificationPermissionState {
    GRANTED,
    NOT_REQUESTED,
    DENIED_CAN_ASK,
    DENIED_PERMANENT,
}

object NotificationPermission {

    /** 纯分类逻辑：不依赖 Android 运行时，JVM 单测锁定。 */
    fun classify(
        runtimePermissionRequired: Boolean,
        permissionGranted: Boolean,
        notificationsEnabled: Boolean,
        requestedBefore: Boolean,
        showRationale: Boolean,
    ): NotificationPermissionState {
        val effectiveGranted = notificationsEnabled &&
            (!runtimePermissionRequired || permissionGranted)
        return when {
            effectiveGranted -> NotificationPermissionState.GRANTED
            // Android 12-：没有运行时弹框，系统开关关闭只能去应用详情设置。
            !runtimePermissionRequired -> NotificationPermissionState.DENIED_PERMANENT
            // Android 13+ 权限已授予但应用通知被系统设置关闭，同样只能去设置。
            permissionGranted -> NotificationPermissionState.DENIED_PERMANENT
            !requestedBefore -> NotificationPermissionState.NOT_REQUESTED
            showRationale -> NotificationPermissionState.DENIED_CAN_ASK
            else -> NotificationPermissionState.DENIED_PERMANENT
        }
    }

    /** 读取当前状态（只读，不弹框），并读取持久化的“是否请求过”。 */
    fun current(context: Context): NotificationPermissionState =
        current(context, Prefs.notificationPermissionRequested(context))

    /** 读取当前状态（只读，不弹框）。 */
    fun current(context: Context, requestedBefore: Boolean): NotificationPermissionState {
        val runtimeRequired = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
        val granted = !runtimeRequired || ContextCompat.checkSelfPermission(
            context, Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
        val notificationsEnabled = NotificationManagerCompat.from(context).areNotificationsEnabled()
        val activity = context.findActivity()
        val rationale = runtimeRequired && activity != null &&
            ActivityCompat.shouldShowRequestPermissionRationale(
                activity, Manifest.permission.POST_NOTIFICATIONS,
            )
        // 找不到 Activity 时无法查询 rationale；此时若“请求过”则按可再问处理，
        // 避免把未知环境误判为永久拒绝。
        val safeRationale = rationale || (runtimeRequired && requestedBefore && activity == null)
        return classify(
            runtimePermissionRequired = runtimeRequired,
            permissionGranted = granted,
            notificationsEnabled = notificationsEnabled,
            requestedBefore = requestedBefore,
            showRationale = safeRationale,
        )
    }

    /** 在发起系统通知授权请求前持久化记录，用于区分首次与永久拒绝。 */
    fun markRequested(context: Context) {
        Prefs.setNotificationPermissionRequested(context, true)
    }

    /** 只有“从未请求”和“可再次请求”允许发起 POST_NOTIFICATIONS 运行时请求。 */
    fun canRequestRuntime(state: NotificationPermissionState): Boolean =
        state == NotificationPermissionState.NOT_REQUESTED ||
            state == NotificationPermissionState.DENIED_CAN_ASK

    /** 永久拒绝/系统通知关闭时设置页应打开应用详情设置，而不是再次弹框。 */
    fun needsAppSettings(state: NotificationPermissionState): Boolean =
        state == NotificationPermissionState.DENIED_PERMANENT

    private fun Context.findActivity(): Activity? {
        var ctx: Context = this
        while (ctx is ContextWrapper) {
            if (ctx is Activity) return ctx
            ctx = ctx.baseContext
        }
        return null
    }
}
