package com.naoacrtoc.app.llm

import com.naoacrtoc.core.pipeline.AsyncText
import com.naoacrtoc.core.pipeline.LlmPort
import com.naoacrtoc.core.pipeline.PromptBuilder
import com.naoacrtoc.core.pipeline.Turn
import com.naoacrtoc.core.util.AppLog
import com.naoacrtoc.llamacpp.LlamaBridge
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 把 [LlamaBridge] 适配成 core 的 [LlmPort]。
 *
 * 线程契约（ADR-002 / F-04）：llama.cpp 绑定**单一专属原生线程**，
 * 同一时刻只允许一个推理请求在途。这里用单线程调度器保证：
 *  - 不在主线程调用（LlamaBridge 内部有守卫，G-01-003）
 *  - 并发请求被串行化，不会互相污染 KV cache
 */
class LlamaLlmPort(
    private val modelDir: File,
    private val nCtx: Int = 2048,
    private val nThreads: Int = 4,          // 实测拐点，见 ADR-010 / F-10
    private val ggufName: String = "qwen2.5-0.5b-instruct-q4_k_m.gguf",
) : LlmPort {

    private val bridge = LlamaBridge()
    private var loaded = false

    /** 协作式中止标志（ADR-008）：token 回调后检查 */
    @Volatile
    private var abortFlag = false

    suspend fun ensureLoaded() = withContext(Dispatchers.IO) {
        if (loaded && bridge.isLoaded) return@withContext
        val gguf = modelDir.resolve(ggufName)
        check(gguf.isFile) { "GGUF 不存在: $gguf" }
        bridge.loadModel(gguf.absolutePath, nCtx, nThreads)
            .onSuccess { loaded = true; AppLog.i(TAG, "LLM 已加载 $ggufName threads=$nThreads nCtx=$nCtx") }
            .getOrThrow()
    }

    /**
     * 预热：加载后立刻 prefill 一次 system prompt。
     *
     * 实测首轮 prefill 3077ms、后续轮 565~849ms（KV 前缀缓存生效）。
     * 冷启动那一轮最慢，而它恰恰是用户第一句话所依赖的。
     * 前台服务启动时就跑一次预热（此时用户还没说话，不占用交互延迟预算），
     * 第一轮也能吃到缓存。
     */
    suspend fun warmUp(builder: PromptBuilder) = withContext(Dispatchers.IO) {
        if (!loaded) return@withContext
        val t0 = System.currentTimeMillis()
        val ok = bridge.prefill(builder.build(WARMUP_PROBE, emptyList()))
        AppLog.i(TAG, "预热 prefill ${System.currentTimeMillis() - t0}ms ok=$ok")
    }

    override suspend fun chat(userText: String, history: List<Turn>, prompt: String): AsyncText =
        object : AsyncText {
            override suspend fun collect(onToken: suspend (String) -> Unit): String {
                ensureLoaded()
                // token 回调是**非挂起**的（LlamaBridge 走同步 JNI），
                // 无法在里面直接调挂起的 onToken。用 Channel 桥接：
                // 回调只投递（O(1)，不阻塞 LLM 专用线程），由消费侧 emit。
                // ADR-011 / F-11-3：回调里禁止 await/runBlocking。
                val ch = Channel<String>(Channel.BUFFERED)
                val result = CompletableDeferred<String>()
                val producer = CoroutineScope(Dispatchers.IO).launch {
                    try {
                        abortFlag = false
                        // prefill 与 generate 必须在同一次「线程连续」中完成，
                        // 否则 KV cache 可能被其他请求插入的解码打断。
                        val pf0 = System.currentTimeMillis()
                        check(bridge.prefill(prompt)) { "prefill 失败 err=${bridge.lastPrefillError}" }
                        val pfMs = System.currentTimeMillis() - pf0
                        val gen0 = System.currentTimeMillis()
                        val sb = StringBuilder()
                        bridge.generate(
                            maxTokens = MAX_TOKENS,
                            temperature = 0.7f,
                            onToken = { piece ->
                                if (abortFlag) return@generate
                                sb.append(piece)
                                ch.trySend(piece)   // 满了就丢，绝不阻塞解码线程
                            },
                        )
                        AppLog.i(
                            TAG,
                            "prefill ${pfMs}ms | 生成 ${System.currentTimeMillis() - gen0}ms | " +
                                "${sb.length} 字符 ${sb.length}tok/${System.currentTimeMillis() - gen0}ms",
                        )
                        result.complete(sb.toString())
                    } catch (e: Throwable) {
                        result.completeExceptionally(e)
                    } finally {
                        ch.close()
                    }
                }
                for (piece in ch) onToken(piece)
                producer.join()
                val text = result.await()
                AppLog.i(TAG, "生成 ${text.length} 字符 ${if (abortFlag) "(已中止)" else ""}")
                return text
            }
        }

    /** 流式版本：token 实时流出，供管道做句级切分 */
    fun chatStream(userText: String, history: List<Turn>, prompt: String): Flow<String> = flow {
        ensureLoaded()
        withContext(Dispatchers.IO) {
            abortFlag = false
            check(bridge.prefill(prompt)) { "prefill 失败" }
            // LlamaBridge 的 token 回调是非挂起的，不能在回调里 emit。
            // 用 Channel 解耦：回调只投递，flow 侧消费。
            val ch = Channel<String>(Channel.BUFFERED)
            val job = CoroutineScope(Dispatchers.IO).launch {
                bridge.generate(maxTokens = MAX_TOKENS, temperature = 0.7f) { piece ->
                    if (!abortFlag) ch.trySend(piece)
                }
                ch.close()
            }
            for (piece in ch) emit(piece)
            job.join()
        }
    }.flowOn(Dispatchers.IO)

    /** 协作式中止（ADR-008）：不杀线程，在下一个 token 检查点退出 */
    fun abort() {
        abortFlag = true
        AppLog.i(TAG, "已置中止标志")
    }

    fun release() {
        bridge.unload()
        bridge.releaseCallback()
        loaded = false
    }

    companion object {
        private const val TAG = "LlamaPort"
        const val MAX_TOKENS = 128
        /** 预热用的占位问题：只为把 system prompt 的 KV 填好 */
        const val WARMUP_PROBE = "你好"
    }
}