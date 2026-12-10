package com.naoacrtoc.app.speech

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * W7：可选大模型下载的应用级任务（跨设置页切换不取消）。
 *
 * 只允许一个下载任务；进度/错误通过 [state] 暴露给设置页。下载器本身
 * 仍负责 HTTPS、断点续传、大小与 SHA-256 校验、临时文件原子落位。
 */
object ModelDownloads {
    private const val TAG = "ModelDownloads"

    data class State(
        val running: Boolean = false,
        val downloadedBytes: Long = 0L,
        val totalBytes: Long = ModelInstaller.LLM_BYTES,
        val error: String? = null,
        val finished: Boolean = false,
    )

    /** 应用进程级作用域；进程结束时随进程终止（.part 保留，可续传）。 */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    /** 启动（或续传）Qwen3 可选模型下载；已在下载中时直接忽略。 */
    fun start(ctx: Context) {
        if (_state.value.running) return
        _state.value = State(running = true)

        val app = ctx.applicationContext
        scope.launch {
            val outcome = ModelDownloader.download(
                spec = ModelCatalog.QWEN3,
                root = ModelInstaller.internalRoot(app),
            ) { done, total ->
                _state.value = _state.value.copy(
                    downloadedBytes = done,
                    totalBytes = total,
                )
            }
            _state.value = when (outcome) {
                is ModelDownloader.Outcome.Success, is ModelDownloader.Outcome.AlreadyPresent -> _state.value.copy(
                    running = false,
                    downloadedBytes = ModelInstaller.LLM_BYTES,
                    totalBytes = ModelInstaller.LLM_BYTES,
                    error = null,
                    finished = true,
                )
                is ModelDownloader.Outcome.Failed -> {
                    // UI 只显示本地化通用失败提示；原始原因（含 HTTP/路径细节）留日志。
                    Log.w(TAG, "Qwen3 download failed: ${outcome.reason}", outcome.cause)
                    _state.value.copy(running = false, error = outcome.reason)
                }
            }
        }
    }
}
