package com.intentguard.app.engine

import com.intentguard.app.data.db.CalibrationRuleEntity
import com.intentguard.app.data.model.BlockCategory
import com.intentguard.app.data.model.CardSnapshot
import com.intentguard.app.data.model.CardVerdict
import com.intentguard.app.data.model.GuardSettings
import com.intentguard.app.data.model.KnowledgeDomain
import com.intentguard.app.data.model.VerdictSource
import com.intentguard.app.data.model.WatchedVideoInsight

/**
 * 纯 Kotlin 端侧快筛规则引擎（<10ms，零网络依赖，可完整运行 JVM 单元测试）。
 * 职责：
 * 1. 优先执行用户亲自纠偏的规则（CalibrationRuleEntity）。
 * 2. 立即响应用户自定义的屏蔽关键词/自然语言偏好。
 * 3. 在未配置 API 或网络抖动时提供诚实可靠的兜底过滤判断。
 */
object LocalRuleClassifier {

    private val polarizationPatterns = listOf(
        "男女对立", "男拳", "女拳", "田园女", "捞女", "普信男", "下头男", "下头女",
        "地域黑", "饭圈", "互撕", "撕逼", "怒怼", "怼哭", "彻底破防", "又赢了",
        "集体沉默", "全网吵翻", "评论区炸了", "吵起来了", "引战", "带节奏", "双标",
        "小仙女", "蝈蝻", "逆天发言", "挂人", "网暴", "孝子", "二极管", "打拳"
    )

    private val anxietyPatterns = listOf(
        "35岁", "彻底废了", "全完了", "再不学就晚了", "再不做就晚了", "淘汰",
        "月薪三千", "失业潮", "裁员潮", "大厂裁员", "学历贬值", "阶层固化",
        "普通人最后的", "完蛋了", "内卷崩溃", "越来越难", "焦虑", "没救了",
        "穷人思维", "被时代抛弃", "寒冬", "毁掉你", "千万别报", "劝退", "后悔死了"
    )

    private val clickbaitPatterns = listOf(
        "震惊", "细思极恐", "千万别看", "全网最惨", "看完沉默了", "太离谱了",
        "居然干出", "诡异", "毛骨悚然", "惊呆了", "你敢信", "绝对想不到",
        "吓死", "真相竟是", "秘密曝光", "背后真相", "反转再反转", "全网爆火",
        "疯了吧", "太炸裂了", "炸裂", "逆天", "离大谱", "社死现场", "奇葩"
    )

    private val slopPatterns = listOf(
        "一口气看完", "一分钟看完", "盘点十大", "十大最", "你绝对不知道的",
        "冷知识", "狗血", "霸道总裁", "爽剧", "土味", "吃瓜合集", "搞笑合集", "下饭神剧",
        "八卦", "瓜田", "吃瓜", "网红翻车", "塌房", "情感语录", "鸡汤",
        "每天一个", "建议收藏转发", "速看", "重磅爆料", "全网都在看"
    )

    private val studyPositivePatterns = listOf(
        "课程", "精讲", "教程", "原理", "解析", "推导", "源码", "架构", "算法",
        "数据结构", "操作系统", "计算机网络", "线性代数", "微积分", "高数", "概率论",
        "机器学习", "深度学习", "论文", "科研", "编程", "kotlin", "android", "python",
        "java", "c++", "rust", "linux", "数据库", "编译原理", "英语", "考研", "雅思",
        "托福", "六级", "读书", "纪录片", "科普", "设计", "排版", "交互", "经济学",
        "历史", "哲学", "逻辑", "思考", "方法论", "笔记", "复盘", "实验", "可视化",
        "物理", "化学", "生物", "天文", "数学", "讲透", "入门到精通", "复习", "真题"
    )

