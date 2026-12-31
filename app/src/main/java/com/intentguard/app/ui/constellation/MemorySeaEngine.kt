package com.intentguard.app.ui.constellation

import com.intentguard.app.data.db.AttentionRecordEntity
import com.intentguard.app.data.model.KnowledgeDomain
import com.intentguard.app.data.model.ManualEdgeOverride
import com.intentguard.app.engine.LocalTopicClassifier
import com.intentguard.app.service.BilibiliNodeParser
import com.intentguard.app.service.ContentUrlHelper
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 3D 记忆海引擎（参照 https://github.com/asdfd3/3d-memory-sea 的纯三维透视渲染与空间排布）：
 * 1. 自动按 BV 号 / 归一化标题去重，重复视频合并为单节点并累加播放时长；
 * 2. 节点半径按播放时长对数放大（短看精致、深看醒目），超过 10 条同类合并为大星；
 * 3. 缩放层级（LOD）动态控制标题：总览隐藏、中距按比例渐进显示部分字、放到足够大显示完整全称；
 * 4. 连线规则：正常节点无连边数量上限，但采用更严格的内容亲和门槛（减少无关冗余连边）；完全孤立点（0 连接）放宽门槛兜底连接最相关节点。
 */
data class Vec3(val x: Float, val y: Float, val z: Float)

data class MemoryStar(
    val id: String,
    val isBigStar: Boolean,
    val clusterId: String,
    val clusterLabel: String,
    val title: String,
    val domain: KnowledgeDomain,
    val x: Float,
    val y: Float,
    val z: Float,
    val clusterCenter: Vec3,
    val baseRadius: Float,
    val phase: Float,
    val weight: Float,
    val totalSeconds: Int,
    val records: List<AttentionRecordEntity>,
    val keywords: List<String>,
    val tags: List<String>,
    val sourceUrl: String,
    val sourceApp: String,
    val latestTimestamp: Long,
    val isLitToday: Boolean,
    val hasNote: Boolean,
    val expandedFromBigStar: Boolean = false,
    val stableKey: String = id
) {
    val mergedCount: Int get() = records.size
    val primaryRecord: AttentionRecordEntity? get() = records.firstOrNull()
}

data class MemoryEdge(
    val fromId: String,
    val toId: String,
    val score: Float,
    val isSameTopic: Boolean,
    val isManual: Boolean = false
)

data class ClusterLabelAnchor(
    val clusterId: String,
    val label: String,
    val count: Int,
    val isCollapsedBigStar: Boolean,
    val center: Vec3,
    val domain: KnowledgeDomain
)

data class MemorySeaScene(
    val stars: List<MemoryStar>,
    val edges: List<MemoryEdge>,
    val clusterAnchors: List<ClusterLabelAnchor>,
    val totalVideoCount: Int,
    val bigStarClusterIds: Set<String>,
    val tagCounts: List<Pair<String, Int>> = emptyList()
)

data class Camera3D(
    val yaw: Float = 0.45f,
    val pitch: Float = -0.28f,
    val dist: Float = 1080f,
    val panX: Float = 0f,
    val panY: Float = 0f
)

data class ProjectedStar(
    val screenX: Float,
    val screenY: Float,
    val scaleFactor: Float,
    val depth: Float
)

object MemorySeaEngine {
    const val BIG_STAR_THRESHOLD = 10
    const val FOCAL_LENGTH = 1060f

    // Per-star continuous perspective-scale LOD thresholds (eliminates binary zoom cliff!):
    // Each star's label fades in & grows smoothly from its OWN projected scaleFactor (depth + zoom):
    // - Slightly zoomed out / overview: front-most important stars calmly keep concise 6–9 char hints (never sudden empty void);
    // - Slightly zoomed in: real pixel AABB collision + restrained budget (7..20) prevents label crowding;
    // - Close zoom (scaleFactor >= 2.15f): seamlessly reveals FULL title without truncation!
    const val LABEL_LOD_START_DIST = 1180f
    const val LABEL_SCALE_MIN = 0.98f
    const val LABEL_SCALE_CLEAR = 1.38f
    const val LABEL_SCALE_FULL_TITLE = 2.15f

    const val AUTO_ORBIT_IDLE_DELAY_MS = 5_000L
    const val AUTO_ORBIT_YAW_RAD_PER_SEC = 0.105f

    /**
     * 刚打开记忆海（lastInteractionMs == 0L）或停止操作满 5 秒后自动进入缓缓旋转态；
     * 一旦手指按下或惯性滑行中立即暂停，确保与手动操控零冲突。
     */
    fun shouldAutoOrbit(
        nowMs: Long,
        lastInteractionMs: Long,
        isPointerDown: Boolean,
        hasInertia: Boolean
    ): Boolean {
        if (isPointerDown || hasInertia) return false
        if (lastInteractionMs <= 0L) return true
        return (nowMs - lastInteractionMs) >= AUTO_ORBIT_IDLE_DELAY_MS
    }

