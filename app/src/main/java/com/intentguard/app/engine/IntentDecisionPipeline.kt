package com.intentguard.app.engine

import android.util.LruCache
import com.intentguard.app.data.db.CalibrationRuleEntity
import com.intentguard.app.data.db.GuardEventEntity
import com.intentguard.app.data.db.IntentDatabase
import com.intentguard.app.data.db.VerdictCacheEntity
import com.intentguard.app.data.model.BlockCategory
import com.intentguard.app.data.model.CardSnapshot
import com.intentguard.app.data.model.CardVerdict
import com.intentguard.app.data.model.GuardEventAction
import com.intentguard.app.data.model.GuardSettings
import com.intentguard.app.data.model.VerdictSource
import com.intentguard.app.platform.InferenceBackend
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.security.MessageDigest
import java.util.Collections

/**
 * 三级意图判定流水线：
 * L0 会话破雾白名单 / 用户纠偏规则 (<1ms)
 * L1 内存 LRU + Room 持久化缓存 (<5ms)
 * L2 本地快筛规则 (<10ms) → 配置 API 时并发批量大模型精判 (~400ms)
 */
class IntentDecisionPipeline(
    private val db: IntentDatabase,
    private val llmBackend: InferenceBackend
) {
    private val memoryCache = LruCache<String, CardVerdict>(1200)
    private val inFlightKeys = Collections.synchronizedSet(mutableSetOf<String>())
    private val sessionUnveiledKeys = Collections.synchronizedSet(mutableSetOf<String>())
    private val loggedKeys = Collections.synchronizedSet(mutableSetOf<String>())
    private val logMutex = Mutex()

    fun markUnveiledInSession(cardKey: String) {
        sessionUnveiledKeys.add(cardKey)
    }

    fun isUnveiledInSession(cardKey: String): Boolean = sessionUnveiledKeys.contains(cardKey)

    fun clearSessionUnveiled() {
        sessionUnveiledKeys.clear()
    }

    fun clearAllCaches() {
        memoryCache.evictAll()
        inFlightKeys.clear()
        sessionUnveiledKeys.clear()
        loggedKeys.clear()
    }

    /**
     * 启动时将最近 1000 条 SQLite 判定缓存预热至内存 LRU，保证冷启动后回滑依然 0.05ms 秒出遮罩。
     */
    suspend fun preloadMemoryCache() = withContext(Dispatchers.IO) {
        try {
            val recent = db.verdictCacheDao().getRecent(1000)
            for (row in recent) {
                if (memoryCache.get(row.cacheKey) == null) {
                    memoryCache.put(
                        row.cacheKey,
                        CardVerdict(
                            cardKey = "",
                            shouldBlock = row.shouldBlock,
                            category = BlockCategory.fromRaw(row.category),
                            confidence = row.confidence,
                            reason = row.reason,
                            source = VerdictSource.CACHE,
                            latencyMs = 0
                        )
                    )
                }
            }
        } catch (_: Throwable) {
        }
    }

    fun computeCacheKey(card: CardSnapshot, policyFingerprint: String): String {
        val normalizedTitle = card.title.trim()
            .lowercase()
            .replace(Regex("[\\s\\p{Punct}，。！？、：；“”‘’【】（）《》…]+"), "")
            .take(32)
        val raw = "$normalizedTitle|$policyFingerprint"
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }.take(24)
    }

    /**
     * < 0.1ms 线程安全同步内存快查（供 60Hz VeilSyncThread 在滑动每一帧实时秒出已分类卡片遮罩）。
     */
    fun peekMemoryVerdict(card: CardSnapshot, settings: GuardSettings): CardVerdict? {
        if (sessionUnveiledKeys.contains(card.cardKey)) {
            return CardVerdict(
                cardKey = card.cardKey,
                shouldBlock = false,
                category = BlockCategory.PASS,
                confidence = 1f,
                reason = "本次会话已手动破雾",
                source = VerdictSource.USER_CALIBRATION,
                latencyMs = 0
            )
        }
        val fp = settings.policyFingerprint()
        val cKey = computeCacheKey(card, fp)
        val hit = memoryCache.get(cKey) ?: return null
        return hit.copy(cardKey = card.cardKey, source = VerdictSource.CACHE, latencyMs = 0)
    }

    /**
     * 立即返回 L0/L1/L2 可用判定，并将需要 LLM 精判的卡片列表交由调用方或异步阶段补齐。
     */
    suspend fun evaluateImmediate(
        cards: List<CardSnapshot>,
        settings: GuardSettings,
        calibrations: List<CalibrationRuleEntity>,
        recordEvents: Boolean = true
    ): Pair<Map<String, CardVerdict>, List<CardSnapshot>> = withContext(Dispatchers.IO) {
        val fp = settings.policyFingerprint()
        val results = LinkedHashMap<String, CardVerdict>()
        val needLlm = mutableListOf<CardSnapshot>()

        for (card in cards) {
            if (sessionUnveiledKeys.contains(card.cardKey)) {
                results[card.cardKey] = CardVerdict(
                    cardKey = card.cardKey,
                    shouldBlock = false,
                    category = BlockCategory.PASS,
                    confidence = 1f,
                    reason = "本次会话已手动破雾",
                    source = VerdictSource.USER_CALIBRATION,
                    latencyMs = 0
                )
                continue
            }

            // Calibration rule check first (always instant & authoritative)
            val local = LocalRuleClassifier.classify(card, settings, calibrations)
            if (local.source == VerdictSource.USER_CALIBRATION) {
                results[card.cardKey] = local
                continue
            }

            // L1 Memory & DB Cache
            val cKey = computeCacheKey(card, fp)
            val memHit = memoryCache.get(cKey)
            if (memHit != null) {
                results[card.cardKey] = memHit.copy(
                    cardKey = card.cardKey,
                    source = VerdictSource.CACHE,
                    latencyMs = 1
                )
                continue
            }

            val dbHit = db.verdictCacheDao().get(cKey)
            if (dbHit != null) {
                val verdict = CardVerdict(
                    cardKey = card.cardKey,
                    shouldBlock = dbHit.shouldBlock,
                    category = BlockCategory.fromRaw(dbHit.category),
                    confidence = dbHit.confidence,
                    reason = dbHit.reason,
                    source = VerdictSource.CACHE,
                    latencyMs = 2
                )
                memoryCache.put(cKey, verdict)
                results[card.cardKey] = verdict
                if (recordEvents) logVerdictOnce(card, verdict, settings)
                continue
            }

            // L2: When API is configured, send ALL uncached cards directly to LLM (only short-circuit explicit custom keyword blocks)
            if (!settings.hasValidApiConfig) {
                results[card.cardKey] = local
                memoryCache.put(cKey, local)
                if (local.shouldBlock) {
                    db.verdictCacheDao().put(
                        VerdictCacheEntity(
                            cacheKey = cKey,
                            shouldBlock = true,
                            category = local.category.name,
                            confidence = local.confidence,
                            reason = local.reason,
                            verdictSource = local.source.name
                        )
                    )
                }
                if (recordEvents) logVerdictOnce(card, local, settings)
            } else {
                if (local.shouldBlock && local.category == BlockCategory.CUSTOM_RULE) {
                    results[card.cardKey] = local
                    if (recordEvents) logVerdictOnce(card, local, settings)
                } else if (inFlightKeys.add(cKey)) {
                    needLlm.add(card)
                }
            }
        }

        results to needLlm
    }

    suspend fun evaluateWithLlmBatches(
        cards: List<CardSnapshot>,
        settings: GuardSettings,
        calibrations: List<CalibrationRuleEntity>,
        recordEvents: Boolean = true
    ): Map<String, CardVerdict> = withContext(Dispatchers.IO) {
        if (cards.isEmpty() || !settings.hasValidApiConfig) return@withContext emptyMap()
        val fp = settings.policyFingerprint()
        val merged = LinkedHashMap<String, CardVerdict>()

        // Run compact 4-card batches concurrently in parallel to cut LLM wait time in half!
        val chunkResults = coroutineScope {
            cards.chunked(4).map { chunk ->
                async {
                    val localMap = LinkedHashMap<String, CardVerdict>()
                    try {
                        val llmResult = llmBackend.classifyBatch(chunk, settings, calibrations)
                        val cacheEntries = mutableListOf<VerdictCacheEntity>()

                        for (card in chunk) {
                            val cKey = computeCacheKey(card, fp)
                            val verdict = llmResult[card.cardKey]
                                ?: LocalRuleClassifier.classify(card, settings, calibrations)
                            localMap[card.cardKey] = verdict
                            memoryCache.put(cKey, verdict)
                            cacheEntries.add(
                                VerdictCacheEntity(
                                    cacheKey = cKey,
                                    shouldBlock = verdict.shouldBlock,
                                    category = verdict.category.name,
                                    confidence = verdict.confidence,
                                    reason = verdict.reason,
                                    verdictSource = verdict.source.name
                                )
                            )
                            if (recordEvents) logVerdictOnce(card, verdict, settings)
                        }
                        if (cacheEntries.isNotEmpty()) {
                            db.verdictCacheDao().putAll(cacheEntries)
                        }
                    } finally {
                        chunk.forEach { inFlightKeys.remove(computeCacheKey(it, fp)) }
                    }
                    localMap
                }
            }.awaitAll()
        }

        for (part in chunkResults) {
            merged.putAll(part)
        }
        merged
    }

    suspend fun recordUserAction(
        card: CardSnapshot,
        verdict: CardVerdict,
        action: GuardEventAction,
        settings: GuardSettings
    ) = withContext(Dispatchers.IO) {
        db.guardEventDao().insert(
            GuardEventEntity(
                cardKey = card.cardKey,
                title = card.title,
                author = card.author,
                category = verdict.category.name,
                reason = verdict.reason,
                confidence = verdict.confidence,
                action = action.name,
                verdictSource = verdict.source.name,
                latencyMs = verdict.latencyMs,
                activeIntent = settings.currentIntent,
                studyModeActive = settings.studyMode
            )
        )
    }

    suspend fun calibrateAllowAuthorOrTitle(card: CardSnapshot, note: String = "用户标记误判放行") =
        withContext(Dispatchers.IO) {
            val matchType = if (card.author.isNotBlank()) "AUTHOR" else "TITLE_EXACT"
            val pattern = if (card.author.isNotBlank()) card.author.trim() else card.title.trim()
            if (pattern.isNotEmpty()) {
                db.calibrationRuleDao().insert(
                    CalibrationRuleEntity(
                        matchType = matchType,
                        pattern = pattern,
                        forceAction = "ALLOW",
                        note = note
                    )
                )
            }
            sessionUnveiledKeys.add(card.cardKey)
            memoryCache.evictAll()
        }

    private suspend fun logVerdictOnce(
        card: CardSnapshot,
        verdict: CardVerdict,
        settings: GuardSettings
    ) {
        val logKey = "${card.cardKey}|${settings.policyFingerprint()}|${verdict.shouldBlock}"
        val shouldInsert = logMutex.withLock {
            loggedKeys.add(logKey)
        }
        if (!shouldInsert) return

        val action = if (verdict.shouldBlock) GuardEventAction.BLOCKED_SKIPPED else GuardEventAction.PASSED
        db.guardEventDao().insert(
            GuardEventEntity(
                cardKey = card.cardKey,
                title = card.title,
                author = card.author,
                category = verdict.category.name,
                reason = verdict.reason,
                confidence = verdict.confidence,
                action = action.name,
                verdictSource = verdict.source.name,
                latencyMs = verdict.latencyMs,
                activeIntent = settings.currentIntent,
                studyModeActive = settings.studyMode
            )
        )
    }
}
