package com.pokec.overlay.updater

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException

/**
 * 纯 Android Framework 的只读 APK ContentProvider（替代 AndroidX FileProvider），
 * 仅向系统包安装器暴露 `cacheDir/updates/` 下的 `.apk` 文件。
 */
class ApkFileProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun getType(uri: Uri): String = MIME_APK

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor {
        val file = resolveApkFile(uri)
        val cols = projection?.takeIf { it.isNotEmpty() }
            ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val cursor = MatrixCursor(cols, 1)
        val row = Array<Any?>(cols.size) { idx ->
            when (cols[idx]) {
                OpenableColumns.DISPLAY_NAME -> file.name
                OpenableColumns.SIZE -> file.length()
                else -> null
            }
        }
        cursor.addRow(row)
        return cursor
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") {
            throw SecurityException("仅支持只读访问 APK 更新文件")
        }
        val file = resolveApkFile(uri)
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? =
        throw UnsupportedOperationException("只读 Provider 不支持写入")

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = throw UnsupportedOperationException("只读 Provider 不支持更新")

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException("只读 Provider 不支持删除")

    private fun resolveApkFile(uri: Uri): File {
        val ctx = context ?: throw FileNotFoundException("Provider context 不可用")
        val segments = uri.pathSegments
        if (segments.size != 1) throw FileNotFoundException("无效的 APK URI")
        val name = segments[0]
        if (name.isBlank() ||
            name.contains('/') ||
            name.contains('\\') ||
            name.contains("..") ||
            !name.endsWith(".apk", ignoreCase = true)
        ) {
            throw FileNotFoundException("非法文件名")
        }
        val baseDir = updatesDir(ctx).canonicalFile
        val target = File(baseDir, name).canonicalFile
        val basePrefix = baseDir.path + File.separator
        if (!target.path.startsWith(basePrefix) || !target.isFile) {
            throw FileNotFoundException("更新包不存在")
        }
        return target
    }

    companion object {
        const val UPDATES_SUBDIR = "updates"
        private const val MIME_APK = "application/vnd.android.package-archive"

        fun updatesDir(context: Context): File = File(context.cacheDir, UPDATES_SUBDIR)

        fun authority(context: Context): String = "${context.packageName}.apkprovider"

        fun uriFor(context: Context, file: File): Uri = Uri.Builder()
            .scheme("content")
            .authority(authority(context))
            .appendPath(file.name)
            .build()
    }
}
