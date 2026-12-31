package com.intentguard.app.ui.constellation

import com.intentguard.app.data.db.AttentionRecordEntity
import com.intentguard.app.data.model.BlockCategory
import com.intentguard.app.data.model.KnowledgeDomain
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 纯 Kotlin 确定性星图布局引擎（可完整进行 JVM 单元测试）：
 * - 支持少量节点（3~8 颗）优雅铺展与大量节点（10~40 颗）自然聚类，杜绝文字标签挤压重叠；
 * - 生成域内最近邻骨架连线 + 同标签/同日跨领域关联脉络；
 * - 被拦截噪声化作外轨道之外的微尘，直观呈现注意力边界。
 */
data class StarNode(
    val id: String,
    val label: String,
    val domain: KnowledgeDomain,
    val x: Float,
    val y: Float,
    val radius: Float,
    val totalSeconds: Int,
    val records: List<AttentionRecordEntity>,
    val isLitToday: Boolean,
    val hasNote: Boolean
)

data class StarEdge(
    val fromId: String,
    val toId: String,
    val colorHex: Long,
    val isSameDomain: Boolean
)

data class NoiseDustPoint(
    val id: String,
    val x: Float,
    val y: Float,
    val radius: Float,
    val category: BlockCategory
)

data class ConstellationGraph(
    val nodes: List<StarNode>,
    val edges: List<StarEdge>,
    val domainAnchors: Map<KnowledgeDomain, Pair<Float, Float>>,
    val noiseDust: List<NoiseDustPoint>,
    val outerOrbitRadius: Float
)

object ConstellationLayoutEngine {
    const val OUTER_ORBIT_RADIUS = 300f

