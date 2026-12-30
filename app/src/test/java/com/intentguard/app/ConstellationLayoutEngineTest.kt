package com.intentguard.app

import com.intentguard.app.data.demo.DemoConstellationData
import com.intentguard.app.data.model.BlockCategory
import com.intentguard.app.ui.constellation.ConstellationLayoutEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.hypot

class ConstellationLayoutEngineTest {

    @Test
    fun layoutIsDeterministicAndFiniteWithoutSevereOverlap() {
        val now = 1_767_000_000_000L
        val samples = DemoConstellationData.sampleRecords(now)
        val g1 = ConstellationLayoutEngine.buildGraph(samples, listOf(BlockCategory.ANXIETY_MONGERING), now - 3600_000L)
        val g2 = ConstellationLayoutEngine.buildGraph(samples, listOf(BlockCategory.ANXIETY_MONGERING), now - 3600_000L)

        assertEquals(g1.nodes.size, g2.nodes.size)
        for (i in g1.nodes.indices) {
            assertEquals(g1.nodes[i].x, g2.nodes[i].x, 0.001f)
            assertEquals(g1.nodes[i].y, g2.nodes[i].y, 0.001f)
            assertTrue(g1.nodes[i].x.isFinite())
            assertTrue(g1.nodes[i].y.isFinite())
            val r = hypot(g1.nodes[i].x, g1.nodes[i].y)
            assertTrue("node inside outer orbit", r <= ConstellationLayoutEngine.OUTER_ORBIT_RADIUS)
        }

        // Verify stars have healthy breathing room
        for (i in g1.nodes.indices) {
            for (j in i + 1 until g1.nodes.size) {
                val a = g1.nodes[i]
                val b = g1.nodes[j]
                val dist = hypot(a.x - b.x, a.y - b.y)
                assertTrue("nodes ${a.label} and ${b.label} too close: $dist", dist >= (a.radius + b.radius) * 0.9f)
            }
        }
        assertEquals(1, g1.noiseDust.size)
    }

    @Test
    fun emptyRecordsProduceEmptyNodesSafely() {
        val g = ConstellationLayoutEngine.buildGraph(emptyList(), emptyList(), 0L)
        assertTrue(g.nodes.isEmpty())
        assertTrue(g.edges.isEmpty())
    }
}