    /**
     * 点到线段的最短欧氏距离（px），用于 3D 记忆图中点击选中连边并断开。
     */
    fun distancePointToSegment(
        px: Float,
        py: Float,
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float
    ): Float {
        val dx = x2 - x1
        val dy = y2 - y1
        val lenSq = dx * dx + dy * dy
        if (lenSq < 1e-4f) return hypot(px - x1, py - y1)
        val t = (((px - x1) * dx + (py - y1) * dy) / lenSq).coerceIn(0f, 1f)
        val projX = x1 + t * dx
        val projY = y1 + t * dy
        return hypot(px - projX, py - projY)
    }

    fun matchesSearchQuery(star: MemoryStar, query: String): Boolean {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return false
        if (star.title.lowercase().contains(q)) return true
        if (star.clusterLabel.lowercase().contains(q)) return true
        if (star.domain.displayName.lowercase().contains(q)) return true
        if (star.tags.any { it.lowercase().contains(q) }) return true
        if (star.records.any {
                it.author.lowercase().contains(q) ||
                    it.userNote.lowercase().contains(q) ||
                    it.title.lowercase().contains(q)
            }
        ) return true
        return false
    }

    private const val STRONG_EDGE_THRESHOLD = 0.60f
    private const val ISOLATED_RESCUE_THRESHOLD = 0.06f

    private val stopChars = (
        "的了是在和有就都也很不我你他她它们这那吗呢吧啊哦嗯呀嘛把被给让对从而且所以因为如果可是没有一个什么怎么这样那样的话时候还要会能去来到说做想觉得然后但是只是真的特别有点一直视频讲解教程合集"
        ).toSet()

    /**
     * 按播放时长计算单个视频节点的视觉基础半径（2.5f ~ 7.8f）：
     * 观看时间越长，星点越大、越醒目；同时仍显著小于大星聚合体（10.5f ~ 22f）。
     */
    fun computeDurationRadius(totalSeconds: Int, hasNote: Boolean = false): Float {
        val mins = totalSeconds.coerceAtLeast(10) / 60f
        val noteBonus = if (hasNote) 0.45f else 0f
        return (2.4f + ln(1f + mins * 0.85f) * 1.48f + noteBonus).coerceIn(2.5f, 7.8f)
    }

    /**
     * 连续克制的标签数量预算（7..20）：绝不因轻微放大就瞬间挤出几十条拥挤文字。
     */
    fun computeLabelBudget(cam: Camera3D): Int {
        val zoomRatio = (1080f / cam.dist.coerceAtLeast(200f)).coerceIn(0.42f, 2.5f)
        return (6f + zoomRatio * 5.2f).toInt().coerceIn(7, 19)
    }

    /**
     * 单星连续透视尺度 LOD 透明度（彻底消除「稍微放大全挤满 / 稍微缩小全消失」的断崖感）：
     * - 仅取决于每颗星自身在当前镜头下的透视尺度 scaleFactor + 轻微时长权重；
     * - 前景核心节点在默认/微缩视角下依然有稀疏几条克制短标题可读，远景与深层节点保持纯净星点。
     */
    fun computeLabelVisibilityAlpha(
        star: MemoryStar,
        projected: ProjectedStar,
        cam: Camera3D,
        isFocused: Boolean,
        isNeighborOfFocus: Boolean
    ): Float {
        if (isFocused) return 0.96f
        if (star.isBigStar) {
            return (0.72f + (projected.scaleFactor - 0.55f) * 0.42f).coerceIn(0.64f, 0.96f)
        }
        if (isNeighborOfFocus) return 0.86f

        val durationProminence = ((star.baseRadius - 2.5f) * 0.030f).coerceIn(0f, 0.16f)
        val effectiveScale = projected.scaleFactor + durationProminence
        if (effectiveScale <= LABEL_SCALE_MIN) return 0f

        val t = ((effectiveScale - LABEL_SCALE_MIN) / (LABEL_SCALE_CLEAR - LABEL_SCALE_MIN)).coerceIn(0f, 1f)
        // Smoothstep ramp so labels glide in gently rather than popping abruptly
        val eased = t * t * (3f - 2f * t)
        return (0.14f + eased * 0.76f).coerceIn(0f, 0.90f)
    }

    /**
     * 按单星实时屏幕放大尺度连续渐进展开文字长度：
     * - 前景初现（scaleFactor ~ 1.0–1.25）：克制显示 6–9 字短标签；
     * - 中距放大（scaleFactor 1.25–2.15）：按平滑曲线从 10 字渐进展开至 32 字；
     * - 放到足够大（scaleFactor >= 2.15）或点击聚焦：完整显示全称，绝不截断！
     */
    fun computeVisibleLabelText(
        star: MemoryStar,
        projected: ProjectedStar,
        cam: Camera3D,
        isFocused: Boolean
    ): String {
        if (star.isBigStar) return star.clusterLabel
        val full = star.title.trim()
        if (isFocused) return full

        val s = projected.scaleFactor
        if (s >= LABEL_SCALE_FULL_TITLE) return full

        val norm = ((s - LABEL_SCALE_MIN) / (LABEL_SCALE_FULL_TITLE - LABEL_SCALE_MIN)).coerceIn(0f, 1f)
        // Quadratic ease keeps mid-zoom labels compact & readable, then opens generously as you zoom close
        val maxChars = (6f + (norm * 0.55f + norm * norm * 0.45f) * 28f).toInt().coerceIn(6, 34)
        return if (full.length <= maxChars) full else full.take(maxChars) + "…"
    }

