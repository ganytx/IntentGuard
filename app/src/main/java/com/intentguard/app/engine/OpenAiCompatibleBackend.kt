package com.intentguard.app.engine

import com.intentguard.app.data.db.AttentionRecordEntity
import com.intentguard.app.data.db.CalibrationRuleEntity
import com.intentguard.app.data.model.CardSnapshot
import com.intentguard.app.data.model.CardVerdict
import com.intentguard.app.data.model.ConnectionTestResult
import com.intentguard.app.data.model.GuardSettings
import com.intentguard.app.data.model.KnowledgeDomain
import com.intentguard.app.data.model.WatchedVideoInsight
import com.intentguard.app.platform.InferenceBackend
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

class OpenAiCompatibleBackend : InferenceBackend {

    override val backendName: String = "OpenAI-Compatible Cloud API"

    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(16, TimeUnit.SECONDS)
        .writeTimeout(8, TimeUnit.SECONDS)
        .build()

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private fun normalizeChatEndpoint(baseUrl: String): String {
        val trimmed = baseUrl.trim().trimEnd('/')
        return when {
            trimmed.endsWith("/chat/completions") -> trimmed
            else -> "$trimmed/chat/completions"
        }
    }

    override suspend fun testConnection(settings: GuardSettings): ConnectionTestResult =
        withContext(Dispatchers.IO) {
            if (!settings.hasValidApiConfig) {
                return@withContext ConnectionTestResult(
                    success = false,
                    latencyMs = 0,
                    message = "请先填写完整的 Base URL、API Key 与 Model 名称"
                )
            }
            val start = System.currentTimeMillis()
            val bodyJson = buildJsonObject {
                put("model", settings.apiModel.trim())
                put("temperature", 0.0)
                put("max_tokens", 16)
                put("messages", buildJsonArray {
                    add(buildJsonObject {
                        put("role", "user")
                        put("content", "请只回复 OK")
                    })
                })
            }

            try {
                val respText = executeChatRequest(settings, bodyJson.toString())
                val elapsed = System.currentTimeMillis() - start
                val content = extractAssistantContent(respText).trim().take(24)
                ConnectionTestResult(
                    success = true,
                    latencyMs = elapsed,
                    modelEcho = content.ifEmpty { "OK" },
                    message = "连接成功 · ${elapsed}ms"
                )
            } catch (e: HttpStatusException) {
                ConnectionTestResult(
                    success = false,
                    latencyMs = System.currentTimeMillis() - start,
                    message = formatHttpError(e.code, e.body)
                )
            } catch (e: SocketTimeoutException) {
                ConnectionTestResult(
                    success = false,
                    latencyMs = System.currentTimeMillis() - start,
                    message = "请求超时，请检查网络或代理设置"
                )
            } catch (e: UnknownHostException) {
                ConnectionTestResult(
                    success = false,
                    latencyMs = System.currentTimeMillis() - start,
                    message = "无法解析域名，请检查 Base URL"
                )
            } catch (e: IOException) {
                ConnectionTestResult(
                    success = false,
                    latencyMs = System.currentTimeMillis() - start,
                    message = "网络错误：${e.message ?: "未知原因"}"
                )
            }
        }

