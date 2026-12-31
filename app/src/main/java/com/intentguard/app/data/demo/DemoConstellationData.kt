package com.intentguard.app.data.demo

import com.intentguard.app.data.db.AttentionRecordEntity
import com.intentguard.app.data.model.BlockCategory
import com.intentguard.app.data.model.KnowledgeDomain

/**
 * 仅在用户主动开启“示例预览”且尚无真实记录时于内存中渲染，绝不写入真实数据库。
 * 包含 12 条高度相似的「操作系统」视频（触发 >10 条自动合并大星、点击展开交互）以及多领域独立视频点。
 */
object DemoConstellationData {

    fun sampleRecords(nowMs: Long = System.currentTimeMillis()): List<AttentionRecordEntity> {
        val hour = 3_600_000L
        val day = 24 * hour
        return listOf(
            // 12 highly similar CS/OS videos -> automatically merge into a Big Star ("操作系统 · 12") until tapped!
            AttentionRecordEntity(
                id = -101,
                title = "操作系统：虚拟内存与多级页表可视化精讲",
                author = "CS-Viz 实验室",
                sourceApp = "Bilibili · 示例",
                sourceUrl = "https://search.bilibili.com/all?keyword=%E6%93%8D%E4%BD%9C%E7%B3%BB%E7%BB%9F+%E8%99%9A%E6%8B%9F%E5%86%85%E5%AD%98",
                domain = KnowledgeDomain.CS_ENGINEERING.name,
                topicLabel = "操作系统",
                tagsJson = "[\"虚拟内存\",\"页表\",\"操作系统\",\"408\"]",
                durationSeconds = 1680,
                userNote = "多级页表本质上是用时间换空间；TLB 命中率决定了实际访存代价。",
                isDemo = true,
                createdAt = nowMs - 1 * hour
            ),
            AttentionRecordEntity(
                id = -102,
                title = "操作系统：Linux CFS 进程调度器源码逐行拆解",
                author = "内核笔记",
                sourceApp = "Bilibili · 示例",
                domain = KnowledgeDomain.CS_ENGINEERING.name,
                topicLabel = "操作系统",
                tagsJson = "[\"Linux\",\"进程调度\",\"操作系统\"]",
                durationSeconds = 1420,
                userNote = "红黑树按 vruntime 排序，最左节点永远是下一个被调度的进程。",
                isDemo = true,
                createdAt = nowMs - 2 * hour
            ),
            AttentionRecordEntity(
                id = -103,
                title = "操作系统：死锁四个必要条件与银行家算法动画演示",
                author = "CS-Viz 实验室",
                sourceApp = "Bilibili · 示例",
                domain = KnowledgeDomain.CS_ENGINEERING.name,
                topicLabel = "操作系统",
                tagsJson = "[\"死锁\",\"操作系统\",\"408\"]",
                durationSeconds = 980,
                userNote = "",
                isDemo = true,
                createdAt = nowMs - 3 * hour
            ),
            AttentionRecordEntity(
                id = -104,
                title = "操作系统：用户态与内核态切换开销到底花在哪？",
                author = "底层探索者",
                sourceApp = "Bilibili · 示例",
                domain = KnowledgeDomain.CS_ENGINEERING.name,
                topicLabel = "操作系统",
                tagsJson = "[\"系统调用\",\"内核态\",\"操作系统\"]",
                durationSeconds = 860,
                userNote = "",
                isDemo = true,
                createdAt = nowMs - 5 * hour
            ),
            AttentionRecordEntity(
                id = -105,
                title = "操作系统：缺页中断与页面置换 LRU / Clock 算法对比",
                author = "408 冲刺笔记",
                sourceApp = "Bilibili · 示例",
                domain = KnowledgeDomain.CS_ENGINEERING.name,
                topicLabel = "操作系统",
                tagsJson = "[\"缺页中断\",\"LRU\",\"操作系统\"]",
                durationSeconds = 1140,
                userNote = "",
                isDemo = true,
                createdAt = nowMs - 1 * day - 2 * hour
            ),
            AttentionRecordEntity(
                id = -106,
                title = "操作系统：POSIX 线程、互斥锁与条件变量实战",
                author = "硬核系统课",
                sourceApp = "Bilibili · 示例",
                domain = KnowledgeDomain.CS_ENGINEERING.name,
                topicLabel = "操作系统",
                tagsJson = "[\"多线程\",\"互斥锁\",\"操作系统\"]",
                durationSeconds = 1320,
                userNote = "",
                isDemo = true,
                createdAt = nowMs - 1 * day - 4 * hour
            ),
            AttentionRecordEntity(
                id = -107,
                title = "操作系统：信号量与经典生产者-消费者问题精讲",
                author = "408 冲刺笔记",
                sourceApp = "Bilibili · 示例",
                domain = KnowledgeDomain.CS_ENGINEERING.name,
                topicLabel = "操作系统",
                tagsJson = "[\"信号量\",\"PV操作\",\"操作系统\"]",
                durationSeconds = 920,
                userNote = "",
                isDemo = true,
                createdAt = nowMs - 2 * day - 1 * hour
            ),
            AttentionRecordEntity(
                id = -108,
                title = "操作系统：ext4 文件系统 inode 与目录项存储结构",
                author = "内核笔记",
                sourceApp = "Bilibili · 示例",
                domain = KnowledgeDomain.CS_ENGINEERING.name,
                topicLabel = "操作系统",
                tagsJson = "[\"文件系统\",\"inode\",\"操作系统\"]",
                durationSeconds = 1260,
                userNote = "",
                isDemo = true,
                createdAt = nowMs - 2 * day - 5 * hour
            ),
            AttentionRecordEntity(
                id = -109,
                title = "操作系统：epoll 与 io_uring 异步 IO 演进原理",
                author = "底层探索者",
                sourceApp = "Bilibili · 示例",
                domain = KnowledgeDomain.CS_ENGINEERING.name,
                topicLabel = "操作系统",
                tagsJson = "[\"epoll\",\"io_uring\",\"操作系统\"]",
                durationSeconds = 1540,
                userNote = "io_uring 用共享环形缓冲区大幅减少了 syscall 切换次数。",
                isDemo = true,
                createdAt = nowMs - 3 * day - 2 * hour
            ),
            AttentionRecordEntity(
                id = -110,
                title = "操作系统：零拷贝 sendfile 与 mmap 内存映射图解",
                author = "CS-Viz 实验室",
                sourceApp = "Bilibili · 示例",
                domain = KnowledgeDomain.CS_ENGINEERING.name,
                topicLabel = "操作系统",
                tagsJson = "[\"零拷贝\",\"mmap\",\"操作系统\"]",
                durationSeconds = 880,
                userNote = "",
                isDemo = true,
                createdAt = nowMs - 3 * day - 6 * hour
            ),
            AttentionRecordEntity(
                id = -111,
                title = "操作系统：从加电自检到 Linux init 进程启动全流程",
                author = "硬核系统课",
                sourceApp = "Bilibili · 示例",
                domain = KnowledgeDomain.CS_ENGINEERING.name,
                topicLabel = "操作系统",
                tagsJson = "[\"启动流程\",\"Bootloader\",\"操作系统\"]",
                durationSeconds = 1100,
                userNote = "",
                isDemo = true,
                createdAt = nowMs - 4 * day - 1 * hour
            ),
            AttentionRecordEntity(
                id = -112,
                title = "操作系统：CPU 缓存一致性 MESI 协议与伪共享优化",
                author = "底层探索者",
                sourceApp = "Bilibili · 示例",
                domain = KnowledgeDomain.CS_ENGINEERING.name,
                topicLabel = "操作系统",
                tagsJson = "[\"MESI\",\"缓存一致性\",\"操作系统\"]",
                durationSeconds = 1380,
                userNote = "",
                isDemo = true,
                createdAt = nowMs - 4 * day - 4 * hour
            ),

            // Individual videos across other topics & domains (<= 10 per topic -> stay individual stars!)
            AttentionRecordEntity(
                id = -201,
                title = "Attention 机制背后的矩阵几何直觉",
                author = "3Blue1Brown",
                sourceApp = "Bilibili · 示例",
                domain = KnowledgeDomain.CS_ENGINEERING.name,
                topicLabel = "深度学习",
                tagsJson = "[\"Transformer\",\"注意力\",\"AI\"]",
                durationSeconds = 1560,
                userNote = "Query 与 Key 的内积在语义子空间里衡量相关性投影。",
                isDemo = true,
                createdAt = nowMs - 2 * hour
            ),
            AttentionRecordEntity(
                id = -202,
                title = "KV Cache 与 FlashAttention 显存带宽优化原理",
                author = "AI 系统工程",
                sourceApp = "Bilibili · 示例",
                domain = KnowledgeDomain.CS_ENGINEERING.name,
                topicLabel = "深度学习",
                tagsJson = "[\"FlashAttention\",\"Transformer\",\"AI\"]",
                durationSeconds = 1280,
                userNote = "",
                isDemo = true,
                createdAt = nowMs - 4 * hour
            ),
            AttentionRecordEntity(
                id = -203,
                title = "Kotlin 协程与 Flow 状态管理最佳实践",
                author = "Android 架构手记",
                sourceApp = "Bilibili · 示例",
                domain = KnowledgeDomain.CS_ENGINEERING.name,
                topicLabel = "Android",
                tagsJson = "[\"Kotlin\",\"Flow\",\"Compose\"]",
                durationSeconds = 1320,
                userNote = "",
                isDemo = true,
                createdAt = nowMs - 1 * day
            ),
            AttentionRecordEntity(
                id = -204,
                title = "特征值与特征向量：从线性变换到主成分分析",
                author = "数理漫游",
                sourceApp = "Bilibili · 示例",
                domain = KnowledgeDomain.SCIENCE_MATH.name,
                topicLabel = "线性代数",
                tagsJson = "[\"PCA\",\"特征值\",\"线性代数\"]",
                durationSeconds = 1140,
                userNote = "协方差矩阵最大特征值对应数据方差最大的投影轴。",
                isDemo = true,
                createdAt = nowMs - 3 * hour
            ),
            AttentionRecordEntity(
                id = -205,
                title = "谱定理直观理解：你并非混乱，只是尚未对角化",
                author = "数理漫游",
                sourceApp = "Bilibili · 示例",
                domain = KnowledgeDomain.SCIENCE_MATH.name,
                topicLabel = "线性代数",
                tagsJson = "[\"谱定理\",\"线性代数\",\"特征值\"]",
                durationSeconds = 960,
                userNote = "",
                isDemo = true,
                createdAt = nowMs - 6 * hour
            ),
            AttentionRecordEntity(
                id = -206,
                title = "傅里叶变换：把复杂的信号拆成旋转的圆",
                author = "物理直觉",
                sourceApp = "Bilibili · 示例",
                domain = KnowledgeDomain.SCIENCE_MATH.name,
                topicLabel = "信号与系统",
                tagsJson = "[\"傅里叶\",\"频域\"]",
                durationSeconds = 980,
                userNote = "",
                isDemo = true,
                createdAt = nowMs - 2 * day
            ),
            AttentionRecordEntity(
                id = -207,
                title = "Dieter Rams 设计十原则与瑞士网格排版",
                author = "界面观察室",
                sourceApp = "Bilibili · 示例",
                domain = KnowledgeDomain.DESIGN_AESTHETICS.name,
                topicLabel = "交互设计",
                tagsJson = "[\"网格\",\"排版\",\"克制\"]",
                durationSeconds = 840,
                userNote = "少即是多，克制的留白让信息自然呼吸。",
                isDemo = true,
                createdAt = nowMs - 4 * hour
            ),
            AttentionRecordEntity(
                id = -208,
                title = "推荐算法为什么总把我们推向情绪极端？",
                author = "媒介考古",
                sourceApp = "知乎 · 示例",
                sourceUrl = "https://www.zhihu.com/search?type=content&q=%E6%8E%A8%E8%8D%90%E7%AE%97%E6%B3%95+%E6%83%85%E7%BB%AA%E6%9E%81%E7%AB%AF",
                domain = KnowledgeDomain.HUMANITIES.name,
                topicLabel = "媒介与社会观察",
                tagsJson = "[\"媒介与社会观察\",\"推荐算法\",\"注意力经济\"]",
                durationSeconds = 1200,
                userNote = "点击率优化不等于长期价值优化。",
                isDemo = true,
                createdAt = nowMs - 5 * hour
            ),
            AttentionRecordEntity(
                id = -209,
                title = "卡片盒笔记法：让输入真正转化为长期记忆",
                author = "知识工坊",
                sourceApp = "知乎 · 示例",
                sourceUrl = "https://www.zhihu.com/search?type=content&q=%E5%8D%A1%E7%89%87%E7%9B%92%E7%AC%94%E8%AE%B0%E6%B3%95",
                domain = KnowledgeDomain.PRODUCTIVITY.name,
                topicLabel = "知识管理与笔记",
                tagsJson = "[\"知识管理与笔记\",\"Zettelkasten\",\"Obsidian\"]",
                durationSeconds = 900,
                userNote = "",
                isDemo = true,
                createdAt = nowMs - 1 * day - 1 * hour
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
