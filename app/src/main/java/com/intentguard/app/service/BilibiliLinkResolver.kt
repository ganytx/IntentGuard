package com.intentguard.app.service

import com.intentguard.app.engine.LocalTopicClassifier
import com.intentguard.app.ui.constellation.MemorySeaEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * 真实 B 站视频直链（BV 号）与官方视频 Tag 解析器：
 * - 通过公开移动端 SSR 页面解析精确匹配的 BV 号（严格校验标题/作者一致性，绝不乱匹配错误视频，也绝不用搜索页充当直链）；
 * - 命中精确 BV 号后可顺带抓取该视频官方真实 Tag（tag_name），用于记忆海细粒度分类。
 */
object BilibiliLinkResolver {

    data class ResolvedVideoMeta(
        val bvid: String,
        val canonicalUrl: String,
        val matchedTitle: String,
        val matchedAuthor: String,
        val officialTags: List<String> = emptyList()
    )

    data class SearchCandidate(
        val bvid: String,
        val title: String,
        val author: String
    )

    private val client = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .build()

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val initialStateRegex = Regex("window\\.__INITIAL_STATE__\\s*=\\s*(\\{[\\s\\S]*?\\});\\s*\\(function")
    private val htmlTagRegex = Regex("<[^>]+>")
    private val officialTagNameRegex = Regex("\"tag_name\"\\s*:\\s*\"([^\"]{2,24})\"")

    private const val MOBILE_UA =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

