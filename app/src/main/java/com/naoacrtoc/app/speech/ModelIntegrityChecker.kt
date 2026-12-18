package com.naoacrtoc.app.speech

import android.content.Context
import android.util.Log
import com.naoacrtoc.core.util.LogPrivacy
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * P-C2：用户手动触发的已安装模型完整性深检（离线、严格只读）。
 *
 * - 仅当用户点击设置页按钮时启动，不接入启动/下载/安装流程；
 * - 对已安装 base 语音包（存在安装清单记录）与已安装可选 LLM（清单目标条目存在）
 *   逐文件按 `ModelCatalog` 的精确字节数与 SHA-256 校验；
 * - 只返回有限计数（checked/passed/missing/sizeMismatch/hashMismatch/unreadable），
 *   不保存/展示路径或异常原文，不删除、修复、移动或改写任何文件；
 * - 所有文件读取在 IO 调度器上执行，取消或异常后由 [guardIntegrityCheck]
 *   恢复非运行状态。
 */
object ModelIntegrityChecker {
    private const val TAG = "ModelIntegrityChecker"

    data class Outcome(
        val checked: Int = 0,
        val passed: Int = 0,
        val missing: Int = 0,
        val sizeMismatch: Int = 0,
        val hashMismatch: Int = 0,
        val unreadable: Int = 0,
    ) {
        val hasIssues: Boolean
            get() = missing > 0 || sizeMismatch > 0 || hashMismatch > 0 || unreadable > 0

        val clean: Boolean
            get() = checked > 0 && !hasIssues

        val nothingToCheck: Boolean
            get() = checked == 0
    }

    enum class CheckError {
        CANCELED,
        UNKNOWN,
    }

