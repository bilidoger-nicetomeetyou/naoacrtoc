package com.naoacrtoc.app.speech

import android.content.Context
import android.util.Log
import com.naoacrtoc.app.BuildConfig
import com.naoacrtoc.core.util.AppLog
import java.io.File
import java.io.IOException
import java.util.Properties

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

    /** W7：可选下载 LLM 的精确字节数（hf-mirror unsloth Q4_K_M，已与本地哈希核对） */
    const val LLM_BYTES = 396_705_472L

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
     * 当前构建的模型集："full" 或 "lite"（由 app/build.gradle.kts 的 product flavor 注入）。
     * W6 起设置页/首启 UI 也用它显示当前模式。
     */
    val MODEL_SET: String = BuildConfig.MODEL_SET

    /**
     * assets 内的模型清单（相对 ASSET_DIR）。
     *
     * **ADR-019（用户直授 2026-10-23）**：TTS 单档化——VITS aishell3 打包退役
     * （内核原档归档 models/tts/ 引擎类保留=案册资产判据数据驱动失格），
     * Kokoro flat 单文件自 OPTIONAL 升 REQUIRED（TTS 缺失=首启显式失败，无回落）。
     *
     * **Lite（2026-12-09）**：Lite 不检查 LLM；ASR/TTS 清单与 Full 完全一致。
     * 缺失任一必需项 → installIfNeeded=false。
     */
    private val REQUIRED_ASR = listOf(
        // ASR（DEF-20：SenseVoice-Small int8 **唯一**档——用户裁决「每个功能模块只安装一个」；
        // 旧 asr/multi zipformer 双语档退役，打包面移除，代码保留检测分支作回滚面）
        "asr/sensevoice/model.int8.onnx",
        "asr/sensevoice/tokens.txt",
    )

    private val REQUIRED_TTS = listOf(
        // TTS（Kokoro 中英混合 v1_1——ADR-019 后唯一 TTS；flat 单文件部分）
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

    private val REQUIRED_FULL = REQUIRED_ASR + "llm/" + LLM_GGUF + REQUIRED_TTS
    private val REQUIRED_LITE = REQUIRED_ASR + REQUIRED_TTS
    private val REQUIRED: List<String> =
        if (MODEL_SET == "lite") REQUIRED_LITE else REQUIRED_FULL

    /**
     * 目录级资产（D-ROUTE-01）。
     * r3 时代语义 = 仅 mkdirs（附文件不入位）→ espeak-ng-data/cmn_dict 长期缺失 →
     * 择档失格式回落缺陷链（D-VER-01 钉根）。现语义 = **递归解压**到设备逐文件幂等落位。
     * ADR-019：vits-aishell3/dict 随档退役，仅存 Kokoro 两目录。
     */
    private val DIRS = listOf(
        "tts/kokoro-multi-lang-v1_1/dict",
        "tts/kokoro-multi-lang-v1_1/espeak-ng-data",
    )

    /**
     * 内部存储的模型根目录（系统不会清理）。
     * 与 [ModelPaths.root] 的外部目录同名同结构，引擎代码无需区分。
     */
    fun internalRoot(ctx: Context): File = File(ctx.filesDir, "models")

    /**
     * W7：Lite 是否已有可用的下载版 LLM。
     *
     * 只认内部 `llm/Qwen3-0.6B-Q4_K_M.gguf` 且长度精确匹配；下载器校验
     * SHA-256 后才落位，因此长度命中即可认为完整。Lite 构建本身不检查
     * LLM（[REQUIRED_LITE]），这个函数只用于运行时“规则回复 / LLM”切换。
     */
    fun hasLlm(ctx: Context): Boolean {
        val f = File(internalRoot(ctx), "llm/$LLM_GGUF")
        return f.isFile && f.length() == LLM_BYTES
    }

    /**
     * 安装清单（W6e）。记录本次成功安装的模型集与每个必需文件的**精确字节数**。
     *
     * 为什么需要清单：旧判据只看「文件存在且非空」。解压被进程中断时
     * （实测 ASR 只剩 23MB / 正常 241MB）文件仍然存在，下次启动直接跳过，
     * 引擎加载截断的 ONNX 才在 native 层 `Protobuf parsing failed` 崩溃。
     * 清单存在时逐文件比对字节数，不一致即重新解压；清单缺失（旧版本升级）
     * 时按“未知”处理并重装一次，杜绝历史残留。
     */
    private const val MANIFEST = ".install-manifest"

    private fun manifestFile(dir: File) = File(dir, MANIFEST)

    /**
     * 生产来源标记（W6e）：探测到 `assets/install` 非空时写入。
     * 存在即表示「内部目录由 APK 解压负责」，[ModelPaths.root] 不再回落到
     * 外部残留目录（即使本次解压尚未完成）。
     */
    private const val AUTHORITATIVE = ".install-authoritative"

    fun isInstallAuthoritative(ctx: Context): Boolean =
        File(internalRoot(ctx), AUTHORITATIVE).isFile

    /** 读取清单；不存在、模型集不符或字段残缺时返回 null（=不可信） */
    private fun readManifest(dir: File): Map<String, Long>? {
        val f = manifestFile(dir)
        if (!f.isFile) return null
        return try {
            val p = Properties()
            f.inputStream().use { p.load(it) }
            if (p.getProperty("modelSet") != MODEL_SET) return null
            REQUIRED.associateWith { rel ->
                p.getProperty("size.$rel")?.toLongOrNull() ?: return null
            }
        } catch (_: Throwable) {
            null
        }
    }

    /** 原子写清单：先写 `.part` 再改名，进程中断不会留下半份清单 */
    private fun writeManifest(dir: File, sizes: Map<String, Long>) {
        val p = Properties()
        p.setProperty("modelSet", MODEL_SET)
        sizes.forEach { (rel, size) -> p.setProperty("size.$rel", size.toString()) }
        val tmp = File(dir, "$MANIFEST.part")
        try {
            tmp.outputStream().use { p.store(it, "naoacrtoc model install manifest") }
            if (!tmp.renameTo(manifestFile(dir))) {
                manifestFile(dir).delete()
                if (!tmp.renameTo(manifestFile(dir))) throw IOException("清单改名失败")
            }
        } catch (e: IOException) {
            tmp.delete()
            AppLog.w(TAG, "写安装清单失败: ${e.message}")
        }
    }

    /**
     * 目录是否为**可信完整**安装（W6e）：清单存在、模型集一致、每个必需文件
     * 的字节数都与安装时一致。供 [ModelPaths.root] 判定内部模型是否可直接使用。
     */
    fun isComplete(dir: File): Boolean {
        val sizes = readManifest(dir) ?: return false
        return sizes.all { (rel, size) ->
            size > 0 && File(dir, rel).let { it.isFile && it.length() == size }
        }
    }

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
        AppLog.i(TAG, "模型集=$MODEL_SET，必需资产 ${REQUIRED.size} 项")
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

        // 打包了资产 → 内部目录是唯一权威来源（W6e，见 AUTHORITATIVE）
        runCatching { File(root, AUTHORITATIVE).writeText(MODEL_SET) }

        var installed = 0
        var skipped = 0
        // W6e：清单缺失（旧版本升级/上次安装未完成）时不能信任现有文件，
        // 因为「存在且非空」无法区分完整 241MB 与截断 23MB。此时全量重装一次。
        val previous = readManifest(root)
        // ADR-019：OPTIONAL 清单已清空（Kokoro 升 REQUIRED，VITS 随档退役）；
        // all=REQUIRED 结构保留（install 循环通用面）
        val all = REQUIRED
        for (rel in all) {
            val assetPath = "$ASSET_DIR/$rel"
            val out = File(root, rel)
            // 仅当清单记录了该文件的精确大小且当前字节数一致才跳过（幂等 + 完整性）
            val expected = previous?.get(rel)
            if (expected != null && out.isFile && out.length() == expected) {
                skipped++
                continue
            }

            out.parentFile?.mkdirs()
            // 先写 .part 再改名：进程被杀时最终文件不会出现半截内容
            val tmp = File(out.parentFile, "${out.name}.part")
            tmp.delete()
            try {
                assets.open(assetPath).use { input ->
                    tmp.outputStream().use { o -> input.copyTo(o, 256 * 1024) }
                }
                if (!tmp.renameTo(out)) {
                    out.delete()
                    if (!tmp.renameTo(out)) throw IOException("改名失败")
                }
                installed++
                AppLog.i(TAG, "已解压 $rel (${out.length() / 1048576}MB)")
            } catch (e: IOException) {
                tmp.delete()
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
        // 只有全部必需文件到位才写清单（失败不写，下次仍按不可信处理并重装）
        if (missing.isEmpty()) {
            writeManifest(root, REQUIRED.associateWith { File(root, it).length() })
        }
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
                val tmp = File(outDir, "$name.part")
                tmp.delete()
                try {
                    assets.open(rel).use { input ->
                        tmp.outputStream().use { o -> input.copyTo(o, 256 * 1024) }
                    }
                    if (!tmp.renameTo(out)) {
                        out.delete()
                        if (!tmp.renameTo(out)) throw IOException("改名失败")
                    }
                    n++
                } catch (e: IOException) {
                    tmp.delete()
                    AppLog.w(TAG, "目录资产解压失败 $rel: ${e.message}")
                }
            }
        }
        return n
    }

    /** 检查必需模型是否齐备且字节数与安装清单一致（W6e；不改动任何文件） */
    fun verify(ctx: Context): List<String> {
        val root = internalRoot(ctx)
        val sizes = readManifest(root)
        return REQUIRED.filter { rel ->
            val f = File(root, rel)
            !f.isFile || f.length() <= 0 || (sizes != null && sizes[rel] != f.length())
        }
    }
}