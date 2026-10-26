package com.naoacrtoc.core.router

/**
 * 全通道引擎注册表（D-ROUTE-02，ADR-017）。
 *
 * D-ROUTE-01 TTS 路由表（SpeechRouter）语义的**泛化**：ASR / LLM / VAD 等通道
 * 以同型「判据 × 择优」入表（能力面由各通道接口承载：AsrEngine/TtsEngine 已有
 * supportedLanguages；LLM/VAD 现为单实现，注册化=统一判据与更换位点）。
 *
 * 择档语义（与 SpeechRouter.selectTts 同构，三级）：
 *  - 逐候选判据判差：`readiness()` 返回**缺失文件/资产清单**——非空即失格
 *    （逐候选写出失格原因，**杜绝静默回落**——D-ROUTE-01 缺陷根因教训）；
 *  - 首个判据就绪者命中返回（泛化通道不做语言能力比对——能力面由通道侧自持）；
 *  - 全 fail → null + 全程解释链（[AppRouter.ModelStatus] 发布面），调用方
 *    显式失败（F-02 语义）。
 *
 * 依赖方向：core 不依赖 sherpa/llamacpp——[RouteEntry.newEngine] 由 app 层
 * 注册（工厂闭包），core 只承载**择档算法与语义**。
 */
object RouteTable {

    private const val TAG = "RouteTable"

    /**
     * 可插拔日志出口（core 单测面零 android 依赖，AppLog 直依赖 android.util.Log）。
     * app 侧启动时注入 AppLog 面；单测默认 null=丢弃观测（择档语义不受影响）。
     */
    fun interface LogSink { fun line(msg: String) }

    @Volatile
    var logSink: LogSink? = null

    private fun log(msg: String) { logSink?.line(msg) }

    // ── 设置态分发现（2026-10-26 连续语音对话——F-16「路由表=唯一拓扑事实源」）──
    //
    // 连续语音对话开关不属于任何单模块私有：app/settings 是持久源（Prefs），
    // 消费方 app/pet 只读**路由表**这一份事实；写点两处——
    //   1) 引擎装配（ConversationEngine.init，app/conversation→app/settings 存量
    //      豁免面）恢复持久值（进程冷启动 π< 引擎就绪 < 任何 SessionEnded，时序闭环）；
    //   2) 设置页开关翻转（app/ui→core.router 合法）即时同步。
    // 禁止消费方绕过本位直读 app/settings（F-15：模块间零直连；G-00-007 守断言）。
    @Volatile
    var continuousDialog: Boolean = false

    /** 注册条目：识别名 + 就绪判据（缺失清单） + 工厂 */
    class RouteEntry<T>(
        val engineId: String,
        /** 就绪判据：返回缺失清单（空 = 可加载）。判据必须与引擎 load 一致。 */
        val readiness: () -> List<String>,
        /** 工厂闭包（app 层注入；零候选命中时不会被调用） */
        val newEngine: () -> T,
    )

    /**
     * 通道择档。逐步 log 解释链（可靠可解释核心——与 SpeechRouter 同型）：
     *
     * ```
     * [RouteTable] ── 通道=asr 择优 ──
     * [RouteTable]   #1 sherpa-zipformer-multi 判据就绪 → 命中
     * ```
     *
     * @return 命中条目；null = 全部候选判据失格（调用方显式抛 ModelMissingException）
     */
    fun <T> select(channel: String, candidates: List<RouteEntry<T>>): RouteEntry<T>? {
        log("── 通道=$channel 择优 ──")
        val reasons = ArrayList<String>()
        for ((i, e) in candidates.withIndex()) {
            val missing = e.readiness()
            if (missing.isEmpty()) {
                val line = "#${i + 1} ${e.engineId} 判据就绪 → 命中"
                log(line); reasons += line
                publishStatus(channel, e.engineId, ready = true, missing = emptyList())
                return e
            }
            val line = "#${i + 1} ${e.engineId} 判据未就绪: $missing"
            log(line); reasons += line
        }
        log("→ 无候选判据就绪（显式失败口径，F-02）")
        publishStatus(
            channel,
            candidates.firstOrNull()?.engineId ?: channel,
            ready = false,
            missing = reasons,
        )
        return null
    }

    /** 判据面广播（观测事件——UI/桌宠/探针侧订阅面就绪） */
    private fun publishStatus(kind: String, engineId: String, ready: Boolean, missing: List<String>) {
        AppRouter.publish(RouterEvent.ModelStatus(kind, engineId, ready, missing))
    }
}
