package com.naoacrtoc.core.pipeline

/**
 * 注入会话源（D-QTTS-r2 步 1；裁决：core 层、由 ConversationEngine 拥有并消费）。
 *
 * - [InjectedText]：文本直注入——ConversationEngine 现注入文本轨的原语义，仅换参数承载
 *   （生产路径：petsay → PetService.startWithText；聊天页 sayText）。
 * - [InjectedPcm]：16k 单声道 PCM 直入 ASR——跳过 mic 启动与 VAD 触发（复刻原 InjectConv
 *   accept/finish 语义）。上采样由调用方完成（裁决勾选①：激励合成瞬态 VITS 在 wrapper 层）。
 * - 探针路径约定 ephemeral=true：会话不写 chatLog、不触发 AppEngines persist 链
 *  （细节见 ConversationEngine.runSession / SessionSink KDoc）。
 */
sealed class InjectedSource {
    data class InjectedText(val text: String) : InjectedSource()
    data class InjectedPcm(
        val pcm: ShortArray,
        /** 约定 16_000；非 16k 由调用方先归一（引擎端只告警并按 16k 解读） */
        val sampleRate: Int = 16_000,
    ) : InjectedSource()
}
