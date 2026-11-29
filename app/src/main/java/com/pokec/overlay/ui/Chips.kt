package com.pokec.overlay.ui

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.widget.TextView
import com.pokec.overlay.R
import com.pokec.overlay.data.BattleMode
import com.pokec.overlay.vision.RecognitionOutcome

/** 生成圆角属性/状态徽章（纯代码，避免为每种颜色新建 drawable）。 */
object Chips {
    fun make(
        context: Context,
        text: String,
        color: Int,
        textSizeSp: Float = 10f,
    ): TextView = TextView(context).apply {
        this.text = text
        setTextColor(Color.WHITE)
        textSize = textSizeSp
        gravity = Gravity.CENTER
        includeFontPadding = false
        setPadding(dp(context, 5), dp(context, 1), dp(context, 5), dp(context, 1))
        background = rounded(color, dp(context, 4).toFloat())
    }

    /** 把已有 TextView 改成指定颜色的徽章（用于模式/状态标签）。 */
    fun style(view: TextView, color: Int, textSizeSp: Float = 10f) {
        view.setTextColor(Color.WHITE)
        view.textSize = textSizeSp
        view.gravity = Gravity.CENTER
        view.includeFontPadding = false
        val paddingH = dp(view.context, 7)
        val paddingV = dp(view.context, 2)
        view.setPadding(paddingH, paddingV, paddingH, paddingV)
        view.background = rounded(color, dp(view.context, 6).toFloat())
    }

    fun rounded(color: Int, radiusPx: Float): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx
            setColor(color)
        }

    /** 模式徽章：单打蓝 / 双打橙 / 未判定灰。 */
    fun applyMode(context: Context, view: TextView, outcome: RecognitionOutcome?) {
        val (text, color) = when (outcome?.battleMode) {
            BattleMode.Single -> context.getString(R.string.mode_single) to
                context.getColor(R.color.accent)

            BattleMode.Double -> context.getString(R.string.mode_double) to
                context.getColor(R.color.orange)

            else -> context.getString(R.string.mode_unknown) to
                context.getColor(R.color.text_faint)
        }
        view.text = text
        style(view, color, 11f)
    }

    /** Trigger 徽章：命中绿 / 未命中红 / 尚无结果灰。 */
    fun applyTrigger(context: Context, view: TextView, outcome: RecognitionOutcome?) {
        val (text, color) = when {
            outcome == null ->
                context.getString(R.string.trigger_none) to context.getColor(R.color.text_faint)
            outcome.trigger ->
                context.getString(R.string.trigger_hit) to context.getColor(R.color.green)
            else ->
                context.getString(R.string.trigger_miss) to context.getColor(R.color.red)
        }
        view.text = text
        style(view, color, 11f)
    }

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()
}
