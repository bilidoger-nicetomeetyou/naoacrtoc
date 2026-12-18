package com.naoacrtoc.app.speech

import java.io.File
import kotlinx.coroutines.delay

/**
 * 有限自动重试策略（D-1）：仅对瞬时下载失败做固定次数、固定退避的重试。
 *
 * - 可重试类别只有 `NETWORK` 与 `INCOMPLETE`；
 * - 每个文件最多 [MAX_ATTEMPTS] 次尝试（首次 + [MAX_RETRIES] 次自动重试）；
 * - 第 1 次失败后等待 1 秒，第 2 次失败后等待 3 秒；
 * - `HTTP`、校验失败、空间/存储、路径/清单、取消、IO 与其他类别不自动重试。
 */
internal object DownloadRetryPolicy {
    const val MAX_ATTEMPTS = 3
    const val MAX_RETRIES = MAX_ATTEMPTS - 1
    private val BACKOFF_MS = longArrayOf(1_000L, 3_000L)

    fun isRetryable(kind: ModelDownloader.FailureKind): Boolean = when (kind) {
        ModelDownloader.FailureKind.NETWORK,
        ModelDownloader.FailureKind.INCOMPLETE,
        -> true
        else -> false
    }

    /** 第 [retryNumber] 次自动重试（从 1 开始）前的等待毫秒数；越界返回 0。 */
    fun backoffMs(retryNumber: Int): Long = BACKOFF_MS.getOrElse(retryNumber - 1) { 0L }
}

/**
 * 对单文件下载执行有限自动重试。
 *
 * 可注入 [sleep] 与 [download] 便于 JVM 单测；生产入口使用可取消的
 * `delay` 与 [ModelDownloader.download]。退避期间取消会直接传播
 * `CancellationException`，不会发起下一次尝试。耗尽后原样返回最后一次
 * 失败结果，由调用方保留手动重试与 `.part` 续传语义。
 */
internal suspend fun downloadFileWithRetry(
    spec: ModelDownloader.Spec,
    root: File,
    onProgress: (Long, Long) -> Unit = { _, _ -> },
    onRetry: (retryNumber: Int, delayMs: Long, kind: ModelDownloader.FailureKind) -> Unit = { _, _, _ -> },
    sleep: suspend (Long) -> Unit = { delay(it) },
    download: suspend (
        ModelDownloader.Spec,
        File,
        (Long, Long) -> Unit,
    ) -> ModelDownloader.Outcome = { item, modelRoot, progress ->
        ModelDownloader.download(item, modelRoot, onProgress = progress)
    },
): ModelDownloader.Outcome {
    var attempt = 0
    while (true) {
        attempt++
        val outcome = download(spec, root, onProgress)
        if (outcome !is ModelDownloader.Outcome.Failed) return outcome
        if (!DownloadRetryPolicy.isRetryable(outcome.kind)) return outcome
        if (attempt >= DownloadRetryPolicy.MAX_ATTEMPTS) return outcome
        val delayMs = DownloadRetryPolicy.backoffMs(attempt)
        onRetry(attempt, delayMs, outcome.kind)
        sleep(delayMs)
    }
}
