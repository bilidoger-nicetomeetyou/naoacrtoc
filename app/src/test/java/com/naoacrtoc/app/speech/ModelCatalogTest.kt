package com.naoacrtoc.app.speech

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ADR-022：模型清单是 APK 内唯一允许的“模型元数据”，必须 fail closed：
 * 非 HTTPS、越界路径、坏 SHA-256、重复路径、空包都要拒绝。
 *
 * 第二个测试读取仓库里的真实 `assets/model-manifest.json`，把来源
 * （hf-mirror.com / ggml-org）与 base 包的关键文件钉住，防止后续
 * 误改 URL 或漏打包语音资产。
 */
class ModelCatalogTest {

    private val sha = "a".repeat(64)

    @Test
    fun `parses base pack and checks total`() {
        val packs = ModelCatalog.parse(
            """
            {
              "schema": 1,
              "packs": {
                "base": {
                  "files": [
                    {"path":"asr/model.onnx","url":"https://hf-mirror.com/a","sha256":"$sha","size":10},
                    {"path":"tts/model.onnx","url":"https://hf-mirror.com/b","sha256":"$sha","size":20}
                  ]
                }
              }
            }
            """.trimIndent(),
        )
        val base = packs.getValue(ModelCatalog.BASE_PACK)
        assertEquals(2, base.files.size)
        assertEquals(30L, base.totalBytes)
        assertEquals("asr/model.onnx", base.files[0].relativePath)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `rejects plain http`() {
        ModelCatalog.parse(
            """
            {"schema":1,"packs":{"base":{"files":[
              {"path":"a.bin","url":"http://hf-mirror.com/a","sha256":"$sha","size":1}
            ]}}}
            """.trimIndent(),
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun `rejects traversal path`() {
        ModelCatalog.parse(
            """
            {"schema":1,"packs":{"base":{"files":[
              {"path":"../escape.bin","url":"https://hf-mirror.com/a","sha256":"$sha","size":1}
            ]}}}
            """.trimIndent(),
        )
    }

    @Test
    fun `repository manifest has verified base and llm packs`() {
        val file = listOf(
            File("src/main/assets/model-manifest.json"),
            File("app/src/main/assets/model-manifest.json"),
        ).firstOrNull { it.isFile }
        assertTrue("model-manifest.json not found", file != null)

        val packs = ModelCatalog.parse(file!!.readText())
        val base = packs.getValue(ModelCatalog.BASE_PACK)
        val llm = packs.getValue(ModelCatalog.LLM_PACK)

        assertTrue(base.totalBytes > 400_000_000L)
        assertTrue(
            base.files.any { it.relativePath == "asr/sensevoice/model.int8.onnx" },
        )
        assertTrue(
            base.files.any {
                it.relativePath == "tts/kokoro-multi-lang-v1_1/espeak-ng-data/cmn_dict" &&
                    it.url.endsWith("/espeak-ng-data/cmn_dict")
            },
        )
        assertTrue(
            base.files.any {
                it.relativePath == "tts/kokoro-multi-lang-v1_1/dict/jieba.dict.utf8" &&
                    it.url.endsWith("/dict/jieba.dict.utf8")
            },
        )
        assertTrue(base.files.all { it.url.startsWith("https://hf-mirror.com/") })

        assertEquals(1, llm.files.size)
        assertEquals("llm/${ModelInstaller.LLM_GGUF}", llm.files[0].relativePath)
        assertTrue(llm.files[0].url.contains("ggml-org/Qwen3-0.6B-GGUF"))
    }
}
