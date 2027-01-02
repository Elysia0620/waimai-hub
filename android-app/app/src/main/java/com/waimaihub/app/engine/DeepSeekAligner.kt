package com.waimaihub.app.engine

import android.content.Context
import android.util.Log
import com.waimaihub.app.model.AggregatedShop
import com.waimaihub.app.model.AiAlignConfig
import com.waimaihub.app.model.PlatformDish
import com.waimaihub.app.model.PlatformShopCandidate
import com.waimaihub.app.model.UnifiedMenuItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * DeepSeek API 智能语义对齐引擎（已针对推理型模型关闭冗余思考、分片攻坚与粗排防截断）：
 * 1. 跨平台门店对齐：解决肯德基/麦当劳/瑞幸等在三平台分店叫法不同被拆成多家孤立店的问题；
 * 2. 两阶段菜品对齐：先用本地全局最优规则秒锁高置信度 3 平台同款，再仅把未满 3 平台的孤儿/歧义菜按相似度聚簇分批交给 AI 精修，彻底消除“前 35 件截断割裂”与 25s 超时；
 * 3. 比价单品补查：先按核心词+规格+价格本地粗排 Top-18 候选，再交给 AI 精准挑出同款同杯型 SKU。
 */
class DeepSeekAligner(context: Context) {
    private val tag = "DeepSeekAligner"
    private val prefs = context.applicationContext.getSharedPreferences("waimaihub_ai_prefs", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(12, TimeUnit.SECONDS)
        .build()

    fun loadConfig(): AiAlignConfig {
        return AiAlignConfig(
            enabled = prefs.getBoolean("enabled", true),
            apiKey = prefs.getString("api_key", "") ?: "",
            baseUrl = (prefs.getString("base_url", "https://api.deepseek.com/chat/completions") ?: "")
                .ifBlank { "https://api.deepseek.com/chat/completions" },
            model = (prefs.getString("model", "deepseek-chat") ?: "")
                .ifBlank { "deepseek-chat" }
        )
    }

    fun saveConfig(cfg: AiAlignConfig) {
        prefs.edit()
            .putBoolean("enabled", cfg.enabled)
            .putString("api_key", cfg.apiKey.trim())
            .putString("base_url", cfg.baseUrl.trim().ifBlank { "https://api.deepseek.com/chat/completions" })
            .putString("model", cfg.model.trim().ifBlank { "deepseek-chat" })
            .apply()
    }

    suspend fun testConnection(cfg: AiAlignConfig = loadConfig()): Result<String> = withContext(Dispatchers.IO) {
        if (cfg.apiKey.isBlank()) {
            return@withContext Result.failure(IllegalArgumentException("请先填写 DeepSeek API Key"))
        }
        runCatching {
            val t0 = System.currentTimeMillis()
            val reply = callChatJson(
                cfg = cfg,
                systemPrompt = "你是外卖菜品识别助手。只输出 JSON：{\"ok\":true,\"msg\":\"连通正常\"}",
                userPrompt = "测试连通性，返回 JSON",
                maxTokens = 200
            )
            val obj = json.parseToJsonElement(reply).jsonObject
            val msg = obj["msg"]?.jsonPrimitive?.contentOrNull ?: "连通正常"
            val ms = System.currentTimeMillis() - t0
            "DeepSeek (${cfg.model}) $msg · ${ms}ms"
        }
    }

    /**
     * 使用 DeepSeek 对三平台搜到的门店候选进行跨平台语义归组（解决肯德基/麦当劳/古茗等因三平台分店名写法不一被拆散的问题）。
     * 仅在 >=2 个平台有结果且规则聚合后仍有可合并空间时调用；任何异常无缝回退规则结果。
     */
    suspend fun alignShops(
        keyword: String,
        byPlatform: Map<String, List<PlatformShopCandidate>>,
        cfg: AiAlignConfig = loadConfig()
    ): Pair<List<AggregatedShop>, String>? = withContext(Dispatchers.IO) {
        if (!cfg.isReady) return@withContext null
        val activePlatforms = listOf("meituan", "eleme", "jd").filter { byPlatform[it].orEmpty().isNotEmpty() }
        if (activePlatforms.size < 2) return@withContext null

        val idToShop = LinkedHashMap<String, PlatformShopCandidate>()
        var seq = 1
        val shopsJson = buildJsonArray {
            for (p in activePlatforms) {
                byPlatform[p].orEmpty().take(8).forEach { s ->
                    val sid = "${p.first()}$seq"
                    seq++
                    idToShop[sid] = s
                    addJsonObject {
                        put("id", sid)
                        put("p", p)
                        put("name", s.shopName)
                        if (s.distanceMeters != null) put("distM", s.distanceMeters.toInt())
                        if (!s.address.isNullOrBlank()) put("addr", s.address.take(36))
                        if (s.minOrderPrice > 0) put("minOrder", s.minOrderPrice)
                    }
                }
            }
        }.toString()

        if (idToShop.size < 2) return@withContext null

        val sys = """
你是中国外卖三平台（美团、饿了么、京东秒送）同门店跨平台对齐专家。
用户搜索「$keyword」，三个平台分别返回了附近门店列表。
规则：
1. 把同一品牌、同一物理分店归入同一组（注意三平台写法差异：如「肯德基宅急送（静安寺店）」「KFC肯德基(南京西路店)」「肯德基（上海静安餐厅）」等，结合品牌、商圈/路名和距离 distM 判断）。
2. 只有同一品牌且确实属于同一物理门店/同一商圈（通常距离差 <= 1500 米，因为不同平台存在直线距离与骑行距离差异，优先结合分店名/商圈/路名判断）才归入同一组；如果两家分店路名明显不同且距离相差超过 1800 米，请拆成各自独立门店，不要强行硬凑！
3. 严禁把不同品牌（如肯德基与华莱士）归入同一组！
4. 每组内同一平台最多只放 1 个 id；所有未合并的单店不必输出，系统会自动保留。
5. 只输出 JSON：{"groups":[{"displayName":"主展示店名","ids":["m1","e2","j1"],"note":"简短说明(可空)"}]}
        """.trimIndent()

        val usr = "搜索词：$keyword\n门店候选：\n$shopsJson"

        runCatching {
            val t0 = System.currentTimeMillis()
            val raw = callChatJson(cfg, sys, usr, maxTokens = 1600)
            val root = json.parseToJsonElement(raw).jsonObject
            val groupsArr = root["groups"]?.jsonArray ?: return@withContext null

            val used = mutableSetOf<String>()
            val out = mutableListOf<AggregatedShop>()
            var multiCnt = 0

            groupsArr.forEachIndexed { idx, el ->
                val gObj = el as? JsonObject ?: return@forEachIndexed
                val disp = gObj["displayName"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val note = gObj["note"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val ids = gObj["ids"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList()

                val platMap = LinkedHashMap<String, PlatformShopCandidate>()
                val tentative = ids.mapNotNull { id -> idToShop[id]?.let { id to it } }
                // 品牌与距离硬护栏：防止模型幻觉把不同品牌或相距过远的不同分店粘到一组
                if (tentative.size >= 2) {
                    val anchorShop = tentative.first().second
                    val anchorParsed = PlatformParsers.extractShopBrandAndBranch(anchorShop.shopName, keyword)
                    val validTentative = tentative.filter { (_, shop) ->
                        val parsed = PlatformParsers.extractShopBrandAndBranch(shop.shopName, keyword)
                        val brandOk = PlatformParsers.textSimilarity(anchorParsed.brand, parsed.brand) >= 0.55
                        val branchSim = if (anchorParsed.branch.isNotBlank() && parsed.branch.isNotBlank()) {
                            PlatformParsers.textSimilarity(anchorParsed.branch, parsed.branch)
                        } else 0.5
                        val distDiff = if (anchorShop.distanceMeters != null && shop.distanceMeters != null) {
                            abs(anchorShop.distanceMeters - shop.distanceMeters)
                        } else null
                        val farDiffBranch = branchSim < 0.25 && distDiff != null && distDiff > 1800.0
                        brandOk && !farDiffBranch
                    }
                    for ((id, shop) in validTentative) {
                        if (!platMap.containsKey(shop.platform) && used.add(id)) {
                            platMap[shop.platform] = shop
                        }
                    }
                }
                if (platMap.isEmpty()) return@forEachIndexed
                if (platMap.size >= 2) multiCnt++
                val primary = platMap["meituan"] ?: platMap["eleme"] ?: platMap["jd"]!!
                out.add(
                    AggregatedShop(
                        groupId = "ai_shop_${idx}_${PlatformParsers.normalizeShopKey(primary.shopName)}",
                        displayName = disp.ifBlank { primary.shopName },
                        addressHint = primary.address ?: primary.deliveryTimeText,
                        distanceMeters = platMap.values.mapNotNull { it.distanceMeters }.minOrNull(),
                        platforms = platMap.toMap(),
                        matchedCount = platMap.size,
                        alignNote = note.ifBlank { if (platMap.size >= 2) "AI 跨平台门店对齐" else "" }
                    )
                )
            }

            // 未被 AI 归组的剩余门店继续交给升级版规则引擎兜底，保证一家不丢
            val leftoverByPlat = mutableMapOf<String, MutableList<PlatformShopCandidate>>()
            idToShop.forEach { (id, shop) ->
                if (!used.contains(id)) {
                    leftoverByPlat.getOrPut(shop.platform) { mutableListOf() }.add(shop)
                }
            }
            for (p in activePlatforms) {
                byPlatform[p].orEmpty().drop(8).forEach { extra ->
                    leftoverByPlat.getOrPut(p) { mutableListOf() }.add(extra)
                }
            }
            if (leftoverByPlat.isNotEmpty()) {
                out.addAll(PlatformParsers.aggregateShops(leftoverByPlat, keyword))
            }

            val sorted = out.sortedWith(
                compareByDescending<AggregatedShop> { it.matchedCount }
                    .thenBy { it.distanceMeters ?: 999999.0 }
            )
            val ms = System.currentTimeMillis() - t0
            sorted to "AI 门店对齐完成 (${ms}ms，跨平台合并 $multiCnt 组)"
        }.onFailure {
            Log.w(tag, "DeepSeek alignShops failed, fallback to rule shop aligner", it)
        }.getOrNull()
    }

    /**
     * 两阶段混合 AI 菜单对齐（彻底消灭“前 35 件截断割裂”和 25s 超时）：
     * 1. 先跑升级版全局最优规则引擎，把 3 平台齐全的高置信度商品直接锁死；
     * 2. 抽出所有「未满 3 平台」的单/双平台主商品，按名称相似度聚簇分批（每批 <= 36 条，确保相似菜在同一批），
     *    并发让 DeepSeek 只输出需要跨平台合并的 merge 组，速度 2~5 秒且覆盖整店全部菜品。
     */
    suspend fun alignMenus(
        shopName: String,
        menusByPlatform: Map<String, List<PlatformDish>>,
        cfg: AiAlignConfig = loadConfig()
    ): Pair<List<UnifiedMenuItem>, String>? = withContext(Dispatchers.IO) {
        if (!cfg.isReady) return@withContext null

        val activePlatforms = listOf("meituan", "eleme", "jd").filter { menusByPlatform[it].orEmpty().isNotEmpty() }
        if (activePlatforms.size < 2) return@withContext null

        val t0 = System.currentTimeMillis()
        // 阶段 1：全局最优规则基线
        val baseUnified = PlatformParsers.unifyMenus(menusByPlatform)

        // 锁定已经满足全部活跃平台且高置信度的条目（不需要浪费 AI token）
        val lockedItems = mutableListOf<UnifiedMenuItem>()
        val needAiItems = mutableListOf<UnifiedMenuItem>()
        val sideItems = mutableListOf<UnifiedMenuItem>()

        for (item in baseUnified) {
            when {
                PlatformParsers.isSideDishCategory(item.category) -> sideItems.add(item)
                item.availablePlatforms.size >= activePlatforms.size && item.confidence == "high" -> lockedItems.add(item)
                else -> needAiItems.add(item)
            }
        }

        if (needAiItems.size < 2) {
            val ms = System.currentTimeMillis() - t0
            return@withContext baseUnified to "规则已精准对齐全部 ${lockedItems.size} 道主菜（${ms}ms）"
        }

        // 拆解待精修条目的每个平台菜品，保留原本双平台配对作为提示
        data class DishToken(
            val id: String,
            val platform: String,
            val dish: PlatformDish,
            val norm: String,
            val spec: String
        )

        val tokens = mutableListOf<DishToken>()
        val idToToken = LinkedHashMap<String, DishToken>()
        var seq = 1
        for (item in needAiItems) {
            for (p in activePlatforms) {
                val d = item.platformDishes[p] ?: continue
                val tid = "${p.first()}$seq"
                seq++
                val spec = d.specLabel.ifBlank { PlatformParsers.extractSpecLabel(d.name, d.rawSpec) }
                val tok = DishToken(
                    id = tid,
                    platform = p,
                    dish = d,
                    norm = PlatformParsers.normalizeBaseDishName(d.name).ifBlank { d.name.lowercase() },
                    spec = spec
                )
                tokens.add(tok)
                idToToken[tid] = tok
            }
        }

        if (tokens.size < 2) {
            return@withContext baseUnified to "无可合并的跨平台剩余菜品"
        }

        // 按相似度贪心聚簇，把高相关跨平台菜品放进同一个小桶，再打包成 <= 36 条的批次（最多 4 批）
        val visited = BooleanArray(tokens.size)
        val miniClusters = mutableListOf<List<DishToken>>()
        for (i in tokens.indices) {
            if (visited[i]) continue
            visited[i] = true
            val bucket = mutableListOf(tokens[i])
            val anchor = tokens[i]
            val related = mutableListOf<Pair<Int, Double>>()
            for (j in i + 1 until tokens.size) {
                if (visited[j]) continue
                val cand = tokens[j]
                val sim = PlatformParsers.textSimilarity(anchor.norm, cand.norm)
                val charHit = anchor.norm.toSet().intersect(cand.norm.toSet()).size
                if (sim >= 0.32 || (charHit >= 2 && sim >= 0.20 && abs(anchor.dish.price - cand.dish.price) <= 9.0)) {
                    related.add(j to sim)
                }
            }
            related.sortedByDescending { it.second }.take(12).forEach { (j, _) ->
                visited[j] = true
                bucket.add(tokens[j])
            }
            miniClusters.add(bucket)
        }

        // 优先处理包含多平台潜在配对的簇，按 40 条/批打包（最多 6 批并行，覆盖 240 条未对齐商品）
        val prioritizedClusters = miniClusters.sortedWith(
            compareByDescending<List<DishToken>> { cl -> cl.map { it.platform }.toSet().size }
                .thenByDescending { it.size }
        )

        val batches = mutableListOf<MutableList<DishToken>>()
        var curBatch = mutableListOf<DishToken>()
        for (cl in prioritizedClusters) {
            if (curBatch.isNotEmpty() && curBatch.size + cl.size > 40) {
                batches.add(curBatch)
                curBatch = mutableListOf()
                if (batches.size >= 6) break
            }
            curBatch.addAll(cl)
        }
        if (curBatch.isNotEmpty() && batches.size < 6) {
            batches.add(curBatch)
        }

        val crossBatches = batches.filter { b -> b.map { it.platform }.toSet().size >= 2 }
        if (crossBatches.isEmpty()) {
            val ms = System.currentTimeMillis() - t0
            return@withContext baseUnified to "规则已对齐 ${lockedItems.size} 道跨平台主菜，其余 ${tokens.size} 项为单平台独有菜品（${ms}ms）"
        }

        val sentIds = crossBatches.flatten().map { it.id }.toSet()

        data class AiMergeGroup(
            val canonicalName: String,
            val specLabel: String,
            val ids: List<String>,
            val confidence: String,
            val note: String
        )

        data class BatchOutcome(
            val ok: Boolean,
            val groups: List<AiMergeGroup>,
            val errorMsg: String? = null
        )

        val outcomes = runCatching {
            coroutineScope {
                crossBatches.map { batch ->
                    async {
                        val itemsJson = buildJsonArray {
                            batch.forEach { t ->
                                addJsonObject {
                                    put("id", t.id)
                                    put("p", t.platform)
                                    put("n", t.dish.name)
                                    put("pr", t.dish.price)
                                    if (t.spec.isNotBlank()) put("sp", t.spec)
                                    if (t.dish.rawSpec.isNotBlank() && t.spec.isBlank()) {
                                        put("rs", t.dish.rawSpec.take(36))
                                    }
                                }
                            }
                        }.toString()

                        val sys = """
你是中国外卖三平台（美团、饿了么、京东秒送）商品跨平台精准对齐专家。
门店：「$shopName」。以下是尚未满三平台的候选菜品（字段：id、p平台、n商品名、pr价格、sp规格、rs原始规格）。
任务：找出所有【跨平台属于同一道菜且同杯型/同件数】的组合并成组。

严格规则：
1. 必须严格区分杯型/份量/件数（小杯/中杯/大杯/超大杯、小份/中份/大份、2块/3块/5块、单人餐/双人餐/桶等）。明确不同规格绝不合并！
2. 严禁把「大杯/超大杯/大份」与未标杯型（sp为空）的低价起步价合并！仅当 A 平台标了「中杯/中份」而 B 平台未标杯型且差价<=20%时，才可以合并并在 note 写「部分平台未标杯型，按默认规格对齐」。
3. 识别各平台别名和营销废话差异（如「【招牌】香辣鸡腿堡」vs「香辣鸡腿汉堡」、「超A芝士葡萄」vs「芝士葡萄果茶」）。
4. 每组至少包含 2 个不同平台的 id，且同一平台在同组内最多 1 个 id；无法跨平台配对的单身商品不要输出（系统自动保留），以节省输出。
5. 只输出 JSON：{"merges":[{"name":"干净标准菜名(不含杯型)","spec":"杯型或件数(无则空)","ids":["m1","e2"],"conf":"high|medium","note":""}]}
                        """.trimIndent()

                        val usr = "待对齐候选（${batch.size}条）：\n$itemsJson"
                        runCatching {
                            val raw = callChatJson(cfg, sys, usr, maxTokens = 2600)
                            val root = json.parseToJsonElement(raw).jsonObject
                            val arr = root["merges"]?.jsonArray ?: root["groups"]?.jsonArray
                                ?: return@runCatching BatchOutcome(true, emptyList())
                            val parsed = arr.mapNotNull { el ->
                                val g = el as? JsonObject ?: return@mapNotNull null
                                val ids = g["ids"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList()
                                if (ids.size < 2) return@mapNotNull null
                                AiMergeGroup(
                                    canonicalName = g["name"]?.jsonPrimitive?.contentOrNull?.trim()
                                        ?: g["canonicalName"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty(),
                                    specLabel = normalizeAiSpec(
                                        g["spec"]?.jsonPrimitive?.contentOrNull?.trim()
                                            ?: g["specLabel"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                                    ),
                                    ids = ids,
                                    confidence = g["conf"]?.jsonPrimitive?.contentOrNull?.trim()
                                        ?: g["confidence"]?.jsonPrimitive?.contentOrNull?.trim()
                                        ?: "high",
                                    note = g["note"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                                )
                            }
                            BatchOutcome(true, parsed)
                        }.getOrElse { e ->
                            Log.w(tag, "AI menu batch failed (${batch.size} items)", e)
                            BatchOutcome(false, emptyList(), e.message ?: "请求异常")
                        }
                    }
                }.awaitAll()
            }
        }.getOrElse {
            Log.w(tag, "AI menu batches failed", it)
            return@withContext null
        }

        if (outcomes.none { it.ok }) {
            Log.w(tag, "All AI menu batches failed: ${outcomes.firstNotNullOfOrNull { it.errorMsg }}")
            return@withContext null
        }
        val batchGroups = outcomes.flatMap { it.groups }

        val usedIds = mutableSetOf<String>()
        val aiUnified = mutableListOf<UnifiedMenuItem>()
        var aiMatchedCount = 0

        batchGroups.forEachIndexed { idx, grp ->
            val platMap = LinkedHashMap<String, PlatformDish>()
            val pickedTokens = mutableListOf<DishToken>()
            for (id in grp.ids) {
                val tok = idToToken[id] ?: continue
                if (platMap.containsKey(tok.platform) || usedIds.contains(id)) continue
                // 硬护栏：校验已选同组内不允许出现明确冲突的杯型/件数，也不允许把大杯/超大杯与未标杯型的起步价硬凑
                val bigSpecs = setOf("大杯", "超大杯", "大份", "超大份")
                val specConflict = pickedTokens.any { prev ->
                    val pDiff = kotlin.math.abs(prev.dish.price - tok.dish.price) / kotlin.math.max(kotlin.math.max(prev.dish.price, tok.dish.price), 1.0)
                    (prev.spec.isNotBlank() && tok.spec.isNotBlank() && prev.spec != tok.spec) ||
                        (prev.spec in bigSpecs && tok.spec.isBlank() && (tok.dish.hasMultiSpec || pDiff > 0.05)) ||
                        (tok.spec in bigSpecs && prev.spec.isBlank() && (prev.dish.hasMultiSpec || pDiff > 0.05))
                }
                if (specConflict) continue
                pickedTokens.add(tok)
                platMap[tok.platform] = if (tok.dish.specLabel.isBlank() && grp.specLabel.isNotBlank()) {
                    tok.dish.copy(specLabel = grp.specLabel)
                } else {
                    tok.dish
                }
            }
            if (platMap.size < 2) return@forEachIndexed
            pickedTokens.forEach { usedIds.add(it.id) }
            aiMatchedCount++

            val anchor = platMap["meituan"] ?: platMap["eleme"] ?: platMap["jd"]!!
            val avail = listOf("meituan", "eleme", "jd").filter { platMap.containsKey(it) }
            val missing = listOf("meituan", "eleme", "jd").filter { !platMap.containsKey(it) }
            val prices = avail.map { platMap[it]!!.price }
            val resolvedSpec = grp.specLabel.ifBlank { pickedTokens.firstOrNull { it.spec.isNotBlank() }?.spec.orEmpty() }
            val baseDisplay = grp.canonicalName.ifBlank { PlatformParsers.cleanDisplayDishName(anchor.name) }
            val finalDisplay = if (resolvedSpec.isNotBlank() && !baseDisplay.contains(resolvedSpec)) {
                "$baseDisplay（$resolvedSpec）"
            } else {
                baseDisplay
            }
            val conf = if (grp.confidence == "medium") "medium" else "high"
            val stableSig = avail.mapNotNull { p -> platMap[p]?.let { "$p:${it.skuId}" } }.joinToString("|")
            val bestImg = listOf("meituan", "eleme", "jd")
                .mapNotNull { platMap[it]?.imageUrl?.takeIf { u -> u.isNotBlank() } }
                .firstOrNull()
                .orEmpty()
            aiUnified.add(
                UnifiedMenuItem(
                    unifiedId = "ai_${stableSig.hashCode()}_${PlatformParsers.normalizeBaseDishName(baseDisplay).hashCode()}_${resolvedSpec.hashCode()}",
                    displayName = finalDisplay,
                    normalizedName = PlatformParsers.normalizeBaseDishName(baseDisplay),
                    specLabel = resolvedSpec,
                    category = anchor.category,
                    confidence = conf,
                    confidenceScore = if (conf == "high") 0.94 else 0.78,
                    alignSource = "deepseek",
                    alignNote = grp.note,
                    minPrice = prices.minOrNull() ?: 0.0,
                    maxPrice = prices.maxOrNull() ?: 0.0,
                    availablePlatforms = avail,
                    missingPlatforms = missing,
                    platformDishes = platMap,
                    imageUrl = bestImg
                )
            )
        }

        // 把未被 AI 合并的剩余菜品全部用规则引擎完整兜底（保证一件不丢）
        val leftoverByPlatform = mutableMapOf<String, MutableList<PlatformDish>>()
        tokens.forEach { tok ->
            if (!usedIds.contains(tok.id)) {
                leftoverByPlatform.getOrPut(tok.platform) { mutableListOf() }.add(tok.dish)
            }
        }
        val leftoverUnified = if (leftoverByPlatform.isNotEmpty()) {
            PlatformParsers.unifyMenus(leftoverByPlatform)
        } else {
            emptyList()
        }

        val allUnified = (lockedItems + aiUnified + leftoverUnified + sideItems).sortedWith(
            compareBy<UnifiedMenuItem> { PlatformParsers.isSideDishCategory(it.category) }
                .thenByDescending { it.availablePlatforms.size }
                .thenByDescending { if (it.alignSource == "deepseek") 1 else 0 }
                .thenByDescending { if (it.specLabel.isNotBlank()) 1 else 0 }
                .thenBy { it.minPrice }
        )

        val elapsed = System.currentTimeMillis() - t0
        val totalMulti = allUnified.count { it.availablePlatforms.size >= 2 }
        val summary = "DeepSeek 智能精修完成（${elapsed}ms，AI 精准对齐 $aiMatchedCount 组，全店共 $totalMulti 道跨平台可比，送审 ${sentIds.size}/${tokens.size} 件未满三平台项）"
        allUnified to summary
    }

    /**
     * 针对比价时补查回来的候选商品，先用本地相关度粗排挑出 Top-18 最相关候选，
     * 再用 DeepSeek 精准挑出与目标菜品+杯型/件数最匹配的那一个 SKU。
     */
    suspend fun pickBestDishCandidate(
        shopName: String,
        targetName: String,
        targetSpec: String,
        targetPrice: Double,
        candidates: List<PlatformDish>,
        cfg: AiAlignConfig = loadConfig()
    ): Triple<PlatformDish?, Boolean, String>? = withContext(Dispatchers.IO) {
        if (!cfg.isReady || candidates.isEmpty()) return@withContext null

        // 关键修复：先按核心词+规格+价格粗排，绝不盲截列表前 15 个！
        val rankedCandidates = PlatformParsers.preRankDishCandidates(
            targetName = targetName,
            targetSpec = targetSpec,
            targetPrice = targetPrice,
            candidates = candidates,
            limit = 18
        )

        val candJson = buildJsonArray {
            rankedCandidates.forEachIndexed { idx, d ->
                addJsonObject {
                    put("idx", idx)
                    put("name", d.name)
                    put("price", d.price)
                    val sp = d.specLabel.ifBlank { PlatformParsers.extractSpecLabel(d.name, d.rawSpec) }
                    if (sp.isNotBlank()) put("spec", sp)
                    if (d.rawSpec.isNotBlank() && sp.isBlank()) put("rawSpec", d.rawSpec.take(40))
                }
            }
        }.toString()

        val sys = """
你是外卖单品精准比对助手。给定目标菜品（含期望杯型/件数规格）和某平台的 Top 候选商品列表，选出唯一最匹配的候选下标 idx。
规则：
1. 必须是同一款饮品/菜品/套餐，不是同款返回 idx: -1。
2. 严查杯型/份量/件数（小杯/中杯/大杯/超大杯、2块/5块、单人/双人等）：同款同规格设 specMatch=true；同款但规格不同仍返回该 idx 但 specMatch=false 并在 note 写清差异；候选未标杯型且价格接近（差价<=25%）可设 specMatch=true 并注明未标杯型。
3. 只输出 JSON：{"idx": 0, "specMatch": true, "note": ""}
        """.trimIndent()
        val usr = "门店：$shopName\n目标：$targetName（期望规格：${targetSpec.ifBlank { "标准/未指定" }}，参考价：¥$targetPrice）\n候选：$candJson"

        runCatching {
            val raw = callChatJson(cfg, sys, usr, maxTokens = 400)
            val obj = json.parseToJsonElement(raw).jsonObject
            val idx = obj["idx"]?.jsonPrimitive?.intOrNull ?: -1
            val specMatch = obj["specMatch"]?.jsonPrimitive?.booleanOrNull ?: true
            val note = obj["note"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val picked = if (idx in rankedCandidates.indices) rankedCandidates[idx] else null
            Triple(picked, specMatch, note)
        }.onFailure {
            Log.w(tag, "pickBestDishCandidate failed", it)
        }.getOrNull()
    }

    private fun normalizeAiSpec(raw: String): String {
        val s = raw.trim()
        if (s.isBlank() || s == "无" || s == "空" || s == "默认" || s == "标准" || s.equals("none", true)) return ""
        return PlatformParsers.extractSpecLabel(s).ifBlank { s.take(8) }
    }

    private fun callChatJson(
        cfg: AiAlignConfig,
        systemPrompt: String,
        userPrompt: String,
        maxTokens: Int = 2400
    ): String {
        return try {
            executeChatRequest(cfg, systemPrompt, userPrompt, maxTokens, disableThinking = true)
        } catch (e: HttpStatusException) {
            // 部分第三方 OpenAI 兼容网关不识别 thinking 字段时自动降级重试
            if (e.code == 400 || e.code == 422) {
                executeChatRequest(cfg, systemPrompt, userPrompt, maxTokens, disableThinking = false)
            } else {
                throw e
            }
        }
    }

    private class HttpStatusException(val code: Int, message: String) : IllegalStateException(message)

    private fun executeChatRequest(
        cfg: AiAlignConfig,
        systemPrompt: String,
        userPrompt: String,
        maxTokens: Int,
        disableThinking: Boolean
    ): String {
        val payload = buildJsonObject {
            put("model", cfg.model)
            put("temperature", 0.1)
            put("max_tokens", maxTokens)
            if (disableThinking) {
                putJsonObject("thinking") {
                    put("type", "disabled")
                }
            }
            putJsonObject("response_format") {
                put("type", "json_object")
            }
            putJsonArray("messages") {
                addJsonObject {
                    put("role", "system")
                    put("content", systemPrompt)
                }
                addJsonObject {
                    put("role", "user")
                    put("content", userPrompt)
                }
            }
        }.toString()

        val req = Request.Builder()
            .url(cfg.baseUrl)
            .addHeader("Authorization", "Bearer ${cfg.apiKey.trim()}")
            .addHeader("Content-Type", "application/json")
            .post(payload.toRequestBody(jsonMedia))
            .build()

        client.newCall(req).execute().use { resp ->
            val bodyStr = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw HttpStatusException(resp.code, "HTTP ${resp.code}: ${bodyStr.take(180)}")
            }
            val root = json.parseToJsonElement(bodyStr).jsonObject
            val content = root["choices"]?.jsonArray?.firstOrNull()?.jsonObject
                ?.get("message")?.jsonObject
                ?.get("content")?.jsonPrimitive?.contentOrNull
                ?.trim()
                ?: throw IllegalStateException("DeepSeek 返回空内容")
            return extractJsonBody(content)
        }
    }

    private fun extractJsonBody(text: String): String {
        var t = text.trim()
        // 兼容部分中转站把思考内容拼在 content 里的 <think>...</think>
        t = t.replace(Regex("""<think>[\s\S]*?</think>""", RegexOption.IGNORE_CASE), "").trim()
        if (t.startsWith("```")) {
            val firstNl = t.indexOf('\n')
            val lastFence = t.lastIndexOf("```")
            if (firstNl > 0 && lastFence > firstNl) {
                t = t.substring(firstNl + 1, lastFence).trim()
            }
        }
        val start = t.indexOf('{')
        val end = t.lastIndexOf('}')
        if (start >= 0 && end > start) {
            return t.substring(start, end + 1)
        }
        return t
    }
}
