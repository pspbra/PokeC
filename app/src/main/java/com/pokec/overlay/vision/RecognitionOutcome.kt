package com.pokec.overlay.vision

import com.pokec.overlay.data.BattleMode
import org.json.JSONArray
import org.json.JSONObject

/** native 返回的单个槽位结果。 */
data class RecognizedSlot(
    val slot: Int,
    val id: String,
    val score: Double,
)

/**
 * `nativeRecognizeFile` / `nativeRecognizeFrame` 的 JSON 结果。
 *
 * C++ 只返回精灵 ID 与分数；中文名、属性、形态归一后的本体 ID 由 Kotlin
 * 数据层（[com.pokec.overlay.data.PokedexRepository]）补齐。悬浮面板是唯一
 * 的结果界面（截图识别与实时识别共用）。
 */
data class RecognitionOutcome(
    val ok: Boolean,
    val error: String?,
    val trigger: Boolean,
    val mode: String,
    val modeScore: Double,
    val valid: Boolean,
    val myValid: Boolean,
    val elapsedMs: Long,
    val frameWidth: Int,
    val frameHeight: Int,
    val slots: List<RecognizedSlot>,
    val mySlots: List<RecognizedSlot>,
) {
    val battleMode: BattleMode
        get() = BattleMode.fromKey(mode)

    fun modeLabel(): String = battleMode.displayName()

    /** 当前应该展示的队伍（true = 我方）。 */
    fun slotsFor(mySide: Boolean): List<RecognizedSlot> =
        if (mySide) mySlots else slots

    /** 单行摘要：模式 / Trigger / 帧尺寸 / 识别耗时。 */
    fun headline(): String = buildString {
        append(modeLabel())
        append(" · ")
        append(if (trigger) "Trigger 命中" else "Trigger 未命中")
        if (frameWidth > 0 && frameHeight > 0) {
            append(" · ").append(frameWidth).append('×').append(frameHeight)
        }
        append(" · ").append(elapsedMs).append(" ms")
    }

    companion object {
        fun parse(json: String): RecognitionOutcome {
            val obj = JSONObject(json)
            val ok = obj.optBoolean("ok", false)
            return RecognitionOutcome(
                ok = ok,
                error = if (ok) null else obj.optString("error").ifBlank { "native 返回失败" },
                trigger = obj.optBoolean("trigger", false),
                mode = obj.optString("mode", "unknown"),
                modeScore = obj.optDouble("modeScore", 0.0),
                valid = obj.optBoolean("valid", false),
                myValid = obj.optBoolean("myValid", false),
                elapsedMs = obj.optLong("elapsedMs", 0L),
                frameWidth = obj.optInt("frameWidth", 0),
                frameHeight = obj.optInt("frameHeight", 0),
                slots = parseSlots(obj.optJSONArray("enemy")),
                mySlots = parseSlots(obj.optJSONArray("my")),
            )
        }

        private fun parseSlots(array: JSONArray?): List<RecognizedSlot> {
            if (array == null) return emptyList()
            val out = ArrayList<RecognizedSlot>(array.length())
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                out += RecognizedSlot(
                    slot = item.optInt("slot", index),
                    id = item.optString("id"),
                    score = item.optDouble("score", 0.0),
                )
            }
            return out
        }
    }
}
