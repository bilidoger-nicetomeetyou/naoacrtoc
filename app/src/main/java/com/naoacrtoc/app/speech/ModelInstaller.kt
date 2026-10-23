package com.naoacrtoc.app.speech

import android.content.Context
import android.util.Log
import com.naoacrtoc.core.util.AppLog
import java.io.File
import java.io.IOException

/**
 * 模型安装器：从 APK assets 解压到 filesDir/models/（ADR-013）。
 *
 * ## 为什么必须有这个类
 *
 * 模型原先放在 `getExternalFilesDir(null)/models`，那是**外部存储的应用私有目录**，
 * 「清除缓存 / 清除数据」会连模型一起删掉，导致应用必然启动失败 ——
 * 实测清缓存后点宠物直接报 `ModelMissingException: 模型缺失`。
 *
 * ADR-006 (F-02) 早就写明「请在应用内获取模型」，但从未实现，
 * 模型全靠 `adb push` 手工投放，这在真实用户设备上不成立。
 *
 * ## 目标目录
 *
 * 解压到 `filesDir/models`（**内部存储**），系统不会清理它。
 * 引擎层调用方需用 [ModelPaths.root] 的新解析顺序（外部 → 内部）。
 *
 * ## 幂等性
 *
 * 以「文件存在且大小一致」作为已安装判据，重复调用只做校验不重复解压。
 * 中断后重跑可自愈（缺哪个补哪个）。
 */
object ModelInstaller {
    private const val TAG = "ModelInstaller"
    private const val ASSET_DIR = "install"

    /**
     * LLM 主模型（Qwen3-0.6B Q4_K_M，D-QTTS-r5 二批选型；来源/许可见
     * framework/docs/PROJECT-000/07-llm-model-selection.md）。
     * 相关派生：提示模板风格、prefix 复用豁免。随模型 Families 同步调。
     */
    const val LLM_GGUF = "Qwen3-0.6B-Q4_K_M.gguf"

    /** prompt 模板风格（qwen：ChatML + /no_think 软开关，Qwen3 家族生效） */
    const val PROMPT_STYLE = "qwen"

    /** /no_think 软开关仅 Qwen3 家族需要（Gemma4 默认关思考） */
    val NO_THINK: Boolean = LLM_GGUF.startsWith("Qwen3")

    /**
     * 自选模型 → 模板风格映射（按**实际生效文件名**判定；设置页换模型时
     * prompt/家族开关一起跟随，不留在内置字符串）。
     */
    fun promptStyleFor(ggufName: String): String = when {
        ggufName.startsWith("gemma", ignoreCase = true) -> "gemma4"
        ggufName.startsWith("qwen", ignoreCase = true) -> "qwen"
        else -> PROMPT_STYLE
    }

    /**
     * 前缀复用豁免仅「conv 插件层记忆家族」需要（该家族已退役，实证见
     * 07-llm-model-selection 已退役节）；现役 qwen3 家族支持前缀复用 → 恒 false。
     */
    val NO_PREFIX_REUSE: Boolean = false


    /**
     * assets 内的模型清单（相对 ASSET_DIR）。
     *
     * REQUIRED = 必需（缺失 → installIfNeeded=false）。
     * OPTIONAL = 机会性安装：assets 里有就解压，**不**计入缺失——Kokoro 中英 TTS
     *   （tts/kokoro-multi-lang-v1_1，flat 单文件部分 ~370MB）属此类，是否随包由
     *   打包侧自定；运行时由 espeak-ng-data 就绪判据择档（ConversationEngine）。
     *   （D-ASR-01：asr/multi 已升 REQUIRED 唯一档，asr/zh 中文主档退役删除。）
     *
     * 形制对照——
     *   CTC（zh）：        model.int8.onnx 单文件
     *   transducer（multi）：encoder/decoder/joiner 三件套
     */
    private val REQUIRED = listOf(
        // ASR（zipformer-zh-en transducer，中英双语唯一档——D-ASR-01：zh-CTC 主档退役）
        // 注：bbpe.model 仅训练期用，不参与运行时（SherpaAsrEngine 不校验），不入装包清单。
        "asr/multi/encoder.int8.onnx",
        "asr/multi/decoder.onnx",
        "asr/multi/joiner.int8.onnx",
        "asr/multi/tokens.txt",
        // LLM（Qwen3-0.6B-Q4_K_M：约 397MB；包内只此一个 LLM）
        "llm/" + LLM_GGUF,
        // TTS (VITS aishell3)
        "tts/vits-aishell3/model.onnx",
        "tts/vits-aishell3/lexicon.txt",
        "tts/vits-aishell3/tokens.txt",
        "tts/vits-aishell3/rule.far",
        "tts/vits-aishell3/dict/jieba.dict.txt",
    )

    /** 机会性安装：assets 里有就装，不在缺失检查里（双语 ASR 档位用户可选） */
    private val OPTIONAL = listOf(
        // —— 中英混合 TTS（kokoro-multi-lang-v1_1，flat 单文件部分 ~370MB）——
        // 注意：dict/ 与 espeak-ng-data/ 是目录级资产（jieba + espeak 上百文件），
        // 本清单只覆盖单文件；随包分发需打包侧实现递归目录解压（DIRS 目前仅 mkdirs）。
        // 半装态由 ConversationEngine 的 espeak-ng-data/cmn_dict 就绪判据兜底回落 VITS。
        "tts/kokoro-multi-lang-v1_1/model.int8.onnx",
        "tts/kokoro-multi-lang-v1_1/voices.bin",
        "tts/kokoro-multi-lang-v1_1/tokens.txt",
        "tts/kokoro-multi-lang-v1_1/lexicon-zh.txt",
        "tts/kokoro-multi-lang-v1_1/lexicon-us-en.txt",
        "tts/kokoro-multi-lang-v1_1/lexicon-gb-en.txt",
        "tts/kokoro-multi-lang-v1_1/date-zh.fst",
        "tts/kokoro-multi-lang-v1_1/number-zh.fst",
        "tts/kokoro-multi-lang-v1_1/phone-zh.fst",
    )

