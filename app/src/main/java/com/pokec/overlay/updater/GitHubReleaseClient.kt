package com.pokec.overlay.updater

import com.pokec.overlay.BuildConfig
import org.json.JSONArray
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/**
 * GitHub Releases API 与附件下载客户端（纯 HttpURLConnection + org.json，零第三方依赖）。
 */
object GitHubReleaseClient {
    const val REPO_OWNER = "pspbra"
    const val REPO_NAME = "PokeC"
    const val RELEASES_API_URL = "https://api.github.com/repos/$REPO_OWNER/$REPO_NAME/releases?per_page=10"
    const val RELEASES_PAGE_URL = "https://github.com/$REPO_OWNER/$REPO_NAME/releases"

    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 20_000
    private const val DOWNLOAD_READ_TIMEOUT_MS = 30_000
    private const val MAX_REDIRECTS = 8
    private const val BUFFER_SIZE = 64 * 1024
    private const val PROGRESS_NOTIFY_INTERVAL_BYTES = 128 * 1024L

    data class ReleaseAsset(
        val name: String,
        val downloadUrl: String,
        val size: Long,
        val contentType: String,
    )

    data class ReleaseInfo(
        val tagName: String,
        val name: String,
        val body: String,
        val htmlUrl: String,
        val publishedAt: String,
        val prerelease: Boolean,
        val assets: List<ReleaseAsset>,
    )

