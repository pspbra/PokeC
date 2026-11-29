package com.pokec.overlay.data

import java.util.Locale

/**
 * 对战模式。与识别 JSON 的 `mode` 字段（"single" / "double" / "unknown"）对应，
 * 也用于选取单打/双打两份使用率数据（规则同 Windows PokemonEntry::usageFor）。
 */
enum class BattleMode {
    Unknown,
    Single,
    Double;

    fun key(): String = when (this) {
        Single -> "single"
        Double -> "double"
        Unknown -> "unknown"
    }

    fun displayName(): String = when (this) {
        Single -> "单打"
        Double -> "双打"
        Unknown -> "未判定"
    }

    companion object {
        fun fromKey(key: String?): BattleMode = when (key?.trim()?.lowercase(Locale.US)) {
            "single" -> Single
            "double" -> Double
            else -> Unknown
        }
    }
}
