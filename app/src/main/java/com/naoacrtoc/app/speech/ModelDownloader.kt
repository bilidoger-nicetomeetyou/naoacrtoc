package com.naoacrtoc.app.speech

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import javax.net.ssl.SSLException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible

/**
 * 模型文件下载器（W6 骨架，W7 接入设置页；**仅用户主动点击时联网**）。
 *
 * 当前提供“单文件”能力：HTTPS、断点续传、大小校验、SHA-256、空间检查、
 * 临时文件 + 原子落位。模型清单见 [ModelCatalog]。
 *
 * 安全边界：
 * - 生产入口只接受 HTTPS；
 * - `relativePath` 必须落在 `root` 内，拒绝 `..` 与绝对路径；
 * - 目标已存在但哈希不符时**不覆盖**，返回失败，避免误删用户自选模型；
 * - 下载过程只写 `*.part`，校验通过后才改名为正式文件；
 * - 失败只保留有限类别代码与脱敏说明，不把绝对路径、服务器文案或异常
 *   原文写入状态/日志。
 *
 * 隐私：应用默认离线；只有用户在设置页主动点“下载大模型”时才会访问
 * [ModelCatalog.QWEN3_URL]，不上传任何本地内容。
 */
object ModelDownloader {
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 60_000
    private const val BUFFER_BYTES = 64 * 1024
    private const val PROGRESS_STEP_BYTES = 1024 * 1024

    /** 额外预留空间，避免下满后无法写临时文件/解压。 */
    internal const val SPACE_MARGIN_BYTES = 16L * 1024 * 1024

    /**
     * 有限失败类别：UI 按代码映射本地化提示，状态/日志只记录代码，
     * 避免把路径、服务器响应文案或异常堆栈原文扩散到界面与日志。
     */
    enum class FailureKind(val code: String) {
        INVALID_SPEC("invalid_spec"),
        HTTPS_REQUIRED("https_required"),
        PATH_REJECTED("path_rejected"),
        TARGET_EXISTS("target_exists"),
        STORAGE("storage"),
        INSUFFICIENT_SPACE("insufficient_space"),
        NETWORK("network"),
        HTTP("http"),
        PROTOCOL("protocol"),
        CHECKSUM("checksum"),
        INCOMPLETE("incomplete"),
        CANCELED("canceled"),
        IO("io"),
        MANIFEST("manifest"),
        UNKNOWN("unknown"),
        ;

        companion object {
            fun fromCode(code: String?): FailureKind =
                entries.firstOrNull { it.code == code } ?: UNKNOWN
        }
    }

    /** 一个待下载模型文件的完整描述；由后续 manifest 层生成。 */
    data class Spec(
        /** 相对模型根目录的路径，例如 `llm/Qwen3-0.6B-Q4_0.gguf`。 */
        val relativePath: String,
        /** 必须是 HTTPS；测试旁路见 [downloadBlocking]。 */
        val url: String,
        /** 小写/大写十六进制均可，长度必须为 64。 */
        val sha256: String,
        /** 精确字节数；用于空间检查、断点续传和大小校验。 */
        val sizeBytes: Long,
    )

    sealed class Outcome {
        data class AlreadyPresent(val file: File) : Outcome()
        data class Success(val file: File, val bytes: Long) : Outcome()
        data class Failed(
            val kind: FailureKind,
            /** 可安全展示/记录的短说明：不含绝对路径、异常原文或服务器文案。 */
            val reason: String,
            /** 仅供内部判断/测试；调用方不得把原始异常文本写入日志。 */
            val cause: Throwable? = null,
        ) : Outcome()
    }

