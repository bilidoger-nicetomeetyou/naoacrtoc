package com.naoacrtoc.app.ui.main

import androidx.annotation.StringRes
import com.naoacrtoc.app.R
import com.naoacrtoc.app.speech.ModelDownloader
import com.naoacrtoc.app.speech.ModelDownloads

/**
 * 把下载状态里的有限错误类别代码映射为本地化通用提示。
 *
 * 状态/日志只保存 `FailureKind.code`；UI 不展示绝对路径、服务器文案或
 * 异常原文，避免在界面扩散诊断细节。
 */
@StringRes
fun downloadErrorMessageRes(code: String?): Int =
    when (ModelDownloader.FailureKind.fromCode(code)) {
        ModelDownloader.FailureKind.NETWORK -> R.string.download_error_network
        ModelDownloader.FailureKind.STORAGE,
        ModelDownloader.FailureKind.INSUFFICIENT_SPACE,
        ModelDownloader.FailureKind.IO,
        -> R.string.download_error_storage
        ModelDownloader.FailureKind.CHECKSUM -> R.string.download_error_checksum
        ModelDownloader.FailureKind.HTTP,
        ModelDownloader.FailureKind.PROTOCOL,
        -> R.string.download_error_http
        ModelDownloader.FailureKind.CANCELED -> R.string.download_error_canceled
        ModelDownloader.FailureKind.MANIFEST -> R.string.download_error_manifest
        ModelDownloader.FailureKind.INVALID_SPEC,
        ModelDownloader.FailureKind.HTTPS_REQUIRED,
        ModelDownloader.FailureKind.PATH_REJECTED,
        ModelDownloader.FailureKind.TARGET_EXISTS,
        ModelDownloader.FailureKind.INCOMPLETE,
        ModelDownloader.FailureKind.UNKNOWN,
        -> R.string.download_error_other
    }

/**
 * 自动重试提示参数：仅在下载运行中且已安排有限重试时返回
 * `(当前重试序号, 最大重试次数)`；上限外的计数收敛到最大值。
 */
internal fun downloadRetryNoticeArgs(state: ModelDownloads.State): Pair<Int, Int>? {
    if (!state.running || state.retryCount <= 0 || state.maxRetries <= 0) return null
    return state.retryCount.coerceAtMost(state.maxRetries) to state.maxRetries
}
