package com.pokec.overlay

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import com.pokec.overlay.data.AssetDataInstaller
import com.pokec.overlay.updater.ApkFileProvider
import com.pokec.overlay.updater.AppUpdateManager
import com.pokec.overlay.updater.DataUpdateManager
import com.pokec.overlay.updater.GitHubDataDownloadManager
import com.pokec.overlay.updater.GitHubReleaseClient
import com.pokec.overlay.vision.NativeEngineHolder
import java.io.File

/**
 * 应用入口：
 *  1. 首次启动向导：导入识别数据（打开数据包 / 联网构建）→ 引导悬浮窗/通知权限 → 进入主界面；
 *  2. 主界面：运行状态、打开数据包、构建数据、打开截图并识别、打开悬浮窗。
 *
 * APK 不内置识别数据：`data.json` 与精灵图必须由用户导入数据包或联网构建，
 * 只有 8 个约 170 KB 的识别模板随安装包提供（见 [AssetDataInstaller]）。
 *
 * 六只宝可梦的结果页面只在悬浮窗显示：截图识别与实时识别都交给
 * [CaptureOverlayService] 的悬浮面板，App 本体不打开结果 Activity。
 */
class MainActivity : Activity() {

    private lateinit var mainScroll: View
    private lateinit var setupScroll: View

    private lateinit var tvMainOverlayPermission: TextView
    private lateinit var tvMainOverlay: TextView
    private lateinit var tvMainEngine: TextView
    private lateinit var tvMainVersion: TextView
    private lateinit var btnCheckUpdate: TextView
    private lateinit var appUpdateStatusGroup: View
    private lateinit var appUpdateProgress: ProgressBar
    private lateinit var tvAppUpdateStatus: TextView
    private lateinit var btnStopOverlay: TextView
    private lateinit var btnGithubData: Button
    private lateinit var btnUpdateData: Button
    private lateinit var btnOpenDataPack: Button
    private lateinit var btnScreenshot: Button
    private lateinit var btnOpenOverlay: Button

    private lateinit var updateStatusGroup: View
    private lateinit var updateProgress: ProgressBar
    private lateinit var tvUpdateStatus: TextView

    private lateinit var setupProgress: ProgressBar
    private lateinit var tvSetupStage: TextView
    private lateinit var tvSetupError: TextView
    private lateinit var btnSetupGithubDownload: Button
    private lateinit var btnSetupOpenPack: Button
    private lateinit var btnSetupBuild: Button
    private lateinit var setupPermissionsGroup: View
    private lateinit var tvSetupOverlayStatus: TextView
    private lateinit var btnGrantOverlay: Button
    private lateinit var setupNotificationRow: View
    private lateinit var tvSetupNotificationStatus: TextView
    private lateinit var btnGrantNotification: Button
    private lateinit var btnEnterMain: Button
    private lateinit var tvSetupVersion: TextView

    private val refreshHandler = Handler(Looper.getMainLooper())
    private val refreshRunnable = object : Runnable {
        override fun run() {
            renderState()
            refreshHandler.postDelayed(this, REFRESH_INTERVAL_MS)
        }
    }

    private var inSetup = true
    private var dataPreparing = false
    private var dataReady = false
    private var importing = false
    private var dataMissingShown = false
    private var lastShownUpdateFinishedAt = 0L
    private var lastShownGithubDataFinishedAt = 0L
    private var lastDataTaskType = DataTaskType.None
    private var lastShownAppCheckAt = 0L
    private var lastShownAppDownloadAt = 0L
    private var pendingInstallApk: File? = null

    private enum class DataTaskType { None, Build, Github }

    private val prefs by lazy { getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        bindViews()
        bindListeners()

        // 上一轮可能停在解压/导入中途，清掉未提交的临时数据。
        AssetDataInstaller.purgeStaging(this)

        dataReady = AssetDataInstaller.isDataReady(this)
        val setupCompleted = prefs.getBoolean(KEY_SETUP_DONE, false)

        if (dataReady && setupCompleted) {
            showMain(startEngine = true)
        } else {
            showSetup()
            if (dataReady) onDataReady() else showDataMissing()
        }
    }

    private fun bindViews() {
        mainScroll = findViewById(R.id.main_scroll)
        setupScroll = findViewById(R.id.setup_scroll)

        tvMainOverlayPermission = findViewById(R.id.tv_main_overlay_permission)
        tvMainOverlay = findViewById(R.id.tv_main_overlay)
        tvMainEngine = findViewById(R.id.tv_main_engine)
        tvMainVersion = findViewById(R.id.tv_main_version)
        btnCheckUpdate = findViewById(R.id.btn_check_update)
        appUpdateStatusGroup = findViewById(R.id.app_update_status_group)
        appUpdateProgress = findViewById(R.id.app_update_progress)
        tvAppUpdateStatus = findViewById(R.id.tv_app_update_status)
        btnStopOverlay = findViewById(R.id.btn_stop_overlay)
        btnGithubData = findViewById(R.id.btn_github_data)
        btnUpdateData = findViewById(R.id.btn_update_data)
        btnOpenDataPack = findViewById(R.id.btn_open_data_pack)
        btnScreenshot = findViewById(R.id.btn_screenshot)
        btnOpenOverlay = findViewById(R.id.btn_open_overlay)

        updateStatusGroup = findViewById(R.id.update_status_group)
        updateProgress = findViewById(R.id.update_progress)
        tvUpdateStatus = findViewById(R.id.tv_update_status)

        setupProgress = findViewById(R.id.setup_progress)
        tvSetupStage = findViewById(R.id.tv_setup_stage)
        tvSetupError = findViewById(R.id.tv_setup_error)
        btnSetupGithubDownload = findViewById(R.id.btn_setup_github_download)
        btnSetupOpenPack = findViewById(R.id.btn_setup_open_pack)
        btnSetupBuild = findViewById(R.id.btn_setup_build)
        setupPermissionsGroup = findViewById(R.id.setup_permissions_group)
        tvSetupOverlayStatus = findViewById(R.id.tv_setup_overlay_status)
        btnGrantOverlay = findViewById(R.id.btn_grant_overlay)
        setupNotificationRow = findViewById(R.id.setup_notification_row)
        tvSetupNotificationStatus = findViewById(R.id.tv_setup_notification_status)
        btnGrantNotification = findViewById(R.id.btn_grant_notification)
        btnEnterMain = findViewById(R.id.btn_enter_main)
        tvSetupVersion = findViewById(R.id.tv_setup_version)

        val versionText = getString(
            R.string.main_version_value,
            BuildConfig.VERSION_NAME,
            BuildConfig.VERSION_CODE,
        )
        tvMainVersion.text = versionText
        tvSetupVersion.text = versionText
    }