    /**
     * 下载并校验一个模型文件。
     *
     * 失败时可安全重试：已写入的 `*.part` 会保留（校验失败除外），
     * 下一次调用会从断点继续。
     */
    suspend fun download(
        spec: Spec,
        root: File,
        onProgress: (downloaded: Long, total: Long) -> Unit = { _, _ -> },
    ): Outcome {
        if (!spec.url.startsWith("https://", ignoreCase = true)) {
            return Outcome.Failed(FailureKind.HTTPS_REQUIRED, "仅允许 HTTPS 下载")
        }
        return runInterruptible(Dispatchers.IO) {
            downloadBlocking(spec, root, onProgress, allowHttp = false)
        }
    }

    /**
     * 阻塞实现。
     *
     * [allowHttp] 仅供 JVM 单测连接本机 `HttpServer`；生产入口 [download]
     * 永远传 `false`，不会放宽 HTTPS 限制。
     */
    internal fun downloadBlocking(
        spec: Spec,
        root: File,
        onProgress: (downloaded: Long, total: Long) -> Unit = { _, _ -> },
        allowHttp: Boolean = false,
    ): Outcome {
        if (spec.sizeBytes <= 0) {
            return Outcome.Failed(FailureKind.INVALID_SPEC, "sizeBytes 必须大于 0")
        }
        if (!DownloadSupport.isSha256(spec.sha256)) {
            return Outcome.Failed(FailureKind.INVALID_SPEC, "SHA-256 格式无效")
        }

        val schemeOk = spec.url.startsWith("https://", ignoreCase = true) ||
            (allowHttp && spec.url.startsWith("http://127.0.0.1:", ignoreCase = true)) ||
            (allowHttp && spec.url.startsWith("http://localhost:", ignoreCase = true))
        if (!schemeOk) return Outcome.Failed(FailureKind.HTTPS_REQUIRED, "仅允许 HTTPS 下载")

        val target = DownloadSupport.resolveInside(root, spec.relativePath)
            ?: return Outcome.Failed(FailureKind.PATH_REJECTED, "相对路径越界")
        if (target.isFile) {
            if (DownloadSupport.sizeAndShaMatch(target, spec.sizeBytes, spec.sha256)) {
                return Outcome.AlreadyPresent(target)
            }
            return Outcome.Failed(
                FailureKind.TARGET_EXISTS,
                "目标文件已存在但校验不符，请先删除",
            )
        }

        val parent = target.parentFile
            ?: return Outcome.Failed(FailureKind.PATH_REJECTED, "无法解析目标目录")
        if (!parent.isDirectory && !parent.mkdirs()) {
            return Outcome.Failed(FailureKind.STORAGE, "无法创建模型目录")
        }

        val part = File(parent, "${target.name}.part")
        if (part.length() > spec.sizeBytes) part.delete()
        var existing = if (part.isFile) part.length() else 0L
        if (existing == spec.sizeBytes) {
            if (DownloadSupport.sizeAndShaMatch(part, spec.sizeBytes, spec.sha256)) {
                return promote(part, target, spec.sizeBytes)
            }
            part.delete()
            existing = 0L
        }

        val need = DownloadSupport.bytesNeeded(spec.sizeBytes, existing)
        val free = parent.usableSpace
        if (!DownloadSupport.hasEnoughSpace(free, need, SPACE_MARGIN_BYTES)) {
            val required = DownloadSupport.requiredBytes(need, SPACE_MARGIN_BYTES)
            return Outcome.Failed(
                FailureKind.INSUFFICIENT_SPACE,
                "空间不足：需要 ${DownloadSupport.mib(required)}，" +
                    "可用 ${DownloadSupport.mib(free)}",
            )
        }

        onProgress(existing, spec.sizeBytes)
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(spec.url).openConnection() as? HttpURLConnection)
                ?: return Outcome.Failed(FailureKind.INVALID_SPEC, "URL 不是 HTTP(S)")
            conn.instanceFollowRedirects = true
            conn.connectTimeout = CONNECT_TIMEOUT_MS
            conn.readTimeout = READ_TIMEOUT_MS
            conn.setRequestProperty("User-Agent", "naoacrtoc-model-downloader/1")
            if (existing > 0) conn.setRequestProperty("Range", "bytes=$existing-")

