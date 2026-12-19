package com.naoacrtoc.app.speech

import android.content.Context
import android.util.Log
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * 应用级模型下载任务（ADR-022）。
 *
 * - `base`：ASR + TTS（首启必需，约 450 MiB）；
 * - `llm`：Qwen3-0.6B Q4_0（可选，约 409 MiB）。
 *
 * 同一时刻只允许一个任务；进度/错误通过 [state] 暴露。下载器本身负责
 * HTTPS、断点续传、大小与 SHA-256 校验、`.part` 原子落位；本类只做
 * 多文件编排和总进度聚合。进程被杀后重入会跳过已完成文件。
 *
 * 瞬时失败（仅 `NETWORK`/`INCOMPLETE`）每文件最多尝试 3 次（1s/3s 退避）；
 * 其他类别不自动重试；耗尽后保留手动重试与 `.part` 续传。
 *
 * 用户可在运行中调用 [cancel] 显式取消当前下载：只停止当前协程，保留
 * `.part` 与已完成目标文件，状态复位为 `canceled`，之后可手动重试续传。
 *
 * `State.error` 只保存 [ModelDownloader.FailureKind.code] 稳定代码，
 * UI 据此映射有限本地化提示；日志只记录类别、包名、重试次数与等待时长。
 */
object ModelDownloads {
    private const val TAG = "ModelDownloads"

    data class State(
        val running: Boolean = false,
        val packId: String? = null,
        val downloadedBytes: Long = 0L,
        val totalBytes: Long = 0L,
        val filesDone: Int = 0,
        val filesTotal: Int = 0,
        val currentPath: String? = null,
        val error: String? = null,
        val finished: Boolean = false,
        /** 当前文件已安排的自动重试次数（0 表示首次尝试）。 */
        val retryCount: Int = 0,
        /** 每文件最多自动重试次数，供 UI 展示有限进度。 */
        val maxRetries: Int = DownloadRetryPolicy.MAX_RETRIES,
    )

    /** 应用进程级作用域；进程结束时随进程终止（.part 保留，可续传）。 */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private val controller = DownloadTaskController(scope, _state)

    /** 启动（或续传）一个模型包；已在下载中或取消收尾中时直接忽略。 */
    fun start(ctx: Context, packId: String = ModelCatalog.LLM_PACK) {
        if (_state.value.running || controller.isBusy()) return
        val app = ctx.applicationContext
        val pack = runCatching { ModelCatalog.pack(app, packId) }.getOrElse {
            Log.e(TAG, "读取模型清单失败：pack=$packId code=${ModelDownloader.FailureKind.MANIFEST.code}")
            _state.value = State(
                packId = packId,
                error = ModelDownloader.FailureKind.MANIFEST.code,
            )
            return
        }
        if (pack == null) {
            Log.w(TAG, "模型清单缺少包：pack=$packId code=${ModelDownloader.FailureKind.MANIFEST.code}")
            _state.value = State(
                packId = packId,
                error = ModelDownloader.FailureKind.MANIFEST.code,
            )
            return
        }

        controller.start(
            initialState = State(
                running = true,
                packId = packId,
                totalBytes = pack.totalBytes,
                filesTotal = pack.files.size,
            ),
            onUnexpected = {
                Log.e(
                    TAG,
                    "模型下载异常终止：pack=$packId code=${ModelDownloader.FailureKind.UNKNOWN.code}",
                )
            },
        ) {
            runPack(app, packId, pack)
        }
    }

    /**
     * BO-068：显式取消当前运行中的模型下载。
     *
     * 只停止当前协程；不删除任何 `.part` 或已完成目标文件，不触发后续
     * 自动重试或下一个文件。状态立即复位为 `running=false`、
     * `currentPath=null`、`finished=false`、`error=canceled`，保留包 id
     * 与有限进度计数；重复调用返回 false 且不改变状态。日志仅记录包名、
     * 稳定错误代码与有限文件计数，不含路径或异常原文。
     */
    fun cancel(): Boolean {
        val cancelled = controller.cancel()
        if (cancelled) {
            val snapshot = _state.value
            Log.w(TAG, downloadCancelLogMessage(snapshot.packId, snapshot.filesDone, snapshot.filesTotal))
        }
        return cancelled
    }

    private suspend fun runPack(app: Context, packId: String, pack: ModelCatalog.Pack) {
        downloadPackFiles(
            packId = packId,
            pack = pack,
            root = ModelInstaller.internalRoot(app),
            getState = { _state.value },
            setState = { controller.updateState(it) },
            markInstalled = { ModelInstaller.markInstalled(app, pack.files) },
            logWarning = { message -> Log.w(TAG, message) },
            logInfo = { message -> Log.i(TAG, message) },
        )
    }

    enum class ClearStatus { CLEARED, NOTHING, BUSY, UNAVAILABLE, FAILED }

    data class ClearOutcome(
        val status: ClearStatus,
        val clearedFiles: Int = 0,
        val clearedBytes: Long = 0L,
    )

