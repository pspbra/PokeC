package com.pokec.overlay.updater

import org.json.JSONArray
import org.json.JSONObject
import java.text.Normalizer
import kotlin.math.floor

/**
 * pokechamdb.com 网页数据解析，逐条移植自 Windows
 * `src/updater/pokecham_parser.cpp`：
 * - 读取 Next.js `self.__next_f.push(...)` 中的资料载荷；
 * - 从本地化脚本中提取中文名 / 日文名→英文 slug 映射（不执行 JS）；
 * - 从 snapshot 中提取指定赛季、单打/双打的使用率；
 * - 生成与 Windows 版一致的 data.json 条目。
 */
object PokeChamParser {

    /** 解析结果；[error] 非空表示失败，[json] 为空对象。 */
    data class ParseResult(val json: JSONObject, val error: String = "") {
        val isEmpty: Boolean get() = json.length() == 0
    }

    private const val SITE = "https://pokechamdb.com"

    private val TYPE_NAMES = mapOf(
        "normal" to "一般", "fire" to "火", "water" to "水", "electric" to "电",
        "grass" to "草", "ice" to "冰", "fighting" to "格斗", "poison" to "毒",
        "ground" to "地面", "flying" to "飞行", "psychic" to "超能力", "bug" to "虫",
        "rock" to "岩石", "ghost" to "幽灵", "dragon" to "龙", "dark" to "恶",
        "steel" to "钢", "fairy" to "妖精",
    )

    private val SCRIPT_RE = Regex(
        """<script\b[^>]*>\s*self\.__next_f\.push\((\[.*?\])\)\s*;?\s*</script>""",
        RegexOption.DOT_MATCHES_ALL,
    )
    private val SCRIPT_SRC_RE = Regex(
        """<script\b[^>]*\bsrc="(/_next/static/chunks/[^"?#]+\.js)"[^>]*>""",
    )

    private val FORM_SLUG_ALIASES = mapOf(
        "palafin-zero" to "palafin",
        "pyroar-male" to "pyroar",
        "mimikyu-disguised" to "mimikyu",
        "aegislash-shield" to "aegislash",
        "basculegion-male" to "basculegion",
        "meowstic-male" to "meowstic",
        "meowstic-male-mega" to "meowstic-mega",
        "lycanroc-midday" to "lycanroc",
        "gourgeist-average" to "gourgeist",
        "maushold-family-of-four" to "maushold",
        "morpeko-full-belly" to "morpeko",
        "indeedee-male" to "indeedee",
        "toxtricity-amped" to "toxtricity",
        "tauros-paldea-combat-breed" to "tauros-paldea-combat",
        "tauros-paldea-blaze-breed" to "tauros-paldea-blaze",
        "tauros-paldea-aqua-breed" to "tauros-paldea-aqua",
    )

    /**
     * 从 Next.js HTML 中找资料载荷。indexPage=true 时查找带 slugs /
     * latestSeasonByFormat 的索引对象，否则查找带 profile / initialDetail 的
     * 宝可梦页面对象。找不到时返回空对象。
     */
    fun pageProps(html: String, indexPage: Boolean): JSONObject {
        if (html.isEmpty()) return JSONObject()
        val flight = StringBuilder()
        for (match in SCRIPT_RE.findAll(html)) {
            val chunk = runCatching { JSONArray(match.groupValues[1]) }.getOrNull() ?: continue
            if (chunk.length() == 2 && chunk.optInt(0) == 1) {
                val text = chunk.opt(1) as? String ?: continue
                flight.append(text)
            }
        }
        for (line in flight.split('\n')) {
            val colon = line.indexOf(':')
            if (colon < 0) continue
            val payload = line.substring(colon + 1).trimStart()
            if (payload.isEmpty()) continue
            val parsed: Any = runCatching {
                if (payload.startsWith("[")) JSONArray(payload) else JSONObject(payload)
            }.getOrNull() ?: continue
            findProps(parsed, indexPage)?.let { return it }
        }
        return JSONObject()
    }