    fun extractEffectiveTags(rec: AttentionRecordEntity): List<String> {
        val domain = LocalTopicClassifier.resolveDomain(rec.domain, rec.title, rec.topicLabel, rec.author, rec.tagsJson)
        val fine = LocalTopicClassifier.extractFineTags(
            title = rec.title,
            author = rec.author,
            topicLabel = rec.topicLabel,
            rawTagsJson = rec.tagsJson
        )
        val primary = LocalTopicClassifier.refineSubTopic(
            rawTopic = rec.topicLabel,
            title = rec.title,
            author = rec.author,
            resolvedDomain = domain,
            rawTagsJson = rec.tagsJson,
            pageTags = fine
        )
        val out = LinkedHashSet<String>()
        if (primary.isNotBlank()) out.add(primary)
        out.addAll(fine)
        return out.take(6).toList()
    }

    private data class DedupedVideo(
        val key: String,
        val primary: AttentionRecordEntity,
        val allRecords: List<AttentionRecordEntity>,
        val cleanTitle: String,
        val totalSeconds: Int,
        val bestUrl: String,
        val mergedTags: List<String>,
        val domain: KnowledgeDomain,
        val primaryTag: String,
        val latestTimestamp: Long,
        val hasNote: Boolean
    )

    private fun deduplicateRecords(records: List<AttentionRecordEntity>): List<DedupedVideo> {
        val groups = mutableListOf<MutableList<AttentionRecordEntity>>()
        val bvToGroupIdx = HashMap<String, Int>()
        val titleToGroupIdx = HashMap<String, Int>()

        for (rec in records) {
            val clean = BilibiliNodeParser.sanitizeContentTitle(rec.title).ifBlank { rec.title.trim() }
            val bv = ContentUrlHelper.extractBvid(rec.sourceUrl)?.lowercase()
            val normTitle = clean.lowercase()
                .replace(Regex("[\\s\\p{Punct}，。！？、：；“”‘’【】（）《》…]+"), "")

            val existingIdx = (if (bv != null) bvToGroupIdx[bv] else null)
                ?: (if (normTitle.isNotEmpty()) titleToGroupIdx[normTitle] else null)

            val targetIdx = if (existingIdx != null) {
                groups[existingIdx].add(rec)
                existingIdx
            } else {
                groups.add(mutableListOf(rec))
                groups.lastIndex
            }
            if (bv != null) bvToGroupIdx[bv] = targetIdx
            if (normTitle.isNotEmpty()) titleToGroupIdx[normTitle] = targetIdx
        }

        return groups.mapIndexed { idx, list ->
            val primary = list.sortedWith(
                compareByDescending<AttentionRecordEntity> { it.userNote.isNotBlank() }
                    .thenByDescending { ContentUrlHelper.isExactContentUrl(it.sourceUrl) }
                    .thenByDescending { it.topicLabel !in setOf("生活", "日常", "其他") }
                    .thenByDescending { it.createdAt }
            ).first()
            val cleanTitle = BilibiliNodeParser.sanitizeContentTitle(primary.title).ifBlank { primary.title.trim() }
            val totalSeconds = list.sumOf { it.durationSeconds.coerceAtLeast(10) }
            val bestUrl = list.firstOrNull { ContentUrlHelper.isExactContentUrl(it.sourceUrl) }?.sourceUrl
                ?: ContentUrlHelper.resolveDisplayUrl(primary.sourceUrl, primary.sourceApp, cleanTitle, primary.author)
            val mergedTags = LinkedHashSet<String>().apply {
                list.forEach { r -> extractEffectiveTags(r).forEach { add(it) } }
            }.take(6).toList()
            val domain = LocalTopicClassifier.resolveDomain(
                primary.domain, cleanTitle, primary.topicLabel, primary.author, primary.tagsJson
            )
            val primaryTag = mergedTags.firstOrNull()
                ?: LocalTopicClassifier.refineSubTopic(primary.topicLabel, cleanTitle, primary.author, domain, primary.tagsJson)
            val dedupKey = ContentUrlHelper.extractBvid(bestUrl)?.lowercase()?.let { "bv:$it" } ?: "t:${cleanTitle}_$idx"
            DedupedVideo(
                key = dedupKey,
                primary = primary.copy(title = cleanTitle, durationSeconds = totalSeconds, sourceUrl = bestUrl),
                allRecords = list.sortedByDescending { it.createdAt },
                cleanTitle = cleanTitle,
                totalSeconds = totalSeconds,
                bestUrl = bestUrl,
                mergedTags = mergedTags,
                domain = domain,
                primaryTag = primaryTag,
                latestTimestamp = list.maxOf { it.createdAt },
                hasNote = list.any { it.userNote.isNotBlank() }
            )
        }
    }

