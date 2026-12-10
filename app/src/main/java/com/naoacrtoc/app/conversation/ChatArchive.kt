package com.naoacrtoc.app.conversation

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import com.naoacrtoc.core.pipeline.Turn
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 对话历史导出（用户要求：保存文本到系统文件夹 Documents/naoacrtoc）。
 *
 * API 29+：走 MediaStore（RELATIVE_PATH=Documents/naoacrtoc），无需运行时权限；
 * API 26-28（本工程 minSdk=26）：直接写公共 Documents 目录，需 WRITE_EXTERNAL_STORAGE，
 * 调用方先查/请求权限（设置窗口里保存失败会给出 toast）。
 */
object ChatArchive {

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
     * 保存到 Documents/naoacrtoc/<name>。返回成功时的显示路径，失败抛异常。
     */
    fun saveText(context: Context, name: String, text: String): String {
        val rel = "Documents/naoacrtoc/$name"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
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
                out.write(text.toByteArray(Charsets.UTF_8)); out.flush()
            } ?: throw Exception("打开输出流失败")
            context.contentResolver.update(
                uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null,
            )
            return rel
        }

        // API 26-28 保守路径
        @Suppress("DEPRECATION")
        val base = File(Environment.getExternalStoragePublicDirectory(
            Environment.DIRECTORY_DOCUMENTS), "naoacrtoc")
        if (!base.isDirectory) base.mkdirs()
        val f = File(base, name)
        f.writeText(text, Charsets.UTF_8)
        return f.absolutePath
    }
}
