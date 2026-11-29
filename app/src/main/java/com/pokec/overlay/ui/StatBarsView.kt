package com.pokec.overlay.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import com.pokec.overlay.data.PokemonStats

/**
 * 六维条（与 Windows 卡片一致）：生命 / 攻击 / 防御 / 特攻 / 特防 / 速度，
 * 满值 180。整块自绘，避免 6 张卡片创建 36 个 ProgressBar。
 */
class StatBarsView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private val names = arrayOf("生命", "攻击", "防御", "特攻", "特防", "速度")
    private val values = IntArray(6)

    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF5C6777.toInt()
        textSize = sp(7.5f)
    }
    private val valuePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF1F2430.toInt()
        textSize = sp(7.5f)
        textAlign = Paint.Align.RIGHT
    }
    private val barBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFE9EDF2.toInt()
    }
    private val barFillPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    private val barRect = RectF()

    fun setStats(stats: PokemonStats?) {
        if (stats == null) {
            values.fill(0)
        } else {
            values[0] = stats.hp
            values[1] = stats.attack
            values[2] = stats.defense
            values[3] = stats.specialAttack
            values[4] = stats.specialDefense
            values[5] = stats.speed
        }
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val desiredHeight = dp(54)
        setMeasuredDimension(
            getDefaultSize(suggestedMinimumWidth, widthMeasureSpec),
            resolveSize(desiredHeight, heightMeasureSpec),
        )
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val left = paddingLeft + dp(26)
        val right = (w - paddingRight - dp(22)).coerceAtLeast(left + 1)
        barFillPaint.shader = LinearGradient(
            left.toFloat(), 0f, right.toFloat(), 0f,
            0xFF3A7DD4.toInt(), 0xFF5FB2E8.toInt(),
            Shader.TileMode.CLAMP,
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val contentHeight = height - paddingTop - paddingBottom
        if (contentHeight <= 0) return
        val rowHeight = contentHeight / 6f
        val barLeft = paddingLeft + dp(26).toFloat()
        val barRight = (width - paddingRight - dp(22)).toFloat().coerceAtLeast(barLeft + 1f)
        val barHeight = dp(4).toFloat()
        val radius = barHeight / 2f

        for (i in 0 until 6) {
            val centerY = paddingTop + rowHeight * i + rowHeight / 2f
            val baseline = centerY - (labelPaint.ascent() + labelPaint.descent()) / 2f

            canvas.drawText(names[i], paddingLeft.toFloat(), baseline, labelPaint)

            barRect.set(barLeft, centerY - barHeight / 2f, barRight, centerY + barHeight / 2f)
            canvas.drawRoundRect(barRect, radius, radius, barBgPaint)

            val fraction = (values[i].coerceIn(0, 180)) / 180f
            if (fraction > 0f) {
                barRect.right = barLeft + (barRight - barLeft) * fraction
                canvas.drawRoundRect(barRect, radius, radius, barFillPaint)
            }

            canvas.drawText(
                if (values[i] > 0) values[i].toString() else "—",
                (width - paddingRight).toFloat(),
                baseline,
                valuePaint,
            )
        }
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    private fun sp(value: Float): Float =
        value * resources.displayMetrics.scaledDensity
}