    fun buildGraph(
        records: List<AttentionRecordEntity>,
        blockedDustCategories: List<BlockCategory> = emptyList(),
        todayStartMs: Long = startOfDayMs(System.currentTimeMillis())
    ): ConstellationGraph {
        if (records.isEmpty()) {
            return ConstellationGraph(
                nodes = emptyList(),
                edges = emptyList(),
                domainAnchors = emptyMap(),
                noiseDust = buildNoiseDust(blockedDustCategories),
                outerOrbitRadius = OUTER_ORBIT_RADIUS
            )
        }

        val grouped = records.groupBy {
            KnowledgeDomain.fromRaw(it.domain) to it.topicLabel.ifBlank { KnowledgeDomain.fromRaw(it.domain).displayName }
        }

        val domainAnchorMap = LinkedHashMap<KnowledgeDomain, Pair<Float, Float>>()
        KnowledgeDomain.entries.forEach { domain ->
            val rad = domain.anchorAngleDeg * (PI / 180.0)
            domainAnchorMap[domain] = (cos(rad) * 165.0).toFloat() to (sin(rad) * 165.0).toFloat()
        }

        val mutableNodes = mutableListOf<MutableNode>()
        val entriesSorted = grouped.entries.sortedWith(
            compareBy<Map.Entry<Pair<KnowledgeDomain, String>, List<AttentionRecordEntity>>> { it.key.first.ordinal }
                .thenByDescending { e -> e.value.sumOf { it.durationSeconds } }
                .thenBy { it.key.second }
        )

        val totalCount = entriesSorted.size
        entriesSorted.forEachIndexed { idx, (key, list) ->
            val (domain, topic) = key
            val totalSec = list.sumOf { it.durationSeconds.coerceAtLeast(30) }
            val radius = (14f + sqrt(totalSec / 180f) * 5.2f).coerceIn(14f, 32f)

            val initX: Float
            val initY: Float
            if (totalCount <= 8) {
                // Balanced constellation spread so small graphs (3-8 nodes) look like a spacious star chart, never a cramped lump!
                val angle = -PI / 2.0 + (2.0 * PI * idx / totalCount.coerceAtLeast(1))
                val ringDist = if (totalCount <= 3) 125f else 145f + (idx % 2) * 38f
                initX = (cos(angle) * ringDist).toFloat()
                initY = (sin(angle) * ringDist).toFloat()
            } else {
                val anchor = domainAnchorMap[domain] ?: (0f to 0f)
                val hashSeed = "$domain|$topic".hashCode()
                val subAngle = ((hashSeed and 0xFFFF) / 65535.0) * 2.0 * PI
                val subDist = 48f + (idx % 3) * 34f
                initX = anchor.first + (cos(subAngle) * subDist).toFloat()
                initY = anchor.second + (sin(subAngle) * subDist).toFloat()
            }

            mutableNodes.add(
                MutableNode(
                    id = "${domain.name}::$topic",
                    label = topic,
                    domain = domain,
                    x = initX,
                    y = initY,
                    radius = radius,
                    totalSeconds = totalSec,
                    records = list.sortedByDescending { it.createdAt },
                    isLitToday = list.any { it.createdAt >= todayStartMs },
                    hasNote = list.any { it.userNote.isNotBlank() }
                )
            )
        }

        // Deterministic label-aware force relaxation so nodes and text labels have generous breathing room
        val minPadding = if (totalCount <= 8) 78f else 54f
        val anchorPull = if (totalCount <= 8) 0.016f else 0.040f
        val iterations = 64
        for (iter in 0 until iterations) {
            for (i in mutableNodes.indices) {
                for (j in i + 1 until mutableNodes.size) {
                    val a = mutableNodes[i]
                    val b = mutableNodes[j]
                    var dx = b.x - a.x
                    var dy = b.y - a.y
                    var dist = hypot(dx, dy)
                    if (dist < 0.01f) {
                        dx = 1f
                        dy = 0.6f
                        dist = hypot(dx, dy)
                    }
                    val minSep = a.radius + b.radius + minPadding
                    if (dist < minSep) {
                        val push = (minSep - dist) * 0.44f
                        val ux = dx / dist
                        val uy = dy / dist
                        a.x -= ux * push
                        a.y -= uy * push
                        b.x += ux * push
                        b.y += uy * push
                    }
                }
            }

            for (n in mutableNodes) {
                val anchor = domainAnchorMap[n.domain] ?: (0f to 0f)
                n.x += (anchor.first - n.x) * anchorPull
                n.y += (anchor.second - n.y) * anchorPull

                val maxR = OUTER_ORBIT_RADIUS - n.radius - 24f
                val r = hypot(n.x, n.y)
                if (r > maxR && r > 0.01f) {
                    val scale = maxR / r
                    n.x *= scale
                    n.y *= scale
                }
            }
        }

        val finalNodes = mutableNodes.map {
            StarNode(
                id = it.id,
                label = it.label,
                domain = it.domain,
                x = if (it.x.isFinite()) it.x else 0f,
                y = if (it.y.isFinite()) it.y else 0f,
                radius = it.radius,
                totalSeconds = it.totalSeconds,
                records = it.records,
                isLitToday = it.isLitToday,
                hasNote = it.hasNote
            )
        }

        // Build clean, organic Obsidian-like graph edges:
        // 1. Within each domain: connect each node to its nearest neighbor (minimum spanning chain -> zero ugly crossed lines!)
        // 2. Across domains: connect nodes lit today or sharing tags/closest temporal proximity
        val edges = mutableListOf<StarEdge>()
        val edgeSet = mutableSetOf<String>()

        fun addEdge(a: StarNode, b: StarNode, colorHex: Long, sameDomain: Boolean) {
            if (a.id == b.id) return
            val key = orderedKey(a.id, b.id)
            if (edgeSet.add(key)) {
                edges.add(StarEdge(a.id, b.id, colorHex, isSameDomain = sameDomain))
            }
        }

        finalNodes.groupBy { it.domain }.forEach { (domain, domainNodes) ->
            if (domainNodes.size >= 2) {
                // Prim-like nearest-neighbor spanning tree inside domain
                val connected = mutableListOf(domainNodes.first())
                val remaining = domainNodes.drop(1).toMutableList()
                while (remaining.isNotEmpty()) {
                    var bestFrom = connected.first()
                    var bestTo = remaining.first()
                    var bestDist = Float.MAX_VALUE
                    for (c in connected) {
                        for (r in remaining) {
                            val d = hypot(c.x - r.x, c.y - r.y)
                            if (d < bestDist) {
                                bestDist = d
                                bestFrom = c
                                bestTo = r
                            }
                        }
                    }
                    addEdge(bestFrom, bestTo, domain.colorHex, sameDomain = true)
                    connected.add(bestTo)
                    remaining.remove(bestTo)
                }
                // Add one graceful triangle closure for rich clusters of >= 4 nodes
                if (domainNodes.size >= 4) {
                    val hub = domainNodes.maxByOrNull { it.totalSeconds }
                    val second = domainNodes.filter { it != hub }.minByOrNull { hypot(it.x - (hub?.x ?: 0f), it.y - (hub?.y ?: 0f)) }
                    if (hub != null && second != null) {
                        addEdge(hub, second, domain.colorHex, sameDomain = true)
                    }
                }
            }
        }

        // Cross-domain bridges: connect nearest pairs across domains (by today activity, shared tags, or nearest neighbor so no orphan islands!)
        val nodesByDomain = finalNodes.groupBy { it.domain }
        val domainHubs = nodesByDomain.values.mapNotNull { list -> list.maxByOrNull { it.totalSeconds } }
        if (domainHubs.size >= 2) {
            val connectedHubs = mutableListOf(domainHubs.first())
            val remainingHubs = domainHubs.drop(1).toMutableList()
            while (remainingHubs.isNotEmpty()) {
                var bestFrom = connectedHubs.first()
                var bestTo = remainingHubs.first()
                var bestDist = Float.MAX_VALUE
                for (c in connectedHubs) {
                    for (r in remainingHubs) {
                        val d = hypot(c.x - r.x, c.y - r.y)
                        if (d < bestDist) {
                            bestDist = d
                            bestFrom = c
                            bestTo = r
                        }
                    }
                }
                addEdge(bestFrom, bestTo, 0xFF64748B, sameDomain = false)
                connectedHubs.add(bestTo)
                remainingHubs.remove(bestTo)
            }
        }

        // Connect same-day study trail across domains
        val litToday = finalNodes.filter { it.isLitToday }.sortedBy { it.records.firstOrNull()?.createdAt ?: 0L }
        for (i in 0 until litToday.size - 1) {
            val a = litToday[i]
            val b = litToday[i + 1]
            if (a.domain != b.domain) {
                addEdge(a, b, 0xFF60A5FA, sameDomain = false)
            }
        }

        val activeAnchors = domainAnchorMap.filterKeys { d -> finalNodes.any { it.domain == d } }

        return ConstellationGraph(
            nodes = finalNodes,
            edges = edges,
            domainAnchors = activeAnchors,
            noiseDust = buildNoiseDust(blockedDustCategories),
            outerOrbitRadius = OUTER_ORBIT_RADIUS
        )
    }

