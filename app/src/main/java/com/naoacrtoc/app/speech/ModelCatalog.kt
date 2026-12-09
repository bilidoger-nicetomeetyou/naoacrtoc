package com.naoacrtoc.app.speech

/**
 * W7：可选的模型下载目录（目前只有 Lite 用的 Qwen3-0.6B Q4_K_M）。
 *
 * 来源：hf-mirror.com 的 `unsloth/Qwen3-0.6B-GGUF`。2026-12-09 已核对
 * 远端 `X-Linked-Size=396705472`、`X-Linked-ETag=ac2d9771…` 与本地
 * `models/llm/archive/Qwen3-0.6B-Q4_K_M.gguf` 完全一致。
 *
 * 注意：`https://hf-mirror.com/ggml-org/models` 已被官方标记 moved，
 * 内容是旧 Mistral/Phi/TinyLlama，不是本应用模型；不要接那个地址。
 */
object ModelCatalog {
    const val QWEN3_NAME = ModelInstaller.LLM_GGUF

    const val QWEN3_URL =
        "https://hf-mirror.com/unsloth/Qwen3-0.6B-GGUF/resolve/main/Qwen3-0.6B-Q4_K_M.gguf"

    const val QWEN3_SHA256 =
        "ac2d97712095a558e31573f62f466a3f9d93990898b0ec79d7c974c1780d524a"

    val QWEN3 = ModelDownloader.Spec(
        relativePath = "llm/$QWEN3_NAME",
        url = QWEN3_URL,
        sha256 = QWEN3_SHA256,
        sizeBytes = ModelInstaller.LLM_BYTES,
    )
}
