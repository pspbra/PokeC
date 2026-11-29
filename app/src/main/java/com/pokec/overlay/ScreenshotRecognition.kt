package com.pokec.overlay

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import com.pokec.overlay.data.PokedexRepository
import com.pokec.overlay.vision.NativeEngineHolder
import com.pokec.overlay.vision.RecognitionOutcome
import java.io.File
import java.io.FileOutputStream

/**
 * “打开截图并识别”的后台任务（阻塞式，调用方放到工作线程）。
 *
 * 流程：把 SAF 选中的图片复制到 cacheDir（native 只接受路径）→ 初始化识别核心
 * → `nativeRecognizeFile(enemyOnly=false)` 同时识别对方/我方 → 解析 JSON。
 *
 * 结果不再由独立 Activity 展示：由 [CaptureOverlayService] 接收后在悬浮面板
 * 显示（与 Windows 主页面一致，App 本体不出现结果页）。
 */
object ScreenshotRecognition {
    private const val TAG = "PokeC"

    data class Result(
        val displayName: String,
        val outcome: RecognitionOutcome,
        val pokedex: PokedexRepository,
        val dataDir: File,
    )

    /**
     * 识别指定 URI 的截图。可在任意后台线程调用；异常信息可直接展示给用户。
     * [onProgress] 在调用线程回调，调用方负责切回 UI 线程。
     */
    fun recognize(
        context: Context,
        uri: Uri,
        onProgress: ((String) -> Unit)? = null,
    ): Result {
        val appContext = context.applicationContext
        onProgress?.invoke(appContext.getString(R.string.screenshot_reading))
        val displayName = queryDisplayName(appContext, uri)
        val cached = copyToCache(appContext, uri)

        onProgress?.invoke(
            appContext.getString(
                if (NativeEngineHolder.isInitialized()) {
                    R.string.screenshot_preparing
                } else {
                    R.string.screenshot_preparing_first
                },
            ),
        )
        val info = NativeEngineHolder.ensureInitialized(appContext)

        onProgress?.invoke(
            appContext.getString(R.string.screenshot_recognizing, displayName),
        )
        val json = NativeEngineHolder.recognizeFile(cached.absolutePath, enemyOnly = false)
        val outcome = RecognitionOutcome.parse(json)
        if (!outcome.ok) {
            val message = outcome.error.orEmpty()
            throw IllegalStateException(
                if (message.contains("failed to read image")) {
                    appContext.getString(R.string.screenshot_bad_image)
                } else {
                    message.ifBlank { "native 返回失败" }
                },
            )
        }

        Log.i(TAG, "screenshot recognition done: $json")
        return Result(
            displayName = displayName,
            outcome = outcome,
            pokedex = info.pokedex,
            dataDir = info.dataDir,
        )
    }

    /**
     * SAF 的 content:// URI 只在授权期内可读；先复制到应用私有 cache，
     * native 之后只接触这个文件。旧文件会在下次选择时清理。
     */
    private fun copyToCache(context: Context, uri: Uri): File {
        val dir = File(context.cacheDir, "picked").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }

        val file = File(dir, "picked-${System.currentTimeMillis()}.png")
        context.contentResolver.openInputStream(uri)?.use { input ->
            FileOutputStream(file).use { output -> input.copyTo(output) }
        } ?: throw IllegalStateException(
            context.getString(R.string.screenshot_open_image_failed),
        )

        if (file.length() <= 0L) {
            file.delete()
            throw IllegalStateException(context.getString(R.string.screenshot_empty_image))
        }
        return file
    }

    private fun queryDisplayName(context: Context, uri: Uri): String {
        val name = runCatching {
            context.contentResolver
                .query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
        }.getOrNull()
        return name?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment ?: "所选截图"
    }
}
