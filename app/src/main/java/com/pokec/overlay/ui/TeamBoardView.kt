package com.pokec.overlay.ui

import android.content.Context
import android.util.AttributeSet
import android.view.View.MeasureSpec
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import com.pokec.overlay.R
import com.pokec.overlay.data.BattleMode
import com.pokec.overlay.data.PokedexRepository
import com.pokec.overlay.vision.RecognitionOutcome
import kotlin.math.max

/**
 * 六只宝可梦的网格（Windows 主页面版式）：
 * - 横屏固定 3 列 × 2 行，网格**正好铺满**悬浮面板给出的高度，不再滚动；
 * - 每张卡片都是一个等大的单元格；卡片内容（名字行数、特性/相克数量）长短
 *   不一时，[FitCardCell] 会等比缩小内容以完整放下，避免像 ScrollView 那样
 *   需要上下拖动；
 * - 支持对方/我方两支队伍（复用同一网格，切换时整体刷新）；
 * - 内部固定 6 张卡片，识别结果通过 [bind] 刷新。
 */
class TeamBoardView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : ViewGroup(context, attrs) {

    private val cards = List(6) { PokemonCardView(context) }
    private val cells = List(6) { FitCardCell(context) }
    private var dialogPresenter: PokemonDialogPresenter? = null

    private val outer = dp(4)
    private val gap = dp(6)

    private var cellWidth = 0
    private var cellHeight = 0

