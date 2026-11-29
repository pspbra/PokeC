package com.pokec.overlay.ui

import android.content.Context
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import kotlin.math.roundToInt

/**
 * 强制横屏容器。
 *
 * 窗口仍是系统当前方向（可能是竖屏），但内容始终按“长边为宽、短边为高”的横屏
 * 尺寸布局；竖屏时把内容旋转 90°，使其在竖着拿手机时也以横屏姿态显示。
 * 内容占铺满屏幕的 90%，四周各留 5% 露出游戏画面。
 *
 * FrameLayout 的触摸分发会使用子 View 的逆变换矩阵，因此按钮/滚动坐标仍然正确。
 * [setCornerView] 把关闭按钮放在内容可见矩形的右上角（按内容自身方向：
 * 横屏在屏幕右上角；竖屏内容旋转后对应屏幕右下角）。
 */
class ForcedLandscapeFrame @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : FrameLayout(context, attrs) {

    private var content: View? = null
    private var contentWidth = 0
    private var contentHeight = 0
    private var cornerView: View? = null

    fun setContent(view: View) {
        content?.let { removeView(it) }
        content = view
        addView(view, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        updateLayout(width, height)
    }

    /** 添加右上角视图（关闭按钮）；圆心对准 90% 内容矩形的右上角。 */
    fun setCornerView(view: View, width: Int, height: Int) {
        cornerView?.let { removeView(it) }
        cornerView = view
        addView(
            view,
            LayoutParams(width, height).apply {
                gravity = Gravity.TOP or Gravity.RIGHT
            },
        )
        updateCornerMargins()
        post { updateCornerMargins() }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updateLayout(w, h)
        updateCornerMargins()
    }

    /**
     * 可见内容矩形永远是居中的 90%，但竖屏时内容会顺时针旋转 90°：
     * - 横屏（内容不旋转）：内容右上角 = 屏幕右上角（右/上各 5% 内）；
     * - 竖屏（内容旋转 90°）：内容右上角会转到屏幕右下角，因此改用 BOTTOM|RIGHT。
     * 这样用户把手机横过来阅读面板时，× 始终在六卡矩形的右上角。
     */
    private fun updateCornerMargins() {
        val corner = cornerView ?: return
        if (width <= 0 || height <= 0) return
        val lp = corner.layoutParams as? LayoutParams ?: return
        val halfWidth = corner.measuredWidth.takeIf { it > 0 }?.div(2f)
            ?: (lp.width / 2f)
        val halfHeight = corner.measuredHeight.takeIf { it > 0 }?.div(2f)
            ?: (lp.height / 2f)
        val rightMargin = (width * 0.05f - halfWidth).roundToInt().coerceAtLeast(0)
        val topMargin = (height * 0.05f - halfHeight).roundToInt().coerceAtLeast(0)
        if (height > width) {
            // 竖屏：内容旋转 90°，右上角对应屏幕右下角。
            lp.gravity = Gravity.BOTTOM or Gravity.RIGHT
            lp.rightMargin = rightMargin
            lp.bottomMargin = topMargin
            lp.topMargin = 0
        } else {
            lp.gravity = Gravity.TOP or Gravity.RIGHT
            lp.rightMargin = rightMargin
            lp.topMargin = topMargin
            lp.bottomMargin = 0
        }
        corner.layoutParams = lp
        corner.requestLayout()
    }

    private fun updateLayout(windowWidth: Int, windowHeight: Int) {
        val child = content ?: return
        if (windowWidth <= 0 || windowHeight <= 0) return
        val portrait = windowWidth < windowHeight
        // 展开区域为铺满屏幕的 90%，四周留 5% 露出游戏画面。
        val landscapeWidth = if (portrait) windowHeight else windowWidth
        val landscapeHeight = if (portrait) windowWidth else windowHeight
        contentWidth = (landscapeWidth * 0.9f).toInt().coerceAtLeast(1)
        contentHeight = (landscapeHeight * 0.9f).toInt().coerceAtLeast(1)
        val lp = child.layoutParams as? LayoutParams
            ?: LayoutParams(contentWidth, contentHeight)
        if (lp.width != contentWidth || lp.height != contentHeight) {
            lp.width = contentWidth
            lp.height = contentHeight
            lp.gravity = Gravity.CENTER
            child.layoutParams = lp
        }
        // 竖屏时顺时针旋转 90°；手机上把手机横过来即可正着看。
        child.rotation = if (portrait) 90f else 0f
    }
}