    private fun findProps(value: Any?, indexPage: Boolean): JSONObject? {
        when (value) {
            is JSONObject -> {
                val match = if (indexPage) {
                    value.has("slugs") && value.has("latestSeasonByFormat")
                } else {
                    value.has("profile") && value.has("initialDetail") && value.has("slug")
                }
                if (match) return value
                val keys = value.keys()
                while (keys.hasNext()) {
                    findProps(value.opt(keys.next()), indexPage)?.let { return it }
                }
            }

            is JSONArray -> {
                for (index in 0 until value.length()) {
                    findProps(value.opt(index), indexPage)?.let { return it }
                }
            }
        }
        return null
    }

    /** 页面引用的 Next.js chunk 路径（去重、保持顺序）。 */
    fun scriptPaths(html: String): List<String> {
        val paths = LinkedHashSet<String>()
        for (match in SCRIPT_SRC_RE.findAll(html)) {
            paths.add(match.groupValues[1])
        }
        return paths.toList()
    }

    /** PokeAPI 形态名 → pokechamdb 页面 slug（与 Windows formSlug 一致）。 */
    fun formSlug(apiName: String): String = FORM_SLUG_ALIASES[apiName] ?: apiName

    /** PokeAPI 形态名 → pokechamdb 页面 slug，处理共享页面与 mega。 */
    fun pageSlug(apiName: String, speciesName: String): String {
        val form = formSlug(apiName)
        if (form == "floette-mega") return "floette-eternal"
        if (form.contains("-mega")) return form.substringBefore("-mega")
        if (form == "palafin-hero" || form == "aegislash-blade" ||
            form.startsWith("castform-") || form == "morpeko-hangry" ||
            form == "maushold-family-of-three"
        ) {
            return speciesName
        }
        return form
    }

    /**
     * 网页内置的本地化表：从 JS chunk 中提取字符串字面量，不执行任何脚本。
     */
    class Translations {
        private val chineseNames = HashMap<String, String>()
        private val japaneseToSlug = HashMap<String, String>()
        private var notesPath = ""

        fun abilityNotesPath(): String = notesPath

        fun addScript(javascript: String) {
            for (objectMatch in OBJECT_RE.findAll(javascript)) {
                val fields = LinkedHashMap<String, String>()
                for (pair in PAIR_RE.findAll(objectMatch.groupValues[1])) {
                    val key = literal(pair.groupValues[1])
                    val value = literal(pair.groupValues[2])
                    fields[key] = value
                }
                val slug = fields["slug"]
                val ja = fields["ja"]
                if (slug != null && ja != null && isSlug(slug)) {
                    japaneseToSlug[ja] = slug
                    continue
                }
                if (fields.size < 3) continue
                // 保持 JavaScript 属性顺序：同名别名以最后一次为准。
                for ((key, value) in fields) {
                    if (isChinese(value)) chineseNames[key] = value
                    if (isSlug(key) && hasKana(value)) japaneseToSlug[value] = key
                    if (hasKana(key) && isSlug(value)) japaneseToSlug[key] = value
                }
            }
            NOTES_RE.find(javascript)?.let { notesPath = it.groupValues[1] }
        }

        fun chinese(name: String): String {
            chineseNames[name]?.takeIf { it.isNotEmpty() }?.let { return it }
            val slug = japaneseToSlug[name] ?: return ""
            return chineseNames[slug] ?: ""
        }

        fun englishSlug(name: String): String =
            if (isSlug(name)) name else japaneseToSlug[name] ?: ""

        fun ready(): Boolean =
            chinese("close-combat").isNotEmpty() &&
                chinese("white-herb").isNotEmpty() &&
                notesPath.isNotEmpty()
    }

