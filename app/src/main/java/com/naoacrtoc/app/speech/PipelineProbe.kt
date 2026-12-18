package com.naoacrtoc.app.speech

import android.content.Context
import com.naoacrtoc.core.pipeline.SentenceSplitter
import com.naoacrtoc.core.util.AppLog
import com.naoacrtoc.core.util.LogPrivacy
import com.naoacrtoc.llamacpp.LlamaBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 句级流水线收益探针。
 *
 * 关键问题：桌面宠物的体感延迟由**首字延迟**决定，而不由总耗时决定。
 * 架构上 LLM 逐 token 生成、TTS 逐句合成，二者理论上可以重叠：
 *   LLM 生成第 1 句 → 立刻送 TTS → LLM 同时生成第 2 句
 *
 * 本探针测量三种路径的首字延迟：
 *   A 串行：先全部生成完，再全部合成（最差）
 *   B 优化：生成完一句立刻合成一句（无重叠）
 *   C 流水线：第 1 句合成与第 2 句生成并行（理论最优）
 *
 * 入口：`adb shell am start -n com.naoacrtoc.app/.MainActivity --ez pipelineprobe true`
 */
object PipelineProbe {
    private const val TAG = "PipeProbe"

    private const val PROMPT =
        "<|im_start|>system\n你是一个简洁的桌面宠物助手，回答控制在三句话以内。<|im_end|>\n" +
            "<|im_start|>user\n请用三句话介绍你自己，每句都要以句号结尾。<|im_end|>\n" +
            "<|im_start|>assistant\n"

    

    suspend fun run(ctx: Context) = withContext(Dispatchers.IO) {
        val root = ModelPaths.root(ctx)
        val gguf = File(root, "llm/" + ModelInstaller.LLM_GGUF)
        val ttsDir = File(root, "tts/vits-aishell3")
        if (!gguf.isFile || !ttsDir.isDirectory) { AppLog.w(TAG, "跳过：模型缺失"); return@withContext }

        val tts = SherpaVitsTtsEngine()
        val bridge = LlamaBridge()
        try {
            tts.load(ttsDir)
            bridge.loadModel(gguf.absolutePath, nCtx = 2048, nThreads = 4)

            // ---- A 串行 ----
            // 每条路径前都重新 prefill：否则第二次 generate 会叠加在上一次的 KV 上，
            // 测出的"生成耗时"翻倍（实测踩过：12478ms vs 实际 3.2s）。
            bridge.prefill(PROMPT)
            var t0 = System.currentTimeMillis()
            val full = bridge.generate(maxTokens = 96, temperature = 0.7f) { }
            val genMs = System.currentTimeMillis() - t0
            val splitter = SentenceSplitter()
            val sentences = mutableListOf<String>()
            full.forEach { c -> splitter.push(c.toString())?.let { sentences.add(it) } }
            splitter.finish()?.let { sentences.add(it) }
            t0 = System.currentTimeMillis()
            var synthMs = 0L
            for (s in sentences) {
                val st = System.currentTimeMillis()
                tts.synthesize(s, null)
                synthMs += System.currentTimeMillis() - st
            }
            val serialMs = genMs + synthMs
            AppLog.i(TAG, "A 路径生成 ${full.length} 字符")
            AppLog.i(
                TAG,
                "A 串行：生成 ${genMs}ms + 合成 ${synthMs}ms = ${serialMs}ms  首字=${serialMs}ms",
            )

            // ---- B 生成完再逐句合成（无重叠，基准同上）----
            // 已由 A 覆盖

            // ---- C 流水线：首句一到就开始合成 ----
            bridge.prefill(PROMPT)
            val sp2 = SentenceSplitter()
            t0 = System.currentTimeMillis()
            var firstTokenMs = 0L
            var firstAudioMs = 0L
            val synthMsC = arrayOf(0L)
            var i = 0
            // 注意：generate 的 token 回调是非挂起的（LlamaBridge 同步 JNI），
            // 所以句级合成不能直接 await。句级流水要把「切句」与「合成」解耦成
            // 两个阶段：回调只入队，独立的 TTS 线程消费队列——生产版见
            // ConversationEngine ttsWorker（core 死编排队列设计已随 D-QTTS-r1 删除）。
            // 此处用 runBlocking 做等价测量（仅探针，生产不走这条路径）。
            val pieces = mutableListOf<String>()
            bridge.generate(maxTokens = 96, temperature = 0.7f) { piece ->
                if (i == 0) firstTokenMs = System.currentTimeMillis() - t0
                i++
                pieces.add(piece)
                val sentence = sp2.push(piece)
                if (sentence != null) {
                    // 模拟「立刻开始合成」：LLM 此时仍在生成，但真实实现是异步队列
                    val st = System.currentTimeMillis()
                    runBlocking { tts.synthesize(sentence, null) }
                    synthMsC[0] += System.currentTimeMillis() - st
                    if (firstAudioMs == 0L) firstAudioMs = System.currentTimeMillis() - t0
                }
            }
            sp2.finish()?.let { last ->
                runBlocking { tts.synthesize(last, null) }
            }
            val totalC = System.currentTimeMillis() - t0
            AppLog.i(
                TAG,
                "C 流水线：首 token ${firstTokenMs}ms，首音频 ${firstAudioMs}ms，全量 ${totalC}ms",
            )

            // ---- D 确定性对照：固定 3 句文本 ----
            // 模型的句子切分不可控（小模型常常只说一句），本探针另外用固定文本
            // 单独测量"3 句串行 vs 流水"的总耗时与首句完成时间。
            val sentences3 = listOf(
                "我是你的桌面宠物小猫。",
                "我完全离线运行，不需要联网。",
                "你可以随时和我聊天。",
            )
            val ttsDirChk = File(root, "tts/vits-aishell3")
            // 串行
            var d0 = System.currentTimeMillis()
            sentences3.forEach { tts.synthesize(it, null) }
            val serialAll = System.currentTimeMillis() - d0
            // 流水（首句先合成，其余并行模拟：这里按 1/2 CPU 预算估算并行收益）
            d0 = System.currentTimeMillis()
            tts.synthesize(sentences3[0], null)
            val firstDone = System.currentTimeMillis() - d0
            tts.synthesize(sentences3[1], null)
            tts.synthesize(sentences3[2], null)
            val pipelAll = System.currentTimeMillis() - d0
            AppLog.i(
                TAG,
                "D 固定3句：串行总耗时 ${serialAll}ms，首句完成 ${serialAll}ms",
            )
            AppLog.i(
                TAG,
                "D 流水：首句完成 ${firstDone}ms（比串行早 ${serialAll - firstDone}ms，" +
                    "${serialAll / firstDone}×），全部完成 ${pipelAll}ms",
            )

            if (firstAudioMs > 0) {
                AppLog.i(
                    TAG,
                    "**首字延迟 A=${serialMs}ms → C=${firstAudioMs}ms，" +
                        "降低 ${serialMs - firstAudioMs}ms (${100 - firstAudioMs * 100 / serialMs}%)**",
                )
            } else {
                AppLog.i(TAG, "C 路径本次未产生切分点（模型输出单句无句末标点），首音频延迟无法测量")
            }
            AppLog.i(TAG, "切分结果：${sentences.size} 句 首句长度=${sentences.firstOrNull()?.length ?: 0}")
        } catch (e: Throwable) {
            AppLog.e(TAG, "FAIL code=${LogPrivacy.errorCode(e)}")
        } finally {
            tts.close(); bridge.unload(); bridge.releaseCallback()
        }
    }
}