package com.pokec.overlay

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.drawable.Icon
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import android.util.DisplayMetrics
import android.util.Log
import android.view.Gravity
import android.view.WindowManager
import android.widget.Toast
import com.pokec.overlay.data.AssetDataInstaller
import com.pokec.overlay.data.PokedexRepository
import com.pokec.overlay.ui.SpriteLoader
import com.pokec.overlay.vision.NativeEngineHolder
import com.pokec.overlay.vision.RecognitionOutcome
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 前台服务：持有 MediaProjection / VirtualDisplay / ImageReader / 悬浮气泡与队伍面板。
 *
 * 两种运行模式：
 *  - 屏幕捕获模式（ACTION_START）：气泡 + 点击气泡识别，同时识别对方/我方；
 *  - 仅显示模式（ACTION_SHOW_SCREENSHOT）：没有 MediaProjection 也能打开悬浮窗，
 *    在面板里展示“打开截图并识别”的结果。结果界面只存在于悬浮窗，App 本体
 *    不再打开六卡页面。
 *
 * 交互：
 *  - 点击气泡打开整屏六卡面板（显示最近一次结果，不触发识别）；
 *  - 只有“选择截图”或画面出现 Trigger 时才自动识别；
 *  - 面板右上角只有“我方/对方”和“收起”两个半透明按钮；
 *  - 卡片可查看常见配置、切换 mega；
 *  - 长按气泡或通知“停止”结束服务。
 *
 * 不保存任何截图；所有像素只用于本机识别。
 */