    data class State(
        val running: Boolean = false,
        val outcome: Outcome? = null,
        val error: CheckError? = null,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()
    private val lock = Any()
    private var job: Job? = null
    private var generation = 0L

    /** 设置页手动触发；深检运行中忽略重复点击。 */
    fun start(ctx: Context) {
        val app = ctx.applicationContext
        synchronized(lock) {
            if (_state.value.running) return
            val myGeneration = ++generation
            _state.value = State(running = true, outcome = null, error = null)
            job = scope.launch {
                guardIntegrityCheck(
                    getState = { _state.value },
                    setState = { newState ->
                        synchronized(lock) {
                            if (myGeneration == generation) _state.value = newState
                        }
                    },
                    onCancelled = {
                        if (isCurrent(myGeneration)) {
                            Log.w(TAG, "模型完整性检查已取消")
                        }
                    },
                    onUnexpected = { code ->
                        if (isCurrent(myGeneration)) {
                            Log.e(TAG, "模型完整性检查异常：code=$code")
                        }
                    },
                ) {
                    val jobContext = currentCoroutineContext()
                    val outcome = verifyInstalled(app) {
                        jobContext.ensureActive()
                        if (!isCurrent(myGeneration)) {
                            throw CancellationException("superseded")
                        }
                    }
                    synchronized(lock) {
                        jobContext.ensureActive()
                        if (myGeneration != generation) {
                            throw CancellationException("canceled")
                        }
                        if (_state.value.running) {
                            Log.i(
                                TAG,
                                "模型完整性检查完成：checked=${outcome.checked} passed=${outcome.passed} " +
                                    "missing=${outcome.missing} size=${outcome.sizeMismatch} " +
                                    "hash=${outcome.hashMismatch} unreadable=${outcome.unreadable}",
                            )
                            _state.value = State(running = false, outcome = outcome, error = null)
                        }
                    }
                }
            }
        }
    }

    private fun isCurrent(expected: Long): Boolean =
        synchronized(lock) { expected == generation }

    /** 用户取消运行中的深检；立即恢复为空闲/取消状态并协作停止逐文件校验。 */
    fun cancel() {
        val active: Job?
        synchronized(lock) {
            val current = _state.value
            if (!current.running) return
            _state.value = current.copy(
                running = false,
                outcome = null,
                error = CheckError.CANCELED,
            )
            active = job
        }
        active?.cancel()
    }

    /** 读取内置清单并校验当前已安装的模型包；清单读取失败由顶层 guard 归一为有限错误。 */
    internal fun verifyInstalled(
        ctx: Context,
        checkActive: () -> Unit = {},
    ): Outcome {
        val packs = ModelCatalog.load(ctx)
        val root = ModelInstaller.internalRoot(ctx)
        return verify(root, installedSpecs(root, packs), checkActive)
    }

    /**
     * 选择待校验清单项：
     * - base 以 `.install-manifest` 记录存在为已安装判据（不解析/不依赖当前文件是否完好）；
     * - 可选 LLM 仅在其清单条目的目标条目存在时纳入，避免未安装用户被报缺失。
     */
    internal fun installedSpecs(
        root: File,
        packs: Map<String, ModelCatalog.Pack>,
    ): List<ModelDownloader.Spec> {
        val base = packs[ModelCatalog.BASE_PACK]?.takeIf {
            ModelInstaller.hasBaseInstallRecord(root)
        }
        val llm = packs[ModelCatalog.LLM_PACK]?.takeIf { llmEntryPresent(root, it) }
        return buildList {
            base?.let { addAll(it.files) }
            llm?.let { addAll(it.files) }
        }
    }

    internal fun llmEntryPresent(root: File, pack: ModelCatalog.Pack?): Boolean {
        if (pack == null) return false
        return pack.files.any { spec ->
            try {
                DownloadSupport.resolveInside(root, spec.relativePath)?.exists() == true
            } catch (_: SecurityException) {
                false
            }
        }
    }

    /**
     * 严格只读校验 [specs]：按路径解析 → 存在性 → 精确大小 → SHA-256 顺序判定。
     * 越界/绝对路径/无法解析或读取异常归入 `unreadable`；任何文件都不写入。
     * [sha256] 可注入用于 JVM 单测覆盖异常路径。
     */
    internal fun verify(
        root: File,
        specs: List<ModelDownloader.Spec>,
        checkActive: () -> Unit = {},
        sha256: (File) -> String = { DownloadSupport.sha256(it) },
    ): Outcome {
        var checked = 0
        var passed = 0
        var missing = 0
        var sizeMismatch = 0
        var hashMismatch = 0
        var unreadable = 0

        for (spec in specs) {
            checkActive()
            checked++
            val target = try {
                DownloadSupport.resolveInside(root, spec.relativePath)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            if (target == null) {
                unreadable++
                continue
            }

            val existence = try {
                when {
                    !target.exists() -> 0
                    !target.isFile -> 1
                    else -> 2
                }
            } catch (_: SecurityException) {
                1
            }
            if (existence == 0) {
                missing++
                continue
            }
            if (existence == 1) {
                unreadable++
                continue
            }

            val length = try {
                target.length()
            } catch (_: SecurityException) {
                unreadable++
                continue
            }
            if (length != spec.sizeBytes) {
                sizeMismatch++
                continue
            }

            val actual = try {
                sha256(target)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                unreadable++
                continue
            }
            if (actual.equals(spec.sha256, ignoreCase = true)) passed++ else hashMismatch++
        }

        return Outcome(
            checked = checked,
            passed = passed,
            missing = missing,
            sizeMismatch = sizeMismatch,
            hashMismatch = hashMismatch,
            unreadable = unreadable,
        )
    }
}

/**
 * 完整性检查协程兜底：未预期异常或取消都不会让 `running` 卡在 true；
 * 异常/取消只保留有限 [ModelIntegrityChecker.CheckError] 代码，不记录原始异常文本。
 */
internal suspend fun guardIntegrityCheck(
    getState: () -> ModelIntegrityChecker.State,
    setState: (ModelIntegrityChecker.State) -> Unit,
    onCancelled: () -> Unit = {},
    onUnexpected: (String) -> Unit = {},
    block: suspend () -> Unit,
) {
    try {
        block()
    } catch (e: CancellationException) {
        onCancelled()
        setState(
            getState().copy(
                running = false,
                outcome = null,
                error = ModelIntegrityChecker.CheckError.CANCELED,
            ),
        )
        throw e
    } catch (e: Throwable) {
        onUnexpected(LogPrivacy.errorCode(e))
        setState(
            getState().copy(
                running = false,
                outcome = null,
                error = ModelIntegrityChecker.CheckError.UNKNOWN,
            ),
        )
    } finally {
        val state = getState()
        if (state.running) {
            setState(state.copy(running = false, outcome = null))
        }
    }
}
