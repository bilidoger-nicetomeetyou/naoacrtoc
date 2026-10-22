package com.naoacrtoc.llamacpp

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow

/**
 * llama.cpp 的 Kotlin 门面。
 *
 * 线程契约（ADR-002 / F-04，违反即门禁 G-01-003 失败）：
 *  - [loadModel] / [prefill] / [generate] **禁止在主线程调用**
 *  - 同一时刻只允许一个推理请求在途，调用方必须串行化
 *  - 必须由 [llamaThread] 这样的专属线程驱动
 */
class LlamaBridge {

    @Volatile
    private var handle: Long = 0L

    @Volatile
    private var nCtx: Int = DEFAULT_N_CTX

    @Volatile
    var isLoaded: Boolean = false
        private set

    /**
     * token 流回调桥（对象实例会被 JNI 长期持有为全局引用）。
     *
     * **不要加 @JvmStatic**：加了会成为静态方法，而 native 侧用的是
     * `GetMethodID` + `CallVoidMethod`（实例方法），运行期直接
     * `NoSuchMethodError` 并 abort 整个进程（实测踩过）。
     */
    private object TokenBridge {
        @Volatile
        var sink: ((String) -> Unit)? = null

        fun onToken(piece: String) {
            sink?.invoke(piece)
        }
    }

    fun loadModel(path: String, nCtx: Int, nThreads: Int, noPrefixReuse: Boolean = false): Result<Unit> {
        require(offMainThread()) { "禁止在主线程加载模型（ADR-002 F-04）" }
        return runCatching {
            nativeInit()
            nativeSetTokenCallback(TokenBridge)
            val h = nativeLoadModel(path, nCtx, nThreads, noPrefixReuse)
            check(h != 0L) { "模型加载失败: $path" }
            handle = h
            this.nCtx = nCtx
            isLoaded = true
        }
    }

    fun unload() {
        if (handle != 0L) {
            nativeFreeModel(handle)
            handle = 0L
            isLoaded = false
        }
    }

    /** @return true 成功；失败时通过 [lastPrefillError] 取具体错误码 */
    fun prefill(prompt: String): Boolean {
        require(offMainThread()) { "禁止在主线程 prefill（ADR-002 F-04）" }
        if (handle == 0L) { lastPrefillError = 1; return false }
        val rc = nativePrefill(handle, prompt)
        lastPrefillError = rc
        return rc == 0
    }

    /**
     * KV-SEQ-01 R2：清 KV 中 [keepPos, -1) 的 turn/生成段；keepPos<=0 全清
     * （persona 前缀长度未知时的退化路径）。线程契约同 [prefill]。
     * @return 0 成功；1 空句柄
     */
    fun kvTrimToPrefix(keepPos: Long): Int {
        require(offMainThread()) { "禁止在主线程 KV 清理（ADR-002 F-04）" }
        if (handle == 0L) return 1
        return nativeKvTrimToPrefix(handle, keepPos)
    }

    /** prefill 错误码：1 空句柄 / 2 tokenize失败 / 3 数量不一致 / 4 decode失败 */
    @Volatile
    var lastPrefillError: Int = 0
        private set

    /**
     * 同步生成，返回完整文本；token 同时经 [onToken] 流出。
     */
    fun generate(
        maxTokens: Int = 256,
        stopTokenId: Int = -1,
        temperature: Float = 0.7f,
        topK: Int = 40,
        onToken: (String) -> Unit,
    ): String {
        require(offMainThread()) { "禁止在主线程生成（ADR-002 F-04）" }
        if (handle == 0L) return ""
        TokenBridge.sink = onToken
        return try {
            nativeGenerate(handle, maxTokens, stopTokenId, temperature, topK)
        } finally {
            TokenBridge.sink = null
        }
    }

    /** 释放回调的全局引用，避免 JNI 引用泄漏 */
    fun releaseCallback() {
        nativeReleaseCallback()
        TokenBridge.sink = null
    }

    fun tokenCount(text: String): Int =
        if (handle == 0L) 0 else nativeTokenCount(handle, text)

    fun contextSize(): Int = nCtx

    // ---- JNI ----
    private external fun nativeInit()
    private external fun nativeLoadModel(path: String, nCtx: Int, nThreads: Int, noPrefixReuse: Boolean): Long
    private external fun nativeFreeModel(handle: Long)
    private external fun nativeSetTokenCallback(callback: Any)
    private external fun nativeReleaseCallback()
    private external fun nativePrefill(handle: Long, prompt: String): Int
    private external fun nativeKvTrimToPrefix(handle: Long, keepPos: Long): Int
    private external fun nativeGenerate(
        handle: Long,
        maxTokens: Int,
        stopTokenId: Int,
        temperature: Float,
        topK: Int,
    ): String

    private external fun nativeIsEog(handle: Long, token: Int): Boolean
    private external fun nativeTokenCount(handle: Long, text: String): Int

    companion object {
        const val DEFAULT_N_CTX = 2048

        init {
            System.loadLibrary("naoacrtoc_llamacpp")
        }

        /** 主线程判定：门禁 G-01-003 的运行时依据 */
        private fun offMainThread(): Boolean =
            android.os.Looper.getMainLooper() != android.os.Looper.myLooper()
    }
}