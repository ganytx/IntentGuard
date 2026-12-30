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
 * 将用户的注意力记录按「知识域 + 主题标签」聚合成璀璨的星座节点，
 * 同一知识域内部以及同日学习的星点之间生成纤细连线，
 * 今日被拦截的低质量内容化作外轨道之外的微尘，象征“守住了注意力边界”。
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

        // Group by (domain, topicLabel) so related videos reinforce the same glowing star
        val grouped = records.groupBy {
            KnowledgeDomain.fromRaw(it.domain) to it.topicLabel.ifBlank { KnowledgeDomain.fromRaw(it.domain).displayName }
        }

        val domainAnchorMap = LinkedHashMap<KnowledgeDomain, Pair<Float, Float>>()
        KnowledgeDomain.entries.forEach { domain ->
            val rad = domain.anchorAngleDeg * (PI / 180.0)
            domainAnchorMap[domain] = (cos(rad) * 165.0).toFloat() to (sin(rad) * 155.0).toFloat()
        }

        val mutableNodes = mutableListOf<MutableNode>()
        val entriesSorted = grouped.entries.sortedWith(
            compareBy<Map.Entry<Pair<KnowledgeDomain, String>, List<AttentionRecordEntity>>> { it.key.first.ordinal }
                .thenBy { it.key.second }
        )

        entriesSorted.forEachIndexed { idx, (key, list) ->
            val (domain, topic) = key
            val anchor = domainAnchorMap[domain] ?: (0f to 0f)
            val hashSeed = "$domain|$topic".hashCode()
            val subAngle = ((hashSeed and 0xFFFF) / 65535.0) * 2.0 * PI
            val subDist = 36f + (idx % 3) * 28f

            val totalSec = list.sumOf { it.durationSeconds.coerceAtLeast(30) }
            val radius = (11f + sqrt(totalSec / 180f) * 4.8f).coerceIn(11f, 30f)

            mutableNodes.add(
                MutableNode(
                    id = "${domain.name}::$topic",
                    label = topic,
                    domain = domain,
                    x = anchor.first + (cos(subAngle) * subDist).toFloat(),
                    y = anchor.second + (sin(subAngle) * subDist).toFloat(),
                    radius = radius,
                    totalSeconds = totalSec,
                    records = list.sortedByDescending { it.createdAt },
                    isLitToday = list.any { it.createdAt >= todayStartMs },
                    hasNote = list.any { it.userNote.isNotBlank() }
                )
            )
        }

        // Deterministic relaxation so stars never collide while staying gracefully clustered
        val iterations = 48
        for (iter in 0 until iterations) {
            // Pairwise repulsion
            for (i in mutableNodes.indices) {
                for (j in i + 1 until mutableNodes.size) {
                    val a = mutableNodes[i]
                    val b = mutableNodes[j]
                    var dx = b.x - a.x
                    var dy = b.y - a.y
                    var dist = hypot(dx, dy)
                    if (dist < 0.01f) {
                        dx = 1f
                        dy = 0.5f
                        dist = hypot(dx, dy)
                    }
                    val minSep = a.radius + b.radius + 36f
                    if (dist < minSep) {
                        val push = (minSep - dist) * 0.42f
                        val ux = dx / dist
                        val uy = dy / dist
                        a.x -= ux * push
                        a.y -= uy * push
                        b.x += ux * push
                        b.y += uy * push
                    }
                }
            }

            // Gentle pull toward domain anchor & keep inside inner safe orbit
            for (n in mutableNodes) {
                val anchor = domainAnchorMap[n.domain] ?: (0f to 0f)
                n.x += (anchor.first - n.x) * 0.045f
                n.y += (anchor.second - n.y) * 0.045f

                val maxR = OUTER_ORBIT_RADIUS - n.radius - 26f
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

        // Build delicate edges: chain within each domain + light bridge across domains lit today
        val edges = mutableListOf<StarEdge>()
        val edgeSet = mutableSetOf<String>()

        finalNodes.groupBy { it.domain }.forEach { (domain, domainNodes) ->
            for (i in 0 until domainNodes.size - 1) {
                val a = domainNodes[i]
                val b = domainNodes[i + 1]
                val key = orderedKey(a.id, b.id)
                if (edgeSet.add(key)) {
                    edges.add(StarEdge(a.id, b.id, domain.colorHex, isSameDomain = true))
                }
            }
        }

        val litToday = finalNodes.filter { it.isLitToday }
        for (i in 0 until litToday.size - 1) {
            val a = litToday[i]
            val b = litToday[i + 1]
            if (a.domain != b.domain) {
                val key = orderedKey(a.id, b.id)
                if (edgeSet.add(key)) {
                    edges.add(StarEdge(a.id, b.id, 0xFF98A2B3, isSameDomain = false))
                }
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