    private fun buildNoiseDust(categories: List<BlockCategory>): List<NoiseDustPoint> {
        return categories.take(36).mapIndexed { i, cat ->
            val goldenAngle = i * 2.3999632
            val orbit = OUTER_ORBIT_RADIUS + 26f + (i % 4) * 14f
            NoiseDustPoint(
                id = "dust_$i",
                x = (cos(goldenAngle) * orbit).toFloat(),
                y = (sin(goldenAngle) * orbit).toFloat(),
                radius = (2.6f + (i % 3) * 1.1f),
                category = cat
            )
        }
    }

    private fun orderedKey(a: String, b: String): String =
        if (a < b) "$a|$b" else "$b|$a"

    fun startOfDayMs(nowMs: Long): Long {
        val cal = java.util.Calendar.getInstance().apply {
            timeInMillis = nowMs
            set(java.util.Calendar.HOUR_OF_DAY, 0)
            set(java.util.Calendar.MINUTE, 0)
            set(java.util.Calendar.SECOND, 0)
            set(java.util.Calendar.MILLISECOND, 0)
        }
        return cal.timeInMillis
    }

    private class MutableNode(
        val id: String,
        val label: String,
        val domain: KnowledgeDomain,
        var x: Float,
        var y: Float,
        val radius: Float,
        val totalSeconds: Int,
        val records: List<AttentionRecordEntity>,
        val isLitToday: Boolean,
        val hasNote: Boolean
    )
}
