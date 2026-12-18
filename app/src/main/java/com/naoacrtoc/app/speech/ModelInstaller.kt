package com.naoacrtoc.app.speech

import android.content.Context
import android.util.Log
import com.naoacrtoc.app.BuildConfig
import com.naoacrtoc.core.util.AppLog
import com.naoacrtoc.core.util.LogPrivacy
import java.io.File
import java.io.IOException
import java.util.Properties

/**
 * 模型安装器：把模型落到 `filesDir/models/` 并维护安装清单。
 *
 * ## 两条来源（ADR-022）
 *
 * 1. **正常发布包**：APK 不内置权重；`ModelDownloads` 从 hf-mirror.com
 *    逐文件下载并校验 SHA-256，落到目标目录后调用 [markInstalled] 写清单。
 * 2. **离线/内置模型特殊构建**：`assets/install/` 仍可随包分发；首次启动
 *    由 [install] 解压（ADR-013 的旧路径，保留给开发者/离线渠道）。
 *
 * ## 为什么必须有这个类
 *
 * 模型原先放在 `getExternalFilesDir(null)/models`，那是**外部存储的应用私有目录**，
 * 「清除缓存 / 清除数据」会连模型一起删掉，导致应用必然启动失败 ——
 * 实测清缓存后点宠物直接报 `ModelMissingException: 模型缺失`。
 *
 * ## 目标目录
 *
 * 落到 `filesDir/models`（**内部存储**），系统不会清理它。
 * 引擎层调用方需用 [ModelPaths.root] 的新解析顺序（外部 → 内部）。
 *
 * ## 幂等性
 *
 * 以「安装清单记录的文件存在且字节数一致」作为已安装判据；中断后重跑
 * 只补缺失/截断项。下载模式由 [ModelDownloader] 保证 `.part` 原子落位。
 */
object ModelInstaller {
    private const val TAG = "ModelInstaller"
    private const val ASSET_DIR = "install"

    /**
     * LLM 主模型（Qwen3-0.6B Q4_0，ADR-022 起从 hf-mirror.com/ggml-org
     * 下载；D-QTTS-r5 二批选型；来源/许可见
     * framework/docs/PROJECT-000/07-llm-model-selection.md）。
     * 相关派生：提示模板风格、prefix 复用豁免。随模型 Families 同步调。
     */
    const val LLM_GGUF = "Qwen3-0.6B-Q4_0.gguf"

    /**
     * ADR-013 时代随旧版 Full 包分发的 Q4_K_M 权重。升级用户文件仍在
     * `filesDir/models/llm/`，继续可用，避免升级后静默丢失对话能力。
     */
    const val LLM_GGUF_LEGACY = "Qwen3-0.6B-Q4_K_M.gguf"

    /** ADR-022：可选下载 LLM 的精确字节数（hf-mirror ggml-org Q4_0） */
    const val LLM_BYTES = 428_970_080L