    /**
     * 取 snapshot 里「某赛季 + 某模式」的使用率三表。
     * 无数据或校验失败时返回空对象并把原因写进 [ParseResult.error]。
     */
    fun usageBlock(
        snapshot: JSONObject,
        slug: String,
        dex: Int,
        season: String,
        format: String,
        translations: Translations,
    ): ParseResult {
        val detail = snapshot.optJSONObject("variants")
            ?.optJSONObject("$season:$format")
        if (detail == null ||
            detail.optString("format") != format ||
            detail.optString("seasonId") != season ||
            detail.optInt("dexNo", Int.MIN_VALUE) != dex ||
            detail.optString("pokemonSlug") != slug
        ) {
            return ParseResult(JSONObject(), "该宝可梦在 $season / $format 下无有效数据")
        }

        val block = JSONObject()
        for (field in listOf("moves", "items", "natures")) {
            val list = detail.optJSONArray(field)
                ?: return ParseResult(JSONObject(), "使用率列表缺失：$field")
            val entries = JSONArray()
            val seen = HashSet<String>()
            for (index in 0 until list.length()) {
                if (entries.length() == 10) break
                val item = list.optJSONObject(index)
                    ?: return ParseResult(JSONObject(), "使用率条目或中文翻译无效：$field / ")
                val name = item.optString("name")
                val nameZh = translations.chinese(name)
                val rate = (item.opt("percentage") as? Number)?.toDouble()
                val rank = (item.opt("rank") as? Number)?.toDouble()
                if (nameZh.isEmpty() || rate == null || rate < 0.0 || rate > 100.0 ||
                    rank == null || rank.toInt() < 1 || floor(rank) != rank ||
                    nameZh in seen
                ) {
                    return ParseResult(
                        JSONObject(),
                        "使用率条目或中文翻译无效：$field / $name",
                    )
                }
                seen.add(nameZh)
                entries.put(
                    JSONObject()
                        .put("name_zh", nameZh)
                        .put("rank", rank)
                        .put("usage_percent", rate),
                )
            }
            block.put(field, entries)
        }
        block.put("season", season)
        block.put("format", format)
        block.put("url", "$SITE/zh-Hans/pokemon/$slug?format=$format&season=$season")
        block.put("updated", detail.opt("updatedAt") ?: "")
        return ParseResult(block)
    }

