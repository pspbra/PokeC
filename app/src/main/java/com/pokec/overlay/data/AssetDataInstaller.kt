package com.pokec.overlay.data

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.util.Log
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

/**
 * 识别数据目录的管理者。
 *
 * 数据**不再内置在 APK 里**，用户必须自己提供一份，两条路径：
 *
 *  1. **打开数据包**：[stageArchive] 解压用户选的 zip 到临时目录并校验，
 *     [commitStaged] 整体替换数据目录（导入流程见 MainActivity）；
 *  2. **在线构建**：[com.pokec.overlay.updater.DataUpdater] 联网抓取精灵图与资料；
 *     耗时长，界面上会明确提示。
 *
 * 本对象不做任何联网操作。
 *
 * 识别模板（Trigger / 模式，共 8 个文件、约 170 KB）内嵌在 APK 的
 * `assets/templates/`：在线构建只产出 `data.json` 与 `Champions_Sprite/`，
 * 不产生这些模板，因此必须由安装包提供（见 [ensureTemplates]）。
 */
object AssetDataInstaller {
    private const val TAG = "PokeC"

    /** 数据来源标记。内容只用于界面展示/排错。 */
    private const val MARKER_NAME = "data.version"

    /** 识别模板的文件名，与 native 端 jni_bridge.cpp 读取的名字一一对应。 */
    private val TEMPLATE_FILES = listOf(
        "Trigger.png", "Trigger2.png",
        "ModeDouble.png", "ModeSingle.png",
        "Trigger1.jpg", "Trigger2.jpg",
        "ModeDouble.jpg", "ModeSingle.jpg",
    )

    /** 数据目录：`filesDir/pokec/data/`。 */
    fun dataDir(context: Context): File = File(File(context.filesDir, "pokec"), "data")

    private fun markerFile(context: Context): File =
        File(dataDir(context).parentFile ?: context.filesDir, MARKER_NAME)

    /** 精灵图库目录（native 识别与 SpriteLoader 都从这里读）。 */
    fun spriteRoot(context: Context): File = File(dataDir(context), "Champions_Sprite")

    /** 数据来源描述；从未写入过标记时返回空串。 */
    fun dataSource(context: Context): String =
        markerFile(context).takeIf { it.isFile }
            ?.let { runCatching { it.readText().trim() }.getOrNull() }
            .orEmpty()

    /** 在线构建成功后记录来源，供向导界面展示。 */
    fun markOnlineSource(context: Context) {
        runCatching { markerFile(context).writeText("online") }
    }

    /**
     * 数据是否完整可用：`data.json` 存在、精灵图目录存在、8 个模板齐全。
     *
     * 做的是**实质校验**而不是读版本标记：数据可能来自 zip 导入、在线构建或
     * 旧版残留，只有真正齐全才算就绪。
     */
    fun isDataReady(context: Context): Boolean = validateRoot(dataDir(context)).ok

    /**
     * 校验一个数据根目录；通过时返回摘要（`ok == true`），否则返回原因。
     *
     * 模板缺失不算失败：它们是 APK 内嵌资源，会在 [commitStaged] /
     * [ensureTemplates] / 引擎初始化时补齐，因此这里只在 [Validation.missingTemplates]
     * 里报告。
     */
    fun validateRoot(root: File): Validation {
        if (!File(root, "data.json").isFile) return Validation(false, "缺少 data.json")
        val sprites = File(root, "Champions_Sprite")
        if (!sprites.isDirectory) return Validation(false, "缺少 Champions_Sprite/ 目录")
        val spriteDirs = sprites.listFiles()?.count { it.isDirectory } ?: 0
        if (spriteDirs == 0) return Validation(false, "Champions_Sprite/ 为空")
        val missing = TEMPLATE_FILES.filterNot { File(root, it).isFile }
        // 模板缺失不算致命：内置资源会在提交时补齐，这里只用于展示。
        val entries = runCatching { PokedexRepository.load(File(root, "data.json")).entries.size }
            .getOrElse { t ->
                return Validation(false, "data.json 无法解析：${t.message ?: t.javaClass.simpleName}")
            }
        if (entries == 0) return Validation(false, "data.json 里没有任何宝可梦条目")
        return Validation(
            ok = true,
            reason = "",
            entries = entries,
            spriteDirs = spriteDirs,
            missingTemplates = missing,
        )
    }

    data class Validation(
        val ok: Boolean,
        val reason: String,
        val entries: Int = 0,
        val spriteDirs: Int = 0,
        val missingTemplates: List<String> = emptyList(),
    )

