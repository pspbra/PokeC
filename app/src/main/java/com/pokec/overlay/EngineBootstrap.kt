package com.pokec.overlay

import android.content.Context
import android.util.Log
import com.pokec.overlay.vision.NativeEngineHolder

/**
 * 主界面进入后的后台识别核心预热。
 *
 * 解压数据由首次启动向导负责；模板加载（约 30–60 秒）放在这里，避免阻塞
 * 主界面。截图识别 / 悬浮面板识别即使先触发，也会通过 [NativeEngineHolder]
 * 的全局锁等待同一次初始化完成，不会重复加载。
 *
 * 数据更新完成后调用 [reload]：等待旧初始化结束、销毁旧引擎，再按新的
 * data.json / 精灵模板重新预热。generation 用于丢弃旧初始化线程的迟到结果。
 */
object EngineBootstrap {
    private const val TAG = "PokeC"

    enum class State { Idle, Loading, Ready, Failed }

    @Volatile
    var state: State = State.Idle
        private set

    @Volatile
    var errorMessage: String? = null
        private set

    @Volatile
    private var generation = 0

    fun start(context: Context) {
        val gen: Int
        synchronized(this) {
            if (state == State.Loading || state == State.Ready) return
            state = State.Loading
            errorMessage = null
            gen = ++generation
        }
        val appContext = context.applicationContext
        Thread({
            try {
                NativeEngineHolder.ensureInitialized(appContext)
                synchronized(this) {
                    if (generation == gen) state = State.Ready
                }
                Log.i(TAG, "engine bootstrap ready")
            } catch (t: Throwable) {
                Log.e(TAG, "engine bootstrap failed", t)
                synchronized(this) {
                    if (generation == gen) {
                        errorMessage = t.message ?: t.javaClass.simpleName
                        state = State.Failed
                    }
                }
            }
        }, "PokeC-EngineBootstrap").start()
    }

    /** 失败后重试（例如模板文件损坏、内存不足）。 */
    fun retry(context: Context) {
        synchronized(this) {
            if (state == State.Loading) return
            state = State.Idle
        }
        start(context)
    }

    /**
     * 更新数据前释放识别核心：更新器需要解析/序列化较大的 data.json，
     * 先释放 native 模板可以显著降低内存峰值。更新结束后调用 [reload]。
     * 只能在悬浮窗未运行（没有识别任务）时调用。
     */
    fun unload() {
        synchronized(this) {
            ++generation
            state = State.Idle
            errorMessage = null
        }
        NativeEngineHolder.release()
    }

    /**
     * 数据更新后重新加载识别核心。先等到任何进行中的初始化结束，再销毁旧
     * handle 并用新数据重新初始化；旧线程的迟到结果由 generation 丢弃。
     */
    fun reload(context: Context) {
        val appContext = context.applicationContext
        val gen: Int
        synchronized(this) {
            gen = ++generation
            state = State.Loading
            errorMessage = null
        }
        Thread({
            try {
                // ensureInitialized/release 共用 NativeEngineHolder 的锁：
                // 若旧初始化仍在进行，release 会等它结束后再释放。
                NativeEngineHolder.release()
                NativeEngineHolder.ensureInitialized(appContext)
                synchronized(this) {
                    if (generation == gen) state = State.Ready
                }
                Log.i(TAG, "engine reloaded with updated data")
            } catch (t: Throwable) {
                Log.e(TAG, "engine reload failed", t)
                synchronized(this) {
                    if (generation == gen) {
                        errorMessage = t.message ?: t.javaClass.simpleName
                        state = State.Failed
                    }
                }
            }
        }, "PokeC-EngineReload").start()
    }
}
