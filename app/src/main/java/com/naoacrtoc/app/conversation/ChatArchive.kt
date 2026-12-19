package com.naoacrtoc.app.conversation

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import com.naoacrtoc.core.pipeline.Turn
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 对话历史导出（用户主动保存纯文本）。
 *
 * API 29+：走 MediaStore（RELATIVE_PATH=Documents/naoacrtoc），无需运行时权限。
 * API 26-28：不写公共目录、不申请旧存储权限；由界面通过系统文件选择器
 * （ACTION_CREATE_DOCUMENT / SAF）取得 Uri，再用 [writeText] 写入。
 */
object ChatArchive {

    /** API 26-28 需通过系统文件选择器导出；API 29+ 直接走 MediaStore。 */
    fun usesSystemPicker(sdkInt: Int = Build.VERSION.SDK_INT): Boolean =
        sdkInt < Build.VERSION_CODES.Q

    /**
     * 对话历史 → 纯文本（含时间头、逐轮 user/pet）。
     *
     * 标签由调用方按当前界面语言传入，保证导出的正文不会在英文界面里
     * 残留硬编码中文；默认值为英文，便于非 Android 测试直接调用。
     */
    fun render(
        history: List<Turn>,
        title: String = "naoacrtoc chat history",
        exportedAtPrefix: String = "Exported at: ",
        userLabel: String = "Me",
        petLabel: String = "Pet",
    ): String {
        val sb = StringBuilder()
        sb.append(title).append('\n')
        sb.append(exportedAtPrefix)
            .append(SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date()))
            .append("\n\n")
        for (t in history) {
            sb.append(if (t.role == Turn.Role.USER) userLabel else petLabel).append(": ")
            sb.append(t.text.trim()).append('\n')
        }
        return sb.toString()
    }

    /**
     * 保存到 Documents/naoacrtoc/<name>（仅 API 29+）。返回成功时的显示路径，失败抛异常。
     */
    fun saveText(context: Context, name: String, text: String): String {
        check(!usesSystemPicker()) { "system file picker required below API 29" }
        val rel = "Documents/naoacrtoc/$name"
        val cv = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "Documents/naoacrtoc")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri: Uri? = context.contentResolver.insert(
            MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), cv,
        )
        checkNotNull(uri) { "MediaStore 创建失败（Documents/naoacrtoc）" }
        context.contentResolver.openOutputStream(uri)?.use { out ->
            writeUtf8(out, text)
        } ?: throw Exception("打开输出流失败")
        context.contentResolver.update(
            uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null,
        )
        return rel
    }

    /**
     * 写入系统文件选择器返回的 Uri（API 26-28 使用，无需存储权限）。
     */
    fun writeText(context: Context, uri: Uri, text: String) {
        context.contentResolver.openOutputStream(uri)?.use { out ->
            writeUtf8(out, text)
        } ?: throw Exception("打开输出流失败")
    }

    internal fun writeUtf8(out: OutputStream, text: String) {
        out.write(text.toByteArray(Charsets.UTF_8))
        out.flush()
    }
}