            val code = conn.responseCode
            val finalProtocol = conn.url.protocol
            if (finalProtocol != "https" && !(allowHttp && isLoopback(conn.url.host))) {
                return Outcome.Failed(
                    FailureKind.HTTPS_REQUIRED,
                    "重定向到非 HTTPS 地址，已拒绝",
                )
            }

            val start: Long = when (code) {
                200 -> {
                    // 服务器不支持 Range：丢弃旧临时文件，从头下载。
                    if (existing > 0) {
                        part.delete()
                        existing = 0L
                    }
                    0L
                }
                206 -> {
                    val startAt = DownloadSupport.contentRangeStart(conn.getHeaderField("Content-Range"))
                        ?: return Outcome.Failed(
                            FailureKind.PROTOCOL,
                            "206 响应缺少有效 Content-Range",
                        )
                    if (startAt != existing) {
                        return Outcome.Failed(FailureKind.PROTOCOL, "续传位置不一致")
                    }
                    startAt
                }
                416 -> return Outcome.Failed(FailureKind.HTTP, "服务器拒绝续传范围，请重试")
                else -> return Outcome.Failed(FailureKind.HTTP, "HTTP $code")
            }

            val contentLength = conn.contentLengthLong
            if (contentLength >= 0 && start + contentLength != spec.sizeBytes) {
                return Outcome.Failed(FailureKind.PROTOCOL, "文件大小不一致")
            }

            conn.inputStream.use { input ->
                FileOutputStream(part, start > 0).use { out ->
                    val buf = ByteArray(BUFFER_BYTES)
                    var downloaded = start
                    var lastReport = start
                    while (true) {
                        if (Thread.currentThread().isInterrupted) {
                            return Outcome.Failed(FailureKind.CANCELED, "下载已取消")
                        }
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        downloaded += n
                        if (downloaded - lastReport >= PROGRESS_STEP_BYTES ||
                            downloaded == spec.sizeBytes
                        ) {
                            onProgress(downloaded, spec.sizeBytes)
                            lastReport = downloaded
                        }
                    }
                    out.flush()
                    out.fd.sync()
                }
            }

            if (part.length() != spec.sizeBytes) {
                return Outcome.Failed(
                    FailureKind.INCOMPLETE,
                    "下载不完整，临时文件保留可续传",
                )
            }
            if (!DownloadSupport.sha256(part).equals(spec.sha256, ignoreCase = true)) {
                part.delete()
                return Outcome.Failed(
                    FailureKind.CHECKSUM,
                    "SHA-256 校验失败，临时文件已删除",
                )
            }
            onProgress(spec.sizeBytes, spec.sizeBytes)
            return promote(part, target, spec.sizeBytes)
        } catch (e: Throwable) {
            if (e is InterruptedException || Thread.currentThread().isInterrupted) {
                return Outcome.Failed(FailureKind.CANCELED, "下载已取消")
            }
            return Outcome.Failed(classifyException(e), "下载失败", e)
        } finally {
            conn?.disconnect()
        }
    }

    private fun classifyException(e: Throwable): FailureKind = when (e) {
        is SocketTimeoutException,
        is UnknownHostException,
        is ConnectException,
        is SocketException,
        is SSLException,
        -> FailureKind.NETWORK
        is IOException -> FailureKind.IO
        else -> FailureKind.UNKNOWN
    }

    private fun promote(part: File, target: File, bytes: Long): Outcome {
        if (part.renameTo(target)) return Outcome.Success(target, bytes)
        return try {
            Files.move(part.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            Outcome.Success(target, bytes)
        } catch (e: Throwable) {
            Outcome.Failed(FailureKind.IO, "临时文件落位失败", e)
        }
    }

    private fun isLoopback(host: String): Boolean =
        host == "127.0.0.1" || host == "localhost" || host == "::1"
}

/**
 * 下载器的纯逻辑/文件校验部分，独立出来便于 JVM 单测。
 */
