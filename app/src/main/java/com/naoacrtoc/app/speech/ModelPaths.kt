package com.naoacrtoc.app.speech

import android.content.Context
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
 * 顺序：外部私有目录 → 内部 filesDir。
 *  - 外部目录开发期由 `adb push` 投放，方便热更新
 *  - 内部目录由 [ModelInstaller] 首次启动时从 assets 解压，
 *    系统**不会**清理它，因此清缓存/清数据不会让应用失效
 *
 * 解析规则：外部目录里若已有对应内容就用外部的（便于调试覆盖），
 * 否则回落到内部目录。两边都没有时返回外部目录，由调用方报缺失。
 */
object ModelPaths {

    fun root(ctx: Context): File {
        val external = ctx.getExternalFilesDir(null)?.let { File(it, "models") }
        val internal = ModelInstaller.internalRoot(ctx)
        // 判据必须是「**有模型子目录**」，而不是「目录非空」。
        // 实测缺陷：外部目录里只放了一个测试用的 inject/xxx.wav，
        // 目录非空判断就成立 → 解析到外部 → 但外部没有模型 →
        // 报 ModelMissingException，而内部目录里明明装好了全套模型。
        if (hasModels(external)) return external!!
        if (hasModels(internal)) return internal
        return external ?: internal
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