    fun buildScene(
        records: List<AttentionRecordEntity>,
        expandedClusterIds: Set<String> = emptySet(),
        todayStartMs: Long = ConstellationLayoutEngine.startOfDayMs(System.currentTimeMillis()),
        manualEdgeOverrides: List<ManualEdgeOverride> = emptyList()
    ): MemorySeaScene {
        if (records.isEmpty()) {
            return MemorySeaScene(
                stars = emptyList(),
                edges = emptyList(),
                clusterAnchors = emptyList(),
                totalVideoCount = 0,
                bigStarClusterIds = emptySet(),
                tagCounts = emptyList()
            )
        }

        // 0. Deduplicate repeated videos FIRST so the same video NEVER produces duplicate nodes!
        val deduped = deduplicateRecords(records).sortedBy { it.latestTimestamp }

        // 1. Tag-first fine-grained clustering
        data class ClusterBucket(
            val id: String,
            val label: String,
            val domain: KnowledgeDomain,
            val members: MutableList<DedupedVideo>,
            val tagSet: MutableSet<String>,
            val kwSet: MutableSet<String>
        )

        val clusters = mutableListOf<ClusterBucket>()
        val byDomainPrimaryTag = LinkedHashMap<String, ClusterBucket>()
        val globalTagFreq = LinkedHashMap<String, Int>()

        for (item in deduped) {
            item.mergedTags.forEach { t -> globalTagFreq[t] = (globalTagFreq[t] ?: 0) + 1 }
            val kw = extractKeywords(item.cleanTitle, item.mergedTags)
            val directKey = "${item.domain.name}::${item.primaryTag}"

            val directBucket = byDomainPrimaryTag[directKey]
            if (directBucket != null) {
                directBucket.members.add(item)
                directBucket.tagSet.addAll(item.mergedTags)
                directBucket.kwSet.addAll(kw)
                continue
            }

            val similarBucket = clusters.firstOrNull { bucket ->
                if (bucket.domain != item.domain) return@firstOrNull false
                val rep = bucket.members.first()
                val titleSim = bigramSimilarity(item.cleanTitle, rep.cleanTitle)
                val sharedFineTags = item.mergedTags.count { it in bucket.tagSet }
                val tagJaccard = if (item.mergedTags.isNotEmpty() && bucket.tagSet.isNotEmpty()) {
                    sharedFineTags.toFloat() / max(1, minOf(item.mergedTags.size, bucket.tagSet.size)).toFloat()
                } else 0f
                titleSim >= 0.36f || (sharedFineTags >= 2 && tagJaccard >= 0.55f)
            }

            if (similarBucket != null) {
                similarBucket.members.add(item)
                similarBucket.tagSet.addAll(item.mergedTags)
                similarBucket.kwSet.addAll(kw)
            } else {
                val created = ClusterBucket(
                    id = directKey,
                    label = item.primaryTag,
                    domain = item.domain,
                    members = mutableListOf(item),
                    tagSet = item.mergedTags.toMutableSet(),
                    kwSet = kw.toMutableSet()
                )
                clusters.add(created)
                byDomainPrimaryTag[directKey] = created
            }
        }

        // 2. 3D Fibonacci sphere layout for clusters
        val totalClusters = max(1, clusters.size)
        val clusterCenters = LinkedHashMap<String, Vec3>(clusters.size)
        val goldenStep = PI * (3.0 - sqrt(5.0))

        clusters.forEachIndexed { index, bucket ->
            val center = if (totalClusters == 1) {
                Vec3(0f, 0f, 0f)
            } else {
                val y = 1.0 - (index.toDouble() / (totalClusters - 1)) * 2.0
                val ring = sqrt((1.0 - y * y).coerceAtLeast(0.0))
                val phi = index * goldenStep + deterministicRand(bucket.id) * 0.6
                val radius = if (totalClusters <= 3) {
                    245.0 + deterministicRand("${bucket.id}_r") * 120.0
                } else {
                    260.0 + deterministicRand("${bucket.id}_r") * 185.0
                }
                Vec3(
                    x = (cos(phi) * ring * radius).toFloat(),
                    y = (y * radius * 0.85).toFloat(),
                    z = (sin(phi) * ring * radius).toFloat()
                )
            }
            clusterCenters[bucket.id] = center
        }

        // 3. Emit stars (> 10 unique videos -> Big Star; <= 10 -> individual duration-scaled stars)
        val stars = ArrayList<MemoryStar>(deduped.size)
        val anchors = ArrayList<ClusterLabelAnchor>(clusters.size)
        val bigStarClusterIds = LinkedHashSet<String>()

        for (bucket in clusters) {
            val center = clusterCenters[bucket.id] ?: Vec3(0f, 0f, 0f)
            val isEligibleBigStar = bucket.members.size > BIG_STAR_THRESHOLD
            if (isEligibleBigStar) bigStarClusterIds.add(bucket.id)

            val isCollapsed = isEligibleBigStar && bucket.id !in expandedClusterIds
            anchors.add(
                ClusterLabelAnchor(
                    clusterId = bucket.id,
                    label = bucket.label,
                    count = bucket.members.size,
                    isCollapsedBigStar = isCollapsed,
                    center = center,
                    domain = bucket.domain
                )
            )

            if (isCollapsed) {
                val count = bucket.members.size
                val totalSec = bucket.members.sumOf { it.totalSeconds }
                val bigRadius = (6.2f + sqrt(count.toFloat()) * 1.65f).coerceIn(10.5f, 22f)
                val sortedMembers = bucket.members.sortedByDescending { it.latestTimestamp }
                val allUnderlyingRecords = sortedMembers.flatMap { it.allRecords }
                val first = sortedMembers.first()
                stars.add(
                    MemoryStar(
                        id = "cluster::${bucket.id}",
                        isBigStar = true,
                        clusterId = bucket.id,
                        clusterLabel = bucket.label,
                        title = "${bucket.label} · ${count}条内容",
                        domain = bucket.domain,
                        x = center.x,
                        y = center.y,
                        z = center.z,
                        clusterCenter = center,
                        baseRadius = bigRadius,
                        phase = deterministicRand("${bucket.id}_p") * (2f * PI.toFloat()),
                        weight = 3.5f + count * 0.25f,
                        totalSeconds = totalSec,
                        records = allUnderlyingRecords,
                        keywords = bucket.kwSet.take(8),
                        tags = bucket.tagSet.take(6),
                        sourceUrl = first.bestUrl,
                        sourceApp = first.primary.sourceApp,
                        latestTimestamp = bucket.members.maxOf { it.latestTimestamp },
                        isLitToday = bucket.members.any { it.latestTimestamp >= todayStartMs },
                        hasNote = bucket.members.any { it.hasNote },
                        expandedFromBigStar = false,
                        stableKey = "cluster::${bucket.id}"
                    )
                )
            } else {
                val nMembers = bucket.members.size
                val isSingleClusterView = totalClusters == 1
                val baseSpread = when {
                    isSingleClusterView -> (195.0 + sqrt(nMembers.toDouble()) * 42.0).coerceAtMost(360.0)
                    nMembers > BIG_STAR_THRESHOLD -> (170.0 + sqrt(nMembers.toDouble()) * 28.0).coerceAtMost(300.0)
                    else -> (120.0 + sqrt(nMembers.toDouble()) * 26.0).coerceAtMost(225.0)
                }

                bucket.members.forEachIndexed { idx, item ->
                    val seed = "vid_${item.key}_${idx}"
                    val px: Float
                    val py: Float
                    val pz: Float
                    if (nMembers == 1) {
                        px = center.x
                        py = center.y
                        pz = center.z
                    } else {
                        val yUnit = 1.0 - ((idx + 0.5) / nMembers.toDouble()) * 2.0
                        val ringUnit = sqrt((1.0 - yUnit * yUnit).coerceAtLeast(0.0))
                        val theta = idx * goldenStep + deterministicRand("${seed}_a") * 0.45
                        val rr = baseSpread * (0.58 + 0.42 * deterministicRand("${seed}_r").toDouble().pow(0.7))
                        px = center.x + (cos(theta) * ringUnit * rr).toFloat()
                        py = center.y + (yUnit * rr * 0.84).toFloat()
                        pz = center.z + (sin(theta) * ringUnit * rr).toFloat()
                    }

                    val sec = item.totalSeconds
                    val r = computeDurationRadius(sec, item.hasNote)
                    val weight = (1.0f + ln(1f + sec / 120f) + if (item.hasNote) 0.5f else 0f).coerceIn(1.0f, 4.5f)
                    stars.add(
                        MemoryStar(
                            id = "rec::${item.primary.id}::${idx}",
                            isBigStar = false,
                            clusterId = bucket.id,
                            clusterLabel = bucket.label,
                            title = item.cleanTitle,
                            domain = item.domain,
                            x = px,
                            y = py,
                            z = pz,
                            clusterCenter = center,
                            baseRadius = r,
                            phase = deterministicRand("${seed}_p") * (2f * PI.toFloat()),
                            weight = weight,
                            totalSeconds = sec,
                            records = item.allRecords,
                            keywords = extractKeywords(item.cleanTitle, item.mergedTags),
                            tags = item.mergedTags,
                            sourceUrl = item.bestUrl,
                            sourceApp = item.primary.sourceApp,
                            latestTimestamp = item.latestTimestamp,
                            isLitToday = item.latestTimestamp >= todayStartMs,
                            hasNote = item.hasNote,
                            expandedFromBigStar = isEligibleBigStar,
                            stableKey = "node::${item.key}"
                        )
                    )
                }
            }
        }

        // 3.5. Spacious 3D pairwise minimum-distance repulsion
        val spacedStars = relaxStarsIn3D(stars, singleClusterView = totalClusters == 1)

        // 4. Clean, strict-affinity graph edges + isolated-node rescue + user manual edge overrides!
        val autoEdges = buildSimilarityEdges(spacedStars)
        val edges = applyManualEdgeOverrides(spacedStars, autoEdges, manualEdgeOverrides)

        val sortedTags = globalTagFreq.entries
            .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
            .map { it.key to it.value }

        return MemorySeaScene(
            stars = spacedStars,
            edges = edges,
            clusterAnchors = anchors,
            totalVideoCount = deduped.size,
            bigStarClusterIds = bigStarClusterIds,
            tagCounts = sortedTags
        )
    }

