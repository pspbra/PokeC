package com.pokec.overlay.updater

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import kotlin.math.floor

/**
 * PokeAPI 基础资料解析（无使用率），移植自 Windows
 * `src/updater/pokeapi_parser.cpp`。
 */
object PokeApiParser {

    data class ParseResult(val json: JSONObject, val error: String = "")

    private val TYPE_NAMES = mapOf(
        "normal" to "一般", "fire" to "火", "water" to "水", "electric" to "电",
        "grass" to "草", "ice" to "冰", "fighting" to "格斗", "poison" to "毒",
        "ground" to "地面", "flying" to "飞行", "psychic" to "超能力", "bug" to "虫",
        "rock" to "岩石", "ghost" to "幽灵", "dragon" to "龙", "dark" to "恶",
        "steel" to "钢", "fairy" to "妖精",
    )

    fun buildEntry(
        pokemon: JSONObject,
        species: JSONObject,
        abilityDetails: Map<String, JSONObject>,
        dex: Int,
        suffix: String,
        apiName: String,
        baseFallback: Boolean,
    ): ParseResult {
        val chineseName = chinese(species.optJSONArray("names"), "name")
        var baseName = ""
        val varieties = species.optJSONArray("varieties") ?: JSONArray()
        for (index in 0 until varieties.length()) {
            val variety = varieties.optJSONObject(index) ?: continue
            if (variety.optBoolean("is_default")) {
                baseName = variety.optJSONObject("pokemon")?.optString("name") ?: ""
            }
        }
        if (apiName.isEmpty() ||
            pokemon.optString("name") != apiName ||
            species.optInt("id", -1) != dex ||
            pokemon.optJSONObject("species")?.optString("name") != species.optString("name") ||
            chineseName.isEmpty() || baseName.isEmpty()
        ) {
            return ParseResult(JSONObject(), "PokeAPI 形态或中文名称无效")
        }

        val statKeys = listOf(
            "hp", "attack", "defense", "special-attack", "special-defense", "speed",
        )
        val stats = JSONObject()
        val sourceStats = pokemon.optJSONArray("stats") ?: JSONArray()
        for (index in 0 until sourceStats.length()) {
            val stat = sourceStats.optJSONObject(index) ?: continue
            val key = stat.optJSONObject("stat")?.optString("name") ?: ""
            val value = (stat.opt("base_stat") as? Number)?.toDouble()
            if (key !in statKeys || stats.has(key) || value == null ||
                value < 1.0 || value > 255.0 || floor(value) != value
            ) {
                return ParseResult(JSONObject(), "PokeAPI 种族值无效")
            }
            stats.put(key, value.toInt())
        }
        if (stats.length() != 6) {
            return ParseResult(JSONObject(), "PokeAPI 种族值缺失")
        }

        val sourceTypes = pokemon.optJSONArray("types") ?: JSONArray()
        val types = mutableListOf<Pair<Int, String>>()
        for (index in 0 until sourceTypes.length()) {
            val entry = sourceTypes.optJSONObject(index) ?: continue
            val slot = (entry.opt("slot") as? Number)?.toInt() ?: 0
            val name = entry.optJSONObject("type")?.optString("name") ?: ""
            types.add(slot to name)
        }
        types.sortBy { it.first }
        if (types.isEmpty() || types.size > 2) {
            return ParseResult(JSONObject(), "PokeAPI 属性缺失")
        }
        val typesEn = JSONArray()
        val typesZh = JSONArray()
        for ((_, typeName) in types) {
            val zh = TYPE_NAMES[typeName]
                ?: return ParseResult(JSONObject(), "PokeAPI 属性无效")
            typesEn.put(typeName)
            typesZh.put(zh)
        }

        val abilities = JSONArray()
        val sourceAbilities = pokemon.optJSONArray("abilities") ?: JSONArray()
        for (index in 0 until sourceAbilities.length()) {
            val entry = sourceAbilities.optJSONObject(index) ?: continue
            val name = entry.optJSONObject("ability")?.optString("name") ?: ""
            val detail = abilityDetails[name] ?: JSONObject()
            val abilityZh = chinese(detail.optJSONArray("names"), "name")
            val hidden = entry.opt("is_hidden")
            val slot = (entry.opt("slot") as? Number)?.toInt()
            if (name.isEmpty() ||
                detail.optString("name") != name ||
                abilityZh.isEmpty() ||
                hidden !is Boolean ||
                slot == null || slot < 1
            ) {
                return ParseResult(JSONObject(), "PokeAPI 特性中文资料缺失：$name")
            }
            val hiddenFlag = hidden as Boolean
            val slotNumber = slot as Int
            var description = chinese(detail.optJSONArray("effect_entries"), "effect")
            if (description.isEmpty()) {
                description = chinese(detail.optJSONArray("flavor_text_entries"), "flavor_text")
            }
            abilities.put(
                JSONObject()
                    .put("name_en", name)
                    .put("name_zh", abilityZh)
                    .put("description_zh", description)
                    .put("description_available", description.isNotEmpty())
                    .put("is_hidden", hiddenFlag)
                    .put("slot", slotNumber),
            )
        }
        if (abilities.length() == 0) {
            return ParseResult(JSONObject(), "PokeAPI 特性缺失")
        }

        return ParseResult(
            JSONObject()
                .put("dex", dex)
                .put("suffix", suffix)
                .put("pokemon_api_name", apiName)
                .put("is_base_fallback", baseFallback)
                .put("base_name_en", baseName)
                .put("name_zh", chineseName)
                .put("name_en", species.optString("name"))
                .put("stats", stats)
                .put("types_en", typesEn)
                .put("types_zh", typesZh)
                .put("abilities", abilities)
                .put("common_moves", JSONArray())
                .put("common_items", JSONArray())
                .put("common_natures", JSONArray())
                .put("complete", true)
                .put(
                    "source",
                    JSONObject()
                        .put("site", "pokeapi")
                        .put("url", "https://pokeapi.co/api/v2/pokemon/$apiName/")
                        .put("updated", Instant.now().toString()),
                ),
        )
    }

    /** 取 zh-hans 文本，并像 Qt 的 simplified() 一样合并多余空白。 */
    private fun chinese(entries: JSONArray?, key: String): String {
        if (entries == null) return ""
        for (index in 0 until entries.length()) {
            val entry = entries.optJSONObject(index) ?: continue
            if (entry.optJSONObject("language")?.optString("name") == "zh-hans") {
                return entry.optString(key)
                    .trim()
                    .replace(Regex("\\s+"), " ")
            }
        }
        return ""
    }
}
