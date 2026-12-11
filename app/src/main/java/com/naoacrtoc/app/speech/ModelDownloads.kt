package com.naoacrtoc.app.speech

import android.content.Context
import android.util.Log
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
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
    )

    /** 应用进程级作用域；进程结束时随进程终止（.part 保留，可续传）。 */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    /** 启动（或续传）一个模型包；已在下载中时直接忽略。 */
    fun start(ctx: Context, packId: String = ModelCatalog.LLM_PACK) {
        if (_state.value.running) return
        val app = ctx.applicationContext
        val pack = runCatching { ModelCatalog.pack(app, packId) }.getOrElse { e ->
            Log.e(TAG, "读取模型清单失败：$packId", e)
            _state.value = State(packId = packId, error = "模型清单无效")
            return
        }
        if (pack == null) {
            Log.e(TAG, "模型清单缺少包：$packId")
            _state.value = State(packId = packId, error = "模型清单缺少包")
            return
        }

        _state.value = State(
            running = true,
            packId = packId,
            totalBytes = pack.totalBytes,
            filesTotal = pack.files.size,
        )

        scope.launch {
            var completed = 0L
            for ((index, spec) in pack.files.withIndex()) {
                _state.value = _state.value.copy(
                    filesDone = index,
                    currentPath = spec.relativePath,
                    downloadedBytes = completed,
                )

                // 托管目录里的旧文件若与当前清单不符，先删掉再下；否则下载器
                // 会按安全策略拒绝覆盖。用户自选模型不在这个目录。
                val target = File(ModelInstaller.internalRoot(app), spec.relativePath)
                if (target.isFile &&
                    !DownloadSupport.sizeAndShaMatch(target, spec.sizeBytes, spec.sha256)
                ) {
                    target.delete()
                }

                val outcome = ModelDownloader.download(
                    spec = spec,
                    root = ModelInstaller.internalRoot(app),
                ) { done, _ ->
                    _state.value = _state.value.copy(
                        downloadedBytes = completed + done,
                        totalBytes = pack.totalBytes,
                    )
                }

                when (outcome) {
                    is ModelDownloader.Outcome.Success,
                    is ModelDownloader.Outcome.AlreadyPresent -> {
                        completed += spec.sizeBytes
                        _state.value = _state.value.copy(
                            filesDone = index + 1,
                            downloadedBytes = completed,
                            currentPath = null,
                        )
                    }
                    is ModelDownloader.Outcome.Failed -> {
                        // UI 只显示本地化通用失败提示；原始原因（含 HTTP/路径细节）留日志。
                        Log.w(TAG, "${spec.relativePath} 下载失败：${outcome.reason}", outcome.cause)
                        _state.value = _state.value.copy(
                            running = false,
                            error = outcome.reason,
                            currentPath = null,
                        )
                        return@launch
                    }
                }
            }

            if (packId == ModelCatalog.BASE_PACK &&
                !ModelInstaller.markInstalled(app, pack.files)
            ) {
                Log.e(TAG, "基础模型下载完成但安装清单校验失败")
                _state.value = _state.value.copy(running = false, error = "模型校验失败")
                return@launch
            }

            _state.value = _state.value.copy(
                running = false,
                downloadedBytes = pack.totalBytes,
                totalBytes = pack.totalBytes,
                filesDone = pack.files.size,
                currentPath = null,
                error = null,
                finished = true,
            )
            Log.i(TAG, "模型包下载完成：$packId（${pack.files.size} 个文件）")
        }
    }
}