    private fun relaxStarsIn3D(stars: List<MemoryStar>, singleClusterView: Boolean): List<MemoryStar> {
        if (stars.size < 2 || stars.size > 260) return stars
        val xs = FloatArray(stars.size) { stars[it].x }
        val ys = FloatArray(stars.size) { stars[it].y }
        val zs = FloatArray(stars.size) { stars[it].z }
        val minSep = if (singleClusterView) 96f else 70f

        repeat(18) {
            for (i in stars.indices) {
                for (j in i + 1 until stars.size) {
                    var dx = xs[j] - xs[i]
                    var dy = ys[j] - ys[i]
                    var dz = zs[j] - zs[i]
                    var dist = sqrt(dx * dx + dy * dy + dz * dz)
                    val targetSep = minSep + (stars[i].baseRadius + stars[j].baseRadius) * 2.4f
                    if (dist < targetSep) {
                        if (dist < 0.01f) {
                            dx = 1f; dy = 0.7f; dz = 0.5f
                            dist = sqrt(dx * dx + dy * dy + dz * dz)
                        }
                        val push = (targetSep - dist) * 0.36f
                        val ux = dx / dist
                        val uy = dy / dist
                        val uz = dz / dist
                        xs[i] -= ux * push; ys[i] -= uy * push; zs[i] -= uz * push
                        xs[j] += ux * push; ys[j] += uy * push; zs[j] += uz * push
                    }
                }
            }
        }

        return stars.mapIndexed { idx, s ->
            s.copy(x = xs[idx], y = ys[idx], z = zs[idx])
        }
    }

