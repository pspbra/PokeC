package com.pokec.overlay.ui

/**
 * 属性颜色与相克表（与 Windows 版 PokemonCard 保持一致）。
 *
 * 相克表只列出非 1× 的攻防组合：攻击属性 → 防御属性 → 倍率。
 */
object TypeChart {

    val typeOrder = listOf(
        "一般", "火", "水", "电", "草", "冰", "格斗", "毒", "地面", "飞行",
        "超能力", "虫", "岩石", "幽灵", "龙", "恶", "钢", "妖精",
    )

    private val colors = mapOf(
        "一般" to 0xFFA8A878.toInt(),
        "火" to 0xFFF08030.toInt(),
        "水" to 0xFF6890F0.toInt(),
        "电" to 0xFFF8D030.toInt(),
        "草" to 0xFF78C850.toInt(),
        "冰" to 0xFF98D8D8.toInt(),
        "格斗" to 0xFFC03028.toInt(),
        "毒" to 0xFFA040A0.toInt(),
        "地面" to 0xFFE0C068.toInt(),
        "飞行" to 0xFFA890F0.toInt(),
        "超能力" to 0xFFF85888.toInt(),
        "虫" to 0xFFA8B820.toInt(),
        "岩石" to 0xFFB8A038.toInt(),
        "幽灵" to 0xFF705898.toInt(),
        "龙" to 0xFF7038F8.toInt(),
        "恶" to 0xFF705848.toInt(),
        "钢" to 0xFFB8B8D0.toInt(),
        "妖精" to 0xFFEE99AC.toInt(),
    )

    fun colorOf(typeZh: String): Int = colors[typeZh] ?: 0xFF909090.toInt()

    private val chart: Map<String, Map<String, Double>> = mapOf(
        "一般" to mapOf("岩石" to 0.5, "钢" to 0.5, "幽灵" to 0.0),
        "火" to mapOf(
            "草" to 2.0, "冰" to 2.0, "虫" to 2.0, "钢" to 2.0,
            "火" to 0.5, "水" to 0.5, "岩石" to 0.5, "龙" to 0.5,
        ),
        "水" to mapOf(
            "火" to 2.0, "地面" to 2.0, "岩石" to 2.0,
            "水" to 0.5, "草" to 0.5, "龙" to 0.5,
        ),
        "电" to mapOf(
            "水" to 2.0, "飞行" to 2.0, "电" to 0.5, "草" to 0.5,
            "龙" to 0.5, "地面" to 0.0,
        ),
        "草" to mapOf(
            "水" to 2.0, "地面" to 2.0, "岩石" to 2.0,
            "火" to 0.5, "草" to 0.5, "毒" to 0.5, "飞行" to 0.5,
            "虫" to 0.5, "龙" to 0.5, "钢" to 0.5,
        ),
        "冰" to mapOf(
            "草" to 2.0, "地面" to 2.0, "飞行" to 2.0, "龙" to 2.0,
            "火" to 0.5, "水" to 0.5, "冰" to 0.5, "钢" to 0.5,
        ),
        "格斗" to mapOf(
            "一般" to 2.0, "冰" to 2.0, "岩石" to 2.0, "恶" to 2.0, "钢" to 2.0,
            "毒" to 0.5, "飞行" to 0.5, "超能力" to 0.5, "虫" to 0.5, "妖精" to 0.5,
            "幽灵" to 0.0,
        ),
        "毒" to mapOf(
            "草" to 2.0, "妖精" to 2.0, "毒" to 0.5, "地面" to 0.5,
            "岩石" to 0.5, "幽灵" to 0.5, "钢" to 0.0,
        ),
        "地面" to mapOf(
            "火" to 2.0, "电" to 2.0, "毒" to 2.0, "岩石" to 2.0, "钢" to 2.0,
            "草" to 0.5, "虫" to 0.5, "飞行" to 0.0,
        ),
        "飞行" to mapOf(
            "草" to 2.0, "格斗" to 2.0, "虫" to 2.0,
            "电" to 0.5, "岩石" to 0.5, "钢" to 0.5,
        ),
        "超能力" to mapOf(
            "格斗" to 2.0, "毒" to 2.0, "超能力" to 0.5, "钢" to 0.5, "恶" to 0.0,
        ),
        "虫" to mapOf(
            "草" to 2.0, "超能力" to 2.0, "恶" to 2.0,
            "火" to 0.5, "格斗" to 0.5, "毒" to 0.5, "飞行" to 0.5,
            "幽灵" to 0.5, "钢" to 0.5, "妖精" to 0.5,
        ),
        "岩石" to mapOf(
            "火" to 2.0, "冰" to 2.0, "飞行" to 2.0, "虫" to 2.0,
            "格斗" to 0.5, "地面" to 0.5, "钢" to 0.5,
        ),
        "幽灵" to mapOf(
            "超能力" to 2.0, "幽灵" to 2.0, "恶" to 0.5, "一般" to 0.0,
        ),
        "龙" to mapOf("龙" to 2.0, "钢" to 0.5, "妖精" to 0.0),
        "恶" to mapOf(
            "超能力" to 2.0, "幽灵" to 2.0,
            "格斗" to 0.5, "恶" to 0.5, "妖精" to 0.5,
        ),
        "钢" to mapOf(
            "冰" to 2.0, "岩石" to 2.0, "妖精" to 2.0,
            "火" to 0.5, "水" to 0.5, "电" to 0.5, "钢" to 0.5,
        ),
        "妖精" to mapOf(
            "格斗" to 2.0, "龙" to 2.0, "恶" to 2.0,
            "火" to 0.5, "毒" to 0.5, "钢" to 0.5,
        ),
    )

    private fun multiplier(attack: String, defend: String): Double =
        chart[attack]?.get(defend) ?: 1.0

    data class Matchup(
        val fourTimesWeak: List<String>,
        val weak: List<String>,
        val halfResist: List<String>,
        val quarterResist: List<String>,
        val immune: List<String>,
    ) {
        val isEmpty: Boolean
            get() = fourTimesWeak.isEmpty() && weak.isEmpty() && halfResist.isEmpty() &&
                quarterResist.isEmpty() && immune.isEmpty()
    }

    fun matchup(defenderTypes: List<String>): Matchup {
        val weak4 = mutableListOf<String>()
        val weak2 = mutableListOf<String>()
        val resistHalf = mutableListOf<String>()
        val resistQuarter = mutableListOf<String>()
        val immune = mutableListOf<String>()

        for (attack in typeOrder) {
            var mult = 1.0
            for (defend in defenderTypes) {
                mult *= multiplier(attack, defend)
            }
            when {
                mult >= 4.0 -> weak4 += attack
                mult >= 2.0 -> weak2 += attack
                mult == 0.0 -> immune += attack
                mult == 0.5 -> resistHalf += attack
                mult == 0.25 -> resistQuarter += attack
            }
        }
        return Matchup(weak4, weak2, resistHalf, resistQuarter, immune)
    }
}
