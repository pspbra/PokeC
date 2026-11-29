package com.pokec.overlay.ui

import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.text.TextUtils
import android.util.TypedValue
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.pokec.overlay.R
import com.pokec.overlay.data.BattleMode
import com.pokec.overlay.data.PokedexRepository
import com.pokec.overlay.data.PokemonAbility
import com.pokec.overlay.data.PokemonEntry
import kotlin.math.roundToInt

/**
 * 单只宝可梦卡片，布局与交互对齐 Windows 版 PokemonCard：
 * - 左列：主图（点击 mega 状态可切回本体）+ 形态标注 + mega 小图标 + 属性徽章；
 * - 右列：中文名（点击查看常见招式/道具/性格）/ 置信度 / 六维 / 特性（点击看说明）；
 * - 底部：按属性相克列出四倍弱点 / 弱点 / 抵抗 / 四倍抵抗 / 免疫。
 *
 * 识别图库不加载 mega 模板，但卡片允许在资料层面切换 mega 形态查看属性、
 * 六维与使用率（与 Windows 一致）。
 */
class PokemonCardView(private val context: Context) {

    val view: View = LayoutInflater.from(context).inflate(R.layout.view_pokemon_card, null)

    private val slotLabel: TextView = view.findViewById(R.id.card_slot)
    private val sprite: ImageView = view.findViewById(R.id.card_sprite)
    private val formSuffix: TextView = view.findViewById(R.id.card_form_suffix)
    private val megaRow: LinearLayout = view.findViewById(R.id.card_mega_row)
    private val typeChips: FlowLayout = view.findViewById(R.id.card_types)
    private val nameLabel: TextView = view.findViewById(R.id.card_name)
    private val confidenceLabel: TextView = view.findViewById(R.id.card_confidence)
    private val statBars: StatBarsView = view.findViewById(R.id.card_stats)
    private val abilityChips: FlowLayout = view.findViewById(R.id.card_abilities)
    private val matchupContainer: LinearLayout = view.findViewById(R.id.card_matchups)

    private var pokedex: PokedexRepository? = null
    private var loader: SpriteLoader? = null
    private var sideName: String = context.getString(R.string.side_enemy)
    private var battleMode: BattleMode = BattleMode.Unknown
    private var slotIndex = 0
    private var confidence = 0.0

    /** 本体 ID（mega 条目会归到本体）与当前显示形态 ID。 */
    private var baseId = ""
    private var currentId = ""

    /** 异步精灵回调的防串图标记。 */
    private var spriteToken = ""

    private var usageDialog: Dialog? = null
    private var abilityDialog: Dialog? = null
    private var dialogPresenter: PokemonDialogPresenter? = null

    init {
        sprite.setOnClickListener {
            // 点击主图：当前是 mega 形态时切回本体
            if (baseId.isNotEmpty() && currentId.isNotEmpty() && currentId != baseId) {
                applyForm(baseId)
            }
        }
        nameLabel.setOnClickListener { showUsage() }
        applyClickableBackground(nameLabel)
    }

    /**
     * @param sideName 标题前缀（对方/我方）
     * @param battleMode 对战模式，决定“常见配置”使用单打还是双打资料
     */
    fun bind(
        slot: Int,
        id: String,
        confidence: Double,
        entry: PokemonEntry?,
        pokedex: PokedexRepository?,
        spriteLoader: SpriteLoader?,
        sideName: String,
        battleMode: BattleMode,
    ) {
        dismissDialogs()
        slotIndex = slot
        this.confidence = confidence.coerceIn(0.0, 1.0)
        this.pokedex = pokedex
        this.loader = spriteLoader
        this.sideName = sideName
        this.battleMode = battleMode
        baseId = ""
        currentId = ""
        spriteToken = ""
        slotLabel.text = context.getString(
            R.string.card_slot_title_side,
            sideName,
            slot + 1,
        )
        sprite.setImageDrawable(null)
        sprite.isClickable = false
        sprite.contentDescription = null
        formSuffix.visibility = View.GONE
        formSuffix.text = ""
        megaRow.removeAllViews()
        megaRow.visibility = View.GONE
        typeChips.removeAllViews()
        abilityChips.removeAllViews()
        matchupContainer.removeAllViews()
        statBars.setStats(null)
        confidenceLabel.text = ""
        nameLabel.isClickable = false
        nameLabel.contentDescription = null

        if (entry == null) {
            slotLabel.text = context.getString(
                if (id.isBlank()) {
                    R.string.card_slot_title_unknown
                } else {
                    R.string.card_slot_title_missing
                },
                sideName,
                slot + 1,
            )
            nameLabel.text = if (id.isBlank()) {
                context.getString(R.string.card_unknown)
            } else {
                context.getString(R.string.card_missing_data, id)
            }
            confidenceLabel.text = if (id.isBlank()) "" else confidenceText(confidence)
            if (id.isNotBlank()) {
                spriteToken = id
                loader?.load(id) { bitmap ->
                    if (spriteToken == id) sprite.setImageBitmap(bitmap)
                }
            }
            return
        }

        baseId = pokedex?.baseIdFor(id) ?: id
        sprite.isClickable = true
        applyForm(id)
    }

