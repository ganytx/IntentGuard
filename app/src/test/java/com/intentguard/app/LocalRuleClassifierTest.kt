package com.intentguard.app

import com.intentguard.app.data.db.CalibrationRuleEntity
import com.intentguard.app.data.model.BlockCategory
import com.intentguard.app.data.model.CardSnapshot
import com.intentguard.app.data.model.GuardSettings
import com.intentguard.app.data.model.VerdictSource
import com.intentguard.app.engine.LocalRuleClassifier
import com.intentguard.app.engine.LocalTopicClassifier
import com.intentguard.app.data.model.KnowledgeDomain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalRuleClassifierTest {

    @Test
    fun blocksPolarizationClickbaitAndAnxiety() {
        val settings = GuardSettings()
        val pol = LocalRuleClassifier.classify(
            CardSnapshot("1", "评论区炸了！男女对立又赢了，彻底破防"),
            settings,
            emptyList()
        )
        assertTrue(pol.shouldBlock)
        assertEquals(BlockCategory.EMOTIONAL_POLARIZATION, pol.category)

        val anx = LocalRuleClassifier.classify(
            CardSnapshot("2", "35岁大厂裁员潮，普通人再不学就彻底废了"),
            settings,
            emptyList()
        )
        assertTrue(anx.shouldBlock)
        assertEquals(BlockCategory.ANXIETY_MONGERING, anx.category)

        val click = LocalRuleClassifier.classify(
            CardSnapshot("3", "震惊！千万别看，细思极恐！！"),
            settings,
            emptyList()
        )
        assertTrue(click.shouldBlock)
        assertEquals(BlockCategory.CLICKBAIT_SENSATIONAL, click.category)
    }

    @Test
    fun passesQualityVideoWhenNotInStudyMode() {
        val res = LocalRuleClassifier.classify(
            CardSnapshot("4", "操作系统虚拟内存与多级页表可视化精讲", "CS-Viz"),
            GuardSettings(studyMode = false),
            emptyList()
        )
        assertFalse(res.shouldBlock)
        assertEquals(BlockCategory.PASS, res.category)
    }

    @Test
    fun studyModeBlocksEntertainmentAndAllowsCourse() {
        val settings = GuardSettings(studyMode = true, currentIntent = "复习操作系统")
        val ent = LocalRuleClassifier.classify(
            CardSnapshot("5", "深夜搞笑鬼畜原神抽卡合集"),
            settings,
            emptyList()
        )
        assertTrue(ent.shouldBlock)
        assertEquals(BlockCategory.OFF_STUDY_INTENT, ent.category)

        val study = LocalRuleClassifier.classify(
            CardSnapshot("6", "操作系统死锁原理精讲"),
            settings,
            emptyList()
        )
        assertFalse(study.shouldBlock)
    }

    @Test
    fun calibrationRuleOverridesDefaultBlock() {
        val settings = GuardSettings()
        val rules = listOf(
            CalibrationRuleEntity(matchType = "AUTHOR", pattern = "理性观察室", forceAction = "ALLOW")
        )
        val res = LocalRuleClassifier.classify(
            CardSnapshot("7", "如何理性看待35岁焦虑与职业转型", "理性观察室"),
            settings,
            rules
        )
        assertFalse(res.shouldBlock)
        assertEquals(VerdictSource.USER_CALIBRATION, res.source)
    }

    @Test
    fun customNaturalLanguageRuleMatchesKeywords() {
        val settings = GuardSettings(customRulesText = "不想看任何考公焦虑、游戏抽卡视频")
        val res = LocalRuleClassifier.classify(
            CardSnapshot("8", "最新游戏抽卡欧皇出货"),
            settings,
            emptyList()
        )
        assertTrue(res.shouldBlock)
        assertEquals(BlockCategory.CUSTOM_RULE, res.category)
    }

    @Test
    fun localTopicClassifierMapsDomains() {
        val cs = LocalTopicClassifier.classify("Kotlin 协程与操作系统原理精讲", "技术手记")
        assertEquals(KnowledgeDomain.CS_ENGINEERING, cs.domain)
        val design = LocalTopicClassifier.classify("macOS 界面排版与交互美学", "设计室")
        assertEquals(KnowledgeDomain.DESIGN_AESTHETICS, design.domain)
    }

    @Test
    fun exclamationMarkAloneIsNotClickbait() {
        val settings = GuardSettings()
        val recordBreak = LocalRuleClassifier.classify(
            CardSnapshot("9", "突破世界纪录！！中国科研团队刷新超导新高度！", "科技前沿"),
            settings,
            emptyList()
        )
        assertFalse(recordBreak.shouldBlock)
    }

    @Test
    fun customStrictModeBlocksUnrelatedContent() {
        val csSettings = GuardSettings(activeModeId = com.intentguard.app.data.model.BuiltInModes.ID_CS_STUDY)
        val csVideo = LocalRuleClassifier.classify(
            CardSnapshot("10", "手写 Linux 虚拟内存分页机制 C++ 实战", "内核实验室"),
            csSettings,
            emptyList()
        )
        assertFalse(csVideo.shouldBlock)

        val unrelated = LocalRuleClassifier.classify(
            CardSnapshot("11", "周末探店成都老火锅，太香了", "美食日记"),
            csSettings,
            emptyList()
        )
        assertTrue(unrelated.shouldBlock)
        assertEquals(BlockCategory.OFF_STUDY_INTENT, unrelated.category)
    }
}