class CaptureOverlayService : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var frameThread: HandlerThread
    private lateinit var frameHandler: Handler

    private lateinit var recognizerThread: HandlerThread
    private lateinit var recognizerHandler: Handler

    @Volatile
    private var projection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null

    private var windowManager: WindowManager? = null
    private var bubbleView: OverlayBubble? = null
    private var bubbleParams: WindowManager.LayoutParams? = null
    private var panel: OverlayPanel? = null

    @Volatile
    private var panelOpen = false

    private val receivedFrames = AtomicLong(0L)

    /** 自动 Trigger 全量识别进行中。 */
    private val recognitionBusy = AtomicBoolean(false)
    private val screenshotBusy = AtomicBoolean(false)

    /** 周期 Trigger 检测进行中（含检测到 Trigger 后的全量识别）。 */
    private val autoCheckBusy = AtomicBoolean(false)

    /** false = 当前这轮 Trigger 已经识别过，等它消失后再重新布防。 */
    @Volatile
    private var autoArmed = true

    @Volatile
    private var lastAutoCheckMs = 0L

    /** 复用一帧的 DirectByteBuffer；帧线程写入、销毁时释放。 */
    @Volatile
    private var recognitionBuffer: ByteBuffer? = null

    private var lastOutcome: RecognitionOutcome? = null
    private var lastPokedex: PokedexRepository? = null
    private var spriteLoader: SpriteLoader? = null
    private var displayMyTeam = false

    private var currentWidth = 0
    private var currentHeight = 0

    @Volatile
    private var stopping = false
    private var foregroundType: Int? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        CaptureState.attach(this)
        CaptureState.serviceRunning = true

        frameThread = HandlerThread("PokeC-FrameReader").also { it.start() }
        frameHandler = Handler(frameThread.looper)
        recognizerThread = HandlerThread(
            "PokeC-Recognizer",
            Process.THREAD_PRIORITY_BACKGROUND,
        ).also { it.start() }
        recognizerHandler = Handler(recognizerThread.looper)
        windowManager = getSystemService(WindowManager::class.java)

        // 自动 Trigger 检测需要模板与数据就绪；即使主界面已销毁也在后台继续预热。
        // 数据缺失时不预热（init 必然失败），由主界面提示用户导入数据包。
        if (!NativeEngineHolder.isInitialized() && AssetDataInstaller.isDataReady(this)) {
            EngineBootstrap.start(this)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                stopping = false
                ensureForeground(
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
                    getString(R.string.notification_text_idle),
                )
                if (foregroundType == null) return START_NOT_STICKY
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val resultData = resultData(intent)
                if (resultCode == Activity.RESULT_OK && resultData != null) {
                    startProjection(resultCode, resultData)
                } else {
                    CaptureState.lastError = getString(R.string.toast_projection_denied)
                    stopCapture(getString(R.string.toast_projection_denied))
                }
            }

            ACTION_SHOW_SCREENSHOT -> {
                stopping = false
                ensureForegroundForScreenshot()
                if (foregroundType == null) return START_NOT_STICKY
                val uri = intentParcelableUri(intent)
                if (uri == null) {
                    toast(getString(R.string.screenshot_open_image_failed))
                    stopCapture(null)
                } else {
                    showScreenshot(uri)
                }
            }

            ACTION_STOP -> stopCapture(getString(R.string.toast_projection_stopped))
            else -> stopCapture(null)
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (stopping) return
        // 旋转/折叠后重建 VirtualDisplay，并让仅显示模式的悬浮面板也重新铺满。
        // 尺寸未变化时 setupVirtualDisplay 会直接返回。
        mainHandler.post {
            if (stopping) return@post
            panel?.dismissDialogs()
            if (projection != null) {
                try {
                    setupVirtualDisplay()
                } catch (t: Throwable) {
                    Log.e(TAG, "重建 VirtualDisplay 失败", t)
                    CaptureState.lastError = t.message ?: t.javaClass.simpleName
                }
            }
            refreshPanelLayout()
        }
    }

    override fun onDestroy() {
        if (!stopping) {
            stopping = true
            releaseCapture()
        }
        clearResults()
        mainHandler.removeCallbacksAndMessages(null)
        frameThread.quitSafely()
        recognizerThread.quitSafely()
        recognitionBuffer = null
        screenshotBusy.set(false)
        autoCheckBusy.set(false)
        recognitionBusy.set(false)
        foregroundType = null
        CaptureState.detach(this)
        CaptureState.markStopped()
        super.onDestroy()
    }

    fun stopFromUi() {
        stopCapture(getString(R.string.toast_projection_stopped))
    }

    // ------------------------------------------------------------------
    // Foreground / 通知
    // ------------------------------------------------------------------

    private fun createNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.notification_channel_desc)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    /**
     * 仅显示模式的前台服务类型。Android 14+ 必须声明 specialUse；更早版本
     * 使用 0（无类型），由 manifest 的 foregroundServiceType 兜底。
     */
    private fun overlayOnlyForegroundType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }

    private fun ensureForegroundForScreenshot() {
        if (foregroundType == null) {
            ensureForeground(
                overlayOnlyForegroundType(),
                getString(R.string.notification_text_recognizing_screenshot),
            )
        } else {
            updateNotification(getString(R.string.notification_text_recognizing_screenshot))
        }
    }

    private fun ensureForeground(type: Int, text: String) {
        if (foregroundType == type) {
            updateNotification(text)
            return
        }
        val notification = buildNotification(text)
        try {
            startForeground(NOTIF_ID, notification, type)
            foregroundType = type
        } catch (t: Throwable) {
            Log.e(TAG, "startForeground 失败 (type=$type)", t)
            foregroundType = null
            CaptureState.lastError = t.message ?: t.javaClass.simpleName
            toast(getString(R.string.toast_service_start_failed, CaptureState.lastError ?: ""))
            stopSelf()
        }
    }

    private fun updateNotification(text: String) {
        if (stopping) return
        try {
            getSystemService(NotificationManager::class.java)
                .notify(NOTIF_ID, buildNotification(text))
        } catch (t: Throwable) {
            Log.w(TAG, "更新通知失败", t)
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            REQUEST_OPEN,
            Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = PendingIntent.getService(
            this,
            REQUEST_STOP,
            Intent(this, CaptureOverlayService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val smallIcon = Icon.createWithResource(this, R.drawable.ic_stat_pokec)

        val builder = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_pokec)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(text)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .addAction(
                Notification.Action.Builder(
                    smallIcon,
                    getString(R.string.notification_action_stop),
                    stopIntent,
                ).build(),
            )

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }
        return builder.build()
    }

    // ------------------------------------------------------------------
    // MediaProjection
    // ------------------------------------------------------------------

    private fun startProjection(resultCode: Int, resultData: Intent) {
        try {
            releaseCapture()
            stopping = false

            val manager = getSystemService(MediaProjectionManager::class.java)
            val newProjection = manager.getMediaProjection(resultCode, resultData)
                ?: throw IllegalStateException("getMediaProjection() 返回 null")

            projection = newProjection
            val callback = object : MediaProjection.Callback() {
                override fun onStop() {
                    Log.i(TAG, "MediaProjection.onStop")
                    if (!stopping) {
                        CaptureState.lastError = "屏幕共享被系统停止，请重新开始"
                        stopCapture(null)
                    }
                }
            }
            projectionCallback = callback
            newProjection.registerCallback(callback, mainHandler)

            setupVirtualDisplay()

            CaptureState.running = true
            CaptureState.overlayVisible = false
            CaptureState.lastError = null
            CaptureState.frameCount = 0L
            receivedFrames.set(0L)
            recognitionBusy.set(false)
            autoCheckBusy.set(false)
            autoArmed = true
            lastAutoCheckMs = 0L
            panelOpen = false

            showBubble()
            updateNotification(getString(R.string.notification_text_idle))
            toast(getString(R.string.toast_projection_started))
        } catch (t: Throwable) {
            Log.e(TAG, "启动屏幕捕获失败", t)
            CaptureState.lastError = t.message ?: t.javaClass.simpleName
            stopCapture(getString(R.string.toast_service_start_failed, CaptureState.lastError))
        }
    }

    private fun setupVirtualDisplay() {
        val activeProjection = projection ?: return
        val display = getSystemService(DisplayManager::class.java)
            .getDisplay(android.view.Display.DEFAULT_DISPLAY) ?: return

        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        display.getRealMetrics(metrics)

        if (virtualDisplay != null &&
            metrics.widthPixels == currentWidth &&
            metrics.heightPixels == currentHeight
        ) {
            return
        }

        releaseVirtualDisplay()

        val width = metrics.widthPixels
        val height = metrics.heightPixels
        val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        reader.setOnImageAvailableListener({ r -> onImageAvailable(r) }, frameHandler)
        imageReader = reader

        virtualDisplay = activeProjection.createVirtualDisplay(
            "PokeC-Capture",
            width,
            height,
            metrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            frameHandler,
        )

        currentWidth = width
        currentHeight = height
        CaptureState.frameWidth = width
        CaptureState.frameHeight = height
        Log.i(TAG, "VirtualDisplay ${width}x$height @${metrics.densityDpi}dpi")
    }

    private fun onImageAvailable(reader: ImageReader) {
        val image = try {
            reader.acquireLatestImage()
        } catch (t: Throwable) {
            Log.w(TAG, "acquireLatestImage 失败", t)
            null
        } ?: return

        try {
            CaptureState.frameCount = receivedFrames.incrementAndGet()
            CaptureState.frameWidth = image.width
            CaptureState.frameHeight = image.height

            // 周期 Trigger 检测：复制这一帧后交给识别线程，不阻塞 ImageReader。
            maybeScheduleAutoCheck(image)
        } catch (t: Throwable) {
            Log.e(TAG, "处理帧失败", t)
            CaptureState.lastError = t.message ?: t.javaClass.simpleName
        } finally {
            image.close()
        }
    }

    /**
     * 只在“面板关闭 + 无截图/识别任务”时做周期 Trigger 检测。气泡位于左上角，
     * 不覆盖 Trigger/槽位 ROI，因此无需隐藏气泡取帧。
     */
    private fun maybeScheduleAutoCheck(image: Image) {
        if (projection == null || stopping || panelOpen) return
        if (recognitionBusy.get() || screenshotBusy.get() || autoCheckBusy.get()) return
        // 模板未就绪时不占用识别线程/阻塞截图任务；由 EngineBootstrap 负责预热。
        if (!NativeEngineHolder.isInitialized()) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastAutoCheckMs < AUTO_CHECK_INTERVAL_MS) return

        val frame = try {
            copyFrame(image)
        } catch (t: Throwable) {
            Log.e(TAG, "复制 Trigger 检测帧失败", t)
            null
        } ?: return

        lastAutoCheckMs = now
        autoCheckBusy.set(true)
        recognizerHandler.post { runAutoTriggerCheck(frame) }
    }

    // ------------------------------------------------------------------
    // 悬浮面板
    // ------------------------------------------------------------------

    /**
     * 气泡点击：只打开面板显示最近一次结果，不触发识别。
     * 识别只由“选择截图”或画面出现 Trigger 自动触发。
     */
    private fun togglePanel() {
        if (panelOpen) hidePanel() else showPanel()
    }

    private fun showPanel() {
        if (stopping) return
        if (!Settings.canDrawOverlays(this)) {
            toast(getString(R.string.toast_overlay_denied))
            return
        }
        panelOpen = true
        // 面板 90% 区域外会露出游戏；气泡在边缘会显得杂乱，打开面板时隐藏。
        removeBubble()
        addPanelView()
    }

    private fun hidePanel() {
        panelOpen = false
        panel?.dismissDialogs()
        removePanelView()
        showBubble()
    }

    private fun addPanelView() {
        if (stopping) return
        val manager = windowManager ?: return
        val current = panel ?: OverlayPanel(
            context = this,
            onToggleTeam = { toggleTeam() },
            onCollapse = { hidePanel() },
        ).also { created -> panel = created }

        if (current.isAttached()) {
            return
        }
        val params = buildPanelParams()
        current.bindWindow(manager, params)
        try {
            manager.addView(current.view, params)
            current.render(lastOutcome, lastPokedex, spriteLoader, displayMyTeam)
            val busy = recognitionBusy.get() || screenshotBusy.get()
            current.setBusy(
                busy,
                if (busy) {
                    getString(
                        if (recognitionBusy.get()) {
                            R.string.panel_recognizing
                        } else {
                            R.string.screenshot_reading
                        },
                    )
                } else {
                    null
                },
            )
        } catch (t: Throwable) {
            Log.e(TAG, "添加悬浮面板失败", t)
            panelOpen = false
            showBubble()
            toast(getString(R.string.toast_overlay_denied))
        }
    }

    private fun removePanelView() {
        val current = panel ?: return
        if (!current.isAttached()) return
        current.dismissDialogs()
        try {
            windowManager?.removeView(current.view)
        } catch (t: Throwable) {
            Log.w(TAG, "移除悬浮面板失败", t)
        }
    }

    private fun destroyPanel() {
        panelOpen = false
        val current = panel ?: return
        removePanelView()
        current.detach()
        panel = null
    }

    private fun buildPanelParams(): WindowManager.LayoutParams =
        WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
            // 横屏时刘海/挖孔通常落在左右短边；面板避开挖孔，避免标题/按钮被遮挡。
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_NEVER
        }

    /** 旋转/折叠后让已打开的悬浮面板重新铺满显示区域。 */
    private fun refreshPanelLayout() {
        val current = panel ?: return
        if (!current.isAttached()) return
        val params = current.params() ?: buildPanelParams()
        params.width = WindowManager.LayoutParams.MATCH_PARENT
        params.height = WindowManager.LayoutParams.MATCH_PARENT
        try {
            windowManager?.updateViewLayout(current.view, params)
        } catch (t: Throwable) {
            Log.w(TAG, "更新悬浮面板布局失败", t)
        }
        current.view.requestLayout()
    }

    private fun toggleTeam() {
        displayMyTeam = !displayMyTeam
        panel?.render(lastOutcome, lastPokedex, spriteLoader, displayMyTeam)
    }

    private fun isCaptureAvailable(): Boolean = projection != null && !stopping

    // ------------------------------------------------------------------
    // 截图识别（结果直接进入悬浮面板）
    // ------------------------------------------------------------------

    private fun showScreenshot(uri: Uri) {
        if (!Settings.canDrawOverlays(this)) {
            toast(getString(R.string.toast_overlay_denied))
            stopCapture(null)
            return
        }
        if (recognitionBusy.get() || autoCheckBusy.get()) {
            toast(getString(R.string.panel_busy))
            return
        }
        if (!screenshotBusy.compareAndSet(false, true)) {
            toast(getString(R.string.toast_screenshot_busy))
            return
        }

        panelOpen = true
        removeBubble()
        addPanelView()
        panel?.setBusy(true, getString(R.string.panel_loading_image))
        updateNotification(getString(R.string.notification_text_recognizing_screenshot))

        Thread({
            var result: ScreenshotRecognition.Result? = null
            var failure: String? = null
            try {
                result = ScreenshotRecognition.recognize(
                    applicationContext,
                    uri,
                ) { message ->
                    mainHandler.post {
                        if (!stopping && screenshotBusy.get()) {
                            panel?.setBusy(true, message)
                            updateNotification(message)
                        }
                    }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "screenshot recognition failed", t)
                failure = t.message ?: t.javaClass.simpleName
            }

            val finalResult = result
            val finalFailure = failure
            mainHandler.post {
                finishScreenshot(finalResult, finalFailure)
            }
        }, "PokeC-ScreenshotOverlay").start()
    }

    private fun finishScreenshot(
        result: ScreenshotRecognition.Result?,
        failure: String?,
    ) {
        screenshotBusy.set(false)
        if (stopping) return
        if (result == null) {
            val message = finalMessage(failure)
            panel?.setBusy(false)
            panel?.showError(getString(R.string.panel_recognize_failed, message))
            toast(getString(R.string.toast_recognize_failed, message))
            updateNotification(getString(R.string.notification_text_recognize_failed))
            return
        }

        lastOutcome = result.outcome
        lastPokedex = result.pokedex
        displayMyTeam = false
        val loader = ensureSpriteLoader(result.dataDir)
        panel?.setBusy(false)
        panel?.render(result.outcome, result.pokedex, loader, displayMyTeam)

        if (result.outcome.trigger) {
            toast(getString(R.string.toast_recognize_done, result.outcome.modeLabel()))
            updateNotification(
                getString(R.string.notification_text_recognized, result.outcome.modeLabel()),
            )
        } else {
            toast(getString(R.string.toast_recognize_no_trigger))
            updateNotification(getString(R.string.notification_text_no_trigger))
        }
    }

    private fun finalMessage(failure: String?): String =
        failure?.takeIf { it.isNotBlank() } ?: "native 返回失败"

    // ------------------------------------------------------------------
    // 自动 Trigger 识别
    // ------------------------------------------------------------------

    private class FrameCopy(
        val buffer: ByteBuffer,
        val rowStride: Int,
        val pixelStride: Int,
        val width: Int,
        val height: Int,
    )

    /**
     * 周期 Trigger 检测：在识别线程调用 nativeCheckTrigger；命中后同一帧做全量
     * 双方识别。每轮 Trigger 只识别一次，Trigger 消失后才重新布防。
     * 不自动打开面板，避免遮挡游戏选人操作；用户点气泡查看最新结果。
     */
    private fun runAutoTriggerCheck(frame: FrameCopy) {
        if (stopping) {
            autoCheckBusy.set(false)
            return
        }
        var info: NativeEngineHolder.Info? = null
        var trigger = false
        try {
            info = NativeEngineHolder.ensureInitialized(applicationContext)
            trigger = NativeEngineHolder.checkTrigger(
                frame.buffer,
                frame.rowStride,
                frame.pixelStride,
                frame.width,
                frame.height,
            )
        } catch (t: Throwable) {
            Log.e(TAG, "Trigger 检测失败", t)
        }

        if (info == null) {
            autoCheckBusy.set(false)
            return
        }
        if (!trigger) {
            autoArmed = true
            autoCheckBusy.set(false)
            return
        }
        if (!autoArmed) {
            // 同一轮 Trigger 已经识别过，不重复跑。
            autoCheckBusy.set(false)
            return
        }

        autoArmed = false
        recognitionBusy.set(true)
        mainHandler.post {
            if (!stopping && panelOpen) {
                panel?.setBusy(true, getString(R.string.panel_recognizing))
            }
        }

        var outcome: RecognitionOutcome? = null
        var pokedex: PokedexRepository? = null
        var dataDir: File? = null
        var failure: String? = null
        try {
            pokedex = info.pokedex
            dataDir = info.dataDir
            val json = NativeEngineHolder.recognizeFrame(
                frame.buffer,
                frame.rowStride,
                frame.pixelStride,
                frame.width,
                frame.height,
                enemyOnly = false,
                forceRecognize = true,
            )
            Log.i(TAG, "auto trigger recognition: $json")
            val parsed = RecognitionOutcome.parse(json)
            if (parsed.ok && parsed.trigger) {
                outcome = parsed
            } else if (!parsed.ok) {
                failure = parsed.error ?: "native 返回失败"
            }
        } catch (t: Throwable) {
            Log.e(TAG, "auto trigger recognition failed", t)
            failure = t.message ?: t.javaClass.simpleName
        }

        val finalOutcome = outcome
        val finalPokedex = pokedex
        val finalDataDir = dataDir
        val finalFailure = failure
        mainHandler.post {
            recognitionBusy.set(false)
            autoCheckBusy.set(false)
            if (stopping) return@post
            if (finalOutcome == null || finalPokedex == null || finalDataDir == null) {
                if (finalFailure != null) {
                    Log.w(TAG, "自动识别失败：$finalFailure")
                }
                // 自动识别失败不打扰用户，保留上次结果。
                return@post
            }

            lastOutcome = finalOutcome
            lastPokedex = finalPokedex
            val loader = ensureSpriteLoader(finalDataDir)
            if (panelOpen) {
                panel?.setBusy(false)
                panel?.render(finalOutcome, finalPokedex, loader, displayMyTeam)
            }
            toast(getString(R.string.toast_recognize_done, finalOutcome.modeLabel()))
            updateNotification(
                getString(R.string.notification_text_recognized, finalOutcome.modeLabel()),
            )
        }
    }

    /**
     * 把 ImageReader 的 RGBA plane 复制到可复用的 DirectByteBuffer。
     * rowStride 可能大于 width×pixelStride，native 会按 rowStride 解析。
     */
    private fun copyFrame(image: Image): FrameCopy? {
        val plane = image.planes.firstOrNull() ?: return null
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        if (pixelStride != 4 || rowStride <= 0) {
            Log.w(TAG, "不支持的帧格式 pixelStride=$pixelStride rowStride=$rowStride")
            return null
        }

        val needed = rowStride.toLong() * image.height
        if (needed <= 0L || needed > Int.MAX_VALUE) return null

        val source = plane.buffer
        source.rewind()
        if (source.remaining().toLong() < needed) {
            Log.w(TAG, "帧缓冲区不足：remaining=${source.remaining()} needed=$needed")
            return null
        }

        var target = recognitionBuffer
        if (target == null || target.capacity().toLong() < needed) {
            target = ByteBuffer.allocateDirect(needed.toInt())
            recognitionBuffer = target
        }
        target.clear()
        val slice = source.duplicate()
        slice.limit((slice.position() + needed).toInt())
        target.put(slice)
        target.position(0)

        return FrameCopy(target, rowStride, pixelStride, image.width, image.height)
    }

    private fun ensureSpriteLoader(dataDir: File): SpriteLoader {
        val existing = spriteLoader
        if (existing != null) return existing
        return SpriteLoader(File(dataDir, "Champions_Sprite")).also { spriteLoader = it }
    }

    // ------------------------------------------------------------------
    // 释放
    // ------------------------------------------------------------------

    /** 释放捕获与悬浮窗，但保留最近一次识别结果（重新开启捕获后可继续查看）。 */
    private fun releaseCapture() {
        recognitionBusy.set(false)
        autoCheckBusy.set(false)
        autoArmed = true
        lastAutoCheckMs = 0L
        destroyPanel()
        removeBubble()
        bubbleParams = null
        releaseVirtualDisplay()

        val callback = projectionCallback
        projectionCallback = null
        if (callback != null) {
            try {
                projection?.unregisterCallback(callback)
            } catch (t: Throwable) {
                Log.w(TAG, "unregisterCallback 失败", t)
            }
        }

        try {
            projection?.stop()
        } catch (t: Throwable) {
            Log.w(TAG, "MediaProjection.stop 失败", t)
        }
        projection = null

        currentWidth = 0
        currentHeight = 0
        CaptureState.running = false
    }

    private fun clearResults() {
        lastOutcome = null
        lastPokedex = null
        displayMyTeam = false
        spriteLoader?.shutdown()
        spriteLoader = null
        screenshotBusy.set(false)
    }

    private fun releaseVirtualDisplay() {
        try {
            virtualDisplay?.release()
        } catch (t: Throwable) {
            Log.w(TAG, "VirtualDisplay.release 失败", t)
        }
        virtualDisplay = null

        try {
            imageReader?.close()
        } catch (t: Throwable) {
            Log.w(TAG, "ImageReader.close 失败", t)
        }
        imageReader = null
    }

    private fun stopCapture(message: String?) {
        if (stopping) return
        stopping = true

        releaseCapture()
        clearResults()

        if (message != null) {
            toast(message)
        }

        stopForeground(STOP_FOREGROUND_REMOVE)
        foregroundType = null
        stopSelf()
    }

    // ------------------------------------------------------------------
    // 悬浮气泡
    // ------------------------------------------------------------------

    private fun showBubble() {
        if (bubbleView != null) return
        if (!Settings.canDrawOverlays(this)) {
            CaptureState.overlayVisible = false
            toast(getString(R.string.toast_overlay_denied))
            return
        }
        val manager = windowManager ?: return

        // 悬浮图标为原 60dp 气泡的 2/3，使用与 App 启动图标一致的 PokeC 图标。
        val size = dp(40)
        val view = OverlayBubble(
            context = this,
            onTap = { togglePanel() },
            onLongPress = { stopFromUi() },
        )
        val (screenWidth, screenHeight) = screenSize(manager)
        val previous = bubbleParams
        val params = WindowManager.LayoutParams(
            size,
            size,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            // 识别前会临时移除气泡；恢复时保留用户拖动后的位置。
            x = (previous?.x ?: dp(16)).coerceIn(0, (screenWidth - size).coerceAtLeast(0))
            y = (previous?.y ?: dp(120)).coerceIn(0, (screenHeight - size).coerceAtLeast(0))
        }
        view.bindWindow(manager, params)
        bubbleParams = params

        try {
            manager.addView(view, params)
            bubbleView = view
            CaptureState.overlayVisible = true
        } catch (t: Throwable) {
            Log.e(TAG, "添加悬浮气泡失败", t)
            CaptureState.overlayVisible = false
            toast(getString(R.string.toast_overlay_denied))
        }
    }

    private fun removeBubble() {
        val view = bubbleView ?: return
        bubbleView = null
        try {
            windowManager?.removeView(view)
        } catch (t: Throwable) {
            Log.w(TAG, "移除悬浮气泡失败", t)
        }
        CaptureState.overlayVisible = false
    }

    private fun screenSize(manager: WindowManager): Pair<Int, Int> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = manager.currentWindowMetrics.bounds
            return bounds.width() to bounds.height()
        }
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        manager.defaultDisplay.getRealMetrics(metrics)
        return metrics.widthPixels to metrics.heightPixels
    }

    // ------------------------------------------------------------------
    // 工具
    // ------------------------------------------------------------------

    private fun resultData(intent: Intent): Intent? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_RESULT_DATA)
        }
    }

    private fun intentParcelableUri(intent: Intent): Uri? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(EXTRA_IMAGE_URI, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_IMAGE_URI)
        }
    }

    private fun toast(text: String) {
        mainHandler.post {
            Toast.makeText(applicationContext, text, Toast.LENGTH_SHORT).show()
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        private const val TAG = "PokeC"
        private const val CHANNEL_ID = "pokec_capture"
        private const val NOTIF_ID = 1001

        private const val ACTION_START = "com.pokec.overlay.action.START"
        private const val ACTION_STOP = "com.pokec.overlay.action.STOP"
        private const val ACTION_SHOW_SCREENSHOT = "com.pokec.overlay.action.SHOW_SCREENSHOT"

        private const val EXTRA_RESULT_CODE = "com.pokec.overlay.extra.RESULT_CODE"
        private const val EXTRA_RESULT_DATA = "com.pokec.overlay.extra.RESULT_DATA"
        private const val EXTRA_IMAGE_URI = "com.pokec.overlay.extra.IMAGE_URI"

        private const val REQUEST_OPEN = 10
        private const val REQUEST_STOP = 12

        /** 自动 Trigger 检测间隔；命中一次后等 Trigger 消失再重新布防。 */
        private const val AUTO_CHECK_INTERVAL_MS = 500L

        /** 由 MainActivity 在拿到 MediaProjection 授权结果后调用。 */
        fun start(context: Context, resultCode: Int, resultData: Intent) {
            val intent = Intent(context, CaptureOverlayService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, resultData)
            }
            context.startForegroundService(intent)
        }

        /** 截图识别：结果直接显示在悬浮窗（没有屏幕捕获也能使用）。 */
        fun showScreenshot(context: Context, uri: Uri) {
            val intent = Intent(context, CaptureOverlayService::class.java).apply {
                action = ACTION_SHOW_SCREENSHOT
                putExtra(EXTRA_IMAGE_URI, uri)
            }
            context.startForegroundService(intent)
        }
    }
}