    override suspend fun classifyBatch(
        cards: List<CardSnapshot>,
        settings: GuardSettings,
        recentCalibrations: List<CalibrationRuleEntity>
    ): Map<String, CardVerdict> = withContext(Dispatchers.IO) {
        if (cards.isEmpty() || !settings.hasValidApiConfig) return@withContext emptyMap()

        val enabledDesc = settings.enabledCategories
            .joinToString("、") { "${it.name}(${it.displayName})" }
            .ifBlank { "无默认屏蔽维度" }

        val calDesc = recentCalibrations.take(8).joinToString("；") {
            val action = if (it.forceAction == "BLOCK") "屏蔽" else "放行"
            "$action:${it.matchType}=${it.pattern}"
        }.ifBlank { "暂无" }

        val activeMode = settings.activeMode
        val systemPrompt = buildString {
            appendLine(settings.effectiveBasePrompt)
            appendLine()
            appendLine("当前运行上下文：")
            appendLine("- 当前模式：「${activeMode.name}」（${if (activeMode.strictExclusive) "严格排他：屏蔽一切与该模式无关的内容" else "常规过滤"}）")
            if (activeMode.description.isNotBlank()) {
                appendLine("- 模式规则：${activeMode.description}")
            }
            if (settings.currentIntent.isNotBlank()) {
                appendLine("- 补充目标：${settings.currentIntent}")
            }
            appendLine("- 已启用噪声类别：$enabledDesc")
            if (settings.customRulesText.isNotBlank()) {
                appendLine("- 额外屏蔽偏好：${settings.customRulesText}")
            }
            if (calDesc != "暂无") {
                appendLine("- 用户历史纠偏：$calDesc")
            }
            appendLine()
            appendLine("只输出紧凑 JSON 数组，不要输出任何思考过程、解释或 Markdown 标记。")
            appendLine("""格式：[{"id":"id","block":true,"category":"EMOTIONAL_POLARIZATION","reason":"8字内原因"}]""")
            appendLine("category 仅限：EMOTIONAL_POLARIZATION、ANXIETY_MONGERING、CLICKBAIT_SENSATIONAL、LOW_EFFORT_SLOP、OFF_STUDY_INTENT、CUSTOM_RULE、PASS。")
        }

        val itemsJson: JsonArray = buildJsonArray {
            cards.forEachIndexed { idx, c ->
                add(buildJsonObject {
                    put("id", "${idx + 1}")
                    put("title", c.title)
                    if (c.author.isNotBlank()) put("author", c.author)
                    if (c.metaText.isNotBlank()) put("meta", c.metaText)
                })
            }
        }
        val shortIdToCardKey = cards.mapIndexed { idx, c -> "${idx + 1}" to c.cardKey }.toMap()

        val userPrompt = "请判定以下内容卡片：\n$itemsJson"
        val bodyJson = buildJsonObject {
            put("model", settings.apiModel.trim())
            put("temperature", 0.1)
            put("max_tokens", 2800)
            put("messages", buildJsonArray {
                add(buildJsonObject {
                    put("role", "system")
                    put("content", systemPrompt)
                })
                add(buildJsonObject {
                    put("role", "user")
                    put("content", userPrompt)
                })
            })
        }

        val endpoint = normalizeChatEndpoint(settings.apiBaseUrl)
        val start = System.currentTimeMillis()
        try {
            val raw = executeChatRequest(settings, bodyJson.toString())
            val elapsed = (System.currentTimeMillis() - start).coerceAtLeast(1L)
            val content = extractAssistantContent(raw)
            val rawParsed = OpenAiJsonParser.parseBatchVerdicts(content, elapsed)
            // Remap short sequential IDs ("1","2"...) back to exact cardKeys (eliminates hex-hash ID typos!)
            val parsed = LinkedHashMap<String, CardVerdict>(rawParsed.size)
            for ((returnedId, verdict) in rawParsed) {
                val mappedKey = shortIdToCardKey[returnedId]
                    ?: cards.firstOrNull { it.cardKey == returnedId }?.cardKey
                    ?: continue
                parsed[mappedKey] = verdict.copy(cardKey = mappedKey)
            }
            DebugTraceStore.recordLlmCall(
                LlmCallTrace(
                    endpoint = endpoint,
                    model = settings.apiModel.trim(),
                    statusText = "HTTP 200 · 解析 ${parsed.size}/${cards.size} 条",
                    latencyMs = elapsed,
                    systemPrompt = systemPrompt,
                    userPrompt = userPrompt,
                    rawResponse = content.ifBlank { raw.take(1200) },
                    parsedSummary = parsed.values.joinToString("\n") {
                        "${it.cardKey}: ${if (it.shouldBlock) "拦截[${it.category.displayName}]" else "放行"} — ${it.reason}"
                    }
                )
            )
            parsed
        } catch (t: Throwable) {
            val elapsed = (System.currentTimeMillis() - start).coerceAtLeast(1L)
            val errMsg = when (t) {
                is HttpStatusException -> formatHttpError(t.code, t.body)
                else -> t.message ?: t.javaClass.simpleName
            }
            DebugTraceStore.recordLlmCall(
                LlmCallTrace(
                    endpoint = endpoint,
                    model = settings.apiModel.trim(),
                    statusText = "失败：$errMsg",
                    latencyMs = elapsed,
                    systemPrompt = systemPrompt,
                    userPrompt = userPrompt,
                    rawResponse = (t as? HttpStatusException)?.body?.take(800) ?: errMsg,
                    parsedSummary = "回退本地规则"
                )
            )
            emptyMap()
        }
    }