    private val entertainmentOffStudyPatterns = listOf(
        "搞笑", "鬼畜", "整蛊", "恶作剧", "游戏解说", "上分", "开箱", "抽卡",
        "王者荣耀", "原神", "吃鸡", "lol", "美女", "热舞", "颜值", "变装",
        "短剧", "恋爱", "前任", "相亲", "美食探店", "大胃王", "吐槽", "综艺",
        "明星", "爱豆", "直播回放", "带货", "种草", "测评网红"
    )

    fun classify(
        card: CardSnapshot,
        settings: GuardSettings,
        calibrations: List<CalibrationRuleEntity>
    ): CardVerdict {
        val startNs = System.nanoTime()
        val combined = "${card.title} ${card.author} ${card.metaText}".trim()
        val combinedLower = combined.lowercase()
        val titleLower = card.title.trim().lowercase()
        val authorLower = card.author.trim().lowercase()

        // 1. User calibration rules have highest priority
        for (rule in calibrations) {
            val pattern = rule.pattern.trim().lowercase()
            if (pattern.isEmpty()) continue
            val matched = when (rule.matchType.uppercase()) {
                "AUTHOR" -> authorLower.isNotEmpty() && authorLower.contains(pattern)
                "TITLE_EXACT" -> titleLower == pattern
                else -> combinedLower.contains(pattern)
            }
            if (matched) {
                val forceBlock = rule.forceAction.equals("BLOCK", ignoreCase = true)
                return CardVerdict(
                    cardKey = card.cardKey,
                    shouldBlock = forceBlock,
                    category = if (forceBlock) BlockCategory.CUSTOM_RULE else BlockCategory.PASS,
                    confidence = 1.0f,
                    reason = if (forceBlock) "命中你的纠偏屏蔽规则「${rule.pattern}」" else "已按你的纠偏偏好放行",
                    source = VerdictSource.USER_CALIBRATION,
                    latencyMs = elapsedMs(startNs)
                )
            }
        }

        // 2. Custom natural-language block rules
        val customKeywords = parseCustomKeywords(settings.customRulesText)
        val matchedCustom = customKeywords.firstOrNull { kw -> combinedLower.contains(kw) }
        if (matchedCustom != null) {
            return CardVerdict(
                cardKey = card.cardKey,
                shouldBlock = true,
                category = BlockCategory.CUSTOM_RULE,
                confidence = 0.94f,
                reason = "命中自定义偏好关键词「$matchedCustom」",
                source = VerdictSource.LOCAL_RULE,
                latencyMs = elapsedMs(startNs)
            )
        }

        // 3. Enabled anti-slop dimensions
        if (BlockCategory.EMOTIONAL_POLARIZATION in settings.enabledCategories) {
            val hit = polarizationPatterns.firstOrNull { combinedLower.contains(it.lowercase()) }
            if (hit != null) {
                return CardVerdict(
                    cardKey = card.cardKey,
                    shouldBlock = true,
                    category = BlockCategory.EMOTIONAL_POLARIZATION,
                    confidence = 0.88f,
                    reason = "含情绪对立/引战信号（$hit）",
                    source = VerdictSource.LOCAL_RULE,
                    latencyMs = elapsedMs(startNs)
                )
            }
        }

        if (BlockCategory.ANXIETY_MONGERING in settings.enabledCategories) {
            val hit = anxietyPatterns.firstOrNull { combinedLower.contains(it.lowercase()) }
            if (hit != null) {
                return CardVerdict(
                    cardKey = card.cardKey,
                    shouldBlock = true,
                    category = BlockCategory.ANXIETY_MONGERING,
                    confidence = 0.84f,
                    reason = "存在制造紧迫与焦虑表述（$hit）",
                    source = VerdictSource.LOCAL_RULE,
                    latencyMs = elapsedMs(startNs)
                )
            }
        }

        if (BlockCategory.CLICKBAIT_SENSATIONAL in settings.enabledCategories) {
            val hit = clickbaitPatterns.firstOrNull { combinedLower.contains(it.lowercase()) }
            if (hit != null) {
                return CardVerdict(
                    cardKey = card.cardKey,
                    shouldBlock = true,
                    category = BlockCategory.CLICKBAIT_SENSATIONAL,
                    confidence = 0.82f,
                    reason = "疑似空洞猎奇标题（$hit）",
                    source = VerdictSource.LOCAL_RULE,
                    latencyMs = elapsedMs(startNs)
                )
            }
        }

        if (BlockCategory.LOW_EFFORT_SLOP in settings.enabledCategories) {
            val hit = slopPatterns.firstOrNull { combinedLower.contains(it.lowercase()) }
            if (hit != null) {
                return CardVerdict(
                    cardKey = card.cardKey,
                    shouldBlock = true,
                    category = BlockCategory.LOW_EFFORT_SLOP,
                    confidence = 0.79f,
                    reason = "典型流水线/低信息密度特征（$hit）",
                    source = VerdictSource.LOCAL_RULE,
                    latencyMs = elapsedMs(startNs)
                )
            }
        }

        // 4. Custom Strict Mode or Study Mode check
        val activeMode = settings.activeMode
        if (activeMode.strictExclusive) {
            val modeAllowTokens = parseCustomKeywords(activeMode.allowKeywords) +
                extractMeaningfulTokens(activeMode.name) +
                extractMeaningfulTokens(settings.currentIntent)
            val matchesMode = modeAllowTokens.any { combinedLower.contains(it) }
            if (!matchesMode) {
                return CardVerdict(
                    cardKey = card.cardKey,
                    shouldBlock = true,
                    category = BlockCategory.OFF_STUDY_INTENT,
                    confidence = 0.82f,
                    reason = "与「${activeMode.name}」模式无关",
                    source = VerdictSource.LOCAL_RULE,
                    latencyMs = elapsedMs(startNs)
                )
            }
        } else if (settings.studyMode) {
            val intentTokens = extractMeaningfulTokens(settings.currentIntent)
            val matchesIntent = intentTokens.any { combinedLower.contains(it) }
            val matchesStudy = studyPositivePatterns.any { combinedLower.contains(it.lowercase()) }
            val matchesEntertainment = entertainmentOffStudyPatterns.any { combinedLower.contains(it.lowercase()) }

            if (matchesEntertainment && !matchesIntent) {
                return CardVerdict(
                    cardKey = card.cardKey,
                    shouldBlock = true,
                    category = BlockCategory.OFF_STUDY_INTENT,
                    confidence = 0.86f,
                    reason = "专注模式下偏离目标",
                    source = VerdictSource.LOCAL_RULE,
                    latencyMs = elapsedMs(startNs)
                )
            }

            if (!matchesStudy && !matchesIntent) {
                val intentHint = if (settings.currentIntent.isNotBlank()) {
                    "未匹配「${settings.currentIntent.take(12)}」"
                } else {
                    "专注模式下未见知识相关词"
                }
                return CardVerdict(
                    cardKey = card.cardKey,
                    shouldBlock = true,
                    category = BlockCategory.OFF_STUDY_INTENT,
                    confidence = 0.68f,
                    reason = intentHint,
                    source = VerdictSource.LOCAL_RULE,
                    latencyMs = elapsedMs(startNs)
                )
            }
        }

        return CardVerdict(
            cardKey = card.cardKey,
            shouldBlock = false,
            category = BlockCategory.PASS,
            confidence = 0.70f,
            reason = "未触发低质量或偏离规则",
            source = VerdictSource.LOCAL_RULE,
            latencyMs = elapsedMs(startNs)
        )
    }

