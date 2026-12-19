package com.naoacrtoc.core.util

import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.time.Instant

/** 本地未捕获异常标记的有限字段；不含任何异常消息、堆栈或线程/路径信息。 */
data class CrashMarker(
    val recordedAt: String,
    val errorCode: String,
)

/**
 * BO-067 C-3 本地未捕获异常最小标记存储。
 *
 * 隐私边界：
 * - 单文件位于应用私有 `filesDir/diagnostics/last-uncaught.txt`；
 * - 只写 schema、UTC ISO-8601 时间与 `LogPrivacy.errorCode` 脱敏异常简单类名；
 * - 不读取/保存 message、stack trace、cause、线程名、路径或任何用户文本；
 * - 不联网、不上传、不新增权限或依赖；
 * - 覆盖式保存最近一次，设置页可读可清；损坏或超限文件严格视为不可读。
 */
object CrashMarkerStore {
    const val SCHEMA_VERSION = 1
    const val FILE_NAME = "last-uncaught.txt"
    const val MAX_FILE_BYTES = 512L

    private const val DIR_NAME = "diagnostics"
    private val CODE_PATTERN = Regex("[A-Za-z0-9_]{1,48}")

    fun fileIn(filesDir: File): File = File(File(filesDir, DIR_NAME), FILE_NAME)

    fun exists(file: File): Boolean = runCatching { file.isFile }.getOrDefault(false)

    /**
     * 安装 Java/Kotlin 未捕获异常处理器。写入标记后必须继续委托原处理器，
     * 不吞异常；重复安装保持幂等。native 崩溃/ANR/进程被杀不经过此入口。
     */
    fun install(file: File) {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        if (previous is CrashMarkerHandler) return
        Thread.setDefaultUncaughtExceptionHandler(CrashMarkerHandler(file, previous))
    }

    fun record(file: File, throwable: Throwable, now: Instant = Instant.now()): Boolean =
        runCatching {
            val dir = file.parentFile ?: return false
            if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) return false
            val payload = buildString {
                append("schema=").append(SCHEMA_VERSION).append('\n')
                append("time=").append(now.toString()).append('\n')
                append("code=").append(LogPrivacy.errorCode(throwable)).append('\n')
            }.toByteArray(StandardCharsets.UTF_8)
            FileOutputStream(file, false).use { out ->
                out.write(payload)
                out.flush()
                runCatching { out.fd.sync() }
            }
            true
        }.getOrDefault(false)

    fun read(file: File): CrashMarker? = runCatching {
        if (!file.isFile || file.length() !in 1..MAX_FILE_BYTES) return null
        val lines = file.readText(StandardCharsets.UTF_8)
            .lineSequence()
            .filter { it.isNotEmpty() }
            .toList()
        if (lines.size != 3) return null
        val fields = LinkedHashMap<String, String>()
        for (line in lines) {
            val idx = line.indexOf('=')
            if (idx <= 0) return null
            val key = line.substring(0, idx)
            val value = line.substring(idx + 1)
            if (fields.put(key, value) != null) return null
        }
        if (fields.keys != setOf("schema", "time", "code")) return null
        if (fields["schema"] != SCHEMA_VERSION.toString()) return null
        val time = fields["time"] ?: return null
        if (Instant.parse(time).toString() != time) return null
        val code = fields["code"] ?: return null
        if (!CODE_PATTERN.matches(code)) return null
        CrashMarker(recordedAt = time, errorCode = code)
    }.getOrNull()

    fun clear(file: File): Boolean = runCatching {
        if (!file.exists()) return true
        if (!file.isFile) return false
        file.delete()
    }.getOrDefault(false)

    private class CrashMarkerHandler(
        private val file: File,
        private val previous: Thread.UncaughtExceptionHandler?,
    ) : Thread.UncaughtExceptionHandler {
        override fun uncaughtException(thread: Thread, error: Throwable) {
            record(file, error)
            if (previous != null && previous !== this) {
                previous.uncaughtException(thread, error)
            } else {
                Runtime.getRuntime().halt(10)
            }
        }
    }
}
