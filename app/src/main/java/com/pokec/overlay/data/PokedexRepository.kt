package com.pokec.overlay.data

import android.util.JsonReader
import android.util.JsonToken
import org.json.JSONException
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.InputStreamReader

/** 六维种族值。字段名与 data.json 的 stats 键对应。 */
data class PokemonStats(
    val hp: Int,
    val attack: Int,
    val defense: Int,
    val specialAttack: Int,
    val specialDefense: Int,
    val speed: Int,
)

data class PokemonAbility(
    val nameEn: String,
    val nameZh: String,
    val descriptionZh: String,
)

/** 使用率条目（data.json 的 usage.<single|double>.moves/items/natures）。 */
data class UsageEntry(
    val nameZh: String,
    val rank: Int,
    val usagePercent: Double,
)

/**
 * 某个对战模式下的使用率三表（常见招式 / 道具 / 性格）。
 * 与 Windows `UsageSet` 对齐：三表都空即视为该模式无数据。
 */
data class UsageSet(
    val moves: List<UsageEntry> = emptyList(),
    val items: List<UsageEntry> = emptyList(),
    val natures: List<UsageEntry> = emptyList(),
    val season: String = "",
    val format: String = "",
) {
    val available: Boolean
        get() = moves.isNotEmpty() || items.isNotEmpty() || natures.isNotEmpty()

    val isEmpty: Boolean
        get() = !available

    companion object {
        val EMPTY = UsageSet()
    }
}

data class PokemonEntry(
    val id: String,
    val dex: Int,
    val suffix: String,
    val pokemonApiName: String,
    val baseNameEn: String,
    val nameZh: String,
    val nameEn: String,
    val isBaseFallback: Boolean,
    val complete: Boolean,
    val stats: PokemonStats,
    val typesEn: List<String>,
    val typesZh: List<String>,
    val abilities: List<PokemonAbility>,
    val isMegaForm: Boolean,
    val singleUsage: UsageSet,
    val doubleUsage: UsageSet,
) {
    /**
     * 取指定模式的使用率；该模式无数据时回退另一模式（返回对象自带 format，
     * 调用方据此标注“当前显示的是哪个模式的数据”）。规则同 Windows
     * PokemonEntry::usageFor：模式未判定时优先双打。
     */
    fun usageFor(mode: BattleMode): UsageSet {
        val wantSingle = mode == BattleMode.Single
        val preferred = if (wantSingle) singleUsage else doubleUsage
        if (preferred.available) return preferred
        val fallback = if (wantSingle) doubleUsage else singleUsage
        return if (fallback.available) fallback else UsageSet.EMPTY
    }
}

/**
 * data.json 数据层。
 *
 * baseIdMap / megaFormIds 的规则必须与 Windows 版
 * windows/src/data/pokedex.cpp 保持一致；否则两端形态归一结果会不一致。
 * 使用率与 mega 形态关联也与 Windows 数据模型对齐。
 */