    fun parseCustomKeywords(raw: String): List<String> {
        if (raw.isBlank()) return emptyList()
        val cleaned = raw
            .replace("我不想看", ",")
            .replace("不想看", ",")
            .replace("请屏蔽", ",")
            .replace("屏蔽", ",")
            .replace("过滤", ",")
            .replace("不要推", ",")
            .replace("任何", "")
            .replace("相关的", "")
            .replace("相关", "")
            .replace("视频", "")
            .replace("内容", "")
        return cleaned
            .split(',', '，', '、', ';', '；', '\n', '。')
            .map { it.trim().lowercase() }
            .filter { it.length >= 2 }
            .distinct()
    }

    private fun extractMeaningfulTokens(intent: String): List<String> {
        if (intent.isBlank()) return emptyList()
        val stopWords = setOf("专注", "学习", "复习", "只想看", "只看", "一些", "关于", "视频", "课程", "内容", "相关")
        return intent
            .split(',', '，', '、', ' ', ';', '；', '和', '与', '及')
            .map { it.trim().lowercase() }
            .filter { it.length >= 2 && it !in stopWords }
            .distinct()
    }

    private fun elapsedMs(startNs: Long): Long =
        ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)
}

/**
 * 纯 Kotlin 端侧主题归类器：当用户未配置 API 或处于离线环境时，
 * 也能将高质量观看记录自动归入七大知识域并点亮注意力星图。
 */
