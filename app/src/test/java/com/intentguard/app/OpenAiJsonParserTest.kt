package com.intentguard.app

import com.intentguard.app.data.model.BlockCategory
import com.intentguard.app.data.model.KnowledgeDomain
import com.intentguard.app.engine.OpenAiJsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenAiJsonParserTest {

    @Test
    fun parsesMarkdownFencedJsonArray() {
        val raw = """
            ```json
            [
              {"id":"c1","block":true,"category":"EMOTIONAL_POLARIZATION","confidence":0.93,"reason":"明显情绪挑动"},
              {"id":"c2","block":false,"category":"PASS","confidence":0.88,"reason":"高质量课程"}
            ]
            ```
        """.trimIndent()

        val result = OpenAiJsonParser.parseBatchVerdicts(raw, latencyMs = 312L)
        assertEquals(2, result.size)
        assertTrue(result["c1"]!!.shouldBlock)
        assertEquals(BlockCategory.EMOTIONAL_POLARIZATION, result["c1"]!!.category)
        assertEquals(312L, result["c1"]!!.latencyMs)
        assertFalse(result["c2"]!!.shouldBlock)
        assertEquals(BlockCategory.PASS, result["c2"]!!.category)
    }

    @Test
    fun parsesWrappedResultsObject() {
        val raw = """
            好的，这是判定结果：
            {"results":[{"id":"a","block":true,"category":"ANXIETY_MONGERING","reason":"贩卖年龄焦虑"}]}
        """.trimIndent()

        val result = OpenAiJsonParser.parseBatchVerdicts(raw, latencyMs = 240L)
        assertEquals(1, result.size)
        assertEquals(BlockCategory.ANXIETY_MONGERING, result["a"]!!.category)
    }

    @Test
    fun malformedJsonReturnsEmptyWithoutCrash() {
        val result = OpenAiJsonParser.parseBatchVerdicts("not valid json at all", latencyMs = 50L)
        assertTrue(result.isEmpty())
    }

    @Test
    fun parsesWatchedVideoInsight() {
        val raw = """{"domain":"SCIENCE_MATH","topicLabel":"线性代数","tags":["特征值","PCA"],"isProductive":true}"""
        val insight = OpenAiJsonParser.parseWatchedInsight(raw)
        assertNotNull(insight)
        assertEquals(KnowledgeDomain.SCIENCE_MATH, insight!!.domain)
        assertEquals("线性代数", insight.topicLabel)
        assertEquals(listOf("特征值", "PCA"), insight.tags)
    }

    @Test
    fun stripsClosedThinkTagsBeforeParsingJson() {
        val raw = """
            <think>
            先逐条判断这批视频标题[注意避免误伤感叹号]：
            c1 明显挑动群体对立 -> block=true
            c2 是正常科研成就 -> block=false
            </think>
            [
              {"id":"c1","block":true,"category":"EMOTIONAL_POLARIZATION","reason":"群体引战"},
              {"id":"c2","block":false,"category":"PASS","reason":"正常成果"}
            ]
        """.trimIndent()

        val result = OpenAiJsonParser.parseBatchVerdicts(raw, latencyMs = 820L)
        assertEquals(2, result.size)
        assertTrue(result["c1"]!!.shouldBlock)
        assertEquals(BlockCategory.EMOTIONAL_POLARIZATION, result["c1"]!!.category)
        assertFalse(result["c2"]!!.shouldBlock)
    }

    @Test
    fun salvagesCompleteObjectsFromTruncatedResponse() {
        val truncated = """
            [
              {"id":"c1","block":true,"category":"ANXIETY_MONGERING","reason":"贩卖焦虑"},
              {"id":"c2","block":false,"category":"PASS","reason":"正常科普"},
              {"id":"c3","block":true,"cate
        """.trimIndent()

        val result = OpenAiJsonParser.parseBatchVerdicts(truncated, latencyMs = 1200L)
        assertEquals(2, result.size)
        assertTrue(result["c1"]!!.shouldBlock)
        assertEquals(BlockCategory.ANXIETY_MONGERING, result["c1"]!!.category)
        assertFalse(result["c2"]!!.shouldBlock)
        assertEquals(BlockCategory.PASS, result["c2"]!!.category)
    }
}