    init {
        cards.forEachIndexed { index, card ->
            // 单元格负责画卡片底色；内容缩放后仍能保持整格铺满。
            card.view.setBackgroundResource(0)
            cells[index].addView(
                card.view,
                FrameLayout.LayoutParams(
                    LayoutParams.MATCH_PARENT,
                    LayoutParams.WRAP_CONTENT,
                ),
            )
            addView(cells[index])
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val heightMode = MeasureSpec.getMode(heightMeasureSpec)
        val horizontalInsets = paddingLeft + paddingRight + outer * 2 + gap * 2
        cellWidth = ((width - horizontalInsets) / COLUMNS).coerceAtLeast(1)

        var height = MeasureSpec.getSize(heightMeasureSpec)
        if (heightMode != MeasureSpec.EXACTLY) {
            // 非悬浮面板场景（理论上不会出现）：先按内容自然高度计算网格高度。
            var maxNatural = 0
            cells.forEach { cell ->
                cell.measure(
                    MeasureSpec.makeMeasureSpec(cellWidth, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
                )
                maxNatural = max(maxNatural, cell.measuredHeight)
            }
            val desired = paddingTop + paddingBottom + outer * 2 + gap + maxNatural * ROWS
            height = resolveSize(desired, heightMeasureSpec)
        }

        val verticalInsets = paddingTop + paddingBottom + outer * 2 + gap
        cellHeight = ((height - verticalInsets) / ROWS).coerceAtLeast(1)

        cells.forEach { cell ->
            cell.measure(
                MeasureSpec.makeMeasureSpec(cellWidth, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(cellHeight, MeasureSpec.EXACTLY),
            )
        }
        setMeasuredDimension(
            resolveSize(width, widthMeasureSpec),
            resolveSize(height, heightMeasureSpec),
        )
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        for (index in 0 until cells.size) {
            val column = index % COLUMNS
            val row = index / COLUMNS
            val left = paddingLeft + outer + column * (cellWidth + gap)
            val top = paddingTop + outer + row * (cellHeight + gap)
            cells[index].layout(left, top, left + cellWidth, top + cellHeight)
        }
    }

    /**
     * @param mySide 当前显示我方（true）还是对方（false）队伍
     * @param mode   对战模式，决定卡片“常见配置”弹窗使用单打/双打哪份使用率
     */
    fun bind(
        outcome: RecognitionOutcome?,
        pokedex: PokedexRepository?,
        loader: SpriteLoader?,
        mySide: Boolean,
        mode: BattleMode,
    ) {
        val sideName = context.getString(
            if (mySide) R.string.side_my else R.string.side_enemy,
        )
        val slots = outcome?.slotsFor(mySide).orEmpty()
        for (index in 0 until 6) {
            val slot = slots.firstOrNull { it.slot == index }
            val id = slot?.id.orEmpty()
            cards[index].bind(
                slot = index,
                id = id,
                confidence = slot?.score ?: 0.0,
                entry = if (id.isBlank()) null else pokedex?.byId(id),
                pokedex = pokedex,
                spriteLoader = loader,
                sideName = sideName,
                battleMode = mode,
            )
        }
    }

    fun clear(loader: SpriteLoader?, mode: BattleMode = BattleMode.Unknown) {
        bind(null, null, loader, mySide = false, mode = mode)
    }

    /** 设置面板内弹窗宿主；null 时卡片退回独立 Dialog（仅在非悬浮场景使用）。 */
    fun setDialogPresenter(presenter: PokemonDialogPresenter?) {
        dialogPresenter = presenter
        cards.forEach { it.setDialogPresenter(presenter) }
    }

    /** 关闭卡片上打开的“常见配置”/特性说明窗口（fallback Dialog 用）。 */
    fun dismissDialogs() {
        cards.forEach { it.dismissDialogs() }
    }

    /**
     * 固定大小的卡槽：背景铺满单元格；内容按单元格宽度测量后，如果比单元格高，
     * 就等比缩小（文字、图片、间距一起缩放）直到完整放下。这样信息多的卡片也
     * 不会把面板撑出滚动区域，六张卡片始终正好铺满页面。
     */
    private class FitCardCell(context: Context) : FrameLayout(context) {

        init {
            setBackgroundResource(R.drawable.bg_pokemon_card)
            clipChildren = true
            clipToPadding = true
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val width = MeasureSpec.getSize(widthMeasureSpec)
            val height = MeasureSpec.getSize(heightMeasureSpec)
            val child = getChildAt(0)
            if (MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.EXACTLY ||
                MeasureSpec.getMode(heightMeasureSpec) != MeasureSpec.EXACTLY ||
                child == null || width <= 0 || height <= 0
            ) {
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
                return
            }

            var scale = 1f
            if (measureAt(child, width, scale) > height) {
                // 以“缩放后的视觉高度不超过单元格”为目标，二分找最大的缩放比。
                // 测量宽度 = 单元格宽 / scale，因此缩放后横向仍正好铺满。
                var low = MIN_SCALE
                var high = 1f
                val lowHeight = measureAt(child, width, low)
                if (lowHeight * low <= height) {
                    repeat(FIT_SEARCH_STEPS) {
                        val mid = (low + high) / 2f
                        val midHeight = measureAt(child, width, mid)
                        if (midHeight * mid <= height) low = mid else high = mid
                    }
                    scale = low
                } else {
                    // 极长内容：允许低于 MIN_SCALE，宁可字小也不裁切信息。
                    scale = (height.toFloat() / lowHeight.coerceAtLeast(1))
                        .coerceIn(0.1f, MIN_SCALE)
                }
                val finalHeight = measureAt(child, width, scale)
                if (finalHeight * scale > height) {
                    scale = (height.toFloat() / finalHeight.coerceAtLeast(1))
                        .coerceIn(0.1f, scale)
                    measureAt(child, width, scale)
                }
            }

            child.scaleX = scale
            child.scaleY = scale
            child.pivotX = 0f
            child.pivotY = 0f
            setMeasuredDimension(width, height)
        }

        /** 按视觉宽度 width 测量子视图，返回其自然高度；缩放比为 scale。 */
        private fun measureAt(child: View, width: Int, scale: Float): Int {
            val measureWidth = (width / scale).toInt().coerceAtLeast(1)
            child.measure(
                MeasureSpec.makeMeasureSpec(measureWidth, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
            )
            return child.measuredHeight
        }

        override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
            val child = getChildAt(0) ?: return
            // 子 View 按缩放前的自然尺寸布局，绘制时由 scale 缩到单元格内。
            child.layout(0, 0, child.measuredWidth, child.measuredHeight)
        }
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    private companion object {
        const val COLUMNS = 3
        const val ROWS = 2
        const val FIT_SEARCH_STEPS = 5
        const val MIN_SCALE = 0.55f
    }
}
