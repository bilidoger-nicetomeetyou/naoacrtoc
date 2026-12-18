package com.naoacrtoc.app.speech

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption

/**
 * D-6/P-D5：显式清理当前模型包未完成的 `.part` 临时文件。
 *
 * 安全边界：
 * - 只处理清单内文件直接旁的 `"${target.name}.part"`；
 * - 路径经 [DownloadSupport.resolveInside] 校验，拒绝越界与绝对路径；
 * - 不跟随符号链接；符号链接、目录及其他非普通文件一律跳过；
 * - 不触碰正式目标文件、其他包 `.part`、安装清单、用户自选模型、设置或聊天；
 * - 仅返回有限计数，不携带路径或异常原文（调用方日志也只记录计数/状态）。
 */
internal object IncompleteDownloadCleaner {
    data class Outcome(
        val clearedFiles: Int = 0,
        val clearedBytes: Long = 0L,
        val skippedFiles: Int = 0,
        val failedFiles: Int = 0,
    )

    fun clearParts(root: File, files: List<ModelDownloader.Spec>): Outcome {
        val rootCanonical = try {
            root.canonicalFile
        } catch (_: IOException) {
            return Outcome()
        }
        if (!rootCanonical.isDirectory) return Outcome()

        var cleared = 0
        var bytes = 0L
        var skipped = 0
        var failed = 0
        val seen = HashSet<String>()

        for (spec in files) {
            val target = DownloadSupport.resolveInside(rootCanonical, spec.relativePath) ?: run {
                skipped++
                continue
            }
            val parent = target.parentFile ?: run {
                skipped++
                continue
            }
            val part = File(parent, "${target.name}.part")
            val partPath = part.toPath()
            if (!seen.add(partPath.toString())) continue

            if (Files.isSymbolicLink(partPath)) {
                skipped++
                continue
            }
            if (!Files.exists(partPath, LinkOption.NOFOLLOW_LINKS)) continue
            if (!Files.isRegularFile(partPath, LinkOption.NOFOLLOW_LINKS)) {
                skipped++
                continue
            }

            // 双保险：临时文件自身规范化后仍须位于 root 内。
            val partCanonical = try {
                part.canonicalFile
            } catch (_: IOException) {
                null
            }
            if (partCanonical == null ||
                !partCanonical.toPath().startsWith(rootCanonical.toPath())
            ) {
                skipped++
                continue
            }

            val length = part.length().coerceAtLeast(0L)
            val deleted = try {
                Files.deleteIfExists(partPath)
            } catch (_: IOException) {
                false
            } catch (_: SecurityException) {
                false
            }
            if (deleted) {
                cleared++
                bytes = if (bytes > Long.MAX_VALUE - length) Long.MAX_VALUE else bytes + length
            } else {
                failed++
            }
        }

        return Outcome(
            clearedFiles = cleared,
            clearedBytes = bytes,
            skippedFiles = skipped,
            failedFiles = failed,
        )
    }
}