    suspend fun resolveExactBilibiliVideo(
        title: String,
        author: String = "",
        fetchOfficialTags: Boolean = true
    ): ResolvedVideoMeta? = withContext(Dispatchers.IO) {
        val cleanTitle = BilibiliNodeParser.sanitizeContentTitle(title)
        if (BilibiliNodeParser.isInvalidContentTitle(cleanTitle)) return@withContext null

        val queries = buildList {
            if (author.isNotBlank()) add("${cleanTitle.take(32)} ${author.trim().take(16)}")
            add(cleanTitle.take(44))
            // Also try a stripped core query without brackets/punctuation for titles with decorators like 【手搓年番】
            val core = cleanTitle.replace(Regex("[【】\\[\\]《》|｜()（）]"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
                .take(36)
            if (core.length >= 6 && core !in this) add(core)
        }

        for (q in queries) {
            val candidates = fetchMobileSearchCandidates(q)
            val best = pickVerifiedMatch(cleanTitle, author, candidates)
            if (best != null) {
                val tags = if (fetchOfficialTags) fetchOfficialVideoTags(best.bvid) else emptyList()
                return@withContext ResolvedVideoMeta(
                    bvid = best.bvid,
                    canonicalUrl = "https://www.bilibili.com/video/${best.bvid}",
                    matchedTitle = best.title,
                    matchedAuthor = best.author,
                    officialTags = tags
                )
            }
        }
        null
    }

    suspend fun fetchOfficialVideoTags(bvid: String): List<String> = withContext(Dispatchers.IO) {
        val cleanBv = ContentUrlHelper.extractBvid(bvid) ?: return@withContext emptyList()
        val html = fetchUrl("https://m.bilibili.com/video/$cleanBv") ?: return@withContext emptyList()
        parseOfficialTagsFromHtml(html)
    }

    fun parseOfficialTagsFromHtml(html: String): List<String> {
        val out = LinkedHashSet<String>()
        for (m in officialTagNameRegex.findAll(html)) {
            val raw = decodeBasicEntities(m.groupValues[1])
            val cleaned = LocalTopicClassifier.cleanTag(raw)
            if (LocalTopicClassifier.isUsefulTag(cleaned) && !cleaned.startsWith("发现《")) {
                out.add(cleaned)
            }
            if (out.size >= 8) break
        }
        return out.toList()
    }

    /**
     * 从移动端 SSR 搜索页 HTML 中提取候选视频列表（纯函数，支持 JVM 单元测试）。
     */
    fun parseSearchCandidatesFromHtml(html: String): List<SearchCandidate> {
        val match = initialStateRegex.find(html) ?: return emptyList()
        val root = try {
            json.parseToJsonElement(match.groupValues[1]).jsonObject
        } catch (_: Throwable) {
            return emptyList()
        }
        val searchNode = root["search"] ?: return emptyList()
        val resultArray = findTotalRankResults(searchNode) ?: return emptyList()

        val out = ArrayList<SearchCandidate>(resultArray.size)
        for (elem in resultArray) {
            val obj = elem as? JsonObject ?: continue
            val bv = obj["bvid"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (ContentUrlHelper.extractBvid(bv) == null) continue
            val rawTitle = obj["title"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val cleanTitle = decodeBasicEntities(htmlTagRegex.replace(rawTitle, "")).trim()
            val ownerName = (obj["owner"] as? JsonObject)?.get("name")?.jsonPrimitive?.contentOrNull?.trim()
                ?: obj["author"]?.jsonPrimitive?.contentOrNull?.trim()
                ?: ""
            if (cleanTitle.isNotBlank()) {
                out.add(SearchCandidate(bvid = bv, title = cleanTitle, author = ownerName))
            }
        }
        return out
    }

    /**
     * 严格校验候选视频是否就是用户观看的那条视频：
     * - 归一化标题完全相等 / 包含（长度 >= 10）；
     * - 或 bigram 相似度 >= 0.72；
     * - 或作者一致且标题 bigram 相似度 >= 0.45。
     * 绝不把无关视频错绑成直链！
     */
    fun pickVerifiedMatch(
        queryTitle: String,
        queryAuthor: String,
        candidates: List<SearchCandidate>
    ): SearchCandidate? {
        val normQuery = normalize(queryTitle)
        if (normQuery.length < 4) return null
        val normAuthor = normalize(queryAuthor)

        var bestCand: SearchCandidate? = null
        var bestScore = 0f

        for (cand in candidates) {
            val normCand = normalize(cand.title)
            if (normCand.length < 4) continue

            val exactOrContain = normCand == normQuery ||
                (normQuery.length >= 10 && normCand.contains(normQuery)) ||
                (normCand.length >= 10 && normQuery.contains(normCand))
            val sim = MemorySeaEngine.bigramSimilarity(queryTitle, cand.title)
            val authorMatches = normAuthor.length >= 2 &&
                normalize(cand.author).let { it.isNotEmpty() && (it == normAuthor || it.contains(normAuthor) || normAuthor.contains(it)) }

            val accepted = exactOrContain || sim >= 0.72f || (authorMatches && sim >= 0.45f)
            if (!accepted) continue

            val score = (if (exactOrContain) 1.0f else sim) + (if (authorMatches) 0.35f else 0f)
            if (score > bestScore) {
                bestScore = score
                bestCand = cand
            }
        }
        return bestCand
    }

    private fun findTotalRankResults(elem: JsonElement): JsonArray? {
        val obj = elem as? JsonObject ?: return null
        val tr = obj["totalrank"] as? JsonObject
        val direct = tr?.get("result") as? JsonArray
        if (direct != null && direct.isNotEmpty()) return direct
        for ((_, v) in obj) {
            val nested = findTotalRankResults(v)
            if (nested != null && nested.isNotEmpty()) return nested
        }
        return null
    }

    private fun fetchMobileSearchCandidates(keyword: String): List<SearchCandidate> {
        val encoded = URLEncoder.encode(keyword, "UTF-8")
        val html = fetchUrl("https://m.bilibili.com/search?keyword=$encoded") ?: return emptyList()
        return parseSearchCandidatesFromHtml(html)
    }

    private fun fetchUrl(url: String): String? {
        return try {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", MOBILE_UA)
                .header("Referer", "https://m.bilibili.com/")
                .header("Accept-Language", "zh-CN,zh;q=0.9")
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                resp.body?.string()
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun decodeBasicEntities(s: String): String = s
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")

    private fun normalize(raw: String): String = raw.trim()
        .lowercase()
        .replace(Regex("[\\s\\p{Punct}，。！？、：；“”‘’【】（）《》…|｜]+"), "")
}