    private fun bindListeners() {
        btnCheckUpdate.setOnClickListener { checkAppUpdateClicked() }
        btnGithubData.setOnClickListener { githubDataClicked() }
        btnUpdateData.setOnClickListener { updateDataClicked() }
        btnOpenDataPack.setOnClickListener { openDataPackPicker() }
        btnScreenshot.setOnClickListener { openScreenshotPicker() }
        btnOpenOverlay.setOnClickListener { openOverlayClicked() }
        btnStopOverlay.setOnClickListener {
            if (!CaptureState.stopCapture()) toast(getString(R.string.toast_not_running))
        }
        tvMainEngine.setOnClickListener {
            if (!NativeEngineHolder.isInitialized() &&
                EngineBootstrap.state == EngineBootstrap.State.Failed
            ) {
                EngineBootstrap.retry(this)
                renderState()
            }
        }

        btnGrantOverlay.setOnClickListener { openOverlaySettings() }
        btnGrantNotification.setOnClickListener { requestNotificationPermission() }
        // 向导里的「从 GitHub 下载 / 在线构建」与主界面走同一条后台路径。
        btnSetupGithubDownload.setOnClickListener { githubDataClicked() }
        btnSetupBuild.setOnClickListener { updateDataClicked() }
        btnSetupOpenPack.setOnClickListener { openDataPackPicker() }
        btnEnterMain.setOnClickListener { enterMain() }
    }

    override fun onResume() {
        super.onResume()
        refreshHandler.removeCallbacks(refreshRunnable)
        refreshHandler.post(refreshRunnable)
        if (inSetup && dataReady) renderPermissions()
    }

    override fun onPause() {
        super.onPause()
        refreshHandler.removeCallbacks(refreshRunnable)
    }

