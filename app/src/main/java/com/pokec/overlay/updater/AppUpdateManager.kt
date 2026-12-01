package com.pokec.overlay.updater

import android.content.Context
import android.util.Log
import com.pokec.overlay.BuildConfig
import java.io.File
import java.io.IOException

/**
 * 应用自身版本检查与 APK 下载管理器：
 * 通过 GitHub Releases 检查更新、下载 APK 到 `cacheDir/updates/`，由界面层触发安装。
 */
object AppUpdateManager {
    private const val TAG = "PokeC"

    data class CheckResult(
        val ok: Boolean,
        val currentVersion: String,
        val hasUpdate: Boolean = false,
        val release: GitHubReleaseClient.ReleaseInfo? = null,
        val apkAsset: GitHubReleaseClient.ReleaseAsset? = null,
        val error: String = "",
    )

    data class DownloadResult(
        val ok: Boolean,
        val apkFile: File? = null,
        val versionTag: String = "",
        val error: String = "",
    )

    data class State(
        val checking: Boolean = false,
        val downloading: Boolean = false,
        val progress: Int = 0,
        val max: Int = 0,
        val status: String = "",
        val checkFinishedAt: Long = 0L,
        val checkResult: CheckResult? = null,
        val downloadFinishedAt: Long = 0L,
        val downloadResult: DownloadResult? = null,
    )

    @Volatile
    private var checking = false

    @Volatile
    private var downloading = false

    @Volatile
    private var progress = 0

    @Volatile
    private var max = 0

    @Volatile
    private var status = ""

    @Volatile
    private var checkFinishedAt = 0L

    @Volatile
    private var checkResult: CheckResult? = null

    @Volatile
    private var downloadFinishedAt = 0L

    @Volatile
    private var downloadResult: DownloadResult? = null

    fun snapshot(): State = State(
        checking = checking,
        downloading = downloading,
        progress = progress,
        max = max,
        status = status,
        checkFinishedAt = checkFinishedAt,
        checkResult = checkResult,
        downloadFinishedAt = downloadFinishedAt,
        downloadResult = downloadResult,
    )

    /** 发起版本检查；若正在检查或下载返回 false。 */
    @Synchronized
    fun checkUpdate(): Boolean {
        if (checking || downloading) return false
        checking = true
        status = "正在检查 GitHub 最新版本…"
        Thread({
            val currentVersion = BuildConfig.VERSION_NAME
            val result = try {
                val releases = GitHubReleaseClient.fetchReleases()
                val pair = GitHubReleaseClient.findLatestAppRelease(releases)
                    ?: throw IOException("GitHub 暂无可用的 Release")
                val (release, apkAsset) = pair
                val tag = release.tagName.ifEmpty { release.name }
                val hasUpdate = tag.isNotEmpty() &&
                    GitHubReleaseClient.isNewerVersion(tag, currentVersion)
                CheckResult(
                    ok = true,
                    currentVersion = currentVersion,
                    hasUpdate = hasUpdate,
                    release = release,
                    apkAsset = apkAsset,
                )
            } catch (t: Throwable) {
                val msg = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
                Log.w(TAG, "检查应用更新失败: $msg", t)
                CheckResult(
                    ok = false,
                    currentVersion = currentVersion,
                    error = msg,
                )
            }

            checkResult = result
            checkFinishedAt = System.currentTimeMillis()
            if (!downloading) status = ""
            checking = false
        }, "PokeC-CheckUpdate").start()
        return true
    }

    /** 下载指定 Release 的 APK 资产；若正在下载返回 false。 */
    @Synchronized
    fun downloadApk(
        context: Context,
        release: GitHubReleaseClient.ReleaseInfo,
        asset: GitHubReleaseClient.ReleaseAsset,
    ): Boolean {
        if (downloading) return false
        downloading = true
        progress = 0
        max = 0
        val label = release.tagName.ifEmpty { release.name }
        status = "正在准备下载 ${asset.name}…"

        val appContext = context.applicationContext
        Thread({
            val updatesDir = ApkFileProvider.updatesDir(appContext).apply { mkdirs() }
            updatesDir.listFiles()?.forEach { old ->
                if (old.isFile &&
                    (old.name.endsWith(".apk", ignoreCase = true) || old.name.endsWith(".part"))
                ) {
                    old.delete()
                }
            }
            val safeName = asset.name.replace(Regex("[^A-Za-z0-9._-]"), "_")
                .let { if (it.endsWith(".apk", ignoreCase = true)) it else "$it.apk" }
            val destFile = File(updatesDir, safeName)

            val result = try {
                GitHubReleaseClient.downloadToFile(
                    url = asset.downloadUrl,
                    destFile = destFile,
                    onProgress = { downloaded, total ->
                        if (total > 0L) {
                            max = 100
                            progress = ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
                            status = "正在下载更新包（" +
                                "${GitHubReleaseClient.formatBytes(downloaded)} / " +
                                "${GitHubReleaseClient.formatBytes(total)}）…"
                        } else {
                            max = 0
                            progress = 0
                            status = "正在下载更新包（已下载 " +
                                "${GitHubReleaseClient.formatBytes(downloaded)}）…"
                        }
                    },
                )
                Log.i(TAG, "应用更新包下载完成: ${destFile.absolutePath}")
                DownloadResult(
                    ok = true,
                    apkFile = destFile,
                    versionTag = label,
                )
            } catch (t: Throwable) {
                destFile.delete()
                val msg = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
                Log.e(TAG, "应用更新包下载失败: $msg", t)
                DownloadResult(
                    ok = false,
                    versionTag = label,
                    error = msg,
                )
            }

            downloadResult = result
            downloadFinishedAt = System.currentTimeMillis()
            status = if (result.ok) "" else "下载更新包失败：${result.error}"
            downloading = false
        }, "PokeC-DownloadApk").start()
        return true
    }
}
