package com.pokec.overlay.updater

import android.content.Context
import android.util.Log
import com.pokec.overlay.CaptureState
import com.pokec.overlay.EngineBootstrap
import com.pokec.overlay.data.AssetDataInstaller

/**
 * 数据更新任务的状态桥：Activity 每 500 ms 轮询 [snapshot]，更新在后台线程
 * 继续执行，Activity 重建/退到后台不会中断。
 *
 * 更新期间悬浮窗未运行时，会先释放 native 识别核心以降低内存峰值；更新结束
 * 后（无论成功与否）重新预热。若悬浮窗仍在运行，则不动引擎，新资料在下次
 * 冷启动时生效。
 */
object DataUpdateManager {
    private const val TAG = "PokeC"

    data class State(
        val running: Boolean = false,
        val done: Int = 0,
        val total: Int = 0,
        val status: String = "",
        val finishedAt: Long = 0L,
        val result: DataUpdater.Result? = null,
    )

    @Volatile
    private var running = false

    @Volatile
    private var done = 0

    @Volatile
    private var total = 0

    @Volatile
    private var status = ""

    @Volatile
    private var finishedAt = 0L

    @Volatile
    private var result: DataUpdater.Result? = null

    fun snapshot(): State = State(running, done, total, status, finishedAt, result)

    /** 启动更新；已有任务在运行时返回 false。 */
    @Synchronized
    fun start(context: Context): Boolean {
        if (running) return false
        running = true
        done = 0
        total = 0
        status = "准备更新…"
        finishedAt = 0L
        result = null

        val appContext = context.applicationContext
        Thread({
            // 更新期间没有识别任务：先释放 native 模板，降低解析/序列化
            // data.json 时的内存峰值；结束时再重新预热。
            if (!CaptureState.serviceRunning) {
                runCatching { EngineBootstrap.unload() }
            }
            val finalResult = try {
                // 数据目录由 AssetDataInstaller 管理；这里只补齐内置模板（在线构建
                // 不产出模板），然后在该目录上从零或增量构建 data.json + 精灵图。
                AssetDataInstaller.ensureTemplates(appContext)
                val dataDir = AssetDataInstaller.dataDir(appContext)
                DataUpdater(
                    dataDir = dataDir,
                    onLog = { line ->
                        status = line
                        Log.i(TAG, line)
                    },
                    onProgress = { current, count ->
                        done = current
                        total = count
                    },
                ).run()
            } catch (t: Throwable) {
                DataUpdater.Result(
                    ok = false,
                    dataSaved = false,
                    summary = t.message ?: t.javaClass.simpleName,
                )
            }

            status = if (finalResult.ok) {
                "更新完成：${finalResult.summary}"
            } else {
                "更新失败：${finalResult.summary}"
            }
            result = finalResult
            finishedAt = System.currentTimeMillis()

            // 成功时记下来源（向导会展示），再恢复识别核心：成功时读取新资料，
            // 失败时恢复原有资料。在 running=false 之前发起，避免 Activity 重建时
            // showMain() 抢先预热；悬浮窗仍在运行时不动引擎，避免与识别冲突。
            if (finalResult.ok) {
                AssetDataInstaller.markOnlineSource(appContext)
            }
            if (!CaptureState.serviceRunning) {
                runCatching { EngineBootstrap.reload(appContext) }
            }
            running = false
        }, "PokeC-DataUpdater").start()
        return true
    }
}