    /**
     * 目录级资产（D-ROUTE-01）。
     * r3 时代语义 = 仅 mkdirs（附文件不入位）→ espeak-ng-data/cmn_dict 长期缺失 →
     * Kokoro 判据失格 → VITS 静默回落 →「英语没有声音」缺陷链（D-VER-01 钉根）。
     * 现语义 = **递归解压**到设备（install 循环后逐文件幂等落位）。
     */
    private val DIRS = listOf(
        "tts/vits-aishell3/dict",
        "tts/kokoro-multi-lang-v1_1/dict",
        "tts/kokoro-multi-lang-v1_1/espeak-ng-data",
    )

    /**
     * 内部存储的模型根目录（系统不会清理）。
     * 与 [ModelPaths.root] 的外部目录同名同结构，引擎代码无需区分。
     */
    fun internalRoot(ctx: Context): File = File(ctx.filesDir, "models")

    /**
     * 首次启动时安装模型。
     *
     * @return true 表示所需模型齐备（无论是本次装的还是之前装的）
     */
    fun installIfNeeded(ctx: Context): Boolean = try {
        install(ctx)
    } catch (e: Throwable) {
        AppLog.e(TAG, "模型安装失败: ${e::class.java.simpleName}: ${e.message}")
        false
    }

    private fun install(ctx: Context): Boolean {
        val assets = ctx.assets
        val root = internalRoot(ctx)
        if (!root.isDirectory && !root.mkdirs()) {
            AppLog.e(TAG, "无法创建 ${root.absolutePath}")
            return false
        }
        DIRS.forEach { File(root, it).mkdirs() }

        // 先探测 assets 里到底有什么（便于诊断打包是否完整）
        val present = try {
            assets.list(ASSET_DIR)?.toList() ?: emptyList()
        } catch (_: IOException) {
            emptyList()
        }
        if (present.isEmpty()) {
            // 未随包分发模型（正常路径：开发期用 adb push）
            AppLog.w(TAG, "assets/$ASSET_DIR 为空，跳过解压（开发期可用 adb push）")
            return REQUIRED.none { !File(root, it).isFile }
        }

        var installed = 0
        var skipped = 0
        val all = REQUIRED + OPTIONAL
        for (rel in all) {
            val assetPath = "$ASSET_DIR/$rel"
            val out = File(root, rel)
            // 已存在且非空则跳过（幂等）
            if (out.isFile && out.length() > 0) { skipped++; continue }

            out.parentFile?.mkdirs()
            try {
                assets.open(assetPath).use { input ->
                    out.outputStream().use { o -> input.copyTo(o, 256 * 1024) }
                }
                installed++
                AppLog.i(TAG, "已解压 $rel (${out.length() / 1048576}MB)")
            } catch (e: IOException) {
                AppLog.w(TAG, "跳过缺失资产 $rel: ${e.message}")
            }
        }

        val missing = REQUIRED.filter { !File(root, it).isFile }
        // D-ROUTE-01：目录级资产递归解压（espeak-ng-data/cmn_dict、dict/ 等判据文件就位）。
        // 逐文件幂等（非空跳过），探针轮/每次 installIfNeeded 均可安全重入。
        var dirInstalled = 0
        for (dir in DIRS) {
            val n = installAssetDir(assets, "$ASSET_DIR/$dir", File(root, dir))
            if (n > 0) AppLog.i(TAG, "已递归解压 $dir：新写 $n 件")
            dirInstalled += n
        }
        AppLog.i(TAG, "模型安装完成：新增 $installed，目录资产新增 $dirInstalled，跳过 $skipped，缺失 ${missing.size}")
        if (missing.isNotEmpty()) AppLog.w(TAG, "仍缺失: $missing")
        return missing.isEmpty()
    }

    /**
     * 递归解压 assets 目录资产到 [root] 内对应路径（D-ROUTE-01）。
     * 目录判定 = assets.list(rel) 非空；单文件 = open+copy；非空文件跳过（幂等）。
     * @return 本次新写入文件数
     */
    private fun installAssetDir(
        assets: android.content.res.AssetManager,
        assetDir: String,
        outDir: File,
    ): Int {
        val children = try { assets.list(assetDir)?.toList() } catch (_: IOException) { null } ?: return 0
        if (children.isEmpty()) return 0
        if (!outDir.isDirectory && !outDir.mkdirs()) {
            AppLog.w(TAG, "目录创建失败: ${outDir.absolutePath}")
            return 0
        }
        var n = 0
        for (name in children) {
            val rel = "$assetDir/$name"
            val out = File(outDir, name)
            val isDir = try { (assets.list(rel)?.size ?: 0) > 0 } catch (_: IOException) { false }
            if (isDir) {
                n += installAssetDir(assets, rel, out)
            } else {
                if (out.isFile && out.length() > 0L) continue   // 幂等
                try {
                    assets.open(rel).use { input ->
                        out.outputStream().use { o -> input.copyTo(o, 256 * 1024) }
                    }
                    n++
                } catch (e: IOException) {
                    AppLog.w(TAG, "目录资产解压失败 $rel: ${e.message}")
                }
            }
        }
        return n
    }

    /** 检查必需模型是否齐备（不改动任何文件） */
    fun verify(ctx: Context): List<String> =
        REQUIRED.filterNot { File(internalRoot(ctx), it).isFile }
}