package com.pokec.overlay.vision

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.pokec.overlay.R
import com.pokec.overlay.data.AssetDataInstaller
import com.pokec.overlay.data.PokedexRepository
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.locks.ReentrantReadWriteLock

/**
 * 全局唯一的 native 识别引擎。
 *
 * 初始化会读取 data.json、解压精灵图库并生成普通+异色模板矩阵（含对方/我方
 * 两套槽位矩阵），耗时可达数十秒、内存占用也明显高于只加载普通模板；只能在
 * 后台线程调用。初始化完成后所有识别共用一个 handle（内部串行）。
 */
object NativeEngineHolder {
    private const val TAG = "PokeC"

    data class Info(
        val handle: Long,
        val dataDir: File,
        val pokemonCount: Int,
        val baseMapSize: Int,
        val megaCount: Int,
        val statsJson: String,
        val initMs: Long,
        val pokedex: PokedexRepository,
    )

    private val lock = Any()

    /**
     * 保护 native handle 的调用与销毁：识别/Trigger 检测持有读锁，[release]
     * 持有写锁。数据更新前后会释放/重建引擎，避免识别线程仍在 native 内部时
     * 销毁 handle。
     */
    private val usageLock = ReentrantReadWriteLock()

    @Volatile
    private var info: Info? = null

    /** 引擎是否已初始化（首次初始化需要 30–60 秒，UI 据此提示用户）。 */
    fun isInitialized(): Boolean = info != null

    /** 已就绪的引擎信息；未初始化时为 null。 */
    fun currentInfo(): Info? = info

    /**
     * @param includeShiny 是否加载异色模板。真机左侧我方队伍可能是异色，
     * 默认加载（内存/首次加载时间会高于只加载普通模板）。
     */
    fun ensureInitialized(context: Context, includeShiny: Boolean = true): Info {
        return synchronized(lock) {
        info?.let { return it }

        val started = SystemClock.elapsedRealtime()
        // 数据由用户导入或在线构建；这里只校验，不再自动解压任何东西。
        if (!AssetDataInstaller.isDataReady(context)) {
            throw IllegalStateException(context.getString(R.string.engine_data_missing))
        }
        AssetDataInstaller.ensureTemplates(context)
        val dataDir = AssetDataInstaller.dataDir(context)
        Log.i(TAG, "data ready at ${dataDir.absolutePath}, parsing data.json")

        val dex = PokedexRepository.load(File(dataDir, "data.json"))
        val baseMap = dex.baseIdMap
        val excluded = dex.megaFormIds
        Log.i(
            TAG,
            "pokedex loaded: entries=${dex.entries.size}, baseMap=${baseMap.size}, mega=${excluded.size}",
        )

        val handle = try {
            NativeVision.nativeCreate(
                dataDir.absolutePath,
                File(dataDir, "Champions_Sprite").absolutePath,
                baseMap.map { "${it.key}=${it.value}" }.toTypedArray(),
                excluded.toTypedArray(),
                includeShiny,
            )
        } catch (t: Throwable) {
            throw IllegalStateException(
                "加载 libpokec_core.so 失败：${t.message ?: t.javaClass.simpleName}。" +
                    "请确认设备为 arm64-v8a 且 APK 包含 native 库。",
                t,
            )
        }

        if (handle == 0L) {
            throw IllegalStateException(
                "nativeCreate 返回 0：精灵模板或 Trigger 模板加载失败。请查看 logcat 中 PokeC-Native 的输出。",
            )
        }

        val stats = NativeVision.nativeStats(handle)
        val result = Info(
            handle = handle,
            dataDir = dataDir,
            pokemonCount = dex.entries.size,
            baseMapSize = baseMap.size,
            megaCount = excluded.size,
            statsJson = stats,
            initMs = SystemClock.elapsedRealtime() - started,
            pokedex = dex,
        )
        info = result
        Log.i(TAG, "native ready: $stats, initMs=${result.initMs}")
        result
        }
    }

    /**
     * 轻量 Trigger 检测：只做颜色门控 + 模板匹配（含迟滞），不做槽位识别。
     * 用于悬浮窗的周期自动检测。
     */
    fun checkTrigger(
        buffer: ByteBuffer,
        rowStride: Int,
        pixelStride: Int,
        width: Int,
        height: Int,
    ): Boolean {
        usageLock.readLock().lock()
        try {
            val current = info ?: return false
            return NativeVision.nativeCheckTrigger(
                current.handle,
                buffer,
                rowStride,
                pixelStride,
                width,
                height,
            )
        } finally {
            usageLock.readLock().unlock()
        }
    }

    /**
     * 轻量 Trigger ROI 检测：仅传递 Trigger 区域像素，避免周期轮询复制整帧。
     */
    fun checkTriggerRoi(
        roiBuffer: ByteBuffer,
        rowStride: Int,
        pixelStride: Int,
        roiWidth: Int,
        roiHeight: Int,
        fullWidth: Int,
        fullHeight: Int,
    ): Boolean {
        usageLock.readLock().lock()
        try {
            val current = info ?: return false
            return NativeVision.nativeCheckTriggerRoi(
                current.handle,
                roiBuffer,
                rowStride,
                pixelStride,
                roiWidth,
                roiHeight,
                fullWidth,
                fullHeight,
            )
        } finally {
            usageLock.readLock().unlock()
        }
    }

    /** 截图识别：默认同时识别对方与我方（悬浮面板支持切换队伍）。 */
    fun recognizeFile(path: String, enemyOnly: Boolean = false): String {
        usageLock.readLock().lock()
        try {
            val current = info ?: error("native engine not initialized")
            return NativeVision.nativeRecognizeFile(current.handle, path, enemyOnly)
        } finally {
            usageLock.readLock().unlock()
        }
    }

    /** MediaProjection 帧识别（RGBA_8888 DirectByteBuffer）。 */
    fun recognizeFrame(
        buffer: ByteBuffer,
        rowStride: Int,
        pixelStride: Int,
        width: Int,
        height: Int,
        enemyOnly: Boolean,
        forceRecognize: Boolean,
    ): String {
        usageLock.readLock().lock()
        try {
            val current = info ?: error("native engine not initialized")
            return NativeVision.nativeRecognizeFrame(
                current.handle,
                buffer,
                rowStride,
                pixelStride,
                width,
                height,
                enemyOnly,
                forceRecognize,
            )
        } finally {
            usageLock.readLock().unlock()
        }
    }

    fun stats(handle: Long): String = NativeVision.nativeStats(handle)

    fun version(): String = NativeVision.nativeVersion()

    fun release() {
        usageLock.writeLock().lock()
        try {
            synchronized(lock) {
                info?.let {
                    NativeVision.nativeDestroy(it.handle)
                    Log.i(TAG, "native engine released")
                }
                info = null
            }
        } finally {
            usageLock.writeLock().unlock()
        }
    }
}