    override suspend fun classifyWatchedVideo(
        title: String,
        author: String,
        durationSec: Int,
        settings: GuardSettings,
        sourceApp: String,
        pageTags: List<String>
    ): WatchedVideoInsight? = withContext(Dispatchers.IO) {
        if (!settings.hasValidApiConfig) return@withContext null

        val domainList = KnowledgeDomain.entries.joinToString(", ") { "${it.name}(${it.displayName})" }
        val systemPrompt = buildString {
            appendLine("你是「净流」的知识归档与细粒度标签提取助手。请结合标题、作者与原始页面标签，为该内容分配最精准的大类 domain、具体细分标签 topicLabel（严禁输出「生活」「日常」「科技」「其他」等宽泛词），以及 3-5 个细粒度中文/技术标签 tags。")
            appendLine("可选 domain：$domainList")
            appendLine("""严格输出单个 JSON 对象：{"domain":"CS_ENGINEERING","topicLabel":"Linux内核","tags":["Linux内核","进程调度","操作系统","底层原理"],"isProductive":true}""")
        }

        val userContent = buildString {
            appendLine("来源：$sourceApp")
            appendLine("标题：$title")
            if (author.isNotBlank()) appendLine("作者：$author")
            if (pageTags.isNotEmpty()) appendLine("原始页面标签：${pageTags.take(10).joinToString("、")}")
            append("停留时长：${durationSec}秒")
        }

        val bodyJson = buildJsonObject {
            put("model", settings.apiModel.trim())
            put("temperature", 0.1)
            put("max_tokens", 200)
            put("messages", buildJsonArray {
                add(buildJsonObject {
                    put("role", "system")
                    put("content", systemPrompt)
                })
                add(buildJsonObject {
                    put("role", "user")
                    put("content", userContent)
                })
            })
        }

        try {
            val raw = executeChatRequest(settings, bodyJson.toString())
            val content = extractAssistantContent(raw)
            OpenAiJsonParser.parseWatchedInsight(content)
        } catch (_: Throwable) {
            null
        }
    }

    override suspend fun generateDailyReflection(
        records: List<AttentionRecordEntity>,
        blockedCount: Int,
        settings: GuardSettings
    ): String? = withContext(Dispatchers.IO) {
        if (!settings.hasValidApiConfig || records.isEmpty()) return@withContext null

        val totalMin = records.sumOf { it.durationSeconds } / 60
        val titles = records.take(12).joinToString("；") {
            "《${it.title}》(${KnowledgeDomain.fromRaw(it.domain).displayName})"
        }

        val bodyJson = buildJsonObject {
            put("model", settings.apiModel.trim())
            put("temperature", 0.5)
            put("max_tokens", 200)
            put("messages", buildJsonArray {
                add(buildJsonObject {
                    put("role", "system")
                    put("content", "你是「净流」的日终回顾助手，文风克制、平实，禁用感叹号和空洞赞美。")
                })
                add(buildJsonObject {
                    put("role", "user")
                    put("content", "今日累计沉淀 ${totalMin} 分钟，拦截噪声 ${blockedCount} 条。观看记录：$titles。请写 2 句话总结用户今天的认知收获。")
                })
            })
        }

        try {
            val raw = executeChatRequest(settings, bodyJson.toString())
            extractAssistantContent(raw).trim().take(160).ifBlank { null }
        } catch (_: Throwable) {
            null
        }
    }

    private fun executeChatRequest(settings: GuardSettings, payload: String): String {
        val url = normalizeChatEndpoint(settings.apiBaseUrl)
        val req = Request.Builder()
            .url(url)
            .addHeader("Authorization", "Bearer ${settings.apiKey.trim()}")
            .addHeader("Content-Type", "application/json")
            .post(payload.toRequestBody(jsonMedia))
            .build()

        client.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw HttpStatusException(resp.code, body)
            }
            return body
        }
    }

    private fun extractAssistantContent(rawJson: String): String {
        val root = json.parseToJsonElement(rawJson).jsonObject
        val choices = root["choices"]?.jsonArray ?: return ""
        val first = choices.firstOrNull() as? JsonObject ?: return ""
        val message = first["message"] as? JsonObject ?: return ""
        return message["content"]?.jsonPrimitive?.contentOrNull.orEmpty()
    }

    private fun formatHttpError(code: Int, body: String): String {
        val snippet = body.take(80).replace('\n', ' ')
        return when (code) {
            401 -> "API Key 无效或未授权（HTTP 401）"
            403 -> "访问被拒绝，请检查 Key 权限（HTTP 403）"
            404 -> "接口或模型不存在，请核对 Base URL / Model（HTTP 404）"
            429 -> "请求频率超限或余额不足（HTTP 429）"
            in 500..599 -> "服务商暂时繁忙（HTTP $code）"
            else -> "HTTP $code：$snippet"
        }
    }

    private class HttpStatusException(val code: Int, val body: String) : IOException("HTTP $code")
}