object LocalTopicClassifier {
    private val domainKeywords: Map<KnowledgeDomain, List<String>> = mapOf(
        KnowledgeDomain.CS_ENGINEERING to listOf(
            "代码", "编程", "算法", "架构", "操作系统", "数据结构", "计算机", "网络",
            "kotlin", "android", "java", "python", "c++", "rust", "linux", "ai",
            "大模型", "llm", "transformer", "数据库", "源码", "开发", "软件", "硬件", "芯片", "408"
        ),
        KnowledgeDomain.SCIENCE_MATH to listOf(
            "数学", "高数", "线代", "线性代数", "微积分", "概率", "统计", "特征值",
            "物理", "化学", "生物", "天文", "量子", "傅里叶", "信号", "方程", "几何", "科普", "科学"
        ),
        KnowledgeDomain.HUMANITIES to listOf(
            "历史", "哲学", "文学", "艺术史", "社会学", "媒介", "思想", "心理学",
            "认知", "康德", "书评", "纪录片", "人文", "伦理", "思辨", "文化"
        ),
        KnowledgeDomain.DESIGN_AESTHETICS to listOf(
            "设计", "ui", "ux", "交互", "排版", "字体", "美学", "色彩", "figma",
            "macos", "建筑", "摄影", "构图", "电影拉片", "视觉", "界面"
        ),
        KnowledgeDomain.ECONOMICS_SOCIETY to listOf(
            "经济", "金融", "宏观", "微观", "商业", "市场", "制度", "周期",
            "政策", "财务", "投资", "社会", "产业", "供应链"
        ),
        KnowledgeDomain.PRODUCTIVITY to listOf(
            "笔记", "知识管理", "卡片盒", "效率", "方法论", "复盘", "写作", "表达",
            "学习法", "英语", "阅读", "时间管理", "思维导图", "ppt", "科研"
        )
    )

    fun classify(title: String, author: String): WatchedVideoInsight {
        val text = "$title $author".lowercase()
        var bestDomain = KnowledgeDomain.LIFE_GROWTH
        var bestScore = 0
        val matchedTags = mutableListOf<String>()

        for ((domain, keywords) in domainKeywords) {
            val hits = keywords.filter { text.contains(it.lowercase()) }
            if (hits.size > bestScore) {
                bestScore = hits.size
                bestDomain = domain
                matchedTags.clear()
                matchedTags.addAll(hits.take(3))
            }
        }

        val topicLabel = when {
            matchedTags.isNotEmpty() -> matchedTags.first().replaceFirstChar { it.titlecase() }
            else -> bestDomain.displayName
        }

        return WatchedVideoInsight(
            domain = bestDomain,
            topicLabel = topicLabel,
            tags = if (matchedTags.isNotEmpty()) matchedTags else listOf(bestDomain.displayName),
            isProductive = bestScore > 0 || title.length >= 6
        )
    }
}
