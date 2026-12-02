package com.pokec.overlay.vision

import java.nio.ByteBuffer

/**
 * libpokec_core.so 的 JNI 门面。
 *
 * 所有方法都是阻塞调用；必须在后台单线程 executor 中调用。
 */
object NativeVision {
    init {
        System.loadLibrary("pokec_core")
    }

    external fun nativeVersion(): String

    /**
     * @param dataDir      包含 Trigger/模式模板的目录：
     *                     1920×1080 用 Trigger.png / Trigger2.png / Mode*.png，
     *                     2688×1216 用 Trigger1.jpg / Trigger2.jpg / Mode*.jpg
     *                     （两套共用同一目录，native 按帧尺寸选择）
     * @param spriteRoot   包含 <ID>/Champions_<ID>_Sprite.png 的目录
     * @param baseMapEntries "folderId=baseId" 数组（形态归一）
     * @param excludedIds  Mega 形态 ID（不加载模板）
     * @param loadShiny    是否加载异色模板（我方队伍可能是异色，默认 true）
     * @return native handle；0 = 初始化失败
     */
    external fun nativeCreate(
        dataDir: String,
        spriteRoot: String,
        baseMapEntries: Array<String>,
        excludedIds: Array<String>,
        loadShiny: Boolean,
    ): Long

    external fun nativeStats(handle: Long): String

    /**
     * 轻量 Trigger 检测（带迟滞），不跑槽位识别。供悬浮窗周期自动检测使用。
     * 帧格式与 [nativeRecognizeFrame] 相同（RGBA_8888 DirectByteBuffer）。
     */
    external fun nativeCheckTrigger(
        handle: Long,
        buffer: ByteBuffer,
        rowStride: Int,
        pixelStride: Int,
        width: Int,
        height: Int,
    ): Boolean

    /**
     * 轻量 Trigger ROI 检测：仅传入裁剪后的 Trigger 区域 DirectByteBuffer，
     * 避免周期检测时复制整帧图像。
     */
    external fun nativeCheckTriggerRoi(
        handle: Long,
        roiBuffer: ByteBuffer,
        rowStride: Int,
        pixelStride: Int,
        roiWidth: Int,
        roiHeight: Int,
        fullWidth: Int,
        fullHeight: Int,
    ): Boolean

    external fun nativeDestroy(handle: Long)

    external fun nativeRecognizeFile(handle: Long, imagePath: String, enemyOnly: Boolean): String

    /**
     * 直接处理 MediaProjection 的 RGBA_8888 DirectByteBuffer。
     * 只读触发检测时 forceRecognize=false；识别阶段传 true。
     */
    external fun nativeRecognizeFrame(
        handle: Long,
        buffer: ByteBuffer,
        rowStride: Int,
        pixelStride: Int,
        width: Int,
        height: Int,
        enemyOnly: Boolean,
        forceRecognize: Boolean,
    ): String
}
