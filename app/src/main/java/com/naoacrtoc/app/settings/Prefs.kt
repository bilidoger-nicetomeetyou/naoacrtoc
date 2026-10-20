package com.naoacrtoc.app.settings

import android.content.Context
import java.io.File

/**
 * 用户设置中心（SharedPreferences）。
 *
 * 现阶段的全部可调项都从这里取值：
 *  - LLM：模型文件（内置 assets / 系统 Download/Models 自选）
 *  - TTS：说话人 sid、语速、噪声参数（sherpa VITS）
 *
 * 设计约定：**读取发生在引擎创建那一刀**（ConversationEngine.init /
 * SherpaVitsTtsEngine.load），存量会话不被热改写——设置变更在「下一次
 * 会话/重启应用」生效，窗口里有提示文案。避免运行中的 llama cache
 * 与 AudioStream 被中途替换引发竞态（ADR-002 线程契约）。
 */
object Prefs {
    private const val FILE = "naoacrtoc_settings"

    private const val K_MODEL_PATH = "llm_model_path"
    private const val K_SPEAKER_ID = "tts_speaker_id"
    private const val K_SPEED = "tts_speed"
    private const val K_NOISE_SCALE = "tts_noise_scale"
    private const val K_NOISE_SCALE_W = "tts_noise_scale_w"

    /** 用户自选模型（绝对路径）；null = 使用随包内置模型 */
    fun selectedModelPath(ctx: Context): String? =
        get(ctx).getString(K_MODEL_PATH, null)?.takeIf { it.isNotBlank() }

    fun setSelectedModelPath(ctx: Context, path: String?) {
        edit(ctx) { it.putString(K_MODEL_PATH, path) }
    }

    fun speakerId(ctx: Context): Int = get(ctx).getInt(K_SPEAKER_ID, 0)
    fun setSpeakerId(ctx: Context, v: Int) = edit(ctx) { it.putInt(K_SPEAKER_ID, v) }

    /** 语速（sherpa OfflineTts.generate 的 speed 参数）0.5..2.0 */
    fun speed(ctx: Context): Float = get(ctx).getFloat(K_SPEED, 1.0f)
    fun setSpeed(ctx: Context, v: Float) = edit(ctx) { it.putFloat(K_SPEED, v) }

    /** LLM 加载参数：nCtx（上下文长度）与线程数；引擎构造时读取 */
    fun nCtx(ctx: Context): Int = get(ctx).getInt("llm_n_ctx", 1024)
    fun setNCtx(ctx: Context, v: Int) = edit(ctx) { it.putInt("llm_n_ctx", v.coerceIn(256, 8192)) }

    fun nThreads(ctx: Context): Int = get(ctx).getInt("llm_n_threads", 4)
    fun setNThreads(ctx: Context, v: Int) = edit(ctx) { it.putInt("llm_n_threads", v.coerceIn(1, 8)) }

    /** 采样噪声（aishell3 实测 0.3 最稳，见 SherpaVitsTtsEngine 注释）*/
    fun noiseScale(ctx: Context): Float = get(ctx).getFloat(K_NOISE_SCALE, 0.3f)
    fun setNoiseScale(ctx: Context, v: Float) = edit(ctx) { it.putFloat(K_NOISE_SCALE, v) }

    fun noiseScaleW(ctx: Context): Float = get(ctx).getFloat(K_NOISE_SCALE_W, 0.3f)
    fun setNoiseScaleW(ctx: Context, v: Float) = edit(ctx) { it.putFloat(K_NOISE_SCALE_W, v) }

    private fun get(ctx: Context) = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    private inline fun edit(ctx: Context, block: (android.content.SharedPreferences.Editor) -> Unit) {
        get(ctx).edit().apply(block).apply()
    }

    /** 用户自选模型文件；null/不可读 = 回退内置 */
    fun selectedModelFile(ctx: Context): java.io.File? =
        selectedModelPath(ctx)?.let(::File)?.takeIf { it.isFile }

    /**
     * 扫描系统 Download/Models 目录下的 gguf（用户从 PC/文件管理器放模型进来）。
     * 直接 File 路径读需要「所有文件访问」权限（MANAGE_EXTERNAL_STORAGE），
     * 设置页里跳系统授权页；无权限时 listFiles 返回 null → 空清单提示。
     */
    fun listDownloadModels(): List<java.io.File> {
        val dir = java.io.File(
            android.os.Environment.getExternalStoragePublicDirectory(
                android.os.Environment.DIRECTORY_DOWNLOADS), "Models")
        if (!dir.isDirectory) return emptyList()
        return dir.listFiles { f -> f.isFile && f.name.endsWith(".gguf", ignoreCase = true) }
            ?.sortedBy { it.name } ?: emptyList()
    }
}