    fun project(
        wx: Float,
        wy: Float,
        wz: Float,
        cam: Camera3D,
        viewportW: Float,
        viewportH: Float
    ): ProjectedStar {
        val cy = cos(cam.yaw)
        val sy = sin(cam.yaw)
        val cp = cos(cam.pitch)
        val sp = sin(cam.pitch)

        val x1 = wx * cy - wz * sy
        val z1 = wx * sy + wz * cy
        val y1 = wy * cp - z1 * sp
        val z2 = wy * sp + z1 * cp

        val depth = cam.dist + z2
        val f = FOCAL_LENGTH / max(120f, depth)
        return ProjectedStar(
            screenX = viewportW * 0.5f + cam.panX + x1 * f,
            screenY = viewportH * 0.5f + cam.panY + y1 * f,
            scaleFactor = f,
            depth = depth
        )
    }

    fun screenDeltaToWorldDelta(
        dxScreen: Float,
        dyScreen: Float,
        scaleFactor: Float,
        cam: Camera3D
    ): Vec3 {
        val invF = 1f / max(0.25f, scaleFactor)
        val vx = dxScreen * invF
        val vy = dyScreen * invF
        val cy = cos(cam.yaw)
        val sy = sin(cam.yaw)
        val cp = cos(cam.pitch)
        val sp = sin(cam.pitch)

        val y0 = vy * cp
        val z1 = -vy * sp
        val x0 = vx * cy + z1 * sy
        val z0 = -vx * sy + z1 * cy
        return Vec3(x0, y0, z0)
    }

    fun bigramSimilarity(a: String, b: String): Float {
        val sa = bigramsOf(a)
        val sb = bigramsOf(b)
        if (sa.isEmpty() || sb.isEmpty()) return 0f
        var inter = 0
        for (g in sa) if (g in sb) inter++
        return (2f * inter) / (sa.size + sb.size).toFloat()
    }

    private fun bigramsOf(raw: String): Set<String> {
        val clean = raw.lowercase().replace(Regex("[^\\u4e00-\\u9fa5a-z0-9]+"), "")
        if (clean.length < 2) return emptySet()
        val out = HashSet<String>(clean.length)
        for (i in 0 until clean.length - 1) {
            val g = clean.substring(i, i + 2)
            if (g[0] in stopChars && g[1] in stopChars) continue
            out.add(g)
        }
        return out
    }

