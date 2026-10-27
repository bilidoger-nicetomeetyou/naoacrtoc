package com.naoacrtoc.core.router

/**
 * 应用级路由中枢（D-ROUTE-02，ADR-017）。
 *
 * 架构语义（用户架构图落地）：所有跨模块通讯（录音/文本输入/主界面/桌宠/文件
 * 存储/设置/语音播放/语音识别/LLM/VAD）经本中枢——模块彼此不直连，星型拓扑，
 * 三大高性能缓存（[AudioRingBuffer] / [BoundedHistory] / `RouteTable`）为中枢
 * 附属路件。
 *
 * 发布/订阅面：
 *  - 生产模块在关键路由决策点 **publish**（会话主控/引擎装配/桌面服务）；
 *  - 消费方可自由订阅（UI/探针）。初代事件不强制消费（保持生产行为零变化，
 *    渐进接入——发布面先就绪）。
 *
 * 背压：extraBufferCapacity=64 + DROP_OLDEST（路由事件为**观测面**，不承载
 * 业务数据——丢旧不丢正确性）。
 */
object AppRouter {

    private val _events = kotlinx.coroutines.flow.MutableSharedFlow<RouterEvent>(
        extraBufferCapacity = 64,
        onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST,
    )

    /** 路由事件流（SharedFlow 订阅面；热流） */
    val events: kotlinx.coroutines.flow.SharedFlow<RouterEvent> = _events

    /** 发布（线程安全；缓冲满时丢旧并返回 false——观测面允忍） */
    fun publish(event: RouterEvent): Boolean = _events.tryEmit(event)
}

/**
 * 路由事件（封闭类——路由表新增事件=显式扩展，止单点匿名 payload）。
 * ts= 发生时刻（毫秒）；观测面排序/诊断用。
 */
sealed class RouterEvent(val ts: Long = System.currentTimeMillis()) {

    /**
     * TTS 引擎档位敲定（D-ROUTE-01 路由链命中面）。
     * reasons = 逐候选解释链长度（详见 SpeechRouter log——事件只带摘要）。
     */
    data class TtsEngineSelected(
        val engineId: String,
        val nativeSampleRate: Int,
        val reasons: Int,
    ) : RouterEvent()

    /**
     * 引擎通道就绪判据状态（注册表判据面广播）。
     * kind ∈ {"asr","llm","tts","vad"}；missing 非空=判据失格（显式失败语义）。
     */
    data class ModelStatus(
        val kind: String,
        val engineId: String,
        val ready: Boolean,
        val missing: List<String>,
    ) : RouterEvent()

    /** 一轮会话结束（PETLOOP_DONE 事件面；探针/桌宠/日志同源） */
    data class SessionDone(
        val asrMs: Long,
        val answerLen: Int,
        val audioBytes: Int,
        val sentences: Int,
    ) : RouterEvent()

    /** 桌宠状态变化（PetState 名面；桌宠渲染/UI 统一入口事件面） */
    data class PetStateChanged(val state: String) : RouterEvent()

    // ── 控制面（D-ROUTE-03 生产**唯一通道**：UI/桌宠 publish，会话引擎订阅处理）──

    /** 请求开语音轮（点击浮窗语义——录音→识别→回答→朗读） */
    data object RequestSessionStart : RouterEvent()

    /** 请求文本注入会话（聊天页 sayText 语义——文本直入，bypass 录音/ASR） */
    data class RequestTextSession(val text: String) : RouterEvent()

    /** 请求打断（barge-in：player/mic/session 全停→IDLE） */
    data object RequestAbort : RouterEvent()

    /**
     * 连续对话开关翻转（DEF-22：设置页 → 桌宠消费方，跳变经路由）。
     *
     * 背景（用户实报 2026-10-27）：「设置里连续对话开启，桌宠应该在监听，
     * 现在显示待机中」——原实现只在 `SessionEnded` 后按开关位续听，**开启
     * 动作本身不起轮**：用户刚打开开关时没有任何会话，循环未武装 → 桌宠
     * 永远停在 IDLE（待机）。本事件让「开启」成为真正的相位跳变显式请求。
     *
     * 语义：`on=true` → 消费方立即起一轮监听（引擎未就绪则等预载）；
     * `on=false` → 消费方打断在途轮并撤出循环（已排队的续听一并失效）。
     * 开关的**事实源仍是 [RouteTable.continuousDialog]**（本事件只承载跳变）。
     */
    data class ContinuousModeChanged(val on: Boolean) : RouterEvent()

    /**
     * 会话收束事件（F-16 连续对话循环订阅面——2026-10-26 连续语音对话设置）：
     * 生产轮正常收尾 / barge-in 后发布；ephemeral 探针轮不发布。
     * 消费方（PetService）依设置勾选择时重发 [RequestSessionStart]
     * （跳变经路由，不新增模块直连；v1 串行循环即分段排队语义）。
     */
    data class SessionEnded(val turnLang: String?) : RouterEvent()

    /**
     * TTS 出声路由事件（DEF-16 审计动作，2026-10-27 用户指令「查出所有发声
     * 路由链是否来自 LLM」）：全发声面审计定案——生产出声路径的文本来源只有
     * LLM token 流 / LLM 空时的系统兜底句 / 用户显式回放；此后**每一句出声
     * 都发布本事件**=「乱说/自言自语」主诉的**权威归因面**（事件流倒查=一句话
     * 定位来源）。origin ∈ {"llm","system","replay"}。
     */
    data class TtsSpoken(val text: String, val origin: String) : RouterEvent()
}