    private fun applyForm(indexId: String) {
        val dex = pokedex ?: return
        val entry = dex.byId(indexId) ?: return
        currentId = indexId
        spriteToken = indexId
        slotLabel.text = context.getString(
            R.string.card_slot_title_side,
            sideName,
            slotIndex + 1,
        )

        loader?.load(indexId) { bitmap ->
            if (spriteToken == indexId) sprite.setImageBitmap(bitmap)
        }
        sprite.contentDescription = if (entry.isMegaForm) {
            context.getString(R.string.card_sprite_revert)
        } else {
            context.getString(R.string.card_sprite_hint, entry.nameZh)
        }

        val formTag = if (entry.isMegaForm) {
            context.getString(R.string.card_mega_tag)
        } else {
            dex.formTag(indexId)
        }
        nameLabel.text = entry.nameZh.ifBlank { entry.nameEn } + formTag
        nameLabel.isClickable = true
        nameLabel.contentDescription = context.getString(R.string.card_name_desc)
        confidenceLabel.text = confidenceText(confidence)

        fillTypeChips(entry.typesZh)
        statBars.setStats(entry.stats)
        fillAbilities(entry.abilities)
        fillMatchups(entry.typesZh)

        // 大图标下方形态标注：mega 形态显示 suffix（如 MX/MY），本体为空
        val suffix = if (entry.isMegaForm) entry.suffix else ""
        formSuffix.text = suffix
        formSuffix.visibility = if (suffix.isBlank()) View.GONE else View.VISIBLE

        rebuildMegaButtons(indexId)
    }

    /**
     * mega 形态按钮（Windows 行为）：
     * - 显示本体时：列出全部 mega 小图标，图标下方标注 suffix；
     * - 显示 mega 时：除当前形态外的其它 mega + 一个本体按钮（本体按钮无 suffix）。
     */
    private fun rebuildMegaButtons(currentIndexId: String) {
        val dex = pokedex ?: return
        megaRow.removeAllViews()

        val showingMega = currentIndexId != baseId
        if (showingMega && baseId.isNotBlank() && dex.byId(baseId) != null) {
            addMegaButton(baseId, "", context.getString(R.string.card_form_base))
        }
        for (megaId in dex.megaVariantIds(baseId)) {
            if (megaId == currentIndexId) continue
            val megaEntry = dex.byId(megaId) ?: continue
            addMegaButton(
                megaId,
                megaEntry.suffix,
                context.getString(R.string.card_form_switch, megaEntry.nameZh),
            )
        }
        megaRow.visibility = if (megaRow.childCount > 0) View.VISIBLE else View.GONE
    }

