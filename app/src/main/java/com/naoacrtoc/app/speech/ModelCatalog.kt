package com.naoacrtoc.app.speech

import android.content.Context
import org.json.JSONObject

/**
 * 模型清单（ADR-022）：APK 只内置清单，不内置权重。
 *
 * `app/src/main/assets/model-manifest.json` 由
 * `tools/gen-model-manifest.py` 生成，列出每个运行时文件的：
 * - 落到 `filesDir/models/` 下的相对路径；
 * - hf-mirror.com 上的 HTTPS 地址；
 * - 精确字节数；
 * - SHA-256。
 *
 * 下载器逐文件校验后才落位；[ModelInstaller] 再写安装清单。清单本身
 * 是构建产物（可审阅的 JSON），不包含任何商业或用户数据。
 */
object ModelCatalog {
    const val ASSET_NAME = "model-manifest.json"
    const val BASE_PACK = "base"
    const val LLM_PACK = "llm"

    data class Pack(
        val id: String,
        val files: List<ModelDownloader.Spec>,
        val totalBytes: Long,
    )

    fun load(ctx: Context): Map<String, Pack> =
        ctx.assets.open(ASSET_NAME).bufferedReader(Charsets.UTF_8).use { parse(it.readText()) }

    fun pack(ctx: Context, id: String): Pack? = load(ctx)[id]

    /**
     * 解析并校验清单。纯函数，便于 JVM 单测；任何越界路径、非 HTTPS
     * 地址、非法 SHA-256、重复路径或空包都会让整份清单失败（fail closed）。
     */
    internal fun parse(json: String): Map<String, Pack> {
        val root = JSONObject(json)
        require(root.optInt("schema", 1) == 1) { "unsupported manifest schema" }
        val packs = root.getJSONObject("packs")
        val out = LinkedHashMap<String, Pack>()
        for (id in packs.keys()) {
            val obj = packs.getJSONObject(id)
            val arr = obj.getJSONArray("files")
            val files = ArrayList<ModelDownloader.Spec>(arr.length())
            var total = 0L
            for (i in 0 until arr.length()) {
                val f = arr.getJSONObject(i)
                val path = f.getString("path")
                val url = f.getString("url")
                val sha = f.getString("sha256")
                val size = f.getLong("size")
                require(path.isNotBlank()) { "$id[$i].path 为空" }
                require(DownloadSupport.resolveInside(java.io.File("."), path) != null) {
                    "$id[$i].path 越界：$path"
                }
                require(url.startsWith("https://", ignoreCase = true)) {
                    "$id[$i].url 必须是 HTTPS"
                }
                require(DownloadSupport.isSha256(sha)) { "$id[$i].sha256 格式无效" }
                require(size > 0) { "$id[$i].size 必须大于 0" }
                require(files.none { it.relativePath == path }) { "$id 路径重复：$path" }
                files += ModelDownloader.Spec(path, url, sha, size)
                total += size
            }
            require(files.isNotEmpty()) { "$id 没有任何文件" }
            out[id] = Pack(id, files, total)
        }
        require(out.containsKey(BASE_PACK)) { "清单缺少 base 包" }
        return out
    }
}
