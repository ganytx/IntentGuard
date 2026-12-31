package com.intentguard.app.engine

import com.intentguard.app.data.model.BlockCategory
import com.intentguard.app.data.model.CardVerdict
import com.intentguard.app.data.model.KnowledgeDomain
import com.intentguard.app.data.model.VerdictSource
import com.intentguard.app.data.model.WatchedVideoInsight
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * 健壮的 LLM JSON 响应解析器（v2.6）：
 * 1. 自动剥离推理模型的 <think>...</think> 思考段（兼容未闭合的被截断 <think>）；
 * 2. 兼容 Markdown 代码块包裹与 {"results":[...]} 外层对象；
 * 3. 当输出因 max_tokens 被中途截断时，自动抢救解析所有已经闭合的 {...} 单条判定对象，绝不整批作废！
 */
object OpenAiJsonParser {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private val closedThinkRegex = Regex("<think>[\\s\\S]*?</think>", RegexOption.IGNORE_CASE)

    fun stripThinkingTags(raw: String): String {
        val noClosed = closedThinkRegex.replace(raw, "")
        // If an unclosed <think> was truncated before </think>, strip it only if JSON appears outside
        val openIdx = noClosed.indexOf("<think>", ignoreCase = true)
        return if (openIdx >= 0) {
            val before = noClosed.substring(0, openIdx).trim()
            if (before.contains('[') || before.contains('{')) before else noClosed.substring(openIdx + 7)
        } else {
            noClosed
        }.trim()
    }

    fun extractJsonPayload(rawContent: String): String {
        val trimmed = stripThinkingTags(rawContent)
        val fenceRegex = Regex("```(?:json)?\\s*([\\s\\S]*?)```", RegexOption.IGNORE_CASE)
        val fenced = fenceRegex.find(trimmed)?.groupValues?.get(1)?.trim()
        if (!fenced.isNullOrBlank()) return fenced

        val firstBracket = trimmed.indexOf('[')
        val lastBracket = trimmed.lastIndexOf(']')
        val firstBrace = trimmed.indexOf('{')
        val lastBrace = trimmed.lastIndexOf('}')

        return when {
            firstBracket in 0 until lastBracket && (firstBrace == -1 || firstBracket < firstBrace) ->
                trimmed.substring(firstBracket, lastBracket + 1)
            firstBrace in 0 until lastBrace ->
                trimmed.substring(firstBrace, lastBrace + 1)
            firstBracket >= 0 -> trimmed.substring(firstBracket)
            firstBrace >= 0 -> trimmed.substring(firstBrace)
            else -> trimmed
        }
    }

    fun parseBatchVerdicts(
        rawContent: String,
        latencyMs: Long
    ): Map<String, CardVerdict> {
        val payload = extractJsonPayload(rawContent)
        val root: JsonElement? = try {
            json.parseToJsonElement(payload)
        } catch (_: Throwable) {
            null
        }

        if (root != null) {
            val array: JsonArray? = when (root) {
                is JsonArray -> root
                is JsonObject -> root["results"]?.jsonArray
                    ?: root["items"]?.jsonArray
                    ?: root["verdicts"]?.jsonArray
                else -> null
            }
            if (array != null) {
                val out = LinkedHashMap<String, CardVerdict>()
                for (item in array) {
                    val obj = item as? JsonObject ?: continue
                    parseSingleVerdict(obj, latencyMs)?.let { out[it.cardKey] = it }
                }
                if (out.isNotEmpty()) return out
            }
        }

        // Salvage mode: recover every complete JSON object {...} from truncated output!
        return salvageTruncatedObjects(payload, latencyMs)
    }

    private fun salvageTruncatedObjects(payload: String, latencyMs: Long): Map<String, CardVerdict> {
        val out = LinkedHashMap<String, CardVerdict>()
        var depth = 0
        var inString = false
        var escape = false
        var objStart = -1

        for (i in payload.indices) {
            val ch = payload[i]
            if (inString) {
                if (escape) {
                    escape = false
                } else if (ch == '\\') {
                    escape = true
                } else if (ch == '"') {
                    inString = false
                }
                continue
            }
            when (ch) {
                '"' -> inString = true
                '{' -> {
                    if (depth == 0) objStart = i
                    depth++
                }
                '}' -> {
                    if (depth > 0) {
                        depth--
                        if (depth == 0 && objStart >= 0) {
                            val slice = payload.substring(objStart, i + 1)
                            try {
                                val obj = json.parseToJsonElement(slice).jsonObject
                                parseSingleVerdict(obj, latencyMs)?.let { out[it.cardKey] = it }
                            } catch (_: Throwable) {
                            }
                            objStart = -1
                        }
                    }
                }
            }
        }
        return out
    }

    private fun parseSingleVerdict(obj: JsonObject, latencyMs: Long): CardVerdict? {
        val id = obj["id"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (id.isEmpty()) return null

        val block = obj["block"]?.jsonPrimitive?.booleanOrNull
            ?: obj["shouldBlock"]?.jsonPrimitive?.booleanOrNull
            ?: false
        val rawCat = obj["category"]?.jsonPrimitive?.contentOrNull
        val category = if (block) BlockCategory.fromRaw(rawCat) else BlockCategory.PASS
        val confidence = (obj["confidence"]?.jsonPrimitive?.floatOrNull ?: if (block) 0.85f else 0.80f)
            .coerceIn(0f, 1f)
        val reason = obj["reason"]?.jsonPrimitive?.contentOrNull
            ?.trim()
            ?.take(24)
            ?.ifBlank { if (block) category.displayName else "放行" }
            ?: if (block) category.displayName else "放行"

        return CardVerdict(
            cardKey = id,
            shouldBlock = block,
            category = category,
            confidence = confidence,
            reason = reason,
            source = VerdictSource.LLM_API,
            latencyMs = latencyMs
        )
    }

    fun parseWatchedInsight(rawContent: String): WatchedVideoInsight? {
        val payload = extractJsonPayload(rawContent)
        val obj = try {
            json.parseToJsonElement(payload).jsonObject
        } catch (_: Throwable) {
            return null
        }

        val domain = KnowledgeDomain.fromRaw(obj["domain"]?.jsonPrimitive?.contentOrNull)
        val topicLabel = obj["topicLabel"]?.jsonPrimitive?.contentOrNull
            ?.trim()
            ?.take(12)
            ?.ifBlank { domain.displayName }
            ?: domain.displayName
        val tags = obj["tags"]?.let { elem ->
            (elem as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull?.trim()?.take(12) }
                ?.filter { it.isNotEmpty() }
                ?.take(6)
        } ?: listOf(topicLabel)
        val isProductive = obj["isProductive"]?.jsonPrimitive?.booleanOrNull ?: true

        return WatchedVideoInsight(
            domain = domain,
            topicLabel = topicLabel,
            tags = tags,
            isProductive = isProductive
        )
    }
}
