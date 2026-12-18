package com.naoacrtoc.app.speech

import android.content.Context
import com.naoacrtoc.core.util.AppLog
import com.naoacrtoc.core.util.LogPrivacy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * ASR 档实测探针（DEF-20）。
 *
 * 目的：在**真机**上量化两件事，而不是靠主观描述——
 *   1. 延迟：每段音频的解码耗时与 RTF（骁龙 835 上 SenseVoice 能否实时）；
 *   2. 语种档位：`auto` 与 `en` 在同一批真机录音上的输出差异
 *      （用户裁决默认 `auto`；实测若 `auto` 明显偏弱，设置页切换面即救命绳）。
 *
 * 语料：`files/models/inject/` 下的 wav（16kHz mono 16bit）。
 * 入口：`adb shell am start -n com.naoacrtoc.app/.MainActivity --ez asrbench true`
 *
 * 注意：探针**只读**生产模型目录，不写、不改、不换档。
 */
object AsrBench {
    private const val TAG = "AsrBench"
    private const val SR = 16_000

    private val LANGS = listOf("auto", "en")

    suspend fun run(ctx: Context) = withContext(Dispatchers.IO) {
        val dir = ModelPaths.asrDir(ctx)
        val inject = File(ModelPaths.root(ctx), "inject")
        val wavs = inject.listFiles { f -> f.isFile && f.extension.equals("wav", true) }
            ?.sortedBy { it.name }
            ?.filter { it.length() > 44 }
            ?: emptyList()
        AppLog.i(TAG, "=== ASR 档实测 dir=${dir.name} 语料=${wavs.size} 段 lang=${LANGS} ===")
        if (!dir.isDirectory) {
            AppLog.e(TAG, "模型目录缺失")
            return@withContext
        }
        if (wavs.isEmpty()) {
            AppLog.w(TAG, "inject/ 无 wav——先 adb push 语料")
            return@withContext
        }

        for (lang in LANGS) {
            val engine = SherpaAsrEngine(language = lang)
            try {
                engine.load(dir)
                var totalAudio = 0L
                var totalMs = 0L
                for (f in wavs) {
                    val pcm = readWavMono16k(f) ?: continue
                    val peak = peakOf(pcm)
                    engine.reset()
                    engine.accept(pcm)
                    val t0 = System.currentTimeMillis()
                    val text = engine.finish()
                    val ms = System.currentTimeMillis() - t0
                    val audioMs = pcm.size * 1000L / SR
                    totalAudio += audioMs
                    totalMs += ms
                    val rtf = if (audioMs > 0) ms.toDouble() / audioMs else Double.NaN
                    AppLog.i(
                        TAG,
                        "[$lang] ${f.name} ${"%.2f".format(audioMs / 1000.0)}s peak=$peak " +
                            "→ ${ms}ms RTF=${"%.2f".format(rtf)} | ${LogPrivacy.textMeta(text)}",
                    )
                }
                val rtfAll = if (totalAudio > 0) totalMs.toDouble() / totalAudio else Double.NaN
                AppLog.i(
                    TAG,
                    "[$lang] 汇总 音频=${"%.2f".format(totalAudio / 1000.0)}s 解码=${totalMs}ms " +
                        "平均 RTF=${"%.2f".format(rtfAll)}",
                )
            } catch (e: Throwable) {
                AppLog.e(TAG, "[$lang] FAIL code=${LogPrivacy.errorCode(e)}")
            } finally {
                runCatching { engine.close() }
            }
        }
        AppLog.i(TAG, "=== ASR 档实测结束 ===")
    }

    /** 读 wav → 16k mono ShortArray（语料已是 16k；非 16k 仅告警不退） */
    private fun readWavMono16k(f: File): ShortArray? = try {
        val bytes = f.readBytes()
        if (bytes.size <= 44) return null
        val channels = ByteBuffer.wrap(bytes, 22, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt()
        if (channels != 1) AppLog.w(TAG, "${f.name} 声道数=$channels（语料应为 mono，按交错解释）")
        val sr = ByteBuffer.wrap(bytes, 24, 4).order(ByteOrder.LITTLE_ENDIAN).int
        if (sr != SR) AppLog.w(TAG, "${f.name} 采样率=$sr ≠ $SR（未重采样，仅告警）")
        val pcm = ShortArray((bytes.size - 44) / 2)
        ByteBuffer.wrap(bytes, 44, bytes.size - 44).order(ByteOrder.LITTLE_ENDIAN)
            .asShortBuffer().get(pcm)
        pcm
    } catch (e: Throwable) {
        AppLog.e(TAG, "读 wav 失败 ${f.name}: code=${LogPrivacy.errorCode(e)}")
        null
    }

    private fun peakOf(pcm: ShortArray): Int {
        var p = 0
        for (v in pcm) {
            val a = kotlin.math.abs(v.toInt())
            if (a > p) p = a
        }
        return p
    }
}