    /**
     * 生成 pokechamdb 来源的 data.json 条目（与 Windows buildEntry 对齐）。
     */
    fun buildEntry(
        props: JSONObject,
        snapshot: JSONObject,
        translations: Translations,
        abilityNotes: JSONObject,
        dex: Int,
        suffix: String,
        apiName: String,
        speciesName: String,
        baseName: String,
        chineseName: String,
        baseFallback: Boolean,
        season: String,
        format: String,
    ): ParseResult {
        val slug = props.optString("slug")
        if (slug != pageSlug(apiName, speciesName) || props.optString("locale") != "zh-Hans") {
            return ParseResult(JSONObject(), "网页身份或语言不匹配")
        }
        if (snapshot.optString("slug") != slug) {
            return ParseResult(JSONObject(), "使用率资源与页面不匹配")
        }
        val detail = snapshot.optJSONObject("variants")
            ?.optJSONObject("$season:$format")
        if (detail == null ||
            detail.optString("format") != format ||
            detail.optString("seasonId") != season ||
            detail.optInt("dexNo", Int.MIN_VALUE) != dex ||
            detail.optString("pokemonSlug") != slug
        ) {
            return ParseResult(JSONObject(), "该宝可梦在 $season / $format 下无有效数据")
        }

        val wanted = formSlug(apiName)
        var profile = props.optJSONObject("profile") ?: JSONObject()
        var selectedForm: JSONObject? = null
        var mega = false
        if (profile.optString("slug") != wanted) {
            for (key in listOf("megaForms", "alternateForms")) {
                val forms = props.optJSONArray(key) ?: continue
                for (index in 0 until forms.length()) {
                    val form = forms.optJSONObject(index) ?: continue
                    if (form.optString("slug") == wanted) {
                        selectedForm = form
                        mega = key == "megaForms"
                    }
                }
            }
            val form = selectedForm
                ?: return ParseResult(JSONObject(), "页面未提供形态 $wanted 的资料")
            profile = form
        }

        val sourceStats = profile.optJSONObject("baseStats") ?: JSONObject()
        val stats = JSONObject()
        for ((sourceKey, outputKey) in listOf(
            "hp" to "hp",
            "atk" to "attack",
            "def" to "defense",
            "spAtk" to "special-attack",
            "spDef" to "special-defense",
            "speed" to "speed",
        )) {
            val value = (sourceStats.opt(sourceKey) as? Number)?.toDouble()
            if (value == null || value < 1.0 || value > 255.0 || floor(value) != value) {
                return ParseResult(JSONObject(), "种族值缺失或无效：$sourceKey")
            }
            stats.put(outputKey, value.toInt())
        }

        val types = profile.optJSONArray("types") ?: JSONArray()
        if (types.length() == 0 || types.length() > 2) {
            return ParseResult(JSONObject(), "属性缺失或无效")
        }
        val typesZh = JSONArray()
        for (index in 0 until types.length()) {
            val type = types.optString(index)
            val zh = TYPE_NAMES[type]
                ?: return ParseResult(JSONObject(), "未知属性")
            typesZh.put(zh)
        }

        var sourceAbilities = detail.optJSONArray("abilities") ?: JSONArray()
        if (mega) {
            sourceAbilities = JSONArray().put(
                JSONObject().put("name", selectedForm?.opt("abilityJa") ?: ""),
            )
        }
        if (sourceAbilities.length() == 0) {
            return ParseResult(JSONObject(), "特性缺失")
        }

        val abilities = JSONArray()
        for (index in 0 until sourceAbilities.length()) {
            val ability = sourceAbilities.optJSONObject(index) ?: continue
            val name = ability.optString("name")
            val zh = translations.chinese(name)
            var description = abilityNotes.optString(name)
            if (description.isEmpty()) {
                val normalized = Normalizer.normalize(name, Normalizer.Form.NFKC)
                    .replace('\u30FB', '\uFF65')
                description = abilityNotes.optString(normalized)
            }
            if (zh.isEmpty()) {
                return ParseResult(JSONObject(), "特性中文名称或说明缺失：$name")
            }
            val descriptionAvailable = isChinese(description)
            abilities.put(
                JSONObject()
                    .put("name_en", translations.englishSlug(name))
                    .put("name_zh", zh)
                    .put("description_zh", if (descriptionAvailable) description else "")
                    .put("description_available", descriptionAvailable)
                    .put("is_hidden", JSONObject.NULL)
                    .put("slot", JSONObject.NULL),
            )
        }
        if (abilities.length() == 0) {
            return ParseResult(JSONObject(), "特性缺失")
        }

        val usage = usageBlock(snapshot, slug, dex, season, format, translations)
        if (usage.isEmpty) {
            return ParseResult(JSONObject(), usage.error)
        }

        return ParseResult(
            JSONObject()
                .put("dex", dex)
                .put("suffix", suffix)
                .put("pokemon_api_name", apiName)
                .put("is_base_fallback", baseFallback)
                .put("base_name_en", baseName)
                .put("name_zh", chineseName)
                .put("name_en", speciesName)
                .put("stats", stats)
                .put("types_zh", typesZh)
                .put("types_en", types)
                .put("abilities", abilities)
                .put("usage", JSONObject().put(format, usage.json))
                .put(
                    "source",
                    JSONObject()
                        .put("site", "pokechamdb")
                        .put(
                            "url",
                            "$SITE/zh-Hans/pokemon/$slug?format=$format&season=$season",
                        )
                        .put("season", season)
                        .put("format", format)
                        .put("form_slug", wanted)
                        .put("usage_scope", "page")
                        .put("updated", detail.opt("updatedAt") ?: ""),
                )
                .put("complete", true),
        )
    }

    // ------------------------------------------------------------------
    // 文本工具
    // ------------------------------------------------------------------
}

// 这些正则在 Translations（嵌套类）和解析函数中都使用，放在文件级避免嵌套类
// 访问外部 object 成员时的可见性问题。

private fun literal(token: String): String {
    if (!token.startsWith("\"")) return token
    return runCatching { JSONArray("[$token]").optString(0) }.getOrDefault("")
}

private val OBJECT_RE = Regex("""\{([^{}]*)\}""")
private val PAIR_RE = Regex(
    """(?:^|,)\s*("(?:\\.|[^"\\])*"|[\p{L}\p{N}_\$]+)\s*:\s*("(?:\\.|[^"\\])*")\s*(?=,|$)""",
)
private val NOTES_RE = Regex("\"(/ability-notes-zh-hans\\.json(?:\\?[^\"\\\\]*)?)\"")
private val HAN_RE = Regex("\\p{IsHan}")
private val KANA_RE = Regex("[\\u3040-\\u30ff]")
private val SLUG_RE = Regex("^[a-z][a-z0-9]*(?:-[a-z0-9]+)*$")

private fun hasKana(value: String): Boolean = KANA_RE.containsMatchIn(value)

private fun isChinese(value: String): Boolean =
    HAN_RE.containsMatchIn(value) && !hasKana(value)

private fun isSlug(value: String): Boolean = SLUG_RE.matches(value)