    /**
     * 查询仓库的公开 Release 列表；跳过 draft，若有正式版则优先只返回正式版。
     */
    fun fetchReleases(): List<ReleaseInfo> {
        val url = URL(RELEASES_API_URL)
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", userAgent())
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
        }
        try {
            val code = conn.responseCode
            if (code == 403 && conn.getHeaderField("X-RateLimit-Remaining") == "0") {
                throw IOException("GitHub API 请求频率受限，请稍后再试或使用浏览器手动下载")
            }
            if (code == 404) {
                throw IOException("未找到 GitHub Release（仓库尚未公开发布）")
            }
            if (code != 200) {
                throw IOException("GitHub 请求失败（HTTP $code）")
            }
            val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val array = JSONArray(body)
            val all = ArrayList<ReleaseInfo>(array.length())
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                if (obj.optBoolean("draft", false)) continue
                val assetsArray = obj.optJSONArray("assets") ?: JSONArray()
                val assets = ArrayList<ReleaseAsset>(assetsArray.length())
                for (j in 0 until assetsArray.length()) {
                    val assetObj = assetsArray.optJSONObject(j) ?: continue
                    val assetName = assetObj.optString("name", "").trim()
                    val downloadUrl = assetObj.optString("browser_download_url", "").trim()
                    if (assetName.isEmpty() || downloadUrl.isEmpty()) continue
                    assets.add(
                        ReleaseAsset(
                            name = assetName,
                            downloadUrl = downloadUrl,
                            size = assetObj.optLong("size", -1L),
                            contentType = assetObj.optString("content_type", ""),
                        ),
                    )
                }
                all.add(
                    ReleaseInfo(
                        tagName = obj.optString("tag_name", "").trim(),
                        name = obj.optString("name", "").trim(),
                        body = obj.optString("body", "").trim(),
                        htmlUrl = obj.optString("html_url", "").trim().ifEmpty { RELEASES_PAGE_URL },
                        publishedAt = obj.optString("published_at", "").trim(),
                        prerelease = obj.optBoolean("prerelease", false),
                        assets = assets,
                    ),
                )
            }
            val stable = all.filterNot { it.prerelease }
            return stable.ifEmpty { all }
        } finally {
            conn.disconnect()
        }
    }

    /**
     * 找到第一个包含数据包 zip 资产的 Release（兼容 APK 与数据包分开发布在不同 Release 的情况）。
     */
    fun findLatestDataRelease(releases: List<ReleaseInfo>): Pair<ReleaseInfo, ReleaseAsset>? {
        for (release in releases) {
            val asset = findDataAsset(release.assets)
            if (asset != null) return release to asset
        }
        return null
    }

    fun findDataAsset(assets: List<ReleaseAsset>): ReleaseAsset? {
        val zips = assets.filter { it.name.lowercase(Locale.ROOT).endsWith(".zip") }
        if (zips.isEmpty()) return null
        val preferred = zips.firstOrNull { it.name.lowercase(Locale.ROOT).contains("data") }
        if (preferred != null) return preferred
        return zips.firstOrNull { asset ->
            val lower = asset.name.lowercase(Locale.ROOT)
            !lower.contains("win") &&
                !lower.contains("windows") &&
                !lower.contains("macos") &&
                !lower.contains("linux")
        }
    }

    /**
     * 获取最新一条 Release 及其 APK 资产（APK 可能为空，此时前端仍可提示更新并跳转浏览器）。
     */
    fun findLatestAppRelease(releases: List<ReleaseInfo>): Pair<ReleaseInfo, ReleaseAsset?>? {
        val latest = releases.firstOrNull() ?: return null
        return latest to findApkAsset(latest.assets)
    }

    fun findApkAsset(assets: List<ReleaseAsset>): ReleaseAsset? {
        val apks = assets.filter { it.name.lowercase(Locale.ROOT).endsWith(".apk") }
        if (apks.isEmpty()) return null

        fun score(asset: ReleaseAsset): Int {
            val lower = asset.name.lowercase(Locale.ROOT)
            val tier = when {
                !lower.contains("unsigned") && !lower.contains("debug") -> 0
                !lower.contains("unsigned") -> 2
                else -> 4
            }
            val archBonus = if (lower.contains("arm64")) 0 else 1
            return tier + archBonus
        }

        return apks.minByOrNull { score(it) }
    }

    /**
     * 下载文件到 [destFile]，先写入同目录 `.part` 临时文件再重命名，避免留下半截文件。
     * 手动跟随 301/302/303/307/308 重定向，确保跨域名跳转到 objects.githubusercontent.com 稳定。
     */
    fun downloadToFile(
        url: String,
        destFile: File,
        onProgress: ((downloaded: Long, total: Long) -> Unit)? = null,
        isCancelled: (() -> Boolean)? = null,
    ) {
        destFile.parentFile?.mkdirs()
        val partFile = File(destFile.parentFile, "${destFile.name}.part")
        partFile.delete()

        var currentUrl = URL(url)
        var conn: HttpURLConnection? = null
        try {
            var redirects = 0
            while (true) {
                if (isCancelled?.invoke() == true) {
                    throw IOException("下载已取消")
                }
                val connection = (currentUrl.openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = DOWNLOAD_READ_TIMEOUT_MS
                    instanceFollowRedirects = false
                    setRequestProperty("User-Agent", userAgent())
                }
                conn = connection
                val code = connection.responseCode
                if (code == HttpURLConnection.HTTP_MOVED_PERM ||
                    code == HttpURLConnection.HTTP_MOVED_TEMP ||
                    code == HttpURLConnection.HTTP_SEE_OTHER ||
                    code == 307 ||
                    code == 308
                ) {
                    val location = connection.getHeaderField("Location")?.trim().orEmpty()
                    connection.disconnect()
                    conn = null
                    if (location.isEmpty()) {
                        throw IOException("下载重定向缺少目标地址（HTTP $code）")
                    }
                    if (++redirects > MAX_REDIRECTS) {
                        throw IOException("下载重定向次数过多")
                    }
                    currentUrl = URL(currentUrl, location)
                    continue
                }
                if (code != HttpURLConnection.HTTP_OK) {
                    throw IOException("下载失败（HTTP $code）")
                }

                val total = connection.contentLengthLong
                onProgress?.invoke(0L, total)
                var downloaded = 0L
                var lastNotified = 0L
                val buffer = ByteArray(BUFFER_SIZE)
                connection.inputStream.use { input ->
                    FileOutputStream(partFile).use { output ->
                        while (true) {
                            if (isCancelled?.invoke() == true) {
                                throw IOException("下载已取消")
                            }
                            val read = input.read(buffer)
                            if (read < 0) break
                            if (read > 0) {
                                output.write(buffer, 0, read)
                                downloaded += read
                                if (downloaded - lastNotified >= PROGRESS_NOTIFY_INTERVAL_BYTES) {
                                    lastNotified = downloaded
                                    onProgress?.invoke(downloaded, total)
                                }
                            }
                        }
                        output.flush()
                    }
                }
                onProgress?.invoke(downloaded, total)
                break
            }

            if (destFile.exists() && !destFile.delete()) {
                throw IOException("无法覆盖旧文件：${destFile.name}")
            }
            if (!partFile.renameTo(destFile)) {
                throw IOException("无法保存下载文件：${destFile.name}")
            }
        } catch (t: Throwable) {
            partFile.delete()
            throw t
        } finally {
            conn?.disconnect()
        }
    }

    fun normalizeVersion(raw: String): String {
        val trimmed = raw.trim()
        return if (trimmed.startsWith("v", ignoreCase = true)) {
            trimmed.substring(1).trim()
        } else {
            trimmed
        }
    }

    /**
     * 比较两个语义化版本号；返回 >0 表示 a > b，0 表示相等，<0 表示 a < b。
     * 同主版本号时无预发布后缀高于带 `-beta`/`-rc` 等后缀的版本。
     */
    fun compareVersions(a: String, b: String): Int {
        val normA = normalizeVersion(a)
        val normB = normalizeVersion(b)
        val partsA = normA.split('-', limit = 2)
        val partsB = normB.split('-', limit = 2)
        val numsA = partsA[0].split('.').map { it.toIntOrNull() ?: 0 }
        val numsB = partsB[0].split('.').map { it.toIntOrNull() ?: 0 }
        val maxLen = maxOf(numsA.size, numsB.size)
        for (i in 0 until maxLen) {
            val va = numsA.getOrElse(i) { 0 }
            val vb = numsB.getOrElse(i) { 0 }
            if (va != vb) return va.compareTo(vb)
        }
        val preA = partsA.getOrNull(1).orEmpty()
        val preB = partsB.getOrNull(1).orEmpty()
        if (preA.isEmpty() && preB.isNotEmpty()) return 1
        if (preA.isNotEmpty() && preB.isEmpty()) return -1
        return preA.compareTo(preB, ignoreCase = true)
    }

    fun isNewerVersion(remoteTag: String, currentVersion: String): Boolean =
        compareVersions(remoteTag, currentVersion) > 0

    fun formatBytes(bytes: Long): String {
        if (bytes < 0L) return "未知大小"
        if (bytes < 1024L) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        return String.format(Locale.US, "%.1f MB", mb)
    }

    private fun userAgent(): String = "PokeC-Android/${BuildConfig.VERSION_NAME}"
}