class PokedexRepository private constructor(
    val entries: Map<String, PokemonEntry>,
) {
    val baseIdMap: Map<String, String> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        buildBaseIdMap(entries)
    }

    val megaFormIds: Set<String> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        entries.values.asSequence().filter { it.isMegaForm }.map { it.id }.toSet()
    }

    /**
     * mega ↔ 本体关联。mega 的识别模板不会加载（截图中只会出现本体），但卡片
     * 允许在资料层面切换到 mega 形态查看属性/六维/使用率。
     */
    private val megaLinks: MegaLinks by lazy(LazyThreadSafetyMode.PUBLICATION) {
        buildMegaLinks(entries)
    }

    fun byId(id: String): PokemonEntry? = entries[id]

    /** 识别结果 ID 的显示本体（mega 归到本体，其余形态保持自身）。 */
    fun baseIdFor(id: String): String = megaLinks.megaToBase[id] ?: id

    /** 本体可切换的 mega 形态（升序）；非本体/无 mega 时为空。 */
    fun megaVariantIds(baseId: String): List<String> =
        megaLinks.baseToMegas[baseId].orEmpty()

    /**
     * 可与本体共享资料的形态（非 mega、未归并为 mega、资料完整），
     * 与 Windows PokeDex::dataAliasMap 一致。更新器据此避免为纯外观形态
     * 重复请求网页资料。
     */
    fun dataAliasMap(): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for ((id, base) in baseIdMap) {
            val entry = entries[id] ?: continue
            val baseEntry = entries[base] ?: continue
            if (entry.complete && baseEntry.complete &&
                !entry.isMegaForm && !baseEntry.isMegaForm && id != base
            ) {
                out[id] = base
            }
        }
        return out
    }

    /**
     * 独立形态的显示标注（与 Windows PokeDex::formTag 一致）：
     * 本体 / 已归并形态 / mega 返回空串；其余按 data.json 的 dex+suffix 标注，
     * 未知组合回退为「（suffix）」。
     */
    fun formTag(id: String): String {
        val entry = entries[id] ?: return ""
        if (entry.suffix.isEmpty() || entry.isMegaForm) return ""
        val base = baseIdMap[id]
        if (!base.isNullOrEmpty() && base != id) return ""
        val label = FORM_TAGS["${entry.dex}|${entry.suffix}"] ?: entry.suffix
        return "（$label）"
    }

    private data class MegaLinks(
        val megaToBase: Map<String, String>,
        val baseToMegas: Map<String, List<String>>,
    )

    companion object {
        /** 独立形态的显示文案；键 = "dex|suffix"（来源：Windows PokeDex::formTag）。 */
        private val FORM_TAGS = mapOf(
            "26|A" to "阿罗拉", "38|A" to "阿罗拉", "59|H" to "洗翠",
            "80|G" to "伽勒尔", "128|PA" to "帕底亚（格斗）",
            "128|PB" to "帕底亚（火焰）", "128|PC" to "帕底亚（流水）",
            "157|H" to "洗翠", "199|G" to "伽勒尔",
            "351|H" to "晴天", "351|R" to "雨天", "351|S" to "雪天",
            "479|F" to "冰箱", "479|Fa" to "风扇", "479|H" to "烤炉",
            "479|M" to "洗衣机", "479|W" to "微波炉",
            "503|H" to "洗翠", "571|H" to "洗翠", "618|G" to "伽勒尔",
            "670|E" to "永恒之花", "681|B" to "盾牌", "706|H" to "洗翠",
            "711|J" to "超大", "711|L" to "大型", "711|S" to "微型",
            "713|H" to "洗翠", "724|H" to "洗翠",
            "745|D" to "黄昏", "745|Mn" to "黑夜",
            "876|F" to "雌性", "902|F" to "雌性", "964|H" to "英雄",
        )

        fun load(file: File): PokedexRepository {
            val stringPool = HashMap<String, String>(2048)
            fun intern(value: String): String =
                if (value.isEmpty()) "" else stringPool.getOrPut(value) { value }

            var entries: LinkedHashMap<String, PokemonEntry>? = null
            JsonReader(
                BufferedReader(InputStreamReader(FileInputStream(file), Charsets.UTF_8), 16 * 1024),
            ).use { reader ->
                reader.beginObject()
                while (reader.hasNext()) {
                    when (reader.nextName()) {
                        "pokemon" -> entries = parsePokemonMap(reader, ::intern)
                        else -> reader.skipValue()
                    }
                }
                reader.endObject()
            }
            return PokedexRepository(
                entries ?: throw JSONException("No value for pokemon"),
            )
        }

        private fun parsePokemonMap(
            reader: JsonReader,
            intern: (String) -> String,
        ): LinkedHashMap<String, PokemonEntry> {
            val entries = LinkedHashMap<String, PokemonEntry>(512)
            if (reader.peek() != JsonToken.BEGIN_OBJECT) {
                reader.skipValue()
                throw JSONException("pokemon is not an object")
            }
            reader.beginObject()
            while (reader.hasNext()) {
                val id = reader.nextName()
                if (reader.peek() != JsonToken.BEGIN_OBJECT) {
                    reader.skipValue()
                    continue
                }
                entries[id] = parsePokemonEntry(reader, id, intern)
            }
            reader.endObject()
            return entries
        }

        private fun parsePokemonEntry(
            reader: JsonReader,
            id: String,
            intern: (String) -> String,
        ): PokemonEntry {
            var dex = 0
            var suffix = ""
            var apiName = ""
            var baseNameEn = ""
            var nameZh = ""
            var nameEn = ""
            var isBaseFallback = false
            var complete = false
            var stats = EMPTY_STATS
            var typesEn: List<String> = emptyList()
            var typesZh: List<String> = emptyList()
            var abilities: List<PokemonAbility> = emptyList()
            var singleUsage = UsageSet.EMPTY
            var doubleUsage = UsageSet.EMPTY
            var fallbackMoves: List<UsageEntry> = emptyList()
            var fallbackItems: List<UsageEntry> = emptyList()
            var fallbackNatures: List<UsageEntry> = emptyList()
            var sourceSeason = ""
            var sourceFormat = ""

            reader.beginObject()
            while (reader.hasNext()) {
                when (reader.nextName()) {
                    "dex" -> dex = readInt(reader)
                    "suffix" -> suffix = intern(readString(reader))
                    "pokemon_api_name" -> apiName = readString(reader)
                    "base_name_en" -> baseNameEn = readString(reader)
                    "name_zh" -> nameZh = readString(reader)
                    "name_en" -> nameEn = readString(reader)
                    "is_base_fallback" -> isBaseFallback = readBoolean(reader)
                    "complete" -> complete = readBoolean(reader)
                    "stats" -> stats = parseStats(reader)
                    "types_en" -> typesEn = readStringList(reader, intern)
                    "types_zh" -> typesZh = readStringList(reader, intern)
                    "abilities" -> abilities = parseAbilities(reader, intern)
                    "usage" -> {
                        if (reader.peek() == JsonToken.BEGIN_OBJECT) {
                            reader.beginObject()
                            while (reader.hasNext()) {
                                when (reader.nextName()) {
                                    "single" -> singleUsage = parseUsageSet(reader, intern)
                                    "double" -> doubleUsage = parseUsageSet(reader, intern)
                                    else -> reader.skipValue()
                                }
                            }
                            reader.endObject()
                        } else {
                            reader.skipValue()
                        }
                    }
                    "common_moves" -> fallbackMoves = parseUsageList(reader, intern)
                    "common_items" -> fallbackItems = parseUsageList(reader, intern)
                    "common_natures" -> fallbackNatures = parseUsageList(reader, intern)
                    "source" -> {
                        if (reader.peek() == JsonToken.BEGIN_OBJECT) {
                            reader.beginObject()
                            while (reader.hasNext()) {
                                when (reader.nextName()) {
                                    "season" -> sourceSeason = intern(readString(reader))
                                    "format" -> sourceFormat = intern(readString(reader))
                                    else -> reader.skipValue()
                                }
                            }
                            reader.endObject()
                        } else {
                            reader.skipValue()
                        }
                    }
                    else -> reader.skipValue()
                }
            }
            reader.endObject()

            // 兼容 v2 及更早的 data.json：使用率只在顶层 common_* 且只有一份
            // （当年按双打抓取），与 Windows 解析逻辑一致。
            if (!singleUsage.available && !doubleUsage.available &&
                (fallbackMoves.isNotEmpty() || fallbackItems.isNotEmpty() || fallbackNatures.isNotEmpty())
            ) {
                doubleUsage = UsageSet(
                    moves = fallbackMoves,
                    items = fallbackItems,
                    natures = fallbackNatures,
                    season = sourceSeason,
                    format = sourceFormat.ifBlank { "double" },
                )
            }

            return PokemonEntry(
                id = id,
                dex = dex,
                suffix = suffix,
                pokemonApiName = apiName,
                baseNameEn = baseNameEn,
                nameZh = nameZh,
                nameEn = nameEn,
                isBaseFallback = isBaseFallback,
                complete = complete,
                stats = stats,
                typesEn = typesEn,
                typesZh = typesZh,
                abilities = abilities,
                isMegaForm = isMegaEntry(suffix, apiName),
                singleUsage = singleUsage,
                doubleUsage = doubleUsage,
            )
        }

        private val EMPTY_STATS = PokemonStats(0, 0, 0, 0, 0, 0)

        private fun isMegaEntry(suffix: String, apiName: String): Boolean =
            suffix == "MX" || suffix == "MY" || suffix == "MZ" ||
                (suffix == "M" && apiName.contains("-mega", ignoreCase = true))

        private fun parseStats(reader: JsonReader): PokemonStats {
            if (reader.peek() != JsonToken.BEGIN_OBJECT) {
                reader.skipValue()
                return EMPTY_STATS
            }
            var hp = 0
            var attack = 0
            var defense = 0
            var specialAttack = 0
            var specialDefense = 0
            var speed = 0
            reader.beginObject()
            while (reader.hasNext()) {
                when (reader.nextName()) {
                    "hp" -> hp = readInt(reader)
                    "attack" -> attack = readInt(reader)
                    "defense" -> defense = readInt(reader)
                    "special-attack" -> specialAttack = readInt(reader)
                    "special-defense" -> specialDefense = readInt(reader)
                    "speed" -> speed = readInt(reader)
                    else -> reader.skipValue()
                }
            }
            reader.endObject()
            return PokemonStats(hp, attack, defense, specialAttack, specialDefense, speed)
        }

        private fun parseAbilities(
            reader: JsonReader,
            intern: (String) -> String,
        ): List<PokemonAbility> {
            if (reader.peek() != JsonToken.BEGIN_ARRAY) {
                reader.skipValue()
                return emptyList()
            }
            val list = ArrayList<PokemonAbility>(3)
            reader.beginArray()
            while (reader.hasNext()) {
                if (reader.peek() != JsonToken.BEGIN_OBJECT) {
                    reader.skipValue()
                    continue
                }
                var nameEn = ""
                var nameZh = ""
                var descZh = ""
                reader.beginObject()
                while (reader.hasNext()) {
                    when (reader.nextName()) {
                        "name_en" -> nameEn = intern(readString(reader))
                        "name_zh" -> nameZh = intern(readString(reader))
                        "description_zh" -> descZh = intern(readString(reader))
                        else -> reader.skipValue()
                    }
                }
                reader.endObject()
                list.add(PokemonAbility(nameEn, nameZh, descZh))
            }
            reader.endArray()
            return if (list.isEmpty()) emptyList() else list
        }

        private fun readStringList(
            reader: JsonReader,
            intern: (String) -> String,
        ): List<String> {
            if (reader.peek() != JsonToken.BEGIN_ARRAY) {
                reader.skipValue()
                return emptyList()
            }
            val list = ArrayList<String>(2)
            reader.beginArray()
            while (reader.hasNext()) {
                list.add(intern(readString(reader)))
            }
            reader.endArray()
            return if (list.isEmpty()) emptyList() else list
        }

        private fun parseUsageList(
            reader: JsonReader,
            intern: (String) -> String,
        ): List<UsageEntry> {
            if (reader.peek() != JsonToken.BEGIN_ARRAY) {
                reader.skipValue()
                return emptyList()
            }
            val list = ArrayList<UsageEntry>()
            reader.beginArray()
            while (reader.hasNext()) {
                if (reader.peek() != JsonToken.BEGIN_OBJECT) {
                    reader.skipValue()
                    continue
                }
                var nameZh = ""
                var rank = 0
                var usagePercent = 0.0
                reader.beginObject()
                while (reader.hasNext()) {
                    when (reader.nextName()) {
                        "name_zh" -> nameZh = intern(readString(reader))
                        "rank" -> rank = readInt(reader)
                        "usage_percent" -> usagePercent = readDouble(reader)
                        else -> reader.skipValue()
                    }
                }
                reader.endObject()
                if (nameZh.isNotBlank()) {
                    list.add(UsageEntry(nameZh, rank, usagePercent))
                }
            }
            reader.endArray()
            return if (list.isEmpty()) emptyList() else list
        }

        private fun parseUsageSet(
            reader: JsonReader,
            intern: (String) -> String,
        ): UsageSet {
            if (reader.peek() != JsonToken.BEGIN_OBJECT) {
                reader.skipValue()
                return UsageSet.EMPTY
            }
            var hasKeys = false
            var moves: List<UsageEntry> = emptyList()
            var items: List<UsageEntry> = emptyList()
            var natures: List<UsageEntry> = emptyList()
            var season = ""
            var format = ""
            reader.beginObject()
            while (reader.hasNext()) {
                hasKeys = true
                when (reader.nextName()) {
                    "moves" -> moves = parseUsageList(reader, intern)
                    "items" -> items = parseUsageList(reader, intern)
                    "natures" -> natures = parseUsageList(reader, intern)
                    "season" -> season = intern(readString(reader))
                    "format" -> format = intern(readString(reader))
                    else -> reader.skipValue()
                }
            }
            reader.endObject()
            if (!hasKeys) return UsageSet.EMPTY
            return UsageSet(moves, items, natures, season, format)
        }

        private fun readString(reader: JsonReader): String = when (reader.peek()) {
            JsonToken.NULL -> {
                reader.nextNull()
                ""
            }
            JsonToken.STRING, JsonToken.NUMBER -> reader.nextString()
            JsonToken.BOOLEAN -> reader.nextBoolean().toString()
            else -> {
                reader.skipValue()
                ""
            }
        }

        private fun readInt(reader: JsonReader, default: Int = 0): Int = when (reader.peek()) {
            JsonToken.NULL -> {
                reader.nextNull()
                default
            }
            JsonToken.NUMBER -> {
                val raw = reader.nextString()
                raw.toIntOrNull() ?: raw.toDoubleOrNull()?.toInt() ?: default
            }
            JsonToken.STRING -> {
                val raw = reader.nextString()
                raw.toIntOrNull() ?: raw.toDoubleOrNull()?.toInt() ?: default
            }
            else -> {
                reader.skipValue()
                default
            }
        }

        private fun readDouble(reader: JsonReader, default: Double = 0.0): Double = when (reader.peek()) {
            JsonToken.NULL -> {
                reader.nextNull()
                default
            }
            JsonToken.NUMBER -> reader.nextDouble()
            JsonToken.STRING -> reader.nextString().toDoubleOrNull() ?: default
            else -> {
                reader.skipValue()
                default
            }
        }

        private fun readBoolean(reader: JsonReader, default: Boolean = false): Boolean = when (reader.peek()) {
            JsonToken.NULL -> {
                reader.nextNull()
                default
            }
            JsonToken.BOOLEAN -> reader.nextBoolean()
            JsonToken.STRING -> reader.nextString().toBooleanStrictOrNull() ?: default
            else -> {
                reader.skipValue()
                default
            }
        }

        /**
         * mega → 本体：同 base_name_en 且非 mega 的 complete 条目；优先同 dex 的
         * 纯数字 ID（避免把 0026MX 关联到 0026A 阿罗拉雷丘）。本体 → mega 由反向
         * 索引得到，保证只列出真正属于该本体的形态。
         */
        private fun buildMegaLinks(entries: Map<String, PokemonEntry>): MegaLinks {
            val complete = entries.values
                .asSequence()
                .filter { it.complete }
                .sortedBy { it.id }
                .toList()
            val nonMega = complete.filter { !it.isMegaForm }
            val megaToBase = LinkedHashMap<String, String>()
            val baseToMegas = LinkedHashMap<String, MutableList<String>>()
            for (mega in complete.filter { it.isMegaForm }) {
                val candidates = nonMega.filter { it.baseNameEn == mega.baseNameEn }
                if (candidates.isEmpty()) continue
                val base = candidates.firstOrNull { it.dex == mega.dex && isNumericId(it.id) }
                    ?: candidates.firstOrNull { it.dex == mega.dex }
                    ?: candidates.firstOrNull { isNumericId(it.id) }
                    ?: candidates.first()
                megaToBase[mega.id] = base.id
                baseToMegas.getOrPut(base.id) { mutableListOf() }.add(mega.id)
            }
            baseToMegas.values.forEach { it.sort() }
            return MegaLinks(megaToBase, baseToMegas)
        }

        private fun isNumericId(id: String): Boolean =
            id.isNotEmpty() && id.all { it.isDigit() }

        private fun normalizedTypes(entry: PokemonEntry): List<String> =
            entry.typesEn.map { it.trim().lowercase() }.sorted()

        private fun normalizedAbilities(entry: PokemonEntry): List<String> =
            entry.abilities.mapNotNull { ability ->
                val name = ability.nameEn.trim().lowercase()
                    .ifEmpty { ability.nameZh.trim() }
                if (name.isEmpty()) null else name
            }.sorted().distinct()

        /**
         * 与 PokeDex::baseIdMap 同步：
         * 1. 按 dex 分组、ID 排序；
         * 2. 本体代表优先纯数字 ID，其次首个非 mega，最后最小 ID；
         * 3. mega、本体本身、以及属性+六维+特性全同的形态 → 本体；任一不同 → 自身。
         */
        private fun buildBaseIdMap(entries: Map<String, PokemonEntry>): Map<String, String> {
            val out = LinkedHashMap<String, String>(entries.size)
            for (group in entries.values.groupBy { it.dex }.values) {
                val ids = group.map { it.id }.sorted()
                val rep = ids.firstOrNull { id -> id.isNotEmpty() && id.all { it.isDigit() } }
                    ?: ids.firstOrNull { !entries.getValue(it).isMegaForm }
                    ?: ids.first()
                val repEntry = entries.getValue(rep)
                val repTypes = normalizedTypes(repEntry)
                val repAbilities = normalizedAbilities(repEntry)
                for (id in ids) {
                    val entry = entries.getValue(id)
                    val sameTraits = entry.stats == repEntry.stats &&
                        normalizedTypes(entry) == repTypes &&
                        normalizedAbilities(entry) == repAbilities
                    out[id] = if (entry.isMegaForm || id == rep || sameTraits) rep else id
                }
            }
            return out
        }
    }
}