    override fun onDestroy() {
        refreshHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    // ------------------------------------------------------------------
    // 首次启动向导
    // ------------------------------------------------------------------

    private fun showSetup() {
        inSetup = true
        setupScroll.visibility = View.VISIBLE
        mainScroll.visibility = View.GONE
        renderPermissions()
    }

    private fun isDataTaskRunning(): Boolean =
        dataPreparing ||
            importing ||
            DataUpdateManager.snapshot().running ||
            GitHubDataDownloadManager.snapshot().running

    private fun showMain(startEngine: Boolean) {
        inSetup = false
        setupScroll.visibility = View.GONE
        mainScroll.visibility = View.VISIBLE
        // 更新/导入期间引擎被主动释放，避免抢占内存；结束后由各自的流程 reload。
        // 数据缺失时不预热：init 会立刻失败，界面改由「GitHub 下载 / 打开数据包 / 构建数据」提示。
        if (startEngine && dataReady && !isDataTaskRunning()) {
            EngineBootstrap.start(this)
        }
        renderState()
    }

    private fun enterMain() {
        prefs.edit().putBoolean(KEY_SETUP_DONE, true).apply()
        showMain(startEngine = true)
    }

    /**
     * 如果数据在应用运行期间被清掉（清除存储、导入失败后回滚等），主界面要退回向导，
     * 否则用户会看到「识别核心加载失败」而不知道要去导入数据包。
     */
    private fun ensureDataPresent(): Boolean {
        if (dataReady && AssetDataInstaller.isDataReady(this)) return true
        dataReady = false
        if (!inSetup) {
            showSetup()
            showDataMissing()
        }
        return false
    }

    /**
     * 数据未就绪时的向导状态。APK 不再内置数据，用户必须自己导入数据包或在线构建。
     */
    private fun showDataMissing() {
        dataPreparing = false
        dataMissingShown = true
        setupProgress.visibility = View.GONE
        setupPermissionsGroup.visibility = View.GONE
        btnEnterMain.visibility = View.GONE
        setSetupButtonsVisible(true)
        setSetupButtonsEnabled(true)
        tvSetupStage.text = getString(R.string.setup_data_missing)
        tvSetupError.visibility = View.GONE
    }

    private fun setSetupButtonsVisible(visible: Boolean) {
        val vis = if (visible) View.VISIBLE else View.GONE
        btnSetupGithubDownload.visibility = vis
        btnSetupOpenPack.visibility = vis
        btnSetupBuild.visibility = vis
    }

    private fun setSetupButtonsEnabled(enabled: Boolean) {
        val alpha = if (enabled) 1f else 0.5f
        btnSetupGithubDownload.isEnabled = enabled
        btnSetupOpenPack.isEnabled = enabled
        btnSetupBuild.isEnabled = enabled
        btnSetupGithubDownload.alpha = alpha
        btnSetupOpenPack.alpha = alpha
        btnSetupBuild.alpha = alpha
    }

    private fun setDataBusy(busy: Boolean, stage: String) {
        dataPreparing = busy
        if (busy) dataMissingShown = false
        setupPermissionsGroup.visibility = if (busy) View.GONE else setupPermissionsGroup.visibility
        btnEnterMain.visibility = View.GONE
        setSetupButtonsEnabled(!busy)
        setupProgress.visibility = if (busy) View.VISIBLE else View.GONE
        setupProgress.isIndeterminate = true
        tvSetupStage.text = stage
        tvSetupError.visibility = View.GONE
    }

    private fun updateDataProgress(done: Int, total: Int) {
        if (total <= 0) return
        setupProgress.isIndeterminate = false
        setupProgress.max = total
        setupProgress.progress = done
        val percent = (done * 100 / total).coerceIn(0, 100)
        tvSetupStage.text = getString(R.string.setup_data_extracting_percent, percent)
    }

    /**
     * 向导里跟随「从 GitHub 下载 / 构建数据」的后台任务（任务在 Manager 里跑，
     * 退出界面也不会中断，所以这里只做展示）。
     */
    private fun renderSetupBuildState() {
        if (dataPreparing) return // 导入流程有自己的进度回调，别打架
        val ghState = GitHubDataDownloadManager.snapshot()
        val buildState = DataUpdateManager.snapshot()

        if (ghState.running || buildState.running) {
            val runningStatus: String
            val progressValue: Int
            val progressMax: Int
            if (ghState.running) {
                lastDataTaskType = DataTaskType.Github
                runningStatus = ghState.status
                progressValue = ghState.progress
                progressMax = ghState.max
            } else {
                lastDataTaskType = DataTaskType.Build
                runningStatus = buildState.status
                progressValue = buildState.done
                progressMax = buildState.total
            }
            // 只更新展示，不动 dataPreparing（那是本地导入流程的互斥标记）。
            setupPermissionsGroup.visibility = View.GONE
            btnEnterMain.visibility = View.GONE
            setSetupButtonsEnabled(false)
            setupProgress.visibility = View.VISIBLE
            setupProgress.isIndeterminate = progressMax <= 0
            if (progressMax > 0) {
                setupProgress.max = progressMax
                setupProgress.progress = progressValue.coerceIn(0, progressMax)
            }
            tvSetupError.visibility = View.GONE
            tvSetupStage.text = runningStatus.ifBlank { getString(R.string.main_update_preparing) }
            return
        }

        val preferGithub = lastDataTaskType == DataTaskType.Github ||
            (lastDataTaskType == DataTaskType.None && ghState.finishedAt > buildState.finishedAt)

        if (preferGithub && ghState.result != null) {
            val ghResult = ghState.result
            if (ghResult.ok) {
                dataReady = AssetDataInstaller.isDataReady(this)
                if (dataReady) {
                    onDataReady()
                    return
                }
                if (ghState.finishedAt == lastShownGithubDataFinishedAt) return
                lastShownGithubDataFinishedAt = ghState.finishedAt
                showDataError(IllegalStateException(getString(R.string.setup_data_build_incomplete)))
                return
            }
            setSetupButtonsEnabled(true)
            setupProgress.visibility = View.GONE
            if (ghState.finishedAt == lastShownGithubDataFinishedAt) return
            lastShownGithubDataFinishedAt = ghState.finishedAt
            showDataError(IllegalStateException(ghResult.summary))
            return
        }

        val result = buildState.result
        if (result != null && result.ok) {
            dataReady = AssetDataInstaller.isDataReady(this)
            if (dataReady) {
                onDataReady()
                return
            }
            // 构建报告成功但数据仍不完整：按失败处理，否则界面会停在一个
            // 既没有按钮也没有错误提示的死状态。
            if (buildState.finishedAt == lastShownUpdateFinishedAt) return
            lastShownUpdateFinishedAt = buildState.finishedAt
            showDataError(IllegalStateException(getString(R.string.setup_data_build_incomplete)))
            return
        }
        if (result != null && !result.ok) {
            setSetupButtonsEnabled(true)
            setupProgress.visibility = View.GONE
            if (buildState.finishedAt == lastShownUpdateFinishedAt) return
            lastShownUpdateFinishedAt = buildState.finishedAt
            showDataError(IllegalStateException(result.summary))
            return
        }
        if (!dataReady) {
            // 首次进入且没数据：不要每 500 ms 重建一次「未导入」状态；但任务失败后
            // 要能把错误清掉、恢复成可重试的状态。
            if (!dataMissingShown) {
                if (buildState.result == null && ghState.result == null) {
                    showDataMissing()
                } else {
                    setSetupButtonsEnabled(true)
                }
            }
        }
    }

    private fun onDataReady() {
        dataReady = true
        dataPreparing = false
        dataMissingShown = false
        setupProgress.isIndeterminate = false
        setupProgress.max = 1
        setupProgress.progress = 1
        val source = AssetDataInstaller.dataSource(this)
        tvSetupStage.text = if (source.isNotEmpty()) {
            getString(R.string.setup_data_ready_from, source)
        } else {
            getString(R.string.setup_data_ready)
        }
        tvSetupError.visibility = View.GONE
        setSetupButtonsVisible(false)
        setupPermissionsGroup.visibility = View.VISIBLE
        btnEnterMain.visibility = View.VISIBLE
        renderPermissions()
    }

    private fun showDataError(t: Throwable) {
        dataPreparing = false
        setupProgress.visibility = View.GONE
        tvSetupStage.text = getString(R.string.setup_data_title)
        tvSetupError.text = getString(
            R.string.setup_data_failed,
            t.message ?: t.javaClass.simpleName,
        )
        tvSetupError.visibility = View.VISIBLE
        setSetupButtonsVisible(true)
        setSetupButtonsEnabled(true)
    }

    // ------------------------------------------------------------------
    // 打开数据包
    // ------------------------------------------------------------------

    private fun openDataPackPicker() {
        if (isDataTaskRunning()) {
            toast(getString(R.string.main_update_running))
            return
        }
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(
                Intent.EXTRA_MIME_TYPES,
                arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream"),
            )
        }
        try {
            startActivityForResult(intent, REQUEST_PICK_DATA_PACK)
        } catch (_: ActivityNotFoundException) {
            toast(getString(R.string.toast_no_picker))
        }
    }

