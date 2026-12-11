package com.naoacrtoc.app.speech

import com.naoacrtoc.core.router.RouteTable
import com.naoacrtoc.core.router.RouterEvent
import com.naoacrtoc.core.router.AppRouter
import com.naoacrtoc.core.speech.VadDetector
import com.naoacrtoc.core.util.AppLog
import java.io.File

/**
 * app 侧全通道注册表（D-ROUTE-02，ADR-017）。
 *
 * 路由表落地面：**判据 × 择优** 收敛单点（与 SpeechRouter TTS 面——D-ROUTE-01
 * 已收口——同构）；ASR / VAD 入表（工厂无参可承载）；LLM 单实现但工厂依赖
 * Prefs/SAF 自选装配（构造参复杂），**判据入表、工厂保留现场**（llmMissing 面）。
 *
 * 语义（F-02）：无候选判据就绪 → null → 调用方显式 `ModelMissingException`，
 * 永不静默。
 */
object AppRouteRegistry {

    private const val TAG = "AppRouteRegistry"

    /** core 零 android 依赖（RouteTable 零 android import），AppLog 由 app 侧布线（启动时一次） */
    fun installLogSink() {
        if (RouteTable.logSink == null) {
            RouteTable.logSink = RouteTable.LogSink { msg -> AppLog.i(TAG, msg) }
        }
    }

    // ── ASR（DEF-20：SenseVoice-Small int8 为**唯一**档；用户裁决「每个功能模块只安装一个」）──

    fun asrCandidates(
        root: File,
        language: String = "auto",
    ): List<RouteTable.RouteEntry<com.naoacrtoc.app.speech.SherpaAsrEngine>> =
        listOf(
            RouteTable.RouteEntry(
                engineId = SherpaAsrEngine.ENGINE_ID,
                readiness = {
                    buildList {
                        listOf("model.int8.onnx", "tokens.txt")
                            .forEach { if (!File(root, "asr/sensevoice/$it").isFile) add("asr/sensevoice/$it") }
                    }
                },
                newEngine = { SherpaAsrEngine(language = language) },
            ),
        )

    /** ASR 择优（判据缺失清单 log + 命中返回条目；null = 显式失败口径） */
    fun selectAsr(
        root: File,
        language: String = "auto",
    ): RouteTable.RouteEntry<com.naoacrtoc.app.speech.SherpaAsrEngine>? =
        RouteTable.select("asr", asrCandidates(root, language))

    // ── LLM（Qwen3 单实现；判据面诊断仅——工厂=Pes/SAF 自选装配面保留 ConvEngine 现场）──

    fun llmMissing(root: File): List<String> {
        val name = ModelInstaller.existingLlmName(root)
        val missing = if (name == null) {
            listOf("llm/${ModelInstaller.LLM_GGUF}")
        } else {
            emptyList()
        }
        AppRouter.publish(
            RouterEvent.ModelStatus(
                "llm",
                name ?: ModelInstaller.LLM_GGUF,
                missing.isEmpty(),
                missing,
            ),
        )
        return missing
    }

    // ── VAD（Silero——R-16 实测主档；判据 = assets 内 silero 模型可读）──

    fun vadCandidates(
        assets: android.content.res.AssetManager,
        modelPath: String = SileroVad.DEFAULT_MODEL_PATH,
    ): List<RouteTable.RouteEntry<com.naoacrtoc.core.speech.VadDetector>> =
        listOf(
            RouteTable.RouteEntry(
                engineId = "silero-vad",
                readiness = {
                    try {
                        assets.open(modelPath).use { it.available() > 0 }
                        emptyList()
                    } catch (_: java.io.IOException) {
                        listOf("assets/$modelPath")
                    }
                },
                newEngine = { SileroVad(assets, modelPath) },
            ),
        )

    /** VAD 择优（判据缺失清单 log + 命中返回条目；null = 显式失败口径） */
    fun selectVad(
        assets: android.content.res.AssetManager,
    ): RouteTable.RouteEntry<com.naoacrtoc.core.speech.VadDetector>? =
        RouteTable.select("vad", vadCandidates(assets))
}
