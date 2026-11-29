package com.pokec.overlay

import android.content.Context
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import com.pokec.overlay.data.BattleMode
import com.pokec.overlay.data.PokedexRepository
import com.pokec.overlay.ui.ForcedLandscapeFrame
import com.pokec.overlay.ui.PokemonDialogPresenter
import com.pokec.overlay.ui.SpriteLoader
import com.pokec.overlay.ui.TeamBoardView
import com.pokec.overlay.vision.RecognitionOutcome

/**
 * 悬浮队伍面板（极简强制横屏版）：
 * - 窗口跟随系统方向，但内容始终按横屏尺寸渲染；竖屏时整块内容旋转 90°；
 * - 六张宝可梦卡片占满横屏，固定 3 列 × 2 行，信息多时在卡片内等比缩小，
 *   不出现上下滚动；
 * - 面板内右上角只有“我方/对方”半透明按钮；“×”是圆形按钮，位于六卡矩形
 *   之外，圆心正好落在矩形右上角；
 * - “常见配置/特性说明”显示在面板内部的宿主中，随面板一起横屏旋转；
 * - 识别进度/错误用底部短暂浮层显示，不占布局空间。
 */
class OverlayPanel(
    private val context: Context,
    onToggleTeam: () -> Unit,
    onCollapse: () -> Unit,
) {
    private val host = ForcedLandscapeFrame(context)
    private val contentView: View = LayoutInflater.from(context)
        .inflate(R.layout.overlay_team_panel, null)
    val view: View = host

    private val teamBoard: TeamBoardView = contentView.findViewById(R.id.panel_team_board)
    private val btnToggleTeam: TextView = contentView.findViewById(R.id.panel_toggle_team)
    private val statusText: TextView = contentView.findViewById(R.id.panel_status)
    private val dialogHost: FrameLayout = contentView.findViewById(R.id.panel_dialog_host)

    private val closeSize = dp(29)
    private val closeButton: TextView = TextView(context).apply {
        text = context.getString(R.string.panel_close)
        textSize = 15f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(context.getColor(R.color.on_accent))
        gravity = Gravity.CENTER
        includeFontPadding = false
        setBackgroundResource(R.drawable.bg_overlay_close)
        isClickable = true
        isFocusable = true
        contentDescription = context.getString(R.string.panel_close_desc)
        setOnClickListener { onCollapse() }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var windowManager: WindowManager? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var displayMy = false
    private var busy = false

    private val hideStatusRunnable = Runnable { hideStatus() }

    init {
        host.setContent(contentView)
        // 关闭按钮不随内容旋转：由宿主把它摆在六卡矩形（旋转后）的右上角。
        host.setCornerView(closeButton, closeSize, closeSize)
        btnToggleTeam.setOnClickListener { onToggleTeam() }
        // 内容根 View 已设置为 clickable，点击卡片空白/间隙会被它吸收，
        // 不再触发“点击任意位置关闭面板”；关闭只由圆形 × 完成。
        dialogHost.setOnClickListener { clearDialog() }
        teamBoard.setDialogPresenter(object : PokemonDialogPresenter {
            override fun show(content: View) = showDialog(content)
            override fun dismiss() = clearDialog()
        })
    }

    fun bindWindow(windowManager: WindowManager, params: WindowManager.LayoutParams) {
        this.windowManager = windowManager
        this.layoutParams = params
    }

    fun params(): WindowManager.LayoutParams? = layoutParams

    fun isAttached(): Boolean = view.parent != null

    /** 识别中/出错时的底部浮层；busy=false 时隐藏。 */
    fun setBusy(busy: Boolean, message: String? = null) {
        this.busy = busy
        if (busy) {
            if (!message.isNullOrBlank()) showStatus(message, isError = false)
        } else {
            hideStatus()
        }
    }

    /** 识别失败/Trigger 未命中：短暂显示红色浮层，不占空间。 */
    fun showError(message: String) {
        showStatus(message, isError = true, autoHideMs = 4000L)
    }

    private fun showStatus(text: String, isError: Boolean, autoHideMs: Long = 0L) {
        mainHandler.removeCallbacks(hideStatusRunnable)
        statusText.text = text
        statusText.setTextColor(
            if (isError) 0xFFFF8A80.toInt() else context.getColor(R.color.on_accent),
        )
        statusText.visibility = View.VISIBLE
        if (autoHideMs > 0L) {
            mainHandler.postDelayed(hideStatusRunnable, autoHideMs)
        }
    }

    private fun hideStatus() {
        mainHandler.removeCallbacks(hideStatusRunnable)
        statusText.visibility = View.GONE
    }

    /** 面板内弹窗宿主：随面板横屏旋转，不另开 Dialog 窗口。 */
    private fun showDialog(content: View) {
        dialogHost.removeAllViews()
        content.isClickable = true
        content.setOnClickListener { } // 吸收内容区点击，只有外部遮罩关闭
        val margin = dp(20)
        dialogHost.addView(
            content,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ).apply { setMargins(margin, margin, margin, margin) },
        )
        dialogHost.visibility = View.VISIBLE
        dialogHost.bringToFront()
    }

    private fun clearDialog() {
        dialogHost.removeAllViews()
        dialogHost.visibility = View.GONE
    }

    /** 刷新六卡与右上角按钮文案。 */
    fun render(
        outcome: RecognitionOutcome?,
        pokedex: PokedexRepository?,
        spriteLoader: SpriteLoader?,
        displayMyTeam: Boolean,
    ) {
        clearDialog()
        displayMy = displayMyTeam
        btnToggleTeam.setText(
            if (displayMy) R.string.panel_switch_enemy else R.string.panel_switch_my,
        )
        teamBoard.bind(
            outcome,
            pokedex,
            spriteLoader,
            displayMy,
            outcome?.battleMode ?: BattleMode.Unknown,
        )

        if (busy) {
            // 识别进行中：保留 setBusy() 设置的进度浮层
        } else if (outcome != null && !outcome.trigger) {
            showStatus(
                context.getString(R.string.screenshot_trigger_warning),
                isError = true,
                autoHideMs = 5000L,
            )
        } else {
            hideStatus()
        }
    }

    fun dismissDialogs() {
        clearDialog()
        teamBoard.dismissDialogs()
    }

    fun detach() {
        mainHandler.removeCallbacksAndMessages(null)
        dismissDialogs()
        windowManager?.let { manager ->
            try {
                manager.removeView(view)
            } catch (_: Throwable) {
                // 权限被撤销或窗口已移除时忽略。
            }
        }
        windowManager = null
        layoutParams = null
    }

    private fun dp(value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()
}
