package com.pokec.overlay

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import kotlin.math.hypot

/**
 * 可拖动的悬浮图标（与 App 启动图标一致，尺寸为原气泡的 2/3）。
 *
 * 点击 = 打开/收起识别面板；长按 = 停止捕获。
 * 图标本身是 WindowManager 的独立窗口，视图尺寸由创建窗口时的 LayoutParams 决定。
 */
class OverlayBubble(
    context: Context,
    private val onTap: () -> Unit,
    private val onLongPress: () -> Unit,
) : View(context) {

    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val icon: Bitmap? = BitmapFactory.decodeResource(context.resources, R.drawable.bubble_icon)
    private val iconBounds = RectF()

    private var windowManager: WindowManager? = null
    private var layoutParams: WindowManager.LayoutParams? = null

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val handler = Handler(Looper.getMainLooper())

    private var downRawX = 0f
    private var downRawY = 0f
    private var startX = 0
    private var startY = 0
    private var moved = false
    private var longPressed = false

    private val longPressRunnable = Runnable {
        if (!moved) {
            longPressed = true
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            onLongPress()
        }
    }

    init {
        isClickable = true
        contentDescription = context.getString(R.string.overlay_bubble_desc)
    }

    fun bindWindow(windowManager: WindowManager, params: WindowManager.LayoutParams) {
        this.windowManager = windowManager
        this.layoutParams = params
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val bitmap = icon ?: return
        iconBounds.set(0f, 0f, width.toFloat(), height.toFloat())
        canvas.drawBitmap(bitmap, null, iconBounds, iconPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downRawX = event.rawX
                downRawY = event.rawY
                startX = layoutParams?.x ?: 0
                startY = layoutParams?.y ?: 0
                moved = false
                longPressed = false
                handler.postDelayed(longPressRunnable, LONG_PRESS_MS)
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val dx = event.rawX - downRawX
                val dy = event.rawY - downRawY
                if (!moved && hypot(dx, dy) > touchSlop) {
                    moved = true
                    handler.removeCallbacks(longPressRunnable)
                }
                if (moved) {
                    updatePosition(startX + dx, startY + dy)
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                handler.removeCallbacks(longPressRunnable)
                if (!moved && !longPressed) {
                    performClick()
                }
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                handler.removeCallbacks(longPressRunnable)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        onTap()
        return true
    }

    override fun onDetachedFromWindow() {
        handler.removeCallbacks(longPressRunnable)
        windowManager = null
        layoutParams = null
        super.onDetachedFromWindow()
    }

    private fun updatePosition(rawX: Float, rawY: Float) {
        val params = layoutParams ?: return
        val windowManager = windowManager ?: return
        if (params.width <= 0 || params.height <= 0) return

        val (screenWidth, screenHeight) = screenSize(windowManager)
        params.x = rawX.toInt().coerceIn(0, (screenWidth - params.width).coerceAtLeast(0))
        params.y = rawY.toInt().coerceIn(0, (screenHeight - params.height).coerceAtLeast(0))
        try {
            windowManager.updateViewLayout(this, params)
        } catch (_: Throwable) {
            // 权限被撤销或窗口已被移除时忽略，下次触摸会自然失效。
        }
    }

    private fun screenSize(windowManager: WindowManager): Pair<Int, Int> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            return bounds.width() to bounds.height()
        }
        val metrics = resources.displayMetrics
        return metrics.widthPixels to metrics.heightPixels
    }

    private companion object {
        const val LONG_PRESS_MS = 550L
    }
}
