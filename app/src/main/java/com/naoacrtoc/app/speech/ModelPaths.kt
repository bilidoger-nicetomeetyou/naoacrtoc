package com.naoacrtoc.app.speech

import android.content.Context
import com.naoacrtoc.app.BuildConfig
import java.io.File

/**
 * 模型根目录与各引擎目录解析（**生产设施**，ADR-013）。
 *
 * D-QTTS-r4 自 SpeechSelfTest 纯搬家（逐字节同文、行为不变；调用点全仓 grep 零反射）——
 * 模型路径解析从来就是生产语义（ConvEngine/LlamaLlmPort/注入链全部依赖），
 * 挂在「自检」对象名下属职责错位，本卡归位。
 *
 * 应用专属外部目录根：无需任何运行时权限；必须用 getExternalFilesDir 拿，
 * 硬编码 /sdcard 路径在应用视角会被 FUSE 重定向而不可见（实测踩过）。
 *
 * 顺序（W6e 修订）：内部安装完整 → 内部；否则看构建形态。
 *  - 打包资产的生产构建：内部是唯一来源，安装未完成也不回落外部残留；
 *  - 未打包资产的开发构建：允许 `adb push` 的外部私有目录兜底（便于调试）。
 *  - 内部目录由 [ModelInstaller] 首次启动时从 assets 解压，或由
 *    [ModelDownloads] 从 hf-mirror.com 下载后落位；系统**不会**清理它，
 *    因此清缓存/清数据不会让应用失效。
 *
 * 历史教训：旧规则「外部有 asr/llm/tts 子目录就优先外部」会被历史残留
 * 或中断解压的截断文件抢占（实测 ASR 23MB/241MB），导致 native 崩溃。
 */
object ModelPaths {

    fun root(ctx: Context): File {
        val internal = ModelInstaller.internalRoot(ctx)
        // W6e：内部安装**完整**（有清单且逐文件大小一致）时无条件优先内部。
        // 旧实现外部只要有一个 asr/llm/tts 子目录就抢占；历史残留或中断解压
        //（实测 ASR 被截断成 23MB）会遮蔽内部完整模型，引擎在 native 层
        // `Protobuf parsing failed` 直接 SIGABRT。
        if (ModelInstaller.isComplete(internal)) return internal

        val external = ctx.getExternalFilesDir(null)?.let { File(it, "models") }
        // 打包资产存在（生产）时内部是唯一来源：即使本次尚未装完也不回落到
        // 外部残留，避免把旧模型当新模型加载。标记由 ModelInstaller 在探测到
        // assets/install 非空时写入。
        if (ModelInstaller.isInstallAuthoritative(ctx)) return internal

        // 未打包资产的开发构建：保留 adb push 到外部目录的旧工作流，
        // 且仅当内部完全没有模型子目录时生效。
        if (BuildConfig.DEBUG && hasModels(external) && !hasModels(internal)) {
            return external!!
        }
        return internal
    }

    /** 该目录是否含可用的模型（至少 asr/ 或 llm/ 子目录） */
    private fun hasModels(dir: File?): Boolean {
        if (dir == null || !dir.isDirectory) return false
        return File(dir, "asr").isDirectory || File(dir, "llm").isDirectory ||
            File(dir, "tts").isDirectory
    }

    /** 自检前确保目录树存在（应用创建的目录属主正确，shell 才能推送进去） */
    fun ensureDirs(ctx: Context) {
        listOf(asrDir(ctx), vitsDir(ctx), kokoroDir(ctx),
               File(root(ctx), "inject"),
               File(vitsDir(ctx), "dict"), File(root(ctx), "llm")).forEach { it.mkdirs() }
    }

    /**
     * ASR 档目录（D-ASR-01 修订 / DEF-20）：SenseVoice-Small int8 为**唯一**档。
     *
     * 旧 `asr/multi`（zipformer-zh-en transducer，73MB）退役——用户裁决
     * 「每个功能模块只安装一个」：设备与打包面只保留 SenseVoice 一份。
     * 形制：`model.int8.onnx` + `tokens.txt`。
     */
    fun asrDir(ctx: Context) = File(root(ctx), "asr/sensevoice")

    /** 退役档路径（**仅**探针/回滚用；生产不再装配、打包面已移除） */
    fun asrLegacyTransducerDir(ctx: Context) = File(root(ctx), "asr/multi")

    fun vitsDir(ctx: Context) = File(root(ctx), "tts/vits-aishell3")
    fun kokoroDir(ctx: Context) = File(root(ctx), "tts/kokoro-multi-lang-v1_1")
}
