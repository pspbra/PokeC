package com.pokec.overlay.updater

import com.pokec.overlay.data.PokedexRepository
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.URLEncoder
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.floor

/**
 * 数据更新器，移植自 Windows `src/updater/data_updater.cpp`。
 *
 * 流程：
 *   1. 抓取 52poke 宝可梦列表（Champions）页面 → 解析图片高清直链；
 *   2. 下载缺失图片到 `Champions_Sprite/<索引ID>/`，已存在则跳过；
 *   3. 优先使用 PokéChamp DB 最新资料（种族值/属性/特性 + 单/双打使用率），
 *      缺失时回退 PokeAPI 基础资料（无使用率）；
 *   4. 原子替换 `data.json`，失败条目保留旧数据。
 *
 * [run] 是阻塞方法，必须在后台线程调用；进度/日志回调也在后台线程。
 */
class DataUpdater(
    private val dataDir: File,
    private val onLog: (String) -> Unit = {},
    private val onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
) {
    data class Result(
        val ok: Boolean,
        val dataSaved: Boolean,
        val summary: String,
    )

    private data class ImageEntry(val filename: String, val url: String)

    private data class IndexId(val dex: Int, val suffix: String)

    private data class EntryJob(
        val id: String,
        val dex: Int,
        val suffix: String,
        val apiName: String,
        val slug: String,
        val species: JSONObject,
        val baseFallback: Boolean,
    )

    private data class ResolvedApiName(val name: String, val useBase: Boolean)

    private val imagesRoot = File(dataDir, "Champions_Sprite")
    private val dataFile = File(dataDir, "data.json")

    private var newImages = 0
    private var skippedImages = 0
    private var failedImages = 0
    private var updatedEntries = 0
    private var failedEntries = 0
    private var reusedEntries = 0
    private var singleUsageEntries = 0
    private var dataSaved = false
    private var lastFailureReason = ""

    private val running = AtomicBoolean(false)
    private lateinit var http: UpdateHttpClient

    fun isRunning(): Boolean = running.get()

    /** 阻塞执行一次完整更新。 */
    fun run(): Result {
        if (!running.compareAndSet(false, true)) {
            return Result(false, false, "更新已在运行")
        }
        try {
            http = UpdateHttpClient(log = onLog)
            log("======== 更新数据开始 ========")

            val imageEntries = fetchImageList()
            if (imageEntries.isEmpty()) {
                log("  ! 跳过图片下载，仅更新 data.json")
            } else {
                downloadImages(imageEntries)
            }

            val ok = buildDataJson()
            val summary = "图片：新增 $newImages / 跳过 $skippedImages / 失败 $failedImages；" +
                "data.json：更新 $updatedEntries / 失败 $failedEntries" +
                (
                    if (!ok && lastFailureReason.isNotEmpty()) {
                        "；最后错误：$lastFailureReason"
                    } else {
                        ""
                    }
                    )
            log("======== 更新数据结束：$summary ========")
            return Result(ok, dataSaved, summary)
        } catch (t: Throwable) {
            val message = t.message ?: t.javaClass.simpleName
            log("  [FAIL] 更新中断：$message")
            return Result(false, dataSaved, message)
        } finally {
            running.set(false)
        }
    }

    // ------------------------------------------------------------------
    // 图片列表与下载
    // ------------------------------------------------------------------

    private fun fetchImageList(): List<ImageEntry> {
        log("→ 抓取列表页: $LIST_URL")
        val response = http.get(LIST_URL, WIKI_REFERER)
        if (!response.ok) {
            log("  ! 图片列表获取失败：${response.error.ifBlank { "未知原因" }}")
            return emptyList()
        }
        val html = response.bytes.toString(Charsets.UTF_8)
        var sectionStart = html.indexOf("id=\"寶可夢列表\"")
        if (sectionStart < 0) sectionStart = html.indexOf("id=\"宝可梦列表\"")
        val sectionEnd = if (sectionStart >= 0) {
            html.indexOf("id=\"還未登場的寶可夢\"", sectionStart)
        } else {
            -1
        }
        if (sectionStart < 0 || sectionEnd < 0) {
            log("  ! 图片列表获取失败：找不到列表章节标题")
            return emptyList()
        }

        val section = html.substring(sectionStart, sectionEnd)
        val entries = mutableListOf<ImageEntry>()
        val seen = HashSet<String>()
        for (match in IMAGE_LINK_RE.findAll(section)) {
            val filename = match.groupValues[1]
            if (!seen.add(filename)) continue
            val srcset = match.groupValues[2]
            var fullUrl = ""
            for (token in srcset.split(',')) {
                val url = token.trim().split(WHITESPACE_RE).firstOrNull().orEmpty()
                if (url.isNotEmpty() && !url.contains("/thumb/")) {
                    fullUrl = url
                    break
                }
            }
            if (fullUrl.isEmpty()) continue
            if (fullUrl.startsWith("//")) fullUrl = "https:$fullUrl"
            entries.add(ImageEntry(filename, fullUrl))
        }
        log("  解析得到 ${entries.size} 个图片条目")
        return entries
    }

    private fun downloadImages(entries: List<ImageEntry>) {
        imagesRoot.mkdirs()
        onProgress(0, entries.size)
        entries.forEachIndexed { index, entry ->
            val position = index + 1
            onProgress(position, entries.size)
            val match = IMAGE_NAME_RE.matchEntire(entry.filename)
            if (match == null) {
                ++failedImages
                log("  [$position/${entries.size}] 跳过（无法解析文件名）: ${entry.filename}")
                return@forEachIndexed
            }
            val id = match.groupValues[1]
            val destDir = File(imagesRoot, id)
            val dest = File(destDir, entry.filename)
            if (dest.isFile && dest.length() > 0L) {
                ++skippedImages
                return@forEachIndexed
            }
            destDir.mkdirs()
            val response = http.get(entry.url, WIKI_REFERER)
            if (response.ok && response.bytes.size > 100) {
                try {
                    writeAtomic(dest, response.bytes)
                    ++newImages
                    log(
                        "  [$position/${entries.size}] [OK]   ${entry.filename} " +
                            "(${response.bytes.size} bytes) → $id/",
                    )
                    return@forEachIndexed
                } catch (t: Throwable) {
                    log(
                        "  [$position/${entries.size}] [FAIL] ${entry.filename} " +
                            "写入失败：${t.message ?: t.javaClass.simpleName}",
                    )
                    ++failedImages
                    return@forEachIndexed
                }
            }
            ++failedImages
            log("  [$position/${entries.size}] [FAIL] ${entry.filename} ${response.error}")
        }
        log("  图片完成：新增 $newImages | 跳过 $skippedImages | 失败 $failedImages")
    }

    // ------------------------------------------------------------------
    // data.json 构建
    // ------------------------------------------------------------------

    private fun buildDataJson(): Boolean {
        val startedAt = System.currentTimeMillis()
        val requestsBefore = http.requestCount()
        val ids = discoverIndexIds().toMutableList()
        if (ids.isEmpty()) {
            log("  [FAIL] 无图片索引目录，保留现有 data.json")
            return false
        }
        log("→ 构建 data.json（最新双打 + 单打使用率，${ids.size} 个图片索引）")
        // 图片阶段由 downloadImages 自己回报进度；从这里开始改用批量请求进度。
        http.progress = onProgress

        val data: JSONObject
        val existing: JSONObject
        if (dataFile.isFile) {
            val parsed = try {
                JSONObject(dataFile.readText(Charsets.UTF_8))
            } catch (t: Throwable) {
                log("  [FAIL] 旧资料格式损坏，保留文件：${t.message ?: t.javaClass.simpleName}")
                return false
            }
            val pokemon = parsed.optJSONObject("pokemon")
            if (pokemon == null) {
                log("  [FAIL] 旧资料缺少 pokemon 段，保留文件")
                return false
            }
            data = parsed
            existing = pokemon
        } else {
            data = JSONObject().put("_meta", JSONObject().put("created", nowIso()))
            existing = JSONObject()
        }

        val oldDex = if (dataFile.isFile) {
            runCatching { PokedexRepository.load(dataFile) }.getOrNull()
        } else {
            null
        }
        val recognizedAliases = oldDex?.dataAliasMap().orEmpty()
        val aliases = LinkedHashMap<String, String>()
        for (id in ids) {
            val recognized = recognizedAliases[id]
            if (recognized != null) {
                aliases[id] = recognized
                continue
            }
            // 已有独立条目的形态不做别名；首次导入时纯外观形态复用本体资料。
            if (oldDex?.byId(id) != null) continue
            val split = splitIndexId(id) ?: continue
            var cosmetic = kDexFormMap[split.dex]?.get(split.suffix) == USE_BASE
            cosmetic = cosmetic ||
                (split.dex == 925 && split.suffix == "T") ||
                (split.dex == 877 && split.suffix == "H") ||
                (split.dex == 678 && split.suffix == "F")
            if (cosmetic) {
                DIGITS_RE.find(id)?.value?.let { aliases[id] = it }
            }
        }

        val idSet = ids.toMutableSet()
        for (target in aliases.values) {
            if (idSet.add(target)) ids.add(target)
        }
        ids.sort()
        log("  ${aliases.size} 个归一形态复用本体；Mega 资料从本体页面提取")

        // 用现有 data.json 的稳定身份信息代替重复的 PokeAPI species 请求。
        val speciesCache = HashMap<Int, JSONObject>()
        val slugPattern = Regex("^[a-z][a-z0-9-]*$")
        val existingKeys = existing.keys()
        while (existingKeys.hasNext()) {
            val key = existingKeys.next()
            val entry = existing.optJSONObject(key) ?: continue
            val dex = entry.optInt("dex", 0)
            val base = entry.optString("base_name_en")
            val name = entry.optString("name_en")
            if (!entry.optBoolean("complete") || dex <= 0 ||
                !slugPattern.matches(base) || !slugPattern.matches(name)
            ) {
                continue
            }
            var species = speciesCache[dex]
            if (species == null) {
                species = JSONObject()
                    .put("name", name)
                    .put(
                        "names",
                        JSONArray().put(
                            JSONObject()
                                .put("name", entry.optString("name_zh"))
                                .put("language", JSONObject().put("name", "zh-hans")),
                        ),
                    )
                    .put(
                        "varieties",
                        JSONArray().put(
                            JSONObject()
                                .put("is_default", true)
                                .put("pokemon", JSONObject().put("name", base)),
                        ),
                    )
                speciesCache[dex] = species
            }
            val apiName = entry.optString("pokemon_api_name")
            if (slugPattern.matches(apiName) && apiName != base) {
                val varieties = species.optJSONArray("varieties") ?: JSONArray()
                varieties.put(
                    JSONObject()
                        .put("is_default", false)
                        .put("pokemon", JSONObject().put("name", apiName)),
                )
                species.put("varieties", varieties)
            }
        }

        val site = "https://pokechamdb.com"
        val format = "double"
        val prepareUrls = mutableListOf("$site/zh-Hans?format=double")
        val neededSpecies = LinkedHashMap<Int, String>()
        for (id in ids) {
            if (aliases.containsKey(id)) continue
            val split = splitIndexId(id) ?: continue
            val species = speciesCache[split.dex]
            val resolved = species?.let {
                suffixToPokeApiName(split.dex, split.suffix, it)
            }
            if (species == null || resolved == null || resolved.name.isEmpty()) {
                neededSpecies[split.dex] =
                    "$POKEAPI/pokemon-species/${split.dex}/"
            }
        }
        for (url in neededSpecies.values) prepareUrls.add(url)
        log("  名称映射：复用本地资料，需请求 PokeAPI ${neededSpecies.size} 次")
        val prepared = http.getMany(prepareUrls, site)
        for ((dex, url) in neededSpecies) {
            speciesCache[dex] = parseObject(prepared[url]?.bytes)
        }

        val indexHtml = prepared[prepareUrls.first()]
            ?.takeIf { it.ok }
            ?.bytes
            ?.toString(Charsets.UTF_8)
            .orEmpty()
        val index = PokeChamParser.pageProps(indexHtml, true)
        val latestSeasons = index.optJSONObject("latestSeasonByFormat") ?: JSONObject()
        val season = latestSeasons.optString(format)
        val seasonSingle = latestSeasons.optString("single")
        val slugs = HashSet<String>()
        index.optJSONArray("slugs")?.let { array ->
            for (indexOfSlug in 0 until array.length()) {
                slugs.add(array.optString(indexOfSlug))
            }
        }
        val siteAvailable = season.isNotEmpty() && slugs.isNotEmpty()
        if (!siteAvailable) {
            log("  [WARN] 网站赛季或目录缺失，回退 PokeAPI")
        } else {
            log(
                "  使用赛季 $season / 双打，" +
                    if (seasonSingle.isEmpty()) {
                        "未发现单打赛季，单打使用率留空"
                    } else {
                        "单打赛季 $seasonSingle"
                    },
            )
        }

        var done = 0
        val jobs = mutableListOf<EntryJob>()

        fun fail(id: String, reason: String) {
            ++failedEntries
            lastFailureReason = "$id：$reason"
            log("  [FAIL] $id：$reason（保留旧条目）")
        }

        for (id in ids) {
            if (aliases.containsKey(id)) continue
            val split = splitIndexId(id)
            if (split == null) {
                fail(id, "索引无效")
                continue
            }
            val species = speciesCache[split.dex]
            if (species == null || species.length() == 0) {
                val networkError = neededSpecies[split.dex]
                    ?.let { prepared[it]?.error }
                    .orEmpty()
                fail(id, "PokeAPI 名称映射失败：$networkError")
                continue
            }
            val resolved = suffixToPokeApiName(split.dex, split.suffix, species)
            if (resolved.name.isEmpty()) {
                fail(id, "无法解析形态 $id")
                continue
            }
            val slug = PokeChamParser.pageSlug(resolved.name, species.optString("name"))
            jobs.add(
                EntryJob(
                    id = id,
                    dex = split.dex,
                    suffix = split.suffix,
                    apiName = resolved.name,
                    slug = slug,
                    species = species,
                    baseFallback = resolved.useBase,
                ),
            )
        }
        if (jobs.isEmpty()) return false

        val pageUrl = { slug: String ->
            "$site/zh-Hans/pokemon/$slug?format=$format&season=$season"
        }
        val snapshotUrl = { slug: String -> "$site/snapshots/pokemon/$slug.json" }

        val translations = PokeChamParser.Translations()
        val pages = HashMap<String, JSONObject>()
        val snapshots = HashMap<String, JSONObject>()
        var notes = JSONObject()

        val bootstrapSlug = if (siteAvailable) {
            jobs.firstOrNull { it.slug in slugs }?.slug
        } else {
            null
        }
        if (bootstrapSlug != null) {
            val bootstrapHtml = http.get(pageUrl(bootstrapSlug), site)
                .takeIf { it.ok }
                ?.bytes
                ?.toString(Charsets.UTF_8)
                .orEmpty()
            val scriptCacheDir = File(dataDir, ".cache/pokecham/scripts")
            scriptCacheDir.mkdirs()
            val scriptBytes = HashMap<String, ByteArray>()
            val missingScripts = mutableListOf<String>()
            val scriptPaths = PokeChamParser.scriptPaths(bootstrapHtml)
            for (path in scriptPaths) {
                val cacheFile = File(scriptCacheDir, sha256(path) + ".js")
                val bytes = if (cacheFile.isFile) {
                    runCatching { cacheFile.readBytes() }.getOrNull()
                } else {
                    null
                }
                if (bytes != null && bytes.isNotEmpty()) {
                    scriptBytes[path] = bytes
                } else {
                    missingScripts.add(site + path)
                }
            }
            log(
                "  中文资源：缓存命中 ${scriptPaths.size - missingScripts.size} / " +
                    "${scriptPaths.size}，按限速补齐缺失资源",
            )
            val downloaded: Map<String, UpdateHttpResult> =
                if (missingScripts.isEmpty()) {
                    emptyMap<String, UpdateHttpResult>()
                } else {
                    http.getMany(missingScripts, site)
                }
            for (path in scriptPaths) {
                var bytes = scriptBytes[path]
                if (bytes == null || bytes.isEmpty()) {
                    val result = downloaded[site + path]
                    if (result != null && result.ok && result.bytes.isNotEmpty()) {
                        bytes = result.bytes
                        runCatching {
                            writeAtomic(
                                File(scriptCacheDir, sha256(path) + ".js"),
                                result.bytes,
                            )
                        }
                    }
                }
                if (bytes != null && bytes.isNotEmpty()) {
                    translations.addScript(bytes.toString(Charsets.UTF_8))
                }
            }
            if (!translations.ready()) {
                log("  [WARN] 网页中文资源不完整，回退 PokeAPI")
            }
            pages[bootstrapSlug] = PokeChamParser.pageProps(bootstrapHtml, false)

            val urls = mutableListOf<String>()
            if (translations.abilityNotesPath().isNotEmpty()) {
                urls.add(site + translations.abilityNotesPath())
            }
            val pageSlugs = LinkedHashSet<String>()
            for (job in jobs) {
                if (!translations.ready() || job.slug !in slugs ||
                    pageSlugs.contains(job.slug)
                ) {
                    continue
                }
                pageSlugs.add(job.slug)
                if (job.slug != bootstrapSlug) urls.add(pageUrl(job.slug))
                urls.add(snapshotUrl(job.slug))
            }
            log(
                "  获取 ${pageSlugs.size} 个独立页面的资料" +
                    "（同站点串行，至少间隔 1.5 秒；限流时自动减速）",
            )
            val responses: Map<String, UpdateHttpResult> =
                if (urls.isEmpty()) {
                    emptyMap<String, UpdateHttpResult>()
                } else {
                    http.getMany(urls, site)
                }
            val notesUrl = site + translations.abilityNotesPath()
            notes = parseObject(responses[notesUrl]?.bytes)
            if (notes.length() == 0) {
                log("  [WARN] 特性中文说明资源缺失，回退 PokeAPI")
            }
            for (slug in pageSlugs) {
                if (slug != bootstrapSlug) {
                    pages[slug] = PokeChamParser.pageProps(
                        responses[pageUrl(slug)]
                            ?.takeIf { it.ok }
                            ?.bytes
                            ?.toString(Charsets.UTF_8)
                            .orEmpty(),
                        false,
                    )
                }
                snapshots[slug] = parseObject(responses[snapshotUrl(slug)]?.bytes)
            }
        }

        // PokeAPI 回退阶段按条目回报进度，单条请求不再覆盖进度条。
        http.progress = null

        val apiCache = HashMap<String, JSONObject>()
        for ((dex, url) in neededSpecies) {
            val cached = speciesCache[dex]
            if (prepared[url]?.ok == true && cached != null && cached.length() > 0) {
                apiCache["/pokemon-species/$dex/"] = cached
            }
        }

        fun apiGet(path: String): JSONObject {
            apiCache[path]?.let { return it }
            val response = http.get(POKEAPI + path)
            val parsed = if (response.ok) parseObject(response.bytes) else JSONObject()
            apiCache[path] = parsed
            return parsed
        }

        fun apiFallback(job: EntryJob): Pair<JSONObject, String> {
            val pokemon = apiGet("/pokemon/${job.apiName}/")
            if (pokemon.length() == 0) {
                return JSONObject() to "PokeAPI 未返回形态 ${job.apiName} 的资料"
            }
            val species = apiGet("/pokemon-species/${job.dex}/")
            val abilityDetails = HashMap<String, JSONObject>()
            val sourceAbilities = pokemon.optJSONArray("abilities") ?: JSONArray()
            for (indexOfAbility in 0 until sourceAbilities.length()) {
                val name = sourceAbilities.optJSONObject(indexOfAbility)
                    ?.optJSONObject("ability")
                    ?.optString("name")
                    ?: continue
                if (name.isNotEmpty()) {
                    abilityDetails[name] = apiGet("/ability/$name/")
                }
            }
            val parsed = PokeApiParser.buildEntry(
                pokemon = pokemon,
                species = species,
                abilityDetails = abilityDetails,
                dex = job.dex,
                suffix = job.suffix,
                apiName = job.apiName,
                baseFallback = job.baseFallback,
            )
            return if (parsed.json.length() == 0) {
                JSONObject() to parsed.error
            } else {
                parsed.json to ""
            }
        }

        fun save(): Boolean {
            data.put("pokemon", existing)
            val meta = data.optJSONObject("_meta") ?: JSONObject()
            // v3：使用率按 usage.single / usage.double 分组。
            meta.put("version", 3)
            meta.put("updated", nowIso())
            data.put("_meta", meta)
            return try {
                writeAtomic(dataFile, data.toString(2).toByteArray(Charsets.UTF_8))
                dataSaved = true
                true
            } catch (t: Throwable) {
                log("  [FAIL] 资料保存失败：${t.message ?: t.javaClass.simpleName}")
                false
            }
        }

        val refreshed = HashSet<String>()
        var savedEntries = 0

        fun reuseAliases(baseId: String) {
            for (id in ids) {
                if (aliases[id] != baseId) continue
                val baseEntry = existing.optJSONObject(baseId) ?: continue
                val entry = JSONObject(baseEntry.toString())
                entry.put("suffix", splitIndexId(id)?.suffix ?: "")
                entry.put("is_base_fallback", true)
                entry.put("normalized_to", baseId)
                existing.put(id, entry)
                refreshed.add(id)
                ++updatedEntries
                ++reusedEntries
                onProgress(++done, ids.size)
                log("  [REUSE] $id → $baseId（不单独请求）")
            }
        }

        for (job in jobs) {
            onProgress(++done, ids.size)
            var entry = JSONObject()
            var reason = "网站页面或资源缺失"
            val page = pages[job.slug]
            val snapshot = snapshots[job.slug]
            if (translations.ready() && notes.length() > 0 &&
                (page?.length() ?: 0) > 0 && (snapshot?.length() ?: 0) > 0
            ) {
                val parsed = PokeChamParser.buildEntry(
                    props = page!!,
                    snapshot = snapshot!!,
                    translations = translations,
                    abilityNotes = notes,
                    dex = job.dex,
                    suffix = job.suffix,
                    apiName = job.apiName,
                    speciesName = job.species.optString("name"),
                    baseName = findBaseVariety(job.species),
                    chineseName = getZhName(job.species),
                    baseFallback = job.baseFallback,
                    season = season,
                    format = format,
                )
                entry = parsed.json
                if (parsed.error.isNotEmpty()) reason = parsed.error
            }
            if (entry.length() == 0) {
                log("  [FALLBACK] ${job.id}：$reason，获取 PokeAPI 基础资料")
                val (fallbackEntry, fallbackError) = apiFallback(job)
                entry = fallbackEntry
                reason = fallbackError
            }
            if (entry.length() == 0) {
                fail(job.id, reason)
                continue
            }

            // snapshot 同时含 single/double 各赛季的数据，补单打不额外发请求。
            val primaryUsage = entry.optJSONObject("usage") ?: JSONObject()
            if (seasonSingle.isNotEmpty() && primaryUsage.has(format)) {
                val usage = JSONObject(primaryUsage.toString())
                val single = PokeChamParser.usageBlock(
                    snapshot = snapshots[job.slug] ?: JSONObject(),
                    slug = job.slug,
                    dex = job.dex,
                    season = seasonSingle,
                    format = "single",
                    translations = translations,
                )
                if (single.json.length() > 0) {
                    usage.put("single", single.json)
                } else {
                    log(
                        "  [WARN] ${job.id} 无单打使用率" +
                            "（$seasonSingle / single）：${single.error}",
                    )
                }
                entry.put("usage", usage)
            }
            if (entry.optJSONObject("usage")?.optJSONObject("single") != null) {
                ++singleUsageEntries
            }

            val abilities = entry.optJSONArray("abilities")
            if (abilities != null) {
                for (indexOfAbility in 0 until abilities.length()) {
                    val ability = abilities.optJSONObject(indexOfAbility) ?: continue
                    if (!ability.optBoolean("description_available", false)) {
                        log(
                            "  [WARN] ${job.id} 特性 ${ability.optString("name_zh")}：" +
                                "数据源未提供中文说明，已留空",
                        )
                    }
                }
            }

            existing.put(job.id, entry)
            refreshed.add(job.id)
            ++updatedEntries
            log(
                "  [OK] ${job.id} ${entry.optString("name_zh")} → " +
                    "${entry.optJSONObject("source")?.optString("site").orEmpty()}",
            )
            reuseAliases(job.id)
            if (updatedEntries - savedEntries >= 20) {
                if (!save()) return false
                savedEntries = updatedEntries
            }
        }

        for (id in ids) {
            if (aliases.containsKey(id) && !refreshed.contains(id)) {
                onProgress(++done, ids.size)
                fail(id, "本体 ${aliases[id]} 更新失败")
            }
        }

        if (updatedEntries == 0 || !save()) return false
        onProgress(ids.size, ids.size)
        val seconds = (System.currentTimeMillis() - startedAt) / 1000.0
        log(
            "  data.json 完成：更新 $updatedEntries（复用 $reusedEntries，" +
                "其中带单打使用率 $singleUsageEntries）| 失败 $failedEntries | " +
                "${String.format(Locale.US, "%.2f", seconds)} 秒 | HTTP 请求 " +
                "${http.requestCount() - requestsBefore} 次（重试 ${http.retryCount()}）",
        )
        return true
    }

    // ------------------------------------------------------------------
    // 名称 / 形态映射（与 Windows 版一致）
    // ------------------------------------------------------------------

    private fun discoverIndexIds(): List<String> =
        (imagesRoot.listFiles() ?: emptyArray<File>())
            .filter { it.isDirectory && INDEX_ID_RE.matches(it.name) }
            .map { it.name }
            .sorted()

    private fun splitIndexId(id: String): IndexId? {
        val match = SPLIT_ID_RE.matchEntire(id) ?: return null
        val dex = match.groupValues[1].toIntOrNull() ?: return null
        return IndexId(dex, match.groupValues[2])
    }

    private fun findBaseVariety(species: JSONObject): String {
        val varieties = species.optJSONArray("varieties") ?: JSONArray()
        for (index in 0 until varieties.length()) {
            val variety = varieties.optJSONObject(index) ?: continue
            if (variety.optBoolean("is_default")) {
                return variety.optJSONObject("pokemon")?.optString("name") ?: ""
            }
        }
        return varieties.optJSONObject(0)
            ?.optJSONObject("pokemon")
            ?.optString("name")
            ?: ""
    }

    private fun findVariety(
        varieties: JSONArray,
        target: String,
        prefixOnly: Boolean = false,
    ): String {
        if (!prefixOnly) {
            for (index in 0 until varieties.length()) {
                val name = varieties.optJSONObject(index)
                    ?.optJSONObject("pokemon")
                    ?.optString("name")
                    ?: continue
                if (name == target) return name
            }
        }
        for (index in 0 until varieties.length()) {
            val name = varieties.optJSONObject(index)
                ?.optJSONObject("pokemon")
                ?.optString("name")
                ?: continue
            if (name.startsWith(target)) return name
        }
        return ""
    }

    /**
     * 后缀 → PokeAPI pokemon 名；返回空名表示解析失败。
     * useBase=true 表示该形态直接复用本体资料（纯外观形态）。
     */
    private fun suffixToPokeApiName(
        dex: Int,
        suffix: String,
        species: JSONObject,
    ): ResolvedApiName {
        val varieties = species.optJSONArray("varieties") ?: JSONArray()
        val base = findBaseVariety(species)

        kDexFormMap[dex]?.get(suffix)?.let { mapped ->
            return if (mapped == USE_BASE) {
                ResolvedApiName(base, true)
            } else {
                ResolvedApiName(mapped, false)
            }
        }

        kGenericSuffix[suffix]?.let { ending ->
            val target = when {
                ending.isEmpty() -> base
                suffix.startsWith("M") -> PokeChamParser.formSlug(base) + ending
                else -> base + ending
            }
            val found = findVariety(varieties, target)
            return ResolvedApiName(if (found.isEmpty()) target else found, false)
        }

        if (suffix.isNotEmpty()) {
            val needle = "-" + suffix.lowercase()
            for (index in 0 until varieties.length()) {
                val name = varieties.optJSONObject(index)
                    ?.optJSONObject("pokemon")
                    ?.optString("name")
                    ?: continue
                if (name.endsWith(needle)) return ResolvedApiName(name, false)
            }
            return ResolvedApiName("", false)
        }
        return ResolvedApiName(base, false)
    }

    private fun getZhName(species: JSONObject): String {
        val names = species.optJSONArray("names") ?: return ""
        for (index in 0 until names.length()) {
            val entry = names.optJSONObject(index) ?: continue
            if (entry.optJSONObject("language")?.optString("name") == "zh-hans") {
                return entry.optString("name")
            }
        }
        return ""
    }

    // ------------------------------------------------------------------
    // 文件 / JSON 工具
    // ------------------------------------------------------------------

    private fun parseObject(bytes: ByteArray?): JSONObject {
        if (bytes == null || bytes.isEmpty()) return JSONObject()
        return runCatching {
            JSONObject(bytes.toString(Charsets.UTF_8))
        }.getOrDefault(JSONObject())
    }

    /** 先写同目录临时文件再原子替换，避免 data.json 出现半截内容。 */
    private fun writeAtomic(target: File, bytes: ByteArray) {
        target.parentFile?.mkdirs()
        val temp = File(target.parentFile, target.name + ".tmp")
        try {
            FileOutputStream(temp).use { output ->
                output.write(bytes)
                output.fd.sync()
            }
            try {
                Files.move(
                    temp.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(
                    temp.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }
        } catch (t: Throwable) {
            temp.delete()
            throw t
        }
    }

    private fun nowIso(): String =
        OffsetDateTime.now().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)

    private fun sha256(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { byte ->
            "%02x".format(Locale.US, byte.toInt() and 0xff)
        }
    }

    private fun log(message: String) = onLog(message)

    private companion object {
        const val USE_BASE = "__USE_BASE__"
        const val POKEAPI = "https://pokeapi.co/api/v2"
        const val WIKI_REFERER = "https://wiki.52poke.com/"

        val LIST_URL: String = "https://wiki.52poke.com/wiki/" +
            URLEncoder.encode("宝可梦列表（Champions）", "UTF-8").replace("+", "%20")

        val WHITESPACE_RE = Regex("\\s+")
        val DIGITS_RE = Regex("^\\d+")
        val INDEX_ID_RE = Regex("^\\d{4,}[A-Za-z]*$")
        val SPLIT_ID_RE = Regex("^0*(\\d+)([A-Za-z]*)$")
        val IMAGE_NAME_RE = Regex("^Champions_(\\d{4,}[A-Za-z]*?)(?:_s)?_Sprite\\.png$")

        val IMAGE_LINK_RE = Regex(
            "<a href=\"(?:https://wiki\\.52poke\\.com)?/wiki/File:([^\"]+)\"[^>]*>" +
                ".*?data-loginonly-srcset=\"([^\"]+)\"",
            RegexOption.DOT_MATCHES_ALL,
        )

        /** 52poke 后缀 → PokeAPI variety 名显式覆盖。 */
        val kDexFormMap: Map<Int, Map<String, String>> = mapOf(
            128 to mapOf(
                "PA" to "tauros-paldea-combat-breed",
                "PB" to "tauros-paldea-blaze-breed",
                "PC" to "tauros-paldea-aqua-breed",
            ),
            211 to mapOf("H" to "qwilfish-hisui"),
            351 to mapOf(
                "H" to "castform-sunny",
                "R" to "castform-rainy",
                "S" to "castform-snowy",
            ),
            479 to mapOf(
                "F" to "rotom-frost",
                "Fa" to "rotom-fan",
                "H" to "rotom-heat",
                "M" to "rotom-mow",
                "W" to "rotom-wash",
            ),
            618 to mapOf("G" to "stunfisk-galar"),
            666 to mapOf(
                "Arc" to USE_BASE, "Con" to USE_BASE, "Ele" to USE_BASE,
                "Fan" to USE_BASE, "Gar" to USE_BASE, "Hig" to USE_BASE,
                "Icy" to USE_BASE, "Jun" to USE_BASE, "Mar" to USE_BASE,
                "Mod" to USE_BASE, "Mon" to USE_BASE, "Oce" to USE_BASE,
                "Pok" to USE_BASE, "Pol" to USE_BASE, "Riv" to USE_BASE,
                "San" to USE_BASE, "Sav" to USE_BASE, "Sun" to USE_BASE,
                "Tun" to USE_BASE,
            ),
            668 to mapOf("F" to USE_BASE, "M" to "pyroar-mega"),
            670 to mapOf("E" to "floette-eternal", "M" to "floette-mega"),
            671 to mapOf("B" to USE_BASE, "O" to USE_BASE, "W" to USE_BASE),
            676 to mapOf(
                "Da" to USE_BASE, "De" to USE_BASE, "Di" to USE_BASE,
                "He" to USE_BASE, "Ka" to USE_BASE, "La" to USE_BASE,
                "Ma" to USE_BASE, "Ph" to USE_BASE, "St" to USE_BASE,
            ),
            678 to mapOf("F" to "meowstic-female", "M" to "meowstic-male-mega"),
            681 to mapOf("B" to "aegislash-blade"),
            711 to mapOf(
                "J" to "gourgeist-super",
                "L" to "gourgeist-large",
                "S" to "gourgeist-small",
            ),
            745 to mapOf("D" to "lycanroc-dusk", "Mn" to "lycanroc-midnight"),
            849 to mapOf("L" to "toxtricity-low-key"),
            869 to mapOf(
                "CS" to USE_BASE, "LC" to USE_BASE, "MaC" to USE_BASE,
                "MiC" to USE_BASE, "RC" to USE_BASE, "RaS" to USE_BASE,
                "RuS" to USE_BASE, "SC" to USE_BASE,
            ),
            876 to mapOf("F" to "indeedee-female"),
            877 to mapOf("H" to "morpeko-hangry"),
            902 to mapOf("F" to "basculegion-female"),
            925 to mapOf("T" to "maushold-family-of-three"),
            964 to mapOf("H" to "palafin-hero"),
        )

        /** 标准后缀通用规则。 */
        val kGenericSuffix = mapOf(
            "" to "",
            "M" to "-mega",
            "MX" to "-mega-x",
            "MY" to "-mega-y",
            "MZ" to "-mega-z",
            "A" to "-alola",
            "G" to "-galar",
            "H" to "-hisui",
        )
    }
}
