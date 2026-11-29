package com.pokec.overlay

import java.lang.ref.WeakReference

/**
 * 悬浮窗服务的只读状态桥：Service 写入，Activity / 气泡读取。
 *
 * 刻意保持极简：没有 LiveData、Flow 或广播；MainActivity 用 500 ms 刷新循环
 * 读取。识别核心的加载状态由 [EngineBootstrap] 单独提供。
 */
object CaptureState {
    /** 屏幕捕获（MediaProjection）是否运行。 */
    @Volatile
    var running: Boolean = false
        internal set

    /** 悬浮窗服务是否存活（可能只有“显示截图识别结果”模式，未捕获屏幕）。 */
    @Volatile
    var serviceRunning: Boolean = false
        internal set

    @Volatile
    var overlayVisible: Boolean = false
        internal set

    @Volatile
    var frameWidth: Int = 0
        internal set

    @Volatile
    var frameHeight: Int = 0
        internal set

    @Volatile
    var frameCount: Long = 0L
        internal set

    @Volatile
    var lastError: String? = null
        internal set

    @Volatile
    private var serviceRef: WeakReference<CaptureOverlayService>? = null

    internal fun attach(service: CaptureOverlayService) {
        serviceRef = WeakReference(service)
    }

    internal fun detach(service: CaptureOverlayService) {
        if (serviceRef?.get() === service) {
            serviceRef = null
        }
    }

    internal fun markStopped() {
        running = false
        serviceRunning = false
        overlayVisible = false
    }

    /** 停止悬浮窗；Service 未运行时返回 false。可在任意线程调用。 */
    fun stopCapture(): Boolean {
        val service = serviceRef?.get() ?: return false
        service.stopFromUi()
        return true
    }
}
