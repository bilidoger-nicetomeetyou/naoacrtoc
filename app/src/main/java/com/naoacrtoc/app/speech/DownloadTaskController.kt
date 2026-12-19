package com.naoacrtoc.app.speech

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/**
 * BO-068：单个应用级模型下载任务的生命周期控制。
 *
 * - 同一时刻只跟踪一个 [Job]；运行中/清理中再次启动会被忽略；
 * - [cancel] 幂等：只有当前任务仍活动且尚未请求取消时返回 true，并立即
 *   将状态复位为 `running=false`、`currentPath=null`、`finished=false`、
 *   `error=canceled`；重复调用不修改状态；
 * - 只取消协程、不接触任何文件（`.part` 与已完成目标由调用方/下载器保留）；
 * - 取消请求后 [updateState] 拒绝后续进度写回，防止旧任务覆盖取消状态；
 * - 不记录日志、不包含路径/异常文本；日志由 [ModelDownloads] 以有限
 *   类别代码与计数输出。
 */
internal class DownloadTaskController(
    private val scope: CoroutineScope,
    private val stateFlow: MutableStateFlow<ModelDownloads.State>,
) {
    private val lock = Any()
    private var activeJob: Job? = null
    private var cancelRequested = false
    private var generation = 0L

    /**
     * 启动一个下载任务；已有活动任务或状态仍为 running 时返回 false。
     * [block] 在受保护的协程中运行，异常/取消由 [guardDownloadJob] 收口。
     */
    fun start(
        initialState: ModelDownloads.State,
        onCancelled: () -> Unit = {},
        onUnexpected: () -> Unit = {},
        block: suspend () -> Unit,
    ): Boolean {
        synchronized(lock) {
            if (activeJob != null || stateFlow.value.running) return false
            val myGeneration = ++generation
            cancelRequested = false
            stateFlow.value = initialState
            lateinit var job: Job
            job = scope.launch(start = CoroutineStart.LAZY) {
                guardDownloadJob(
                    getState = { stateFlow.value },
                    setState = { updated ->
                        synchronized(lock) {
                            if (activeJob === job && myGeneration == generation) {
                                if (!cancelRequested ||
                                    updated.error == ModelDownloader.FailureKind.CANCELED.code
                                ) {
                                    stateFlow.value = updated
                                }
                            }
                        }
                    },
                    onCancelled = onCancelled,
                    onUnexpected = {
                        synchronized(lock) {
                            if (!cancelRequested && myGeneration == generation) {
                                onUnexpected()
                            }
                        }
                    },
                    block = block,
                )
            }
            activeJob = job
            job.invokeOnCompletion {
                synchronized(lock) {
                    if (activeJob === job) {
                        activeJob = null
                        cancelRequested = false
                    }
                }
            }
            job.start()
            return true
        }
    }

    /** 仅接受活动任务的进度/状态更新；取消后或空闲时忽略并返回 false。 */
    fun updateState(updated: ModelDownloads.State): Boolean {
        synchronized(lock) {
            val job = activeJob ?: return false
            if (cancelRequested || !job.isActive) return false
            stateFlow.value = updated
            return true
        }
    }

    /** 幂等取消：只取消当前活动任务并复位有限状态，不触碰文件。 */
    fun cancel(): Boolean {
        val job: Job
        synchronized(lock) {
            val current = activeJob ?: return false
            if (cancelRequested || !current.isActive) return false
            cancelRequested = true
            stateFlow.value = stateFlow.value.copy(
                running = false,
                currentPath = null,
                error = ModelDownloader.FailureKind.CANCELED.code,
                finished = false,
            )
            job = current
        }
        job.cancel()
        return true
    }

    /** 是否仍有任务（含取消后尚未完成收尾的协程），供清理入口拒绝并发操作。 */
    fun isBusy(): Boolean = synchronized(lock) { activeJob != null }
}
