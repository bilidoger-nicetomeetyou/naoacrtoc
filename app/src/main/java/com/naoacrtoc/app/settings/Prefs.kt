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
    private const val K_ASR_LANG = "asr_language"
    private const val K_MIC_REQUESTED = "mic_permission_requested"
    private const val K_NOTIFICATION_REQUESTED = "notification_permission_requested"

    // ── 麦克风权限（P-C3）：持久化“是否发起过系统授权请求” ──
    // 用于区分“从未请求”与“永久拒绝”：两者 shouldShowRequestPermissionRationale
    // 都为 false，没有这条记录就无法决定是弹框还是引导到应用详情设置。
    fun micPermissionRequested(ctx: Context): Boolean =
        get(ctx).getBoolean(K_MIC_REQUESTED, false)

    fun setMicPermissionRequested(ctx: Context, v: Boolean) =
        edit(ctx) { it.putBoolean(K_MIC_REQUESTED, v) }

    // ── 通知权限（BO-065）：持久化“是否发起过 POST_NOTIFICATIONS 请求” ──
    // Android 13+ 用它与 shouldShowRequestPermissionRationale 区分首次与永久拒绝。
    fun notificationPermissionRequested(ctx: Context): Boolean =
        get(ctx).getBoolean(K_NOTIFICATION_REQUESTED, false)

    fun setNotificationPermissionRequested(ctx: Context, v: Boolean) =
        edit(ctx) { it.putBoolean(K_NOTIFICATION_REQUESTED, v) }

    /** 用户自选模型（普通绝对路径，或 "uri:<content://…>" SAF 形式）；null = 内置 */
    fun selectedModelPath(ctx: Context): String? =
        get(ctx).getString(K_MODEL_PATH, null)?.takeIf { it.isNotBlank() }

    fun setSelectedModelPath(ctx: Context, path: String?) {
        edit(ctx) { it.putString(K_MODEL_PATH, path) }
    }

    /** SAF 文件浏览选中：存 "uri:" 形式并取得持久可读授权（重启后依然有效） */
    fun setSelectedModelFromUri(ctx: Context, uri: android.net.Uri): Boolean = runCatching {
        ctx.contentResolver.takePersistableUriPermission(
            uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        setSelectedModelPath(ctx, "uri:$uri")
        true
    }.getOrDefault(false)

    /**
     * 解析当前自选为可装载源：
     * - 无自选 → (null, null) = 用内置
     * - 普通路径 → (File(path), null)
     * - "uri:<content://…>"（SAF 文件浏览，ADR-015 零授权主路径）→ 打开
     *   ParcelFileDescriptor，返回合成路径 /proc/self/fd/<fd>（llama.cpp fopen
     *   /proc/self/fd/N 会重开同一底层文件；mmap 照常成立），close 回调由调用方
     *   在 ensureLoaded 完成后调用（fd 关早了路径失效）。
     */
    fun openSelectedModel(ctx: Context): Pair<java.io.File?, (() -> Unit)?> {
        val src = selectedModelPath(ctx) ?: return null to null
        if (src.startsWith("uri:")) {
            val uri = android.net.Uri.parse(src.substring(4))
            val pfd = ctx.contentResolver.openFileDescriptor(uri, "r") ?: return null to null
            return java.io.File("/proc/self/fd/${pfd.fd}") to { runCatching { pfd.close() } }
        }
        return File(src) to null
    }

    /** 自选的**文件名**（含 uri: 形式；供模板风格/家族旗标推导与展示） */
    fun modelSourceName(ctx: Context): String? = selectedModelPath(ctx)?.let { src ->
        if (src.startsWith("uri:")) {
            val seg = android.net.Uri.parse(src.substring(4)).lastPathSegment ?: ""
            runCatching { java.net.URLDecoder.decode(seg, "UTF-8") }.getOrDefault(seg)
                .substringAfterLast('/')
        } else src.substringAfterLast('/')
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

    // ── TTS 音色（DEF-21：设置页可选；按语种分列）──
    // 语义：**只存用户显式选择**；未设置返回 -1 → 上层沿用路由表 sidFor 默认
    // （音色默认值的唯一事实源仍在 SpeechRouter，避免两处常量漂移）。
    fun ttsSid(ctx: Context, lang: String): Int =
        get(ctx).getInt("tts_sid_$lang", -1)

    fun setTtsSid(ctx: Context, lang: String, sid: Int) =
        edit(ctx) { it.putInt("tts_sid_$lang", sid) }

    // ── ASR 识别语言档（DEF-20：SenseVoice 语言槽）──
    // 取值 auto/zh/en/ja/ko/yue。**默认 en**（用户终裁 2026-10-27：「en + 手动切 zh」）。
    // 实测注记：同一段真机英文录音上 auto 出「in the咖fe.」，en 出「Here in the cafe.」
    // —— 差一整句，故不取 auto 作默认。
    fun asrLanguage(ctx: Context): String =
        get(ctx).getString(K_ASR_LANG, "en") ?: "en"
    fun setAsrLanguage(ctx: Context, v: String) = edit(ctx) { it.putString(K_ASR_LANG, v) }

    // ── 连续语音对话（2026-10-26 F-16 设置面：勾选→会话收束自动回听）──
    fun continuousDialog(ctx: Context): Boolean = get(ctx).getBoolean("continuous_dialog", false)
    fun setContinuousDialog(ctx: Context, v: Boolean) =
        edit(ctx) { it.putBoolean("continuous_dialog", v) }

    private fun get(ctx: Context) = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    private inline fun edit(ctx: Context, block: (android.content.SharedPreferences.Editor) -> Unit) {
        get(ctx).edit().apply(block).apply()
    }

    /**
     * 扫描系统 Download/Models 目录下的 gguf（用户从 PC/文件管理器放模型进来）。
     * 【ADR-015 实证】本冻结真机（Android 10）**裸路径读取需要有 READ 授权**——
     * 而主路径「SAF 文件浏览」零授权即可用（系统授权底账）。这里改为机会性
     * 便捷列表：授权在则列模型，不在则空（设置页提示走零授权文件浏览）。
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