    private fun extractKeywords(title: String, fineTags: List<String>): List<String> {
        val out = LinkedHashSet<String>()
        fineTags.forEach { out.add(it.lowercase()) }
        val clean = title.replace(Regex("[^\\u4e00-\\u9fa5a-zA-Z0-9]+"), " ").trim()
        for (seg in clean.split(Regex("\\s+"))) {
            if (seg.matches(Regex("^[a-zA-Z0-9]+$"))) {
                if (seg.length >= 2) out.add(seg.lowercase())
            } else {
                for (i in 0 until seg.length - 1) {
                    val bi = seg.substring(i, i + 2)
                    if (bi[0] in stopChars || bi[1] in stopChars) continue
                    out.add(bi)
                    if (out.size >= 10) break
                }
            }
            if (out.size >= 10) break
        }
        return out.take(10)
    }

    /**
     * 两阶段图谱连线算法（v5.2）：
     * - 阶段 1（无上限严格强关联）：彻底取消节点连边数量上限，但提高真实内容亲和度门槛（Jaccard 标签重合 / 标题词面 / 关键词 / 同作者 / 同细类，阈值 >= 0.60），
     *   让真正高度相关的知识簇自然形成丰富联结，同时整体减少松散噪声连边；
     * - 阶段 2（孤立点放宽兜底）：对阶段 1 后仍为 0 连接的完全孤立点大幅放宽门槛（>= 0.06），连向最相关 1 个节点（不限制对方已有连边数）。
     */
    private fun buildSimilarityEdges(stars: List<MemoryStar>): List<MemoryEdge> {
        if (stars.size < 2) return emptyList()

        data class PairScore(val i: Int, val j: Int, val strongScore: Float, val relaxedScore: Float, val sameTopic: Boolean)

        fun computeAffinity(a: MemoryStar, b: MemoryStar): Triple<Float, Float, Boolean> {
            val sameCluster = a.clusterId == b.clusterId
            val sameDomain = a.domain == b.domain
            val sharedTags = a.tags.count { it in b.tags }
            val tagUnion = (a.tags.size + b.tags.size - sharedTags).coerceAtLeast(1)
            val tagJaccard = if (sharedTags > 0) sharedTags.toFloat() / tagUnion.toFloat() else 0f

            val titleSim = bigramSimilarity(a.title, b.title)
            val sharedKw = a.keywords.count { it in b.keywords }
            val kwUnion = (a.keywords.size + b.keywords.size - sharedKw).coerceAtLeast(1)
            val kwJaccard = if (sharedKw > 0) sharedKw.toFloat() / kwUnion.toFloat() else 0f

            val authorA = a.primaryRecord?.author?.trim().orEmpty()
            val authorB = b.primaryRecord?.author?.trim().orEmpty()
            val sameAuthor = authorA.length >= 2 && authorA.equals(authorB, ignoreCase = true)

            // Stricter normal affinity (no degree cap): requires genuine multi-signal content overlap, not just sharing one broad topic/domain
            val strong = (if (sameCluster) 0.24f else 0f) +
                0.32f * tagJaccard +
                0.42f * titleSim +
                0.26f * kwJaccard +
                (if (sameAuthor && (sameCluster || sharedTags > 0 || sameDomain)) 0.12f else 0f) +
                (if (sameDomain && (sharedTags > 0 || titleSim >= 0.18f || sharedKw >= 2)) 0.06f else 0f)

            // Relaxed affinity ONLY used to rescue completely isolated (degree == 0) stars
            val relaxed = strong +
                (if (sameDomain) 0.16f else 0f) +
                (if (sharedTags > 0) 0.10f else 0f) +
                (if (sharedKw > 0) 0.08f else 0f) +
                (if (sameAuthor) 0.10f else 0f)

            return Triple(strong, relaxed, sameCluster || sharedTags > 0)
        }

        val strongCandidates = ArrayList<PairScore>()
        val n = stars.size
        if (n <= 180) {
            for (i in 0 until n) {
                for (j in i + 1 until n) {
                    val (strong, relaxed, sameTopic) = computeAffinity(stars[i], stars[j])
                    if (strong >= STRONG_EDGE_THRESHOLD) {
                        strongCandidates.add(PairScore(i, j, strong, relaxed, sameTopic))
                    }
                }
            }
        } else {
            val pairKeys = HashSet<Long>()
            fun consider(i: Int, j: Int) {
                if (i == j) return
                val lo = minOf(i, j)
                val hi = maxOf(i, j)
                val pk = (lo.toLong() shl 20) or hi.toLong()
                if (!pairKeys.add(pk)) return
                val (strong, relaxed, sameTopic) = computeAffinity(stars[lo], stars[hi])
                if (strong >= STRONG_EDGE_THRESHOLD) {
                    strongCandidates.add(PairScore(lo, hi, strong, relaxed, sameTopic))
                }
            }
            val byCluster = HashMap<String, MutableList<Int>>()
            val byTag = HashMap<String, MutableList<Int>>()
            val byKw = HashMap<String, MutableList<Int>>()
            stars.forEachIndexed { idx, s ->
                byCluster.getOrPut(s.clusterId) { mutableListOf() }.add(idx)
                s.tags.forEach { t -> byTag.getOrPut(t) { mutableListOf() }.add(idx) }
                s.keywords.forEach { k -> byKw.getOrPut(k) { mutableListOf() }.add(idx) }
            }
            for ((_, b) in byCluster) {
                val lim = minOf(b.size, 36)
                for (x in 0 until lim) for (y in x + 1 until lim) consider(b[x], b[y])
            }
            for ((_, b) in byTag) {
                if (b.size in 2..40) for (x in 0 until b.size) for (y in x + 1 until b.size) consider(b[x], b[y])
            }
            for ((_, b) in byKw) {
                if (b.size in 2..36) for (x in 0 until b.size) for (y in x + 1 until b.size) consider(b[x], b[y])
            }
        }

        val degree = IntArray(n)
        val connectedPairs = HashSet<Long>()
        val out = ArrayList<MemoryEdge>()

        // Pass 1: Add ALL pairs meeting the stricter strong-affinity bar (NO per-star degree upper cap!)
        for (e in strongCandidates.sortedByDescending { it.strongScore }) {
            val pk = (minOf(e.i, e.j).toLong() shl 20) or maxOf(e.i, e.j).toLong()
            if (!connectedPairs.add(pk)) continue
            degree[e.i]++
            degree[e.j]++
            out.add(
                MemoryEdge(
                    fromId = stars[e.i].id,
                    toId = stars[e.j].id,
                    score = e.strongScore.coerceAtMost(1f),
                    isSameTopic = e.sameTopic
                )
            )
        }

        // Pass 2: Rescue ONLY completely isolated stars (degree == 0) with relaxed requirements
        val rescueScanLimit = minOf(n, 220)
        for (i in 0 until rescueScanLimit) {
            if (degree[i] > 0) continue
            var bestJ = -1
            var bestRelaxed = ISOLATED_RESCUE_THRESHOLD
            var bestSameTopic = false
            for (j in 0 until rescueScanLimit) {
                if (i == j) continue
                val (_, relaxed, sameTopic) = computeAffinity(stars[i], stars[j])
                // Gentle tie-breaker prefers slightly less-crowded partners without blocking high-degree hubs
                val adjusted = relaxed - degree[j] * 0.008f
                if (adjusted > bestRelaxed) {
                    bestRelaxed = adjusted
                    bestJ = j
                    bestSameTopic = sameTopic
                }
            }
            if (bestJ >= 0) {
                val pk = (minOf(i, bestJ).toLong() shl 20) or maxOf(i, bestJ).toLong()
                if (connectedPairs.add(pk)) {
                    degree[i]++
                    degree[bestJ]++
                    out.add(
                        MemoryEdge(
                            fromId = stars[i].id,
                            toId = stars[bestJ].id,
                            score = bestRelaxed.coerceIn(0.15f, 0.55f),
                            isSameTopic = bestSameTopic
                        )
                    )
                }
            }
        }

        return out
    }

