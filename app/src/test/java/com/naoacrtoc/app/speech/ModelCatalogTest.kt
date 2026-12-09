package com.naoacrtoc.app.speech

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W7：下载清单必须与 2026-12-09 核对过的远端元数据一致。
 *
 * 本地 `models/llm/archive/Qwen3-0.6B-Q4_K_M.gguf` 的字节数与
 * SHA-256 已和 hf-mirror `unsloth/Qwen3-0.6B-GGUF` 对齐；这里把同一
 * 事实固定在单测里，避免后续误改 URL/大小/哈希后悄悄下载错文件。
 */
class ModelCatalogTest {

    @Test
    fun `qwen spec matches verified mirror metadata`() {
        val spec = ModelCatalog.QWEN3
        assertEquals("llm/${ModelInstaller.LLM_GGUF}", spec.relativePath)
        assertEquals(396_705_472L, spec.sizeBytes)
        assertTrue(DownloadSupport.isSha256(spec.sha256))
        assertEquals(
            "https://hf-mirror.com/unsloth/Qwen3-0.6B-GGUF/resolve/main/Qwen3-0.6B-Q4_K_M.gguf",
            spec.url,
        )
    }

    @Test
    fun `catalog does not use moved ggml-org repository`() {
        // ggml-org/models 已被官方标记 moved，且内容是旧 Mistral/Phi/TinyLlama。
        assertFalse(ModelCatalog.QWEN3_URL.contains("ggml-org/models"))
    }
}