    /**
     * D-6/P-D5：显式清理当前包未完成的 `.part` 临时文件（半成品下载恢复入口）。
     *
     * - 下载运行中或取消收尾中直接拒绝（BUSY），不打断任务、不触碰文件；
     * - 只清当前包清单文件旁的普通 `.part` 文件，保留正式目标文件/其他包/清单；
     * - 日志只记录 pack、状态、文件数与字节数，不含路径或异常原文。
     */
    fun clearPartialDownloads(ctx: Context, packId: String = ModelCatalog.LLM_PACK): ClearOutcome {
        if (_state.value.running || controller.isBusy()) {
            Log.i(TAG, "清理未完成下载被拒绝：pack=$packId status=${ClearStatus.BUSY}")
            return ClearOutcome(ClearStatus.BUSY)
        }
        val app = ctx.applicationContext
        val pack = runCatching { ModelCatalog.pack(app, packId) }.getOrNull()
        val outcome = clearDownloadParts(
            nowRunning = _state.value.running || controller.isBusy(),
            pack = pack,
            root = ModelInstaller.internalRoot(app),
        )
        when (outcome.status) {
            ClearStatus.UNAVAILABLE -> Log.w(
                TAG,
                "清理未完成下载失败：pack=$packId status=${outcome.status}",
            )
            ClearStatus.BUSY -> Log.i(
                TAG,
                "清理未完成下载被拒绝：pack=$packId status=${outcome.status}",
            )
            else -> Log.i(
                TAG,
                "清理未完成下载：pack=$packId status=${outcome.status} " +
                    "files=${outcome.clearedFiles} bytes=${outcome.clearedBytes}",
            )
        }
        return outcome
    }
}

/**
 * BO-068：多文件下载编排（可注入下载器/文件回调，JVM 单测覆盖取消、
 * 重试退避取消、手动重试续传）。取消只中断协程；不删除 `.part` 或已完成
 * 目标，不在取消后启动下一个文件，不自动重试已取消任务。
 */
internal suspend fun downloadPackFiles(
    packId: String,
    pack: ModelCatalog.Pack,
    root: File,
    getState: () -> ModelDownloads.State,
    setState: (ModelDownloads.State) -> Unit,
    checkActive: suspend () -> Unit = { currentCoroutineContext().ensureActive() },
    markInstalled: () -> Boolean = { true },
    downloadFile: suspend (
        spec: ModelDownloader.Spec,
        root: File,
        onProgress: (Long, Long) -> Unit,
        onRetry: (Int, Long, ModelDownloader.FailureKind) -> Unit,
    ) -> ModelDownloader.Outcome = { spec, modelRoot, onProgress, onRetry ->
        downloadFileWithRetry(
            spec = spec,
            root = modelRoot,
            onProgress = onProgress,
            onRetry = onRetry,
        )
    },
    logWarning: (String) -> Unit = {},
    logInfo: (String) -> Unit = {},
): Boolean {
    fun fail(kind: ModelDownloader.FailureKind, detail: String) {
        logWarning("模型下载失败：pack=$packId code=${kind.code} detail=$detail")
        setState(
            getState().copy(
                running = false,
                currentPath = null,
                error = kind.code,
                finished = false,
            ),
        )
    }

    checkActive()
    if (!root.isDirectory && !root.mkdirs()) {
        fail(ModelDownloader.FailureKind.STORAGE, "stage=storage_precheck")
        return false
    }

    // D-4/P-D3：下载整包前按剩余字节 + 余量做一次空间预检；
    // 已完成文件计 0、有效 .part 续传计剩余部分，不删除任何已下载内容。
    val remaining = DownloadSupport.packBytesNeeded(root, pack.files)
    if (remaining > 0L &&
        !DownloadSupport.hasEnoughSpace(
            root.usableSpace,
            remaining,
            ModelDownloader.SPACE_MARGIN_BYTES,
        )
    ) {
        fail(ModelDownloader.FailureKind.INSUFFICIENT_SPACE, "stage=space_precheck")
        return false
    }

    var completed = 0L
    for ((index, spec) in pack.files.withIndex()) {
        checkActive()
        setState(
            getState().copy(
                filesDone = index,
                currentPath = spec.relativePath,
                downloadedBytes = completed,
                retryCount = 0,
            ),
        )
        checkActive()

        // 托管目录里的旧文件若与当前清单不符，先删掉再下；否则下载器
        // 会按安全策略拒绝覆盖。用户自选模型不在这个目录。
        // 非法相对路径不在此处解析/删除，交由下载器拒绝。
        val target = DownloadSupport.resolveInside(root, spec.relativePath)
        if (target != null &&
            target.isFile &&
            !DownloadSupport.sizeAndShaMatch(target, spec.sizeBytes, spec.sha256)
        ) {
            target.delete()
        }

        val outcome = downloadFile(
            spec,
            root,
            { done, _ ->
                setState(
                    getState().copy(
                        downloadedBytes = completed + done,
                        totalBytes = pack.totalBytes,
                    ),
                )
            },
            { retryNumber, delayMs, kind ->
                // 只记录有限类别与次数/等待时长；不写异常原文或任何路径。
                logWarning(
                    "模型下载将自动重试：pack=$packId code=${kind.code} " +
                        "retry=$retryNumber/${DownloadRetryPolicy.MAX_RETRIES} delayMs=$delayMs",
                )
                setState(
                    getState().copy(
                        retryCount = retryNumber,
                        error = null,
                    ),
                )
            },
        )
        checkActive()

        when (outcome) {
            is ModelDownloader.Outcome.Success,
            is ModelDownloader.Outcome.AlreadyPresent -> {
                completed += spec.sizeBytes
                setState(
                    getState().copy(
                        filesDone = index + 1,
                        downloadedBytes = completed,
                        currentPath = null,
                        retryCount = 0,
                    ),
                )
            }
            is ModelDownloader.Outcome.Failed -> {
                if (outcome.kind == ModelDownloader.FailureKind.CANCELED) {
                    setState(
                        getState().copy(
                            running = false,
                            currentPath = null,
                            error = ModelDownloader.FailureKind.CANCELED.code,
                            finished = false,
                        ),
                    )
                    return false
                }
                // UI/状态只保留有限类别代码；日志不含绝对路径、异常原文或服务器文案。
                fail(outcome.kind, "file=${spec.relativePath}")
                return false
            }
        }
    }

    checkActive()
    if (packId == ModelCatalog.BASE_PACK && !markInstalled()) {
        fail(ModelDownloader.FailureKind.MANIFEST, "stage=manifest_verify")
        return false
    }

    checkActive()
    setState(
        getState().copy(
            running = false,
            downloadedBytes = pack.totalBytes,
            totalBytes = pack.totalBytes,
            filesDone = pack.files.size,
            currentPath = null,
            error = null,
            finished = true,
            retryCount = 0,
        ),
    )
    logInfo("模型包下载完成：pack=$packId files=${pack.files.size}")
    return true
}

