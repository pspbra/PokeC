package com.pokec.overlay.ui

import android.content.Context
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup
import kotlin.math.max

/**
 * 极简流式布局：子视图从左到右排列，超出宽度自动换行。
 * 用于属性徽章、特性名称与相克徽章（不引入 AndroidX / Flexbox）。
 */
class FlowLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : ViewGroup(context, attrs) {

    var horizontalSpacing: Int = dp(3)
    var verticalSpacing: Int = dp(2)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val widthMode = MeasureSpec.getMode(widthMeasureSpec)
        val widthSize = MeasureSpec.getSize(widthMeasureSpec)
        val available = if (widthMode == MeasureSpec.UNSPECIFIED) {
            Int.MAX_VALUE
        } else {
            (widthSize - paddingLeft - paddingRight).coerceAtLeast(0)
        }

        var lineWidth = 0
        var lineHeight = 0
        var totalHeight = 0
        var maxLineWidth = 0

        for (index in 0 until childCount) {
            val child = getChildAt(index)
            if (child.visibility == GONE) continue
            measureChild(
                child,
                MeasureSpec.makeMeasureSpec(available, MeasureSpec.AT_MOST),
                heightMeasureSpec,
            )
            val childWidth = child.measuredWidth
            val childHeight = child.measuredHeight

            if (lineWidth > 0 && lineWidth + horizontalSpacing + childWidth > available) {
                maxLineWidth = max(maxLineWidth, lineWidth)
                totalHeight += lineHeight + verticalSpacing
                lineWidth = 0
                lineHeight = 0
            }
            lineWidth += (if (lineWidth > 0) horizontalSpacing else 0) + childWidth
            lineHeight = max(lineHeight, childHeight)
        }
        maxLineWidth = max(maxLineWidth, lineWidth)
        totalHeight += lineHeight

        val measuredWidth = if (widthMode == MeasureSpec.UNSPECIFIED) maxLineWidth else widthSize
        setMeasuredDimension(
            resolveSize(measuredWidth + paddingLeft + paddingRight, widthMeasureSpec),
            resolveSize(totalHeight + paddingTop + paddingBottom, heightMeasureSpec),
        )
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val available = (r - l - paddingLeft - paddingRight).coerceAtLeast(0)
        var x = paddingLeft
        var y = paddingTop
        var lineHeight = 0

        for (index in 0 until childCount) {
            val child = getChildAt(index)
            if (child.visibility == GONE) continue
            val childWidth = child.measuredWidth
            val childHeight = child.measuredHeight

            if (x > paddingLeft && x + childWidth > paddingLeft + available) {
                x = paddingLeft
                y += lineHeight + verticalSpacing
                lineHeight = 0
            }
            child.layout(x, y, x + childWidth, y + childHeight)
            x += childWidth + horizontalSpacing
            lineHeight = max(lineHeight, childHeight)
        }
    }

    override fun generateDefaultLayoutParams(): ViewGroup.LayoutParams =
        ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()
}