    /** 旧版 Full 内置 Q4_K_M 的精确字节数（W7 已验证）。 */
    const val LLM_BYTES_LEGACY = 396_705_472L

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
     * 运行时必需文件（相对模型根目录）。
     *
     * **ADR-022（用户直授 2026-12-10）**：APK 不再内置 ASR/TTS/LLM 权重；
     * 首启下载 `base` 包（ASR+TTS）。LLM 变为可选下载，不再进入必需清单。
     * 因此 Full/Lite 的必需集一致，差异只剩 ABI（Full 额外 x86_64）。
     *
     * **ADR-019**：Kokoro 中英混合 v1_1 是唯一 TTS；VITS aishell3 退役。
     * 目录级资产用两个哨兵文件纳入清单校验，避免「目录存在但内容缺失」。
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
        // 目录级哨兵（D-ROUTE-01 / ADR-022）：确认 espeak 与 jieba 词典已落位
        "tts/kokoro-multi-lang-v1_1/espeak-ng-data/cmn_dict",
        "tts/kokoro-multi-lang-v1_1/dict/jieba.dict.utf8",
    )

    private val REQUIRED: List<String> = REQUIRED_ASR + REQUIRED_TTS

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
     * 是否已有可用的下载版 LLM（ADR-022：LLM 对 Full/Lite 都是可选）。
     *
     * 只认内部 `llm/Qwen3-0.6B-Q4_0.gguf` 且长度精确匹配；下载器校验
     * SHA-256 后才落位，因此长度命中即可认为完整。
     */
    fun hasLlm(ctx: Context): Boolean = existingLlmName(ctx) != null

    /**
     * 返回实际可用的内部 LLM 文件名：优先 ADR-022 的 Q4_0，其次 ADR-013
     * 旧版 Full 包留下的 Q4_K_M；都没有则 null。长度命中即可认为完整，
     * 因为随包资产与下载器都在落位前校验过 SHA-256。
     */
    fun existingLlmName(ctx: Context): String? = existingLlmName(internalRoot(ctx))

    fun existingLlmName(root: File): String? {
        val current = File(root, "llm/$LLM_GGUF")
        if (current.isFile && current.length() == LLM_BYTES) return LLM_GGUF
        val legacy = File(root, "llm/$LLM_GGUF_LEGACY")
        if (legacy.isFile && legacy.length() == LLM_BYTES_LEGACY) return LLM_GGUF_LEGACY
        return null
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

    /**
     * 清单版本标记。ADR-022 起基础模型集对 Full/Lite 一致，统一写 `base`；
     * 旧版的 `lite`/`full` 清单会因缺少新增哨兵字段被判为不可信，走迁移/重装。
     */
    private const val MANIFEST_SET = "base"

    private fun manifestFile(dir: File) = File(dir, MANIFEST)

    /** 旧版 ADR-013 安装清单是否仍在（modelSet=lite/full），用于安全迁移。 */
    private fun hasLegacyManifest(dir: File): Boolean = try {
        val p = Properties()
        manifestFile(dir).inputStream().use { p.load(it) }
        p.getProperty("modelSet") in setOf("lite", "full")
    } catch (_: Throwable) {
        false
    }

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
            if (p.getProperty("modelSet") != MANIFEST_SET) return null
            val sizes = LinkedHashMap<String, Long>()
            for (key in p.stringPropertyNames()) {
                if (!key.startsWith("size.")) continue
                val rel = key.substring("size.".length)
                if (rel.isEmpty()) return null
                sizes[rel] = p.getProperty(key).toLongOrNull() ?: return null
            }
            if (sizes.isEmpty()) return null
            sizes
        } catch (_: Throwable) {
            null
        }
    }

    /** 原子写清单：先写 `.part` 再改名，进程中断不会留下半份清单 */
    private fun writeManifest(dir: File, sizes: Map<String, Long>) {
        val p = Properties()
        p.setProperty("modelSet", MANIFEST_SET)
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
            AppLog.w(TAG, "写安装清单失败: code=${LogPrivacy.errorCode(e)}")
        }
    }

    /**
     * 目录是否为**可信完整**安装（W6e）：清单存在、模型集一致、每个文件
     * 的字节数都与安装时一致。供 [ModelPaths.root] 判定内部模型是否可直接使用。
     */
    fun isComplete(ctx: Context): Boolean = isComplete(internalRoot(ctx))

    fun isComplete(dir: File): Boolean {
        val sizes = readManifest(dir) ?: return false
        return sizes.all { (rel, size) ->
            size > 0 && File(dir, rel).let { it.isFile && it.length() == size }
        }
    }

    /**
     * 是否留有 base 安装记录（P-C2 手动深检选择已安装包用）。
     * 只判断清单文件存在，不解析内容也不校验文件完整性，避免损坏文件导致跳过检查。
     */
    internal fun hasBaseInstallRecord(dir: File): Boolean = manifestFile(dir).isFile

    /**
     * 下载器逐文件校验完成后调用：把整个基础包的实际字节数写成安装清单。
     *
     * 不是只记录 [REQUIRED] 哨兵：清单覆盖 `model-manifest.json` 里 base
     * 包的每个文件，后续启动能发现任意文件被删/被截断。任何缺失或大小
     * 不符都返回 false，避免「部分下载被误判为完整安装」。写清单成功才写
     * authoritative 标记，让 [ModelPaths.root] 不再回落到外部残留目录。
     */
    fun markInstalled(ctx: Context, files: Collection<ModelDownloader.Spec>): Boolean =
        markInstalled(internalRoot(ctx), files.associate { it.relativePath to it.sizeBytes })

    internal fun markInstalled(dir: File, expected: Map<String, Long>): Boolean {
        if (expected.isEmpty()) return false
        val sizes = LinkedHashMap<String, Long>(expected.size)
        for ((rel, size) in expected) {
            val f = File(dir, rel)
            if (!f.isFile || size <= 0L || f.length() != size) {
                AppLog.w(TAG, "下载完成但文件缺失或大小不符：$rel")
                return false
            }
            sizes[rel] = size
        }
        writeManifest(dir, sizes)
        runCatching { File(dir, AUTHORITATIVE).writeText(MANIFEST_SET) }
        return isComplete(dir)
    }

    /**
     * 首次启动时安装模型。
     *
     * @return true 表示所需模型齐备（无论是本次装的还是之前装的）
     */
    fun installIfNeeded(ctx: Context): Boolean = try {
        install(ctx)
    } catch (e: Throwable) {
        AppLog.e(TAG, "模型安装失败: code=${LogPrivacy.errorCode(e)}")
        false
    }

    private fun install(ctx: Context): Boolean {
        AppLog.i(TAG, "模型集=$MODEL_SET，必需资产 ${REQUIRED.size} 项")
        val assets = ctx.assets
        val root = internalRoot(ctx)
        if (!root.isDirectory && !root.mkdirs()) {
            AppLog.e(TAG, "无法创建模型根目录")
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
            // ADR-022 正常发布路径：APK 不带权重，等待用户下载。
            if (isComplete(root)) return true

            // 迁移：从旧版内置模型升级时，文件已在 filesDir，但清单格式是
            // lite/full 且没有新增哨兵字段。只对确实存在旧清单的目录接管，
            // 避免“下载中断但恰好已落位全部哨兵”被误判为完整安装。
            val sizes = REQUIRED.associateWith { rel ->
                File(root, rel).let { if (it.isFile) it.length() else 0L }
            }
            if (hasLegacyManifest(root) && sizes.all { (_, size) -> size > 0L }) {
                writeManifest(root, sizes)
                runCatching { File(root, AUTHORITATIVE).writeText(MANIFEST_SET) }
                AppLog.i(TAG, "检测到旧版已解压模型，已重建安装清单")
                return true
            }
            AppLog.w(TAG, "assets/$ASSET_DIR 为空，等待用户下载模型")
            return false
        }

        // 打包了资产 → 内部目录是唯一权威来源（W6e，见 AUTHORITATIVE）
        runCatching { File(root, AUTHORITATIVE).writeText(MANIFEST_SET) }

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
                AppLog.w(TAG, "跳过缺失资产 $rel: code=${LogPrivacy.errorCode(e)}")
            }
        }

        val missing = REQUIRED.filter { !File(root, it).isFile }
        // D-ROUTE-01：目录级资产递归解压（espeak-ng-data/cmn_dict、dict/ 等判据文件就位）。
        // 逐文件幂等（非空跳过），探针轮/每次 installIfNeeded 均可安全重入。
        var dirInstalled = 0
        for (dir in DIRS) {
            val n = installAssetDir(assets, "$ASSET_DIR/$dir", File(root, dir))
            if (n > 0) AppLog.i(TAG, "已递归解压目录资产：新写 $n 件")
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
            AppLog.w(TAG, "目录创建失败: ${outDir.name}")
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
                    AppLog.w(TAG, "目录资产解压失败 $rel: code=${LogPrivacy.errorCode(e)}")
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