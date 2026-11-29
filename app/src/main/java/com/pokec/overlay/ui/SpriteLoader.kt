package com.pokec.overlay.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import java.io.File
import java.util.concurrent.Executors

/**
 * 精灵图异步加载 + 内存缓存。
 * 图片来自 `filesDir/pokec/data/Champions_Sprite/<ID>/Champions_<ID>_Sprite.png`。
 */
class SpriteLoader(private val spriteRoot: File) {

    private val cache = object : LruCache<String, Bitmap>(32) {
        override fun sizeOf(key: String, value: Bitmap): Int = 1
    }
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "PokeC-SpriteLoader").apply { isDaemon = true }
    }
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var closed = false

    /** 回调在主线程执行；[onLoaded] 可能收到 null（图片缺失）。 */
    fun load(id: String, onLoaded: (Bitmap?) -> Unit) {
        if (id.isBlank()) {
            onLoaded(null)
            return
        }
        cache.get(id)?.let {
            onLoaded(it)
            return
        }
        executor.execute {
            val bitmap = cache.get(id) ?: decode(id)?.also { cache.put(id, it) }
            if (!closed) {
                mainHandler.post {
                    if (!closed) onLoaded(bitmap)
                }
            }
        }
    }

    fun shutdown() {
        closed = true
        executor.shutdownNow()
        cache.evictAll()
    }

    private fun decode(id: String): Bitmap? {
        val file = File(File(spriteRoot, id), "Champions_${id}_Sprite.png")
        if (!file.isFile) return null
        val options = BitmapFactory.Options().apply { inScaled = false }
        return BitmapFactory.decodeFile(file.absolutePath, options)
    }
}
