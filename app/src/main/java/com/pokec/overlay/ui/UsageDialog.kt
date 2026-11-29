package com.pokec.overlay.ui

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.pokec.overlay.R
import com.pokec.overlay.data.BattleMode
import com.pokec.overlay.data.PokemonEntry
import com.pokec.overlay.data.UsageEntry
import com.pokec.overlay.data.UsageSet
import java.util.Locale
import kotlin.math.min

/**
 * “常见配置”窗口（Windows PokemonCard::showUsage）：
 * 常见招式 / 常见道具 / 常见性格三列，按当前对战模式取对应使用率；该模式
 * 缺数据时回退另一模式，并在标题下方注明。
 *
 * 悬浮面板使用 Service context，没有 Activity token；窗口改用
 * TYPE_APPLICATION_OVERLAY（SYSTEM_ALERT_WINDOW 已授权）。
 */
object UsageDialog {

    /**
     * 构建“常见配置”内容 View，可直接放进悬浮面板内部宿主（随面板横屏旋转）。
     * [onClose] 由关闭按钮触发。
     */
    fun build(
        context: Context,
        entry: PokemonEntry,
        mode: BattleMode,
        onClose: () -> Unit,
    ): View {
        val content = LayoutInflater.from(context).inflate(R.layout.dialog_usage, null)

        val usage = entry.usageFor(mode)
        val shownMode = BattleMode.fromKey(usage.format)
        val name = entry.nameZh.ifBlank { entry.nameEn } +
            if (entry.isMegaForm) context.getString(R.string.card_mega_tag) else ""

        val titleView = content.findViewById<TextView>(R.id.usage_title)
        titleView.text = if (mode == BattleMode.Unknown) {
            context.getString(R.string.usage_title_full, name)
        } else {
            context.getString(
                R.string.usage_title_full_mode,
                name,
                mode.displayName(),
            )
        }

        val contextParts = mutableListOf<String>()
        if (usage.season.isNotBlank()) {
            contextParts += context.getString(R.string.usage_season, usage.season)
        }
        if (shownMode != BattleMode.Unknown) {
            contextParts += shownMode.displayName()
        }
        if (usage.available) {
            contextParts += context.getString(R.string.usage_stats_note)
            if (mode != BattleMode.Unknown && shownMode != BattleMode.Unknown &&
                shownMode != mode
            ) {
                contextParts += context.getString(
                    R.string.usage_fallback,
                    mode.displayName(),
                    shownMode.displayName(),
                )
            }
        }
        val contextView = content.findViewById<TextView>(R.id.usage_context)
        contextView.text = if (contextParts.isEmpty()) {
            context.getString(R.string.usage_empty)
        } else {
            contextParts.joinToString(" · ")
        }

        fillColumn(
            context,
            content.findViewById(R.id.usage_moves_list),
            usage,
            Column.Moves,
        )
        fillColumn(
            context,
            content.findViewById(R.id.usage_items_list),
            usage,
            Column.Items,
        )
        fillColumn(
            context,
            content.findViewById(R.id.usage_natures_list),
            usage,
            Column.Natures,
        )

        content.findViewById<Button>(R.id.usage_close).setOnClickListener { onClose() }
        return content
    }

    /** 独立窗口版本（仅非悬浮场景 fallback；悬浮面板使用 [build] + 面板内宿主）。 */
    fun show(context: Context, entry: PokemonEntry, mode: BattleMode): Dialog? {
        val dialog = Dialog(context, android.R.style.Theme_Material_Light_Dialog_Alert)
        val content = build(context, entry, mode) { dialog.dismiss() }
        dialog.setContentView(content)
        dialog.setCanceledOnTouchOutside(true)

        val window = dialog.window ?: return null
        window.setType(
            if (context is Activity) {
                WindowManager.LayoutParams.TYPE_APPLICATION
            } else {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            },
        )
        window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        window.setDimAmount(0.35f)
        window.setGravity(Gravity.CENTER)

        try {
            dialog.show()
        } catch (t: Throwable) {
            Toast.makeText(
                context,
                context.getString(R.string.usage_open_failed, t.message ?: ""),
                Toast.LENGTH_SHORT,
            ).show()
            return null
        }

        val metrics = context.resources.displayMetrics
        val width = min(
            (metrics.widthPixels * 0.9f).toInt(),
            dp(context, 1100),
        ).coerceAtLeast(dp(context, 320))
        val height = min(
            (metrics.heightPixels * 0.82f).toInt(),
            dp(context, 700),
        ).coerceAtLeast(dp(context, 260))
        window.setLayout(width, height)
        return dialog
    }

    private enum class Column { Moves, Items, Natures }

    private fun fillColumn(
        context: Context,
        container: LinearLayout,
        usage: UsageSet,
        column: Column,
    ) {
        container.removeAllViews()
        val entries: List<UsageEntry> = when (column) {
            Column.Moves -> usage.moves
            Column.Items -> usage.items
            Column.Natures -> usage.natures
        }
        if (entries.isEmpty()) {
            container.addView(
                TextView(context).apply {
                    text = context.getString(R.string.usage_empty)
                    textSize = 9.5f
                    setTextColor(context.getColor(R.color.text_faint))
                    setPadding(0, dp(context, 4), 0, 0)
                },
            )
            return
        }

        container.addView(
            headerRow(
                context,
                context.getString(R.string.usage_rank),
                context.getString(R.string.usage_name),
                context.getString(R.string.usage_percent),
            ),
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        entries.forEach { entry ->
            container.addView(
                row(context, entry),
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
    }

    private fun headerRow(
        context: Context,
        rank: String,
        name: String,
        percent: String,
    ): LinearLayout {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        row.addView(
            cell(context, rank, dp(context, 22), 0f, R.color.text_faint, 8.5f, false),
        )
        row.addView(
            cell(context, name, 0, 1f, R.color.text_faint, 8.5f, false),
        )
        row.addView(
            cell(context, percent, dp(context, 46), 0f, R.color.text_faint, 8.5f, false),
        )
        return row
    }

    private fun row(context: Context, entry: UsageEntry): LinearLayout {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(context, 1), 0, dp(context, 1))
        }
        row.addView(
            cell(
                context,
                entry.rank.toString(),
                dp(context, 22),
                0f,
                R.color.text_secondary,
                10f,
                false,
            ),
        )
        row.addView(
            cell(
                context,
                entry.nameZh,
                0,
                1f,
                R.color.text_primary,
                10.5f,
                false,
            ),
        )
        row.addView(
            cell(
                context,
                String.format(Locale.US, "%.1f%%", entry.usagePercent),
                dp(context, 46),
                0f,
                R.color.text_secondary,
                10f,
                false,
            ),
        )
        return row
    }

    private fun cell(
        context: Context,
        text: String,
        widthPx: Int,
        weight: Float,
        colorRes: Int,
        textSizeSp: Float,
        bold: Boolean,
    ): TextView = TextView(context).apply {
        this.text = text
        textSize = textSizeSp
        setTextColor(context.getColor(colorRes))
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        if (bold) typeface = Typeface.DEFAULT_BOLD
        layoutParams = LinearLayout.LayoutParams(
            widthPx,
            LinearLayout.LayoutParams.WRAP_CONTENT,
            weight,
        )
    }

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()
}