    private fun applyManualEdgeOverrides(
        stars: List<MemoryStar>,
        autoEdges: List<MemoryEdge>,
        overrides: List<ManualEdgeOverride>
    ): List<MemoryEdge> {
        if (overrides.isEmpty()) return autoEdges
        val starById = stars.associateBy { it.id }
        val starByStableKey = stars.associateBy { it.stableKey }

        val removedOverrides = overrides.filter { it.removed }
        val addedOverrides = overrides.filter { !it.removed }

        val out = ArrayList<MemoryEdge>(autoEdges.size + addedOverrides.size)
        val existingPairs = HashSet<String>(autoEdges.size * 2)

        for (e in autoEdges) {
            val a = starById[e.fromId] ?: continue
            val b = starById[e.toId] ?: continue
            if (removedOverrides.any { it.matches(a.stableKey, b.stableKey) }) continue
            val pk = pairKey(a.id, b.id)
            if (existingPairs.add(pk)) {
                out.add(e)
            }
        }

        for (add in addedOverrides) {
            val a = starByStableKey[add.fromKey] ?: continue
            val b = starByStableKey[add.toKey] ?: continue
            if (a.id == b.id) continue
            val pk = pairKey(a.id, b.id)
            if (existingPairs.add(pk)) {
                out.add(
                    MemoryEdge(
                        fromId = a.id,
                        toId = b.id,
                        score = 1f,
                        isSameTopic = true,
                        isManual = true
                    )
                )
            } else {
                // Upgrade existing auto edge to reflect manual connection
                val idx = out.indexOfFirst {
                    (it.fromId == a.id && it.toId == b.id) || (it.fromId == b.id && it.toId == a.id)
                }
                if (idx >= 0) out[idx] = out[idx].copy(isManual = true, score = 1f)
            }
        }
        return out
    }

    private fun pairKey(idA: String, idB: String): String =
        if (idA < idB) "$idA|$idB" else "$idB|$idA"

    private fun fnv1a(str: String): Long {
        var h = 2166136261L
        for (ch in str) {
            h = h xor ch.code.toLong()
            h = (h * 16777619L) and 0xFFFFFFFFL
        }
        return h
    }

    private fun deterministicRand(seed: String): Float {
        return (fnv1a(seed) % 100000L).toFloat() / 100000f
    }
}