    /**
     * 把 APK 内嵌的识别模板补齐到数据目录；已存在且非空的文件不覆盖。
     * 只写模板，不碰 `data.json` 与精灵图。返回实际写入的文件数。
     * 必须在后台线程调用。
     */
    fun ensureTemplates(context: Context): Int {
        val dir = dataDir(context).apply { mkdirs() }
        var written = 0
        for (name in TEMPLATE_FILES) {
            val target = File(dir, name)
            if (target.isFile && target.length() > 0L) continue
            try {
                context.assets.open("templates/$name").use { input ->
                    target.parentFile?.mkdirs()
                    FileOutputStream(target).use { output -> input.copyTo(output) }
                }
                ++written
            } catch (t: Throwable) {
                // 单张失败不中断：native 侧缺模板时只影响对应分辨率方案。
                Log.e(TAG, "内置模板写入失败: $name", t)
            }
        }
        if (written > 0) Log.i(TAG, "已从 APK 内嵌资源写入 $written 个识别模板")
        return written
    }

    /**
     * 解压用户选择的 zip 到临时目录并校验，**不触碰**当前数据目录。
     *
     * zip 结构约定（开发者文档 §4.4）：
     * ```
     * data.json
     * Champions_Sprite/<ID>/Champions_<ID>[_s]_Sprite.png
     * Trigger.png / Trigger2.png / ModeDouble.png / ModeSingle.png            （可选）
     * Trigger1.jpg / Trigger2.jpg / ModeDouble.jpg / ModeSingle.jpg           （可选）
     * ```
     * 缺模板时由 [ensureTemplates] 用内置资源补齐。允许整个 zip 外面再套一层目录。
     *
     * 必须在后台线程调用；返回的 [StagedData] 需要交给 [commitStaged] 或
     * [discardStaged]，否则会一直占用缓存空间。
     *
     * @param onProgress (已解压文件数, 总条目数)
     */
    fun stageArchive(
        context: Context,
        uri: Uri,
        onProgress: ((done: Int, total: Int) -> Unit)? = null,
    ): StagedData {
        val resolver = context.contentResolver
        // 先清理上一次残留，再把新的解压结果放到一个带后缀的目录里：commitStaged
        // 会用 rename 把这个目录整体挪到数据目录，因此两者必须在同一分区（都在 cacheDir）。
        purgeStaging(context)
        val staging = File(context.cacheDir, STAGING_DIR).apply { mkdirs() }
        try {
            val total = countEntries(resolver, uri)
            onProgress?.invoke(0, total)
            extractArchive(resolver.openInputStream(uri), staging, total, onProgress)

            // 允许 zip 内套一层目录（如 PokeC-data/）。
            val root = stripSingleTopDirectory(staging)
            val validation = validateRoot(root)
            if (!validation.ok) throw ImportException(validation.reason)
            return StagedData(root, staging, validation, uri.lastPathSegment.orEmpty())
        } catch (t: Throwable) {
            staging.deleteRecursively()
            throw t
        }
    }

    /**
     * 解压本地 zip 文件（如从 GitHub Release 下载的数据包）到临时目录并校验，**不触碰**当前数据目录。
     *
     * 必须在后台线程调用；返回的 [StagedData] 需要交给 [commitStaged] 或 [discardStaged]。
     *
     * @param sourceMarker 写入 `data.version` 的来源标记（如 `github:v1.1/PokeC-data.zip`）
     * @param onProgress (已解压文件数, 总条目数)
     */
    fun stageArchiveFile(
        context: Context,
        zipFile: File,
        sourceMarker: String,
        onProgress: ((done: Int, total: Int) -> Unit)? = null,
    ): StagedData {
        if (!zipFile.isFile) throw ImportException("数据包文件不存在")
        purgeStaging(context)
        val staging = File(context.cacheDir, STAGING_DIR).apply { mkdirs() }
        try {
            val total = countZipFileEntries(zipFile)
            onProgress?.invoke(0, total)
            FileInputStream(zipFile).use { input ->
                extractArchive(input, staging, total, onProgress)
            }

            val root = stripSingleTopDirectory(staging)
            val validation = validateRoot(root)
            if (!validation.ok) throw ImportException(validation.reason)
            return StagedData(root, staging, validation, zipFile.name, sourceMarker)
        } catch (t: Throwable) {
            staging.deleteRecursively()
            throw t
        }
    }

    /**
     * 用已校验的临时目录整体替换当前数据目录，并补齐内置模板。
     *
     * 调用前必须确保识别核心已释放（`EngineBootstrap.unload()`），否则 native
     * 侧可能仍持有旧路径。替换失败时回滚，原数据不受影响。
     *
     * 从 filesDir 到 cacheDir 是跨目录，用复制（而不是 rename）落地，再删临时目录；
     * 失败时旧的备份目录仍会还原。
     */
    fun commitStaged(context: Context, staged: StagedData): Validation {
        val target = dataDir(context)
        val parent = target.parentFile ?: context.filesDir
        parent.mkdirs()
        val backup = File(parent, "data.old")
        backup.deleteRecursively()

        val hadData = target.exists()
        if (hadData && !target.renameTo(backup)) {
            throw ImportException("无法替换现有数据目录（可能仍被识别核心占用）")
        }
        try {
            if (!copyTree(staged.root, target)) {
                throw ImportException("写入数据目录失败（存储空间不足？）")
            }
        } catch (t: Throwable) {
            target.deleteRecursively()
            if (hadData && backup.exists()) backup.renameTo(target)
            throw ImportException(t.message ?: "写入数据目录失败")
        }
        backup.deleteRecursively()
        discardStaged(staged)

        val written = ensureTemplates(context)
        markerFile(context).writeText(staged.sourceMarker)
        Log.i(
            TAG,
            "数据包导入完成：${staged.validation.entries} 条资料 / " +
                "${staged.validation.spriteDirs} 个图库目录 / 补写模板 $written",
        )
        return validateRoot(target)
    }