    private fun addMegaButton(indexId: String, suffix: String, description: String) {
        val cell = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            contentDescription = description
            setPadding(dp(1), dp(1), dp(1), dp(1))
            background = Chips.rounded(0xFFE6EBF2.toInt(), dp(4).toFloat())
            setOnClickListener { applyForm(indexId) }
        }
        val thumb = ImageView(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(22), dp(22))
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = null
        }
        loader?.load(indexId) { bitmap -> thumb.setImageBitmap(bitmap) }
        cell.addView(thumb)
        if (suffix.isNotBlank()) {
            val tag = TextView(context).apply {
                text = suffix
                textSize = 6.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(context.getColor(R.color.amber))
                gravity = Gravity.CENTER
                includeFontPadding = false
            }
            cell.addView(tag)
        }
        megaRow.addView(
            cell,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = dp(2) },
        )
    }

    private fun confidenceText(confidence: Double): String =
        context.getString(
            R.string.card_confidence,
            (confidence.coerceIn(0.0, 1.0) * 100).roundToInt(),
        )

    private fun fillTypeChips(types: List<String>) {
        typeChips.removeAllViews()
        types.filter { it.isNotBlank() }.forEach { type ->
            typeChips.addView(Chips.make(context, type, TypeChart.colorOf(type), 8.5f))
        }
    }

    private fun fillAbilities(abilities: List<PokemonAbility>) {
        abilityChips.removeAllViews()
        if (abilities.isEmpty()) {
            abilityChips.addView(
                TextView(context).apply {
                    text = context.getString(R.string.card_no_abilities)
                    textSize = 8.5f
                    setTextColor(context.getColor(R.color.text_secondary))
                },
            )
            return
        }
        abilities.forEach { ability ->
            val label = TextView(context).apply {
                text = ability.nameZh.ifBlank { ability.nameEn }
                textSize = 9f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(context.getColor(R.color.amber))
                setPadding(dp(3), dp(1), dp(3), dp(1))
                isClickable = true
                isFocusable = true
                contentDescription = context.getString(R.string.card_ability_desc)
                applyClickableBackground(this)
                setOnClickListener { showAbilityDialog(ability) }
            }
            abilityChips.addView(label)
        }
    }

    /** 由悬浮面板注入：弹窗显示在面板内部，随强制横屏一起旋转。 */
    fun setDialogPresenter(presenter: PokemonDialogPresenter?) {
        dialogPresenter = presenter
    }

    private fun showAbilityDialog(ability: PokemonAbility) {
        dismissAbilityDialog()
        val title = ability.nameZh.ifBlank { ability.nameEn }
        val description = ability.descriptionZh.trim()
            .ifEmpty { context.getString(R.string.card_ability_no_desc) }
        val presenter = dialogPresenter
        if (presenter != null) {
            presenter.show(
                MessageDialog.build(context, title, description) { presenter.dismiss() },
            )
            return
        }
        val dialogContext = if (context is Activity) {
            context
        } else {
            ContextThemeWrapper(context, android.R.style.Theme_Material_Light_Dialog_Alert)
        }
        val dialog = AlertDialog.Builder(dialogContext)
            .setTitle(title)
            .setMessage(description)
            .setPositiveButton(android.R.string.ok, null)
            .create()
        // 悬浮面板使用 Service context，没有 Activity token；改为 overlay 类型窗口
        // （SYSTEM_ALERT_WINDOW 已授权），否则 show() 会 BadTokenException。
        dialog.window?.setType(
            if (context is Activity) {
                WindowManager.LayoutParams.TYPE_APPLICATION
            } else {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            },
        )
        dialog.setOnDismissListener {
            if (abilityDialog === dialog) abilityDialog = null
        }
        abilityDialog = dialog
        try {
            dialog.show()
            dialog.window?.setLayout(
                (screenWidth() * 0.72f).toInt().coerceAtLeast(dp(240)),
                WindowManager.LayoutParams.WRAP_CONTENT,
            )
        } catch (_: Throwable) {
            // 悬浮窗权限被撤销等极端情况下退回 Toast，避免直接闪退。
            Toast.makeText(context, "$title\n$description", Toast.LENGTH_LONG).show()
        }
    }

    private fun showUsage() {
        val dex = pokedex ?: return
        if (currentId.isBlank()) return
        val entry = dex.byId(currentId) ?: return
        dismissUsageDialog()
        val presenter = dialogPresenter
        if (presenter != null) {
            presenter.show(
                UsageDialog.build(context, entry, battleMode) { presenter.dismiss() },
            )
            return
        }
        val dialog = UsageDialog.show(context, entry, battleMode)
        usageDialog = dialog
        dialog?.setOnDismissListener {
            if (usageDialog == dialog) usageDialog = null
        }
    }

    private fun fillMatchups(types: List<String>) {
        matchupContainer.removeAllViews()
        val matchup = TypeChart.matchup(types)
        addMatchupRow(
            context.getString(R.string.matchup_four_weak),
            Color.rgb(0x8F, 0x1F, 0x1F),
            matchup.fourTimesWeak,
        )
        addMatchupRow(
            context.getString(R.string.matchup_weak),
            Color.rgb(0xC2, 0x3B, 0x3B),
            matchup.weak,
        )
        addMatchupRow(
            context.getString(R.string.matchup_resist),
            Color.rgb(0x2F, 0x8F, 0x4E),
            matchup.halfResist,
        )
        addMatchupRow(
            context.getString(R.string.matchup_four_resist),
            Color.rgb(0x1C, 0x6B, 0x38),
            matchup.quarterResist,
        )
        addMatchupRow(
            context.getString(R.string.matchup_immune),
            Color.rgb(0x14, 0x53, 0x2D),
            matchup.immune,
        )
    }

    private fun addMatchupRow(title: String, titleColor: Int, types: List<String>) {
        if (types.isEmpty()) return

        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
        }
        row.addView(
            TextView(context).apply {
                text = title
                textSize = 8.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(titleColor)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(
                    dp(42),
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                )
            },
        )
        val flow = FlowLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            horizontalSpacing = dp(2)
            verticalSpacing = dp(1)
        }
        types.forEach { type ->
            flow.addView(Chips.make(context, type, TypeChart.colorOf(type), 8f))
        }
        row.addView(flow)

        matchupContainer.addView(
            row,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
    }

    /** 关闭卡片上打开的使用率/特性窗口。 */
    fun dismissDialogs() {
        dismissUsageDialog()
        dismissAbilityDialog()
    }

    private fun dismissUsageDialog() {
        usageDialog?.dismiss()
        usageDialog = null
    }

    private fun dismissAbilityDialog() {
        abilityDialog?.dismiss()
        abilityDialog = null
    }

    private fun applyClickableBackground(view: View) {
        val value = TypedValue()
        if (context.theme.resolveAttribute(
                android.R.attr.selectableItemBackground,
                value,
                true,
            )
        ) {
            view.setBackgroundResource(value.resourceId)
        }
    }

    private fun screenWidth(): Int = context.resources.displayMetrics.widthPixels

    private fun dp(value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()
}