internal object DownloadSupport {
    private val SHA256_RE = Regex("^[0-9a-fA-F]{64}$")
    private val CONTENT_RANGE_RE =
        Regex("""^bytes\s+(\d+)-\d+/(\d+|\*)$""", RegexOption.IGNORE_CASE)

    fun isSha256(value: String): Boolean = SHA256_RE.matches(value)

    /** 拒绝绝对路径、空段、`.`、`..`，并确认 canonical 路径仍在 root 内。 */
    fun resolveInside(root: File, relativePath: String): File? {
        val rel = relativePath.replace('\\', '/').trim()
        if (rel.isEmpty() || rel.startsWith('/')) return null
        val segments = rel.split('/')
        if (segments.any { it.isEmpty() || it == "." || it == ".." }) return null
        val rootCanonical = root.canonicalFile
        val target = File(rootCanonical, rel).canonicalFile
        return if (target.toPath().startsWith(rootCanonical.toPath())) target else null
    }

    fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    fun sizeAndShaMatch(file: File, size: Long, sha256: String): Boolean =
        file.isFile && file.length() == size && sha256(file).equals(sha256, ignoreCase = true)

    fun contentRangeStart(header: String?): Long? {
        val value = header?.trim() ?: return null
        val match = CONTENT_RANGE_RE.matchEntire(value) ?: return null
        return match.groupValues[1].toLongOrNull()
    }

    fun bytesNeeded(total: Long, existing: Long): Long = (total - existing).coerceAtLeast(0L)

    /** 需要字节 + 余量；饱和加法避免极大清单值溢出后误判空间充足。 */
    fun requiredBytes(needBytes: Long, marginBytes: Long): Long {
        if (needBytes <= 0L) return 0L
        if (marginBytes <= 0L) return needBytes
        return if (needBytes > Long.MAX_VALUE - marginBytes) {
            Long.MAX_VALUE
        } else {
            needBytes + marginBytes
        }
    }

    /**
     * 空间是否足够：`usableSpace` 返回 <= 0 视为未知，不误报空间不足；
     * 仅在已知可用空间小于所需 + 余量时返回 false。
     */
    fun hasEnoughSpace(
        freeBytes: Long,
        needBytes: Long,
        marginBytes: Long = ModelDownloader.SPACE_MARGIN_BYTES,
    ): Boolean {
        if (freeBytes <= 0L) return true
        val required = requiredBytes(needBytes, marginBytes)
        return required == 0L || freeBytes >= required
    }

    /**
     * 计算整包剩余需下载字节数（下载前空间预检）：
     * 已校验通过的目标文件计 0；有效 `.part` 只计未完成部分；
     * 其余（含损坏目标/超长或满尺寸待校验 `.part`）按完整大小计。
     */
    fun packBytesNeeded(root: File, files: List<ModelDownloader.Spec>): Long {
        var total = 0L
        for (spec in files) {
            val full = spec.sizeBytes.coerceAtLeast(0L)
            val target = resolveInside(root, spec.relativePath)
            val remaining = when {
                target == null -> full
                target.isFile && sizeAndShaMatch(target, spec.sizeBytes, spec.sha256) -> 0L
                else -> {
                    val part = target.parentFile?.let { File(it, "${target.name}.part") }
                    val existing = if (part != null && part.isFile &&
                        part.length() < spec.sizeBytes
                    ) {
                        part.length()
                    } else {
                        0L
                    }
                    bytesNeeded(full, existing)
                }
            }
            total = saturatingAdd(total, remaining)
        }
        return total
    }

    private fun saturatingAdd(a: Long, b: Long): Long {
        if (a <= 0L) return b.coerceAtLeast(0L)
        if (b <= 0L) return a
        return if (a > Long.MAX_VALUE - b) Long.MAX_VALUE else a + b
    }

    fun mib(bytes: Long): String = "%.1f MiB".format(bytes / 1048576.0)
}
