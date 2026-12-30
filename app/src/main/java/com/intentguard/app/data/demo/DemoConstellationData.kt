package com.intentguard.app.data.demo

import com.intentguard.app.data.db.AttentionRecordEntity
import com.intentguard.app.data.model.BlockCategory
import com.intentguard.app.data.model.KnowledgeDomain

/**
 * 仅在用户主动开启“演示数据预览”时于内存中渲染，绝不写入真实数据库，
 * 严格遵循比赛通用要求 #2（数据诚实：缺失与演示数据明确标注）。
 */
object DemoConstellationData {

    fun sampleRecords(nowMs: Long = System.currentTimeMillis()): List<AttentionRecordEntity> {
        val hour = 3_600_000L
        val day = 24 * hour
        return listOf(
            AttentionRecordEntity(
                id = -101,
                title = "操作系统：虚拟内存与页表机制可视化精讲",
                author = "CS-Viz 实验室",
                sourceApp = "Bilibili · 演示",
                domain = KnowledgeDomain.CS_ENGINEERING.name,
                topicLabel = "操作系统",
                tagsJson = "[\"虚拟内存\",\"页表\",\"408\"]",
                durationSeconds = 1680,
                userNote = "多级页表本质上是用时间换空间；TLB 命中率决定了实际访存代价。",
                isDemo = true,
                createdAt = nowMs - 2 * hour
            ),
            AttentionRecordEntity(
                id = -102,
                title = "Kotlin 协程与 Flow 状态管理最佳实践",
                author = "Android 架构手记",
                sourceApp = "Bilibili · 演示",
                domain = KnowledgeDomain.CS_ENGINEERING.name,
                topicLabel = "Android 架构",
                tagsJson = "[\"Kotlin\",\"Flow\",\"Compose\"]",
                durationSeconds = 1320,
                userNote = "UI 层只订阅不可变 StateFlow，副作用统一由 ViewModel/Pipeline 调度。",
                isDemo = true,
                createdAt = nowMs - 5 * hour
            ),
            AttentionRecordEntity(
                id = -103,
                title = "Attention 机制背后的矩阵几何直觉",
                author = "3Blue1Brown",
                sourceApp = "Bilibili · 演示",
                domain = KnowledgeDomain.CS_ENGINEERING.name,
                topicLabel = "深度学习",
                tagsJson = "[\"Transformer\",\"注意力\"]",
                durationSeconds = 1560,
                userNote = "Query 与 Key 的内积在语义子空间里衡量“相关性投影”。",
                isDemo = true,
                createdAt = nowMs - 1 * day - 3 * hour
            ),
            AttentionRecordEntity(
                id = -104,
                title = "特征值与特征向量：从线性变换到主成分分析",
                author = "数理漫游",
                sourceApp = "Bilibili · 演示",
                domain = KnowledgeDomain.SCIENCE_MATH.name,
                topicLabel = "线性代数",
                tagsJson = "[\"PCA\",\"特征值\"]",
                durationSeconds = 1140,
                userNote = "协方差矩阵最大特征值对应数据方差最大的投影轴。",
                isDemo = true,
                createdAt = nowMs - 3 * hour
            ),
            AttentionRecordEntity(
                id = -105,
                title = "傅里叶变换：把复杂的信号拆成旋转的圆",
                author = "物理直觉",
                sourceApp = "Bilibili · 演示",
                domain = KnowledgeDomain.SCIENCE_MATH.name,
                topicLabel = "信号与系统",
                tagsJson = "[\"傅里叶\",\"频域\"]",
                durationSeconds = 980,
                userNote = "",
                isDemo = true,
                createdAt = nowMs - 2 * day
            ),
            AttentionRecordEntity(
                id = -106,
                title = "macOS 人机界面指南解析：为什么克制让人专注",
                author = "界面观察室",
                sourceApp = "Bilibili · 演示",
                domain = KnowledgeDomain.DESIGN_AESTHETICS.name,
                topicLabel = "交互设计",
                tagsJson = "[\"HIG\",\"材质\",\"留白\"]",
                durationSeconds = 840,
                userNote = "毛玻璃不是炫技，它保留了空间上下文，让用户知道自己没有离开工作台。",
                isDemo = true,
                createdAt = nowMs - 4 * hour
            ),
            AttentionRecordEntity(
                id = -107,
                title = "瑞士网格排版：信息层级与阅读节奏",
                author = "字形研习",
                sourceApp = "Bilibili · 演示",
                domain = KnowledgeDomain.DESIGN_AESTHETICS.name,
                topicLabel = "视觉排版",
                tagsJson = "[\"字体\",\"网格\"]",
                durationSeconds = 720,
                userNote = "",
                isDemo = true,
                createdAt = nowMs - 3 * day
            ),
            AttentionRecordEntity(
                id = -108,
                title = "推荐算法为什么总把我们推向情绪极端？",
                author = "媒介考古",
                sourceApp = "Bilibili · 演示",
                domain = KnowledgeDomain.HUMANITIES.name,
                topicLabel = "媒介与社会",
                tagsJson = "[\"算法\",\"注意力经济\"]",
                durationSeconds = 1200,
                userNote = "点击率优化 ≠ 长期幸福感优化，需要用户侧的意图锚点做制衡。",
                isDemo = true,
                createdAt = nowMs - 6 * hour
            ),
            AttentionRecordEntity(
                id = -109,
                title = "康德、休谟与现代认知科学里的因果推断",
                author = "思想史读书会",
                sourceApp = "Bilibili · 演示",
                domain = KnowledgeDomain.HUMANITIES.name,
                topicLabel = "哲学思辨",
                tagsJson = "[\"认识论\",\"因果\"]",
                durationSeconds = 1440,
                userNote = "",
                isDemo = true,
                createdAt = nowMs - 4 * day
            ),
            AttentionRecordEntity(
                id = -110,
                title = "宏观经济周期与普通人的跨期决策",
                author = "理性经济笔记",
                sourceApp = "Bilibili · 演示",
                domain = KnowledgeDomain.ECONOMICS_SOCIETY.name,
                topicLabel = "宏观经济",
                tagsJson = "[\"周期\",\"理性决策\"]",
                durationSeconds = 1080,
                userNote = "",
                isDemo = true,
                createdAt = nowMs - 2 * day - 5 * hour
            ),
            AttentionRecordEntity(
                id = -111,
                title = "卡片盒笔记法：让输入真正转化为输出",
                author = "知识工坊",
                sourceApp = "手动记录 · 演示",
                domain = KnowledgeDomain.PRODUCTIVITY.name,
                topicLabel = "知识管理",
                tagsJson = "[\"Zettelkasten\",\"复利\"]",
                durationSeconds = 900,
                userNote = "每看一段高质量内容，只写一句自己的理解就够了。",
                isDemo = true,
                createdAt = nowMs - 1 * hour
            ),
            AttentionRecordEntity(
                id = -112,
                title = "番茄钟之外：如何用温和摩擦保护心流",
                author = "认知效率",
                sourceApp = "Bilibili · 演示",
                domain = KnowledgeDomain.LIFE_GROWTH.name,
                topicLabel = "注意力管理",
                tagsJson = "[\"心流\",\"数字主权\"]",
                durationSeconds = 780,
                userNote = "1.5 秒长按延迟足够唤醒前额叶皮层。",
                isDemo = true,
                createdAt = nowMs - 5 * day
            )
        )
    }

    val sampleBlockedDustCategories: List<BlockCategory> = listOf(
        BlockCategory.EMOTIONAL_POLARIZATION,
        BlockCategory.ANXIETY_MONGERING,
        BlockCategory.CLICKBAIT_SENSATIONAL,
        BlockCategory.LOW_EFFORT_SLOP,
        BlockCategory.EMOTIONAL_POLARIZATION,
        BlockCategory.ANXIETY_MONGERING,
        BlockCategory.CLICKBAIT_SENSATIONAL,
        BlockCategory.OFF_STUDY_INTENT,
        BlockCategory.LOW_EFFORT_SLOP,
        BlockCategory.EMOTIONAL_POLARIZATION
    )
}