/**
 * BO-068：取消日志只含包名（或 unknown）、稳定代码与有限文件计数；
 * 不包含路径、异常原文、服务器响应或用户内容。
 */
internal fun downloadCancelLogMessage(
    packId: String?,
    filesDone: Int,
    filesTotal: Int,
): String =
    "模型下载已取消：pack=${packId ?: "unknown"} " +
        "code=${ModelDownloader.FailureKind.CANCELED.code} " +
        "filesDone=$filesDone/$filesTotal"

/**
 * 纯计数编排（JVM 单测可覆盖）：运行中直接 BUSY 且不触碰文件；
 * 清单缺失返回 UNAVAILABLE；其余委托 [IncompleteDownloadCleaner]。
 */
internal fun clearDownloadParts(
    nowRunning: Boolean,
    pack: ModelCatalog.Pack?,
    root: File,
): ModelDownloads.ClearOutcome {
    if (nowRunning) return ModelDownloads.ClearOutcome(ModelDownloads.ClearStatus.BUSY)
    if (pack == null) return ModelDownloads.ClearOutcome(ModelDownloads.ClearStatus.UNAVAILABLE)
    val result = IncompleteDownloadCleaner.clearParts(root, pack.files)
    val status = when {
        result.failedFiles > 0 -> ModelDownloads.ClearStatus.FAILED
        result.clearedFiles > 0 -> ModelDownloads.ClearStatus.CLEARED
        else -> ModelDownloads.ClearStatus.NOTHING
    }
    return ModelDownloads.ClearOutcome(
        status = status,
        clearedFiles = result.clearedFiles,
        clearedBytes = result.clearedBytes,
    )
}

/**
 * 下载协程顶层保护：任何未预期异常或取消都不会让
 * [ModelDownloads.State.running] 卡在 true；异常/取消只记录有限类别代码。
 * 独立为顶层函数便于 JVM 单测直接覆盖兜底路径。
 */
internal suspend fun guardDownloadJob(
    getState: () -> ModelDownloads.State,
    setState: (ModelDownloads.State) -> Unit,
    onCancelled: () -> Unit = {},
    onUnexpected: () -> Unit = {},
    block: suspend () -> Unit,
) {
    try {
        block()
    } catch (e: CancellationException) {
        onCancelled()
        setState(
            getState().copy(
                running = false,
                currentPath = null,
                error = ModelDownloader.FailureKind.CANCELED.code,
                finished = false,
            ),
        )
        throw e
    } catch (_: Throwable) {
        onUnexpected()
        setState(
            getState().copy(
                running = false,
                currentPath = null,
                error = ModelDownloader.FailureKind.UNKNOWN.code,
                finished = false,
            ),
        )
    } finally {
        val state = getState()
        if (state.running) {
            setState(state.copy(running = false, currentPath = null))
        }
    }
}
