package com.naoacrtoc.app.llm

import com.naoacrtoc.app.speech.ModelInstaller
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
import kotlinx.coroutines.asCoroutineDispatcher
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
    private val nCtx: Int = 1024,          // ADR-014：对话形态最小够用（原 2048）
    private val nThreads: Int = 4,          // 实测拐点，见 ADR-010 / F-10
    private val ggufName: String = ModelInstaller.LLM_GGUF,
    /** 用户自选模型（设置页「Download/Models」选择）；优先于 assets 内置路径 */
    private val ggufOverride: File? = null,
    /** 真实模型名（SAF 自选 procfd 合成路径时用它做家族旗标推导；ADR-015） */
    private val nameHint: String? = null,
) : LlmPort {

    /**
     * Qwen3 思考块剥离器（R-LLM-01）。
     *
     * /no_think 软开关已让模型直接给最终答案，但输出流里仍固定残留
     * 一个空思考标记对（think 标记以整 token 输出，无正文）。
     * 标记进入 TTS 句队列会污染断句，必须剥掉。
     *
     * 状态机：初始 inThink=true（Qwen3 必然先产出闭合标记）；遇闭合后
     * 透传；再遇开启标记（极罕见，防御）重新进入丢弃态。
     * 非 Qwen3 家族模型不启用本剥离器（保持旧版直通行为）；家族归一见 D-QTTS-r5。
     */
    private class ThinkStripper {
        private var inThink = true

        fun feed(piece: String): String {
            val out = StringBuilder()
            var idx = 0
            while (idx < piece.length) {
                if (inThink) {
                    val c = piece.indexOf(THINK_CLOSE, idx)
                    if (c < 0) return out.toString()
                    idx = c + THINK_CLOSE.length
                    inThink = false
                } else {
                    val o = piece.indexOf(THINK_OPEN, idx)
                    if (o < 0) {
                        out.append(piece, idx, piece.length)
                        idx = piece.length
                    } else {
                        out.append(piece, idx, o)
                        idx = o + THINK_OPEN.length
                        inThink = true
                    }
                }
            }
            return out.toString()
        }

        private companion object {
            // 实测（logcat 码点核对 U+003C/74/68/69/6E/6B/3E）：
            // Qwen3 标记即普通 ASCII <think> / </think>，且均为单 token 整块出现，
            // 不会跨 piece 撕裂（bench 六问流式实证）。
            const val THINK_OPEN = "<think>"
            const val THINK_CLOSE = "</think>"
        }
    }

    private val thinkStripper: ThinkStripper? =
        if (effectiveGgufName().startsWith("Qwen3")) ThinkStripper() else null

    /** 实际生效的模型文件名（自选覆盖 > 内置默认）；家族判定统一走这里 */
    private fun effectiveGgufName(): String =
        // nameHint：SAF 自选（uri: 形式）时合成路径是 /proc/self/fd/<fd>，name 会退化为
        // fd 编号，家族旗标/ThinkStripper 推导必须用**真实模型名**（ADR-015）。
        nameHint ?: ggufOverride?.name ?: ggufName

    private val bridge = LlamaBridge()
    private var loaded = false

    /**
     * D-ROUTE-03b 裁决三（DEF-3 串行化契约实装）：
     * 头注释「llama.cpp 绑定**单一专属原生线程**，同一时刻只允许一个推理请求在途」
     * 原实现并未达成——原 Dispatchers.IO 池多线程裸 JNI（LlamaBridge 零同步），
     * 并发调用 prefill/generate/kvTrim 可达 native 并发（KV 污染/SIGSEGV 隐患；
     * 2026-10-23 18:34:41 一加5T 现场已发生 A 孤儿生产者 × B prefill 重叠）。
     * 现以**进程唯一单线程执行器**承载全部bridge 原生调用五路：
     * ensureLoaded / warmUp / kvTrimToPrefix / chat·collect 生产者 / chatStream 生产者
     * ——并发协程请求自动在本线程排队，契约承诺成真（仍非主线程，G-01-003 不受影响）。
     */
    private val serialExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val serialDisp: kotlinx.coroutines.CoroutineDispatcher =
        serialExecutor.asCoroutineDispatcher()

    /** 协作式中止标志（ADR-008）：token 回调后检查 */
    @Volatile
    private var abortFlag = false

    suspend fun ensureLoaded() = withContext(serialDisp) {
        if (loaded && bridge.isLoaded) return@withContext
        val gguf = ggufOverride?.takeIf { it.isFile } ?: modelDir.resolve(ggufName)
        check(gguf.isFile) { "GGUF 不存在: $gguf" }
        // 前缀复用豁免仅历史 conv 记忆家族需要（已退役）；现役 qwen3 支持复用
        val noReuse = false
        bridge.loadModel(gguf.absolutePath, nCtx, nThreads, noReuse)
            .onSuccess { loaded = true; AppLog.i(TAG, "LLM 已加载 ${effectiveGgufName()} threads=$nThreads nCtx=$nCtx") }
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
    suspend fun warmUp(builder: PromptBuilder) = withContext(serialDisp) {
        if (!loaded) return@withContext
        val t0 = System.currentTimeMillis()
        val ok = bridge.prefill(builder.build(WARMUP_PROBE, emptyList()))
        AppLog.i(TAG, "预热 prefill ${System.currentTimeMillis() - t0}ms ok=$ok")
        if (ok) recordPersonaKvKeep(builder)
    }

    /**
     * KV-SEQ-01 R2：persona 前缀 KV 保留线（token 数）。
     *
     * warmUp 成功后用 build("", emptyList())（persona + 空 user 段）做一次
     * llama_tokenize 计数记录； counting 稍大无碍（下轮 prefill 的 token 层
     * 比较与 partial path seq_rm 会裁掉多余段），计不出（-1/异常）则保持 0 ——
     * 会话结束退化为全清（安全回退，仅损失 persona 复用，不损正确性）。
     */
    @Volatile
    private var personaKvKeep: Int = 0

    private fun recordPersonaKvKeep(builder: PromptBuilder) {
        runCatching { bridge.tokenCount(builder.build("", emptyList())) }
            .onSuccess { if (it >= 0) personaKvKeep = it }
    }

    /**
     * KV-SEQ-01 R2：会话结束清 turn/生成段、仅保留 persona 前缀。
     * bridge 契约要求非主线程 —— runSessionLocked 与其 finally 在主线程跑，
     * 故这里切 IO（与 chat/warmUp 同模式），失败抛出，
     * 由 ConversationEngine 的 runCatching 包住，不阻塞状态收尾。
     */
    suspend fun kvTrimToPrefix() = withContext(serialDisp) {
        check(loaded) { "LLM 未加载" }
        val rc = bridge.kvTrimToPrefix(personaKvKeep.toLong())
        check(rc == 0) { "kvTrim 失败 rc=$rc" }
        AppLog.i(TAG, "KV trim ok keep=$personaKvKeep")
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
                val producer = CoroutineScope(serialDisp).launch {
                    try {
                        abortFlag = false
                        // prefill 与 generate 必须在同一次「线程连续」中完成，
                        // 否则 KV cache 可能被其他请求插入的解码打断。
                        val pf0 = System.currentTimeMillis()
                        check(bridge.prefill(clampPrompt(prompt))) { "prefill 失败 err=${bridge.lastPrefillError}" }
                        val pfMs = System.currentTimeMillis() - pf0
                        val gen0 = System.currentTimeMillis()
                        val sb = StringBuilder()

                        // 小模型退化保护（实测「点宠物 → 在听 → 思考 → 待机，没有声音」）：
                        // 0.5B 模型在某些输入下**第一个采样 token 就是 EOS**，
                        // 结果 0 字符返回、没有任何句子可送 TTS，
                        // 表现为宠物「想了一下就沉默了」。
                        // 实测：输入「你想先洗个头吗<unk>」→ 生成 578ms / 0 字符 0tok。
                        //
                        // 对策：结果为空时，用更高的最小 token 数 + 降温度重试，
                        // 逼模型产出内容（贪心解码避免再次立刻 EOS）。
                        var attempt = 0
                        while (true) {
                            sb.clear()
                            attempt++
                            val retry = attempt > 1
                            bridge.generate(
                                // 首次最少也要能产出一句；重试时给更长预算
                                maxTokens = if (retry) MAX_TOKENS * 2 else MAX_TOKENS,
                                // 重试时用贪心（temp=0），top_k 失效，
                                // 避免又采样到 EOS
                                temperature = if (retry) 0.0f else FIRST_PASS_TEMP,
                                onToken = { piece ->
                                    if (abortFlag) return@generate
                                    // Qwen3：/no_think 下仍会产出（空）思考标记，
                                    // 绝不能入 TTS 句队列。
                                    val view = if (thinkStripper != null) thinkStripper!!.feed(piece) else piece
                                    if (view.isNotEmpty()) {
                                        sb.append(view)
                                        ch.trySend(view)
                                    }
                                },
                            )
                            if (sb.isNotBlank() || attempt >= 3 || abortFlag) break
                            AppLog.w(TAG, "生成结果为空（第 $attempt 次），降温度重试")
                        }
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
        withContext(serialDisp) {
            abortFlag = false
            check(bridge.prefill(clampPrompt(prompt))) { "prefill 失败" }
            // LlamaBridge 的 token 回调是非挂起的，不能在回调里 emit。
            // 用 Channel 解耦：回调只投递，flow 侧消费。
            val ch = Channel<String>(Channel.BUFFERED)
            val job = CoroutineScope(serialDisp).launch {
                bridge.generate(maxTokens = MAX_TOKENS, temperature = 0.7f) { piece ->
                    if (!abortFlag) {
                        val view = if (thinkStripper != null) thinkStripper!!.feed(piece) else piece
                        if (view.isNotEmpty()) ch.trySend(view)
                    }
                }
                ch.close()
            }
            for (piece in ch) emit(piece)
            job.join()
        }
    }.flowOn(Dispatchers.IO)

    /**
     * 截断超长 prompt，避免 native 层 abort。
     * 从尾部截断：超长几乎总来自用户长篇大论，截尾对语义损伤最小。
     */
    private fun clampPrompt(prompt: String): String {
        if (prompt.length <= MAX_INPUT_CHARS) return prompt
        AppLog.w(TAG, "prompt 超长(${prompt.length}字符)，截断至 $MAX_INPUT_CHARS")
        return prompt.takeLast(MAX_INPUT_CHARS)
    }

    /** 协作式中止（ADR-008）：不杀线程，在下一个 token 检查点退出 */
    fun abort() {
        abortFlag = true
        AppLog.i(TAG, "已置中止标志")
    }

    fun release() {
        bridge.unload()
        bridge.releaseCallback()
        loaded = false
        // 串行执行器收尾（契约线程生命周期=port；release 现零调用者，防御卫生面）
        serialExecutor.shutdown()
    }

    companion object {
        private const val TAG = "LlamaPort"
        const val MAX_TOKENS = 128        /** 预热用的占位问题：只为把 system prompt 的 KV 填好 */
        const val WARMUP_PROBE = "你好"

        /**
         * 整条 prompt 的字符上限（最后一道防御，正常生产不触发）。
         *
         * 历史口径（DEF-10 判定 2026-10-27）：旧值 300 对整条 prompt 截尾，
         * system 段从第 2 轮起被砍 → 0.5B 只出公式答（用户实测根因）。
         * 现防御已前移到 PetPromptBuilder 组装层（system+本轮永远完整、
         * 历史按新→旧预算装入，总预算 PROMPT_BUDGET_CHARS=1200）。
         * 本防线与 builder 同口径上调为 1200（=n_ctx 2048 token 减生成与
         * KV keep 余量），仅剩余的场景=绕过 builder 的病态直调（探针直做
         * 700 字长串的历史用途已由 builder 钳制天然覆盖）。
         */
        const val MAX_INPUT_CHARS = 1200

        /** 首轮生成温度 */
        const val FIRST_PASS_TEMP = 0.7f

        /**
         * 空结果兜底：模型反复退化时直接返回这句，保证宠物**永远有话可说**。
         * 宁可给一句无关紧要的话，也不要让用户对着沉默的宠物。
         */
        const val FALLBACK_ANSWER = "我刚才走神啦，再问我一次好吗？"

        /**
         * 单字假轮澄清句（DEF-14，2026-10-27）：ASR 低置信把短发声畸形解码成
         * ≤2 字假轮（「哈/咳/新页」——触帧≈0 轨短发声，0 帧拦截刀管不了）进链，
         * 0.5B 对单字只会 echo 式复读（「咳，我听清了」「哈，我听到你了」——
         * 反射源是它自己解错的词，用户听感=「它乱说」）。单字轮跳 LLM 固定澄清。
         */
        const val CLARIFY_ANSWER = "没听清，再说一遍好吗？"

        /**
         * EN 轮澄清句（DEF-14）：与 [CLARIFY_ANSWER] 同义，语种跟随判定。
         */
        const val CLARIFY_ANSWER_EN = "I didn't catch that — say it again?"

        /**
         * EN 轮兜底句（DEF-5 回复语言跟随族）：语言标记判定为 en 时启用，
         * 与 [FALLBACK_ANSWER] 同义（走神+邀请重问），保持零行为差异面除语种。
         */
        const val FALLBACK_ANSWER_EN = "I just spaced out — ask me again, okay?"
    }
}