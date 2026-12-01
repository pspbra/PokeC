package com.pokec.overlay.updater

import android.content.Context
import android.util.Log
import com.pokec.overlay.CaptureState
import com.pokec.overlay.EngineBootstrap
import com.pokec.overlay.data.AssetDataInstaller
import java.io.File
import java.io.IOException

/**
 * 从 GitHub Release 下载数据包并导入的状态桥：
 * Activity 每 500 ms 轮询 [snapshot]，下载与解压都在后台线程运行，
 * Activity 重建或退到后台不会中断任务。
 */
object GitHubDataDownloadManager {
    private const val TAG = "PokeC"
    private const val TEMP_ZIP_NAME = "github-data-pack.zip"

    data class Result(
        val ok: Boolean,
        val summary: String,
        val entries: Int = 0,
        val spriteDirs: Int = 0,
    )

    data class State(
        val running: Boolean = false,
        val progress: Int = 0,
        val max: Int = 0,
        val status: String = "",
        val finishedAt: Long = 0L,
        val result: Result? = null,
    )

    @Volatile
    private var running = false

    @Volatile
    private var progress = 0

    @Volatile
    private var max = 0

    @Volatile
    private var status = ""

    @Volatile
    private var finishedAt = 0L

    @Volatile
    private var result: Result? = null

    fun snapshot(): State = State(running, progress, max, status, finishedAt, result)

    /** 启动下载并导入数据包；已有任务在运行时返回 false。 */
    @Synchronized
    fun start(context: Context): Boolean {
        if (running) return false
        running = true
        progress = 0
        max = 0
        status = "正在查询 GitHub Release…"
        finishedAt = 0L
        result = null

        val appContext = context.applicationContext
        Thread({
            val tempZip = File(appContext.cacheDir, TEMP_ZIP_NAME)
            var staged: AssetDataInstaller.StagedData? = null
            var unloaded = false
            val finalResult = try {
                val releases = GitHubReleaseClient.fetchReleases()
                val (release, asset) = GitHubReleaseClient.findLatestDataRelease(releases)
                    ?: throw IOException("GitHub Release 中未找到数据包 zip")

                val label = release.tagName.ifEmpty { release.name }
                status = "正在下载 ${asset.name}（$label）…"
                GitHubReleaseClient.downloadToFile(
                    url = asset.downloadUrl,
                    destFile = tempZip,
                    onProgress = { downloaded, total ->
                        if (total > 0L) {
                            max = 100
                            progress = ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
                            status = "正在下载 ${asset.name}（" +
                                "${GitHubReleaseClient.formatBytes(downloaded)} / " +
                                "${GitHubReleaseClient.formatBytes(total)}）…"
                        } else {
                            max = 0
                            progress = 0
                            status = "正在下载 ${asset.name}（已下载 " +
                                "${GitHubReleaseClient.formatBytes(downloaded)}）…"
                        }
                    },
                )

                // commitStaged 会整体替换数据目录，此时不能让识别核心持有旧路径。
                if (!CaptureState.serviceRunning) {
                    runCatching { EngineBootstrap.unload() }
                    unloaded = true
                }

                max = 0
                progress = 0
                status = "正在校验并解压 ${asset.name}…"
                staged = AssetDataInstaller.stageArchiveFile(
                    context = appContext,
                    zipFile = tempZip,
                    sourceMarker = "github:$label/${asset.name}",
                ) { done, total ->
                    if (total > 0) {
                        max = total
                        progress = done.coerceIn(0, total)
                        val percent = (done * 100 / total).coerceIn(0, 100)
                        status = "正在解压数据包… $percent%"
                    }
                }

                val validation = AssetDataInstaller.commitStaged(appContext, staged)
                staged = null
                val summary = "$label（${validation.entries} 条资料 / ${validation.spriteDirs} 个图库目录）"
                Log.i(TAG, "GitHub 数据包导入完成：$summary")
                Result(
                    ok = true,
                    summary = summary,
                    entries = validation.entries,
                    spriteDirs = validation.spriteDirs,
                )
            } catch (t: Throwable) {
                AssetDataInstaller.discardStaged(staged)
                val msg = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
                Log.e(TAG, "GitHub 数据包下载或导入失败: $msg", t)
                Result(ok = false, summary = msg)
            } finally {
                tempZip.delete()
            }

            status = if (finalResult.ok) {
                "GitHub 数据包已就绪：${finalResult.summary}"
            } else {
                "GitHub 下载失败：${finalResult.summary}"
            }
            result = finalResult
            finishedAt = System.currentTimeMillis()

            // 若卸过引擎，在 running = false 之前重新预热，避免 Activity 抢先预热或漏加载旧数据。
            if ((finalResult.ok || unloaded) &&
                !CaptureState.serviceRunning &&
                AssetDataInstaller.isDataReady(appContext)
            ) {
                runCatching { EngineBootstrap.reload(appContext) }
            }
            running = false
        }, "PokeC-GitHubData").start()
        return true
    }
}