    /** 放弃已解压的数据（用户取消，或提交前出错）。 */
    fun discardStaged(staged: StagedData?) {
        staged?.stagingRoot?.deleteRecursively()
    }

    /** 清理所有未提交的临时解压结果。 */
    fun purgeStaging(context: Context) {
        File(context.cacheDir, STAGING_DIR).deleteRecursively()
    }

    /** 递归复制目录；任一步失败返回 false（调用方据此回滚）。 */
    private fun copyTree(src: File, dst: File): Boolean {
        val children = src.listFiles() ?: return false
        if (!dst.exists() && !dst.mkdirs()) return false
        for (child in children) {
            val out = File(dst, child.name)
            if (child.isDirectory) {
                if (!copyTree(child, out)) return false
            } else {
                try {
                    child.inputStream().use { input ->
                        FileOutputStream(out).use { output -> input.copyTo(output, BUFFER_SIZE) }
                    }
                } catch (t: Throwable) {
                    Log.e(TAG, "复制失败: ${child.absolutePath}", t)
                    return false
                }
            }
        }
        return true
    }

    data class StagedData(
        /** 真正的数据根（若 zip 套了一层目录，这里是里层）。 */
        val root: File,
        /** 临时解压根目录，用于整体清理。 */
        val stagingRoot: File,
        val validation: Validation,
        val sourceName: String,
        val sourceMarker: String = "zip:$sourceName",
    )

    class ImportException(message: String) : Exception(message)

    /** zip 若只有一个顶层目录（如 `PokeC-data/`），以它为数据根。 */
    private fun stripSingleTopDirectory(dir: File): File {
        val children = dir.listFiles() ?: return dir
        if (children.size != 1) return dir
        val only = children[0]
        return if (only.isDirectory) only else dir
    }

    private fun extractArchive(
        stream: InputStream?,
        dest: File,
        total: Int,
        onProgress: ((done: Int, total: Int) -> Unit)?,
    ) {
        if (stream == null) throw ImportException("无法打开所选文件")
        val rootPath = dest.canonicalPath + File.separator
        var done = 0
        ZipInputStream(BufferedInputStream(stream, BUFFER_SIZE)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val name = entry.name
                // 防目录穿越：拒绝绝对路径与 .. 段。
                if (name.contains("..") || name.startsWith('/') || name.startsWith('\\')) {
                    zip.closeEntry()
                    continue
                }
                val outFile = File(dest, name).canonicalFile
                if (!outFile.path.startsWith(rootPath)) {
                    zip.closeEntry()
                    continue
                }
                if (entry.isDirectory) {
                    outFile.mkdirs()
                } else {
                    outFile.parentFile?.mkdirs()
                    FileOutputStream(outFile).use { output -> zip.copyTo(output, BUFFER_SIZE) }
                    ++done
                    if (done % 16 == 0 || done == total) onProgress?.invoke(done, total)
                }
                zip.closeEntry()
            }
        }
        if (done == 0) throw ImportException("数据包是空的")
        onProgress?.invoke(done, total)
    }

    private fun countZipFileEntries(zipFile: File): Int {
        return try {
            ZipFile(zipFile).use { zip ->
                var count = 0
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    if (!entries.nextElement().isDirectory) ++count
                }
                count
            }
        } catch (t: Throwable) {
            throw ImportException("下载的文件不是有效的 zip：${t.message ?: t.javaClass.simpleName}")
        }
    }

    private fun countEntries(resolver: ContentResolver, uri: Uri): Int {
        return try {
            resolver.openInputStream(uri)?.use { raw ->
                var count = 0
                ZipInputStream(BufferedInputStream(raw, BUFFER_SIZE)).use { zip ->
                    while (true) {
                        val entry = zip.nextEntry ?: break
                        if (!entry.isDirectory) ++count
                        zip.closeEntry()
                    }
                }
                count
            } ?: throw ImportException("无法打开所选文件")
        } catch (e: ImportException) {
            throw e
        } catch (t: Throwable) {
            throw ImportException("所选文件不是有效的 zip：${t.message ?: t.javaClass.simpleName}")
        }
    }

    private const val BUFFER_SIZE = 64 * 1024

    /** 临时解压目录名（位于 cacheDir 下）。 */
    private const val STAGING_DIR = "data-import"
}