    private fun handlePickedDataPack(resultCode: Int, data: Intent?) {
        if (resultCode != RESULT_OK || data == null) return
        val uri = data.data ?: return

        // 已有可用数据时，导入会整体覆盖，先确认。
        if (AssetDataInstaller.isDataReady(this)) {
            AlertDialog.Builder(this)
                .setTitle(R.string.data_pack_title)
                .setMessage(R.string.data_pack_replace_confirm)
                .setPositiveButton(R.string.data_pack_replace) { _, _ -> beginDataImport(uri) }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
            return
        }
        beginDataImport(uri)
    }

    /**
     * 导入数据包：先停掉悬浮窗并释放识别核心（替换数据目录时不能让 native 持有旧路径），
     * 然后在后台解压 → 校验 → 提交 → 重新预热。
     */
    private fun beginDataImport(uri: Uri) {
        if (dataPreparing) return
        if (CaptureState.serviceRunning) {
            AlertDialog.Builder(this)
                .setTitle(R.string.data_pack_title)
                .setMessage(R.string.data_pack_stop_overlay)
                .setPositiveButton(R.string.main_update_stop_and_update) { _, _ ->
                    CaptureState.stopCapture()
                    refreshHandler.postDelayed({ startDataImport(uri) }, STOP_SETTLE_MS)
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
            return
        }
        startDataImport(uri)
    }

    private fun startDataImport(uri: Uri) {
        if (importing) return
        if (inSetup) {
            setDataBusy(true, getString(R.string.data_pack_reading))
        } else {
            renderImportState(running = true, getString(R.string.data_pack_reading))
        }

        Thread({
            // commitStaged 会整体替换数据目录，此时不能让识别核心持有旧路径。
            // 悬浮窗已在 beginDataImport 里确认停止；这里再释放一次引擎（幂等）。
            runCatching { EngineBootstrap.unload() }
            var staged: AssetDataInstaller.StagedData? = null
            try {
                staged = AssetDataInstaller.stageArchive(applicationContext, uri) { done, total ->
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        if (inSetup) updateDataProgress(done, total)
                    }
                }
                val validation = AssetDataInstaller.commitStaged(applicationContext, staged)
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    dataReady = true
                    onImportFinished(validation.entries, validation.spriteDirs, null)
                }
            } catch (t: Throwable) {
                AssetDataInstaller.discardStaged(staged)
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    dataReady = AssetDataInstaller.isDataReady(this)
                    onImportFinished(0, 0, t)
                }
            }
        }, "PokeC-DataImport").start()
    }

    private fun onImportFinished(entries: Int, spriteDirs: Int, error: Throwable?) {
        importing = false
        if (error != null) {
            if (inSetup) {
                showDataError(error)
            } else {
                renderImportState(running = false, "")
                toast(getString(R.string.data_pack_failed, error.message ?: error.javaClass.simpleName))
            }
            return
        }
        toast(getString(R.string.data_pack_done_toast, entries, spriteDirs))
        if (inSetup) {
            // onDataReady 会自己把向导切到「权限准备」并恢复各按钮。
            onDataReady()
        } else {
            renderImportState(running = false, "")
            EngineBootstrap.reload(this)
            renderState()
        }
    }

    /** 主界面的导入进度（复用数据区下方的状态区）。 */
    private fun renderImportState(running: Boolean, status: String) {
        importing = running
        if (running) {
            updateStatusGroup.visibility = View.VISIBLE
            updateProgress.visibility = View.VISIBLE
            updateProgress.isIndeterminate = true
            tvUpdateStatus.setTextColor(getColor(R.color.text_secondary))
            tvUpdateStatus.text = status
            setDataButtonsEnabled(false)
            setMainActionsEnabled(false)
            return
        }
        updateStatusGroup.visibility = View.GONE
        setDataButtonsEnabled(true)
        setMainActionsEnabled(true)
    }

    private fun setDataButtonsEnabled(enabled: Boolean) {
        val alpha = if (enabled) 1f else 0.6f
        btnGithubData.isEnabled = enabled
        btnOpenDataPack.isEnabled = enabled
        btnUpdateData.isEnabled = enabled
        btnGithubData.alpha = alpha
        btnOpenDataPack.alpha = alpha
        btnUpdateData.alpha = alpha
    }

    private fun renderPermissions() {
        val overlayGranted = Settings.canDrawOverlays(this)
        tvSetupOverlayStatus.text = getString(
            if (overlayGranted) R.string.setup_permission_granted else R.string.setup_permission_denied,
        )
        tvSetupOverlayStatus.setTextColor(getColor(if (overlayGranted) R.color.green else R.color.red))
        btnGrantOverlay.visibility = if (overlayGranted) View.GONE else View.VISIBLE

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            setupNotificationRow.visibility = View.VISIBLE
            val granted = notificationGranted()
            tvSetupNotificationStatus.text = getString(
                if (granted) R.string.setup_permission_granted else R.string.setup_permission_denied,
            )
            tvSetupNotificationStatus.setTextColor(
                getColor(if (granted) R.color.green else R.color.red),
            )
            btnGrantNotification.visibility = if (granted) View.GONE else View.VISIBLE
        } else {
            setupNotificationRow.visibility = View.GONE
        }
    }

    private fun openOverlaySettings() {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName"),
        )
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION))
            } catch (t: Throwable) {
                toast(t.message ?: getString(R.string.toast_need_overlay))
            }
        }
    }

    // ------------------------------------------------------------------
    // 从 GitHub Release 下载数据包
    // ------------------------------------------------------------------

    private fun githubDataClicked() {
        if (isDataTaskRunning()) {
            toast(getString(R.string.main_update_running))
            return
        }
        if (AssetDataInstaller.isDataReady(this)) {
            AlertDialog.Builder(this)
                .setTitle(R.string.github_data_title)
                .setMessage(R.string.github_data_replace_confirm)
                .setPositiveButton(R.string.github_data_replace) { _, _ ->
                    confirmStopOverlayThenGithubData()
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
            return
        }
        confirmStopOverlayThenGithubData()
    }

    private fun confirmStopOverlayThenGithubData() {
        if (CaptureState.serviceRunning) {
            AlertDialog.Builder(this)
                .setTitle(R.string.github_data_title)
                .setMessage(R.string.github_data_stop_overlay)
                .setPositiveButton(R.string.main_update_stop_and_update) { _, _ ->
                    CaptureState.stopCapture()
                    refreshHandler.postDelayed(
                        { startGithubDataDownload() },
                        STOP_SETTLE_MS,
                    )
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
            return
        }
        startGithubDataDownload()
    }

    private fun startGithubDataDownload() {
        lastDataTaskType = DataTaskType.Github
        if (!GitHubDataDownloadManager.start(this)) {
            toast(getString(R.string.main_update_running))
            return
        }
        renderState()
    }

    // ------------------------------------------------------------------
    // 在线构建数据
    // ------------------------------------------------------------------

    private fun updateDataClicked() {
        if (isDataTaskRunning()) {
            toast(getString(R.string.main_update_running))
            return
        }

        // 在线构建从零开始要下载全部精灵图与资料，耗时以小时计——先把预期说清楚，
        // 并给出「从 GitHub 下载 / 打开数据包」这两条快得多的替代路径。
        AlertDialog.Builder(this)
            .setTitle(R.string.main_build_title)
            .setMessage(R.string.main_build_confirm)
            .setPositiveButton(R.string.main_build_confirm_ok) { _, _ -> confirmStopOverlayThenBuild() }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun confirmStopOverlayThenBuild() {
        if (CaptureState.serviceRunning) {
            AlertDialog.Builder(this)
                .setTitle(R.string.main_update_title)
                .setMessage(R.string.main_update_stop_overlay)
                .setPositiveButton(R.string.main_update_stop_and_update) { _, _ ->
                    CaptureState.stopCapture()
                    // 等悬浮窗服务释放引擎/窗口后再开始写数据。
                    refreshHandler.postDelayed(
                        { startDataUpdate() },
                        STOP_SETTLE_MS,
                    )
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
            return
        }
        startDataUpdate()
    }

    private fun startDataUpdate() {
        lastDataTaskType = DataTaskType.Build
        if (!DataUpdateManager.start(this)) {
            toast(getString(R.string.main_update_running))
            return
        }
        renderUpdateState()
    }

    /**
     * 更新状态轮询：按钮文字/进度条/结果摘要。任务在后台线程继续，
     * Activity 重建或退到后台不会中断任务。
     */
    private fun renderUpdateState() {
        if (importing) return

        val ghState = GitHubDataDownloadManager.snapshot()
        val buildState = DataUpdateManager.snapshot()

        if (ghState.running) {
            lastDataTaskType = DataTaskType.Github
            showMainDataProgress(ghState.progress, ghState.max, ghState.status)
            btnGithubData.text = getString(R.string.github_data_running_button)
            btnUpdateData.text = getString(R.string.main_btn_update_data)
            setDataButtonsEnabled(false)
            setMainActionsEnabled(false)
            return
        }

        if (buildState.running) {
            lastDataTaskType = DataTaskType.Build
            showMainDataProgress(buildState.done, buildState.total, buildState.status)
            btnGithubData.text = getString(R.string.main_btn_github_data)
            btnUpdateData.text = getString(R.string.main_update_running_button)
            setDataButtonsEnabled(false)
            setMainActionsEnabled(false)
            return
        }

        btnGithubData.text = getString(R.string.main_btn_github_data)
        btnUpdateData.text = getString(R.string.main_btn_update_data)
        setDataButtonsEnabled(true)
        setMainActionsEnabled(true)

        val preferGithub = lastDataTaskType == DataTaskType.Github ||
            (lastDataTaskType == DataTaskType.None && ghState.finishedAt > buildState.finishedAt)

        if (preferGithub && ghState.result != null) {
            val ghResult = ghState.result
            updateStatusGroup.visibility = View.VISIBLE
            updateProgress.visibility = View.GONE
            tvUpdateStatus.setTextColor(
                getColor(if (ghResult.ok) R.color.green else R.color.red),
            )
            tvUpdateStatus.text = if (ghResult.ok) {
                getString(R.string.github_data_done, ghResult.summary)
            } else {
                getString(R.string.github_data_failed, ghResult.summary)
            }
            if (ghState.finishedAt != lastShownGithubDataFinishedAt) {
                lastShownGithubDataFinishedAt = ghState.finishedAt
                toast(
                    if (ghResult.ok) {
                        getString(R.string.github_data_done_toast, ghResult.summary)
                    } else {
                        getString(R.string.github_data_failed_toast, ghResult.summary)
                    },
                )
                dataReady = AssetDataInstaller.isDataReady(this)
            }
            return
        }

        val result = buildState.result
        if (result == null) {
            updateStatusGroup.visibility = View.GONE
            return
        }

        updateStatusGroup.visibility = View.VISIBLE
        updateProgress.visibility = View.GONE
        tvUpdateStatus.setTextColor(
            getColor(if (result.ok) R.color.green else R.color.red),
        )
        tvUpdateStatus.text = if (result.ok) {
            getString(R.string.main_update_done, result.summary)
        } else {
            getString(R.string.main_update_failed, result.summary)
        }
        if (buildState.finishedAt != lastShownUpdateFinishedAt) {
            lastShownUpdateFinishedAt = buildState.finishedAt
            toast(
                if (result.ok) {
                    getString(R.string.main_update_done_toast)
                } else {
                    getString(R.string.main_update_failed_toast, result.summary)
                },
            )
            // 主界面发起构建后数据可能刚齐全；向导场景由 renderSetupBuildState 处理。
            dataReady = AssetDataInstaller.isDataReady(this)
        }
    }

    private fun showMainDataProgress(done: Int, total: Int, status: String) {
        updateStatusGroup.visibility = View.VISIBLE
        updateProgress.visibility = View.VISIBLE
        if (total > 0) {
            updateProgress.isIndeterminate = false
            updateProgress.max = total
            updateProgress.progress = done.coerceIn(0, total)
        } else {
            updateProgress.isIndeterminate = true
        }
        tvUpdateStatus.setTextColor(getColor(R.color.text_secondary))
        tvUpdateStatus.text = status.ifBlank { getString(R.string.main_update_preparing) }
    }

    private fun setMainActionsEnabled(enabled: Boolean) {
        btnScreenshot.isEnabled = enabled
        btnOpenOverlay.isEnabled = enabled
        btnStopOverlay.isEnabled = enabled
        val alpha = if (enabled) 1f else 0.5f
        btnScreenshot.alpha = alpha
        btnOpenOverlay.alpha = alpha
        btnStopOverlay.alpha = alpha
    }

    // ------------------------------------------------------------------
    // 截图识别
    // ------------------------------------------------------------------

    private fun openScreenshotPicker() {
        if (isDataTaskRunning()) {
            toast(getString(R.string.main_update_running))
            return
        }
        if (!ensureDataPresent()) {
            toast(getString(R.string.main_update_data_not_ready))
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            toast(getString(R.string.toast_need_overlay))
            openOverlaySettings()
            return
        }
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "image/*"
        }
        try {
            startActivityForResult(intent, REQUEST_PICK_SCREENSHOT)
        } catch (_: ActivityNotFoundException) {
            toast(getString(R.string.toast_no_picker))
        }
    }

    /**
     * 截图识别结果只显示在悬浮窗：把 URI 交给前台服务，App 立即退到后台。
     * 不使用 TeamBoardActivity，避免“识别后界面出现在 App 本体”。
     */
    private fun handlePickedScreenshot(resultCode: Int, data: Intent?) {
        if (resultCode != RESULT_OK || data == null) return
        val uri = data.data ?: return

        try {
            CaptureOverlayService.showScreenshot(this, uri)
            toast(getString(R.string.toast_screenshot_overlay))
            window.decorView.postDelayed({ moveTaskToBack(true) }, 500L)
        } catch (t: Throwable) {
            toast(
                getString(
                    R.string.toast_service_start_failed,
                    t.message ?: t.javaClass.simpleName,
                ),
            )
        }
    }

    // ------------------------------------------------------------------
    // 悬浮窗
    // ------------------------------------------------------------------

    private fun openOverlayClicked() {
        if (isDataTaskRunning()) {
            toast(getString(R.string.main_update_running))
            return
        }
        if (!ensureDataPresent()) {
            toast(getString(R.string.main_update_data_not_ready))
            return
        }
        if (CaptureState.running) {
            moveTaskToBack(true)
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            toast(getString(R.string.toast_need_overlay))
            openOverlaySettings()
            return
        }
        requestNotificationPermissionIfNeeded()

        val manager = getSystemService(MediaProjectionManager::class.java)
        startActivityForResult(manager.createScreenCaptureIntent(), REQUEST_MEDIA_PROJECTION)
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)

        when (requestCode) {
            REQUEST_MEDIA_PROJECTION -> {
                if (resultCode != RESULT_OK || data == null) {
                    toast(getString(R.string.toast_projection_denied))
                    return
                }
                try {
                    CaptureOverlayService.start(this, resultCode, data)
                    toast(getString(R.string.toast_projection_started))
                    window.decorView.postDelayed({ moveTaskToBack(true) }, 800L)
                } catch (t: Throwable) {
                    toast(
                        getString(
                            R.string.toast_service_start_failed,
                            t.message ?: t.javaClass.simpleName,
                        ),
                    )
                }
            }

            REQUEST_PICK_SCREENSHOT -> handlePickedScreenshot(resultCode, data)
            REQUEST_PICK_DATA_PACK -> handlePickedDataPack(resultCode, data)
            REQUEST_UNKNOWN_APP_SOURCES -> {
                val apk = pendingInstallApk
                if (apk != null && packageManager.canRequestPackageInstalls()) {
                    installDownloadedApk(apk)
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // 应用版本检查与 GitHub 自更新
    // ------------------------------------------------------------------

    private fun checkAppUpdateClicked() {
        val state = AppUpdateManager.snapshot()
        if (state.checking || state.downloading) return
        if (!AppUpdateManager.checkUpdate()) return
        renderAppUpdateState()
    }

    private fun renderAppUpdateState() {
        val state = AppUpdateManager.snapshot()
        btnCheckUpdate.isEnabled = !state.checking && !state.downloading
        btnCheckUpdate.alpha = if (btnCheckUpdate.isEnabled) 1f else 0.5f
        btnCheckUpdate.text = getString(
            when {
                state.checking -> R.string.main_checking_update
                state.downloading -> R.string.main_downloading_update
                else -> R.string.main_btn_check_update
            },
        )

        if (state.checking || state.downloading) {
            appUpdateStatusGroup.visibility = View.VISIBLE
            appUpdateProgress.visibility = View.VISIBLE
            if (state.downloading && state.max > 0) {
                appUpdateProgress.isIndeterminate = false
                appUpdateProgress.max = state.max
                appUpdateProgress.progress = state.progress.coerceIn(0, state.max)
            } else {
                appUpdateProgress.isIndeterminate = true
            }
            tvAppUpdateStatus.setTextColor(getColor(R.color.text_secondary))
            tvAppUpdateStatus.text = state.status
        } else {
            val dl = state.downloadResult
            if (dl != null && !dl.ok && state.downloadFinishedAt != 0L) {
                appUpdateStatusGroup.visibility = View.VISIBLE
                appUpdateProgress.visibility = View.GONE
                tvAppUpdateStatus.setTextColor(getColor(R.color.red))
                tvAppUpdateStatus.text = getString(R.string.app_update_download_failed, dl.error)
            } else {
                appUpdateStatusGroup.visibility = View.GONE
            }
        }

        val check = state.checkResult
        if (check != null && state.checkFinishedAt != 0L && state.checkFinishedAt != lastShownAppCheckAt) {
            lastShownAppCheckAt = state.checkFinishedAt
            handleAppCheckResult(check)
        }

        val download = state.downloadResult
        if (download != null &&
            state.downloadFinishedAt != 0L &&
            state.downloadFinishedAt != lastShownAppDownloadAt
        ) {
            lastShownAppDownloadAt = state.downloadFinishedAt
            if (download.ok && download.apkFile != null) {
                installDownloadedApk(download.apkFile)
            } else if (!download.ok) {
                AlertDialog.Builder(this)
                    .setTitle(R.string.app_update_title)
                    .setMessage(getString(R.string.app_update_download_failed, download.error))
                    .setPositiveButton(R.string.app_update_open_browser) { _, _ ->
                        openUrlInBrowser(
                            state.checkResult?.release?.htmlUrl ?: GitHubReleaseClient.RELEASES_PAGE_URL,
                        )
                    }
                    .setNegativeButton(android.R.string.ok, null)
                    .show()
            }
        }
    }

    private fun handleAppCheckResult(check: AppUpdateManager.CheckResult) {
        if (!check.ok) {
            AlertDialog.Builder(this)
                .setTitle(R.string.app_update_title)
                .setMessage(getString(R.string.app_update_check_failed, check.error))
                .setPositiveButton(R.string.app_update_open_browser) { _, _ ->
                    openUrlInBrowser(GitHubReleaseClient.RELEASES_PAGE_URL)
                }
                .setNegativeButton(android.R.string.ok, null)
                .show()
            return
        }

        val release = check.release
        if (!check.hasUpdate || release == null) {
            toast(getString(R.string.app_update_latest, check.currentVersion))
            return
        }

        val tag = release.tagName.ifEmpty { release.name }
        val notes = release.body.trim().let { raw ->
            when {
                raw.isEmpty() -> getString(R.string.app_update_no_notes)
                raw.length > 800 -> raw.take(800) + "\n…"
                else -> raw
            }
        }
        val apk = check.apkAsset
        val builder = AlertDialog.Builder(this)
            .setTitle(getString(R.string.app_update_found_title, tag))
            .setNeutralButton(R.string.app_update_later, null)

        if (apk != null) {
            val sizeText = GitHubReleaseClient.formatBytes(apk.size)
            builder.setMessage(
                getString(
                    R.string.app_update_found_message,
                    check.currentVersion,
                    tag,
                    apk.name,
                    sizeText,
                    notes,
                ),
            )
            builder.setPositiveButton(R.string.app_update_download_install) { _, _ ->
                AppUpdateManager.downloadApk(this, release, apk)
                renderAppUpdateState()
            }
            builder.setNegativeButton(R.string.app_update_open_browser) { _, _ ->
                openUrlInBrowser(release.htmlUrl)
            }
        } else {
            builder.setMessage(
                getString(
                    R.string.app_update_found_no_apk,
                    check.currentVersion,
                    tag,
                    notes,
                ),
            )
            builder.setPositiveButton(R.string.app_update_open_browser) { _, _ ->
                openUrlInBrowser(release.htmlUrl)
            }
        }
        builder.show()
    }

    private fun installDownloadedApk(apkFile: File) {
        if (!apkFile.isFile) return
        if (!packageManager.canRequestPackageInstalls()) {
            pendingInstallApk = apkFile
            AlertDialog.Builder(this)
                .setTitle(R.string.app_update_install_permission_title)
                .setMessage(R.string.app_update_install_permission_msg)
                .setPositiveButton(R.string.app_update_install_permission_go) { _, _ ->
                    val intent = Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:$packageName"),
                    )
                    try {
                        startActivityForResult(intent, REQUEST_UNKNOWN_APP_SOURCES)
                    } catch (t: Throwable) {
                        toast(
                            getString(
                                R.string.app_update_install_failed,
                                t.message ?: t.javaClass.simpleName,
                            ),
                        )
                    }
                }
                .setNegativeButton(android.R.string.cancel) { _, _ ->
                    pendingInstallApk = null
                }
                .show()
            return
        }

        pendingInstallApk = null
        val contentUri = ApkFileProvider.uriFor(this, apkFile)
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(contentUri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            startActivity(installIntent)
        } catch (t: Throwable) {
            toast(
                getString(
                    R.string.app_update_install_failed,
                    t.message ?: t.javaClass.simpleName,
                ),
            )
        }
    }

    private fun openUrlInBrowser(url: String) {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            toast(getString(R.string.app_update_no_browser))
        }
    }

    // ------------------------------------------------------------------
    // 权限
    // ------------------------------------------------------------------

    private fun notificationGranted(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED

    private fun requestNotificationPermissionIfNeeded() {
        if (!notificationGranted()) requestNotificationPermission()
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            requestPermissions(
                arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                REQUEST_NOTIFICATIONS,
            )
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_NOTIFICATIONS) {
            renderState()
            if (grantResults.firstOrNull() != PackageManager.PERMISSION_GRANTED) {
                toast(getString(R.string.toast_notification_denied))
            }
        }
    }

    // ------------------------------------------------------------------
    // 状态渲染
    // ------------------------------------------------------------------

    private fun renderState() {
        if (inSetup) {
            renderPermissions()
            // 数据来源可能是「GitHub 下载」或「构建数据」：都在后台跑，进度与结果都要在向导里体现。
            // 本地导入有自己的进度回调（updateDataProgress），这里跟随上述两个后台任务。
            if (DataUpdateManager.snapshot().running ||
                GitHubDataDownloadManager.snapshot().running ||
                !dataReady
            ) {
                renderSetupBuildState()
            }
            return
        }
        renderUpdateState()
        renderAppUpdateState()

        val overlayGranted = Settings.canDrawOverlays(this)
        tvMainOverlayPermission.text = getString(
            if (overlayGranted) R.string.setup_permission_granted else R.string.setup_permission_denied,
        )
        tvMainOverlayPermission.setTextColor(
            getColor(if (overlayGranted) R.color.green else R.color.red),
        )

        val running = CaptureState.running
        val serviceRunning = CaptureState.serviceRunning
        val captureError = CaptureState.lastError
        if (running) {
            tvMainOverlay.text = getString(
                R.string.main_overlay_running,
                CaptureState.frameWidth,
                CaptureState.frameHeight,
            )
            tvMainOverlay.setTextColor(getColor(R.color.green))
        } else if (serviceRunning) {
            // 仅显示模式：悬浮窗已打开并展示截图识别结果，但没有 MediaProjection。
            tvMainOverlay.text = getString(R.string.main_overlay_display_only)
            tvMainOverlay.setTextColor(getColor(R.color.green))
        } else {
            tvMainOverlay.text = if (!captureError.isNullOrBlank()) {
                getString(R.string.main_overlay_error, captureError)
            } else {
                getString(R.string.main_overlay_stopped)
            }
            tvMainOverlay.setTextColor(
                getColor(if (!captureError.isNullOrBlank()) R.color.red else R.color.text_secondary),
            )
        }
        btnStopOverlay.visibility = if (serviceRunning) View.VISIBLE else View.GONE
        btnOpenOverlay.text = getString(
            when {
                running -> R.string.main_btn_return_game
                serviceRunning -> R.string.main_btn_start_capture
                else -> R.string.main_btn_open_overlay
            },
        )

        when (if (NativeEngineHolder.isInitialized()) EngineBootstrap.State.Ready else EngineBootstrap.state) {
            EngineBootstrap.State.Ready -> {
                tvMainEngine.text = getString(R.string.main_engine_ready)
                tvMainEngine.setTextColor(getColor(R.color.green))
            }

            EngineBootstrap.State.Loading -> {
                tvMainEngine.text = getString(R.string.main_engine_loading)
                tvMainEngine.setTextColor(getColor(R.color.amber))
            }

            EngineBootstrap.State.Failed -> {
                tvMainEngine.text = getString(R.string.main_engine_failed_retry)
                tvMainEngine.setTextColor(getColor(R.color.red))
            }

            EngineBootstrap.State.Idle -> {
                tvMainEngine.text = getString(R.string.main_engine_idle)
                tvMainEngine.setTextColor(getColor(R.color.text_secondary))
            }
        }
    }

    private fun toast(text: String) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
    }

    private companion object {
        const val PREFS_NAME = "pokec"
        const val KEY_SETUP_DONE = "setup_completed"

        const val REQUEST_MEDIA_PROJECTION = 100
        const val REQUEST_NOTIFICATIONS = 101
        const val REQUEST_PICK_SCREENSHOT = 102
        const val REQUEST_PICK_DATA_PACK = 103
        const val REQUEST_UNKNOWN_APP_SOURCES = 104
        const val REFRESH_INTERVAL_MS = 500L
        const val STOP_SETTLE_MS = 800L
    }
}
