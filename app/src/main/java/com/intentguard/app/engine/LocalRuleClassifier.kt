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
 * 纯 Kotlin 端侧精细标签与主题归类引擎（80+ 细粒度 Tag 词典 + 页面真实 Tag 优先融合）：
 * - 既用于实时归类 B 站 / 知乎等已守护应用的内容，也能无损对历史 Room 记录做细粒度标签重分类；
 * - 彻底告别「生活」「科技」「其他」这类粗糙宽泛归类，让记忆海真正按真实细分 Tag 组织。
 */
object LocalTopicClassifier {

    data class FineTagRule(
        val tag: String,
        val domain: KnowledgeDomain,
        val keywords: List<String>
    )

    private val genericNoiseTags = setOf(
        "生活", "日常", "其他", "杂谈", "综合", "其他生活", "视频", "教程", "分享", "推荐",
        "热门", "科普", "知识", "科技", "必看", "干货", "合集", "纪录", "记录", "心得",
        "日常记录", "生活记录", "bilibili", "b站", "知乎", "问答", "回答", "专栏", "原创"
    )

    val fineTagRules: List<FineTagRule> = listOf(
        // CS & Engineering
        FineTagRule("操作系统", KnowledgeDomain.CS_ENGINEERING, listOf("操作系统", "虚拟内存", "页表", "死锁", "进程调度", "线程", "系统调用", "文件系统", "inode", "epoll", "io_uring", "零拷贝", "mmap", "mesi", "中断", "信号量")),
        FineTagRule("Linux内核", KnowledgeDomain.CS_ENGINEERING, listOf("linux", "内核", "kernel", "cfs", "systemd", "shell", "bash", "ubuntu", "arch", "docker", "k8s", "kubernetes", "容器")),
        FineTagRule("计算机网络", KnowledgeDomain.CS_ENGINEERING, listOf("计算机网络", "计网", "tcp", "udp", "http", "https", "quic", "dns", "bgp", "tls", "网络协议", "抓包", "wireshark", "socket")),
        FineTagRule("数据结构与算法", KnowledgeDomain.CS_ENGINEERING, listOf("算法", "数据结构", "leetcode", "力扣", "动态规划", "红黑树", "二叉树", "图论", "排序", "刷题", "acm")),
        FineTagRule("大模型与AI", KnowledgeDomain.CS_ENGINEERING, listOf("大模型", "llm", "transformer", "attention", "gpt", "claude", "gemini", "deepseek", "agent", "rag", "kv cache", "flashattention", "提示词", "微调", "lora", "vllm", "ollama", "codex")),
        FineTagRule("深度学习", KnowledgeDomain.CS_ENGINEERING, listOf("深度学习", "神经网络", "pytorch", "tensorflow", "机器学习", "强化学习", "扩散模型", "diffusion", "梯度下降", "反向传播", "cv", "nlp")),
        FineTagRule("Android开发", KnowledgeDomain.CS_ENGINEERING, listOf("android", "kotlin", "compose", "jetpack", "gradle", "apk", "无障碍", "binder", "framework", "flutter")),
        FineTagRule("前端与Web", KnowledgeDomain.CS_ENGINEERING, listOf("前端", "react", "vue", "typescript", "javascript", "css", "html", "nextjs", "tailwind", "webgl", "three.js", "canvas", "浏览器")),
        FineTagRule("后端与架构", KnowledgeDomain.CS_ENGINEERING, listOf("后端", "微服务", "分布式", "高并发", "系统设计", "架构", "消息队列", "kafka", "redis", "nginx", "rpc", "go语言", "golang")),
        FineTagRule("数据库内核", KnowledgeDomain.CS_ENGINEERING, listOf("数据库", "mysql", "postgres", "postgresql", "sqlite", "b+树", "mvcc", "事务", "索引", "sql", "lsm")),
        FineTagRule("Rust与系统编程", KnowledgeDomain.CS_ENGINEERING, listOf("rust", "c++", "cpp", "c语言", "汇编", "编译原理", "编译器", "llvm", "wasm", "内存管理", "csapp")),
        FineTagRule("Python编程", KnowledgeDomain.CS_ENGINEERING, listOf("python", "爬虫", "脚本", "pandas", "fastapi", "django")),
        FineTagRule("开源与工程", KnowledgeDomain.CS_ENGINEERING, listOf("github", "开源", "git", "ci/cd", "源码", "重构", "测试", "程序员", "软件工程", "独立开发")),
        FineTagRule("嵌入式与芯片", KnowledgeDomain.CS_ENGINEERING, listOf("单片机", "stm32", "esp32", "fpga", "树莓派", "arduino", "嵌入式", "电路", "pcb", "risc-v")),

        // Tech & Digital
        FineTagRule("手机评测", KnowledgeDomain.TECH_DIGITAL, listOf("手机", "iphone", "华为", "小米", "荣耀", "oppo", "vivo", "三星", "旗舰机", "影像测评", "续航测试", "鸿蒙", "ios")),
        FineTagRule("显卡与装机", KnowledgeDomain.TECH_DIGITAL, listOf("显卡", "rtx", "gpu", "cpu", "装机", "主板", "机箱", "散热", "水冷", "amd", "intel", "英伟达", "内存条", "固态硬盘")),
        FineTagRule("笔电与平板", KnowledgeDomain.TECH_DIGITAL, listOf("笔记本", "macbook", "thinkpad", "ipad", "平板", "掌机", "steam deck", "mini主机")),
        FineTagRule("键盘与外设", KnowledgeDomain.TECH_DIGITAL, listOf("键盘", "机械键盘", "鼠标", "显示器", "客制化", "外设", "桌搭", "人体工学椅")),
        FineTagRule("耳机与音频", KnowledgeDomain.TECH_DIGITAL, listOf("耳机", "降噪", "hifi", "音箱", "声卡", "麦克风", "airpods", "dac")),
        FineTagRule("摄影器材", KnowledgeDomain.TECH_DIGITAL, listOf("相机", "镜头", "索尼", "富士", "佳能", "尼康", "微单", "胶片", "无人机", "大疆", "运动相机")),
        FineTagRule("NAS与家庭网络", KnowledgeDomain.TECH_DIGITAL, listOf("nas", "路由器", "软路由", "家庭影院", "内网穿透", "群晖", "飞牛", "wifi7", "万兆")),
        FineTagRule("智能汽车", KnowledgeDomain.TECH_DIGITAL, listOf("汽车", "新能源", "智驾", "自动驾驶", "特斯拉", "比亚迪", "小米汽车", "问界", "理想", "试驾", "车评")),

        // Science & Math
        FineTagRule("线性代数", KnowledgeDomain.SCIENCE_MATH, listOf("线性代数", "线代", "特征值", "特征向量", "谱定理", "矩阵", "svd", "pca", "向量空间", "行列式")),
        FineTagRule("高等数学", KnowledgeDomain.SCIENCE_MATH, listOf("高数", "微积分", "导数", "积分", "泰勒", "级数", "微分方程", "实分析", "复变函数")),
        FineTagRule("概率与统计", KnowledgeDomain.SCIENCE_MATH, listOf("概率论", "概率", "统计", "贝叶斯", "马尔可夫", "信息论", "熵", "随机过程")),
        FineTagRule("信号与系统", KnowledgeDomain.SCIENCE_MATH, listOf("傅里叶", "拉普拉斯", "信号与系统", "频域", "滤波", "采样定理", "控制理论", "pid")),
        FineTagRule("理论物理", KnowledgeDomain.SCIENCE_MATH, listOf("量子力学", "相对论", "量子", "热力学", "电磁学", "麦克斯韦", "拉格朗日", "粒子物理", "物理")),
        FineTagRule("几何与拓扑", KnowledgeDomain.SCIENCE_MATH, listOf("拓扑", "群论", "黎曼", "流形", "数论", "几何", "数学证明")),

        // Pop Science
        FineTagRule("天文与宇宙", KnowledgeDomain.POP_SCIENCE, listOf("宇宙", "黑洞", "天文", "星系", "火箭", "航天", "火星", "詹姆斯韦伯", "三体", "引力波")),
        FineTagRule("生命与医学", KnowledgeDomain.POP_SCIENCE, listOf("生物", "基因", "进化", "大脑", "神经科学", "医学", "免疫", "病毒", "细胞", "解剖")),
        FineTagRule("自然与博物", KnowledgeDomain.POP_SCIENCE, listOf("动物", "植物", "昆虫", "海洋", "恐龙", "地质", "火山", "气象", "博物", "自然")),
        FineTagRule("机械与硬核工程", KnowledgeDomain.POP_SCIENCE, listOf("机械", "发动机", "航空", "高铁", "桥梁", "化工", "材料", "制造", "光刻机", "工业", "核聚变")),
        FineTagRule("趣味科学实验", KnowledgeDomain.POP_SCIENCE, listOf("科学实验", "化学实验", "物理实验", "硬核科普", "实验")),

        // Design & Aesthetics
        FineTagRule("交互与UI设计", KnowledgeDomain.DESIGN_AESTHETICS, listOf("ui", "ux", "交互设计", "界面设计", "figma", "设计系统", "动效", "macos", "ios设计", "dieter rams", "产品设计")),
        FineTagRule("平面与字体排版", KnowledgeDomain.DESIGN_AESTHETICS, listOf("排版", "字体", "网格", "平面设计", "海报", "品牌视觉", "配色", "色彩")),
        FineTagRule("摄影与调色", KnowledgeDomain.DESIGN_AESTHETICS, listOf("摄影", "构图", "布光", "调色", "达芬奇", "lightroom", "人像摄影", "风光摄影", "扫街")),
        FineTagRule("视频剪辑与后期", KnowledgeDomain.DESIGN_AESTHETICS, listOf("剪辑", "后期", "pr", "ae", "blender", "c4d", "三维建模", "渲染", "特效", "分镜")),
        FineTagRule("建筑与空间美学", KnowledgeDomain.DESIGN_AESTHETICS, listOf("建筑", "室内设计", "空间设计", "家具设计", "工业设计", "包豪斯", "美学")),
        FineTagRule("绘画与插画", KnowledgeDomain.DESIGN_AESTHETICS, listOf("绘画", "插画", "手绘", "板绘", "素描", "水彩", "原画", "procreate")),

        // Humanities
        FineTagRule("中国历史", KnowledgeDomain.HUMANITIES, listOf("中国史", "秦朝", "汉朝", "唐朝", "宋朝", "明朝", "清朝", "三国", "近代史", "史记", "资治通鉴")),
        FineTagRule("世界历史", KnowledgeDomain.HUMANITIES, listOf("世界史", "罗马", "欧洲史", "二战", "一战", "冷战", "工业革命", "文明史", "考古", "历史")),
        FineTagRule("哲学思辨", KnowledgeDomain.HUMANITIES, listOf("哲学", "康德", "黑格尔", "尼采", "存在主义", "斯多葛", "逻辑学", "形而上学", "伦理", "思想史")),
        FineTagRule("心理学与认知", KnowledgeDomain.HUMANITIES, listOf("心理学", "认知偏差", "行为心理", "依恋", "潜意识", "心理咨询", "情绪", "认知")),
        FineTagRule("文学与书评", KnowledgeDomain.HUMANITIES, listOf("文学", "小说", "书评", "读书", "诗歌", "红楼梦", "鲁迅", "陀思妥耶夫斯基", "科幻", "传记")),
        FineTagRule("媒介与社会观察", KnowledgeDomain.HUMANITIES, listOf("社会学", "媒介", "传播学", "注意力经济", "信息茧房", "互联网文化", "城市化", "法律", "纪录片")),

        // Economics & Career
        FineTagRule("宏观经济", KnowledgeDomain.ECONOMICS_SOCIETY, listOf("宏观经济", "美联储", "利率", "通胀", "汇率", "债务周期", "gdp", "经济周期", "货币政策", "经济学")),
        FineTagRule("商业与行业分析", KnowledgeDomain.ECONOMICS_SOCIETY, listOf("商业", "财报", "护城河", "商业模式", "供应链", "产业链", "创业", "出海", "公司分析")),
        FineTagRule("投资理财", KnowledgeDomain.ECONOMICS_SOCIETY, listOf("投资", "股票", "基金", "etf", "巴菲特", "价值投资", "资产配置", "理财", "金融")),
        FineTagRule("职场与面试", KnowledgeDomain.ECONOMICS_SOCIETY, listOf("面试", "简历", "求职", "秋招", "春招", "职场", "沟通", "晋升", "副业")),

        // Productivity & Learning
        FineTagRule("考研备考", KnowledgeDomain.PRODUCTIVITY, listOf("考研", "408", "肖秀荣", "张宇", "武忠祥", "汤家凤", "政治", "复试", "真题", "上岸")),
        FineTagRule("外语学习", KnowledgeDomain.PRODUCTIVITY, listOf("英语", "雅思", "托福", "四六级", "口语", "听力", "背单词", "日语", "外语", "精读")),
        FineTagRule("知识管理与笔记", KnowledgeDomain.PRODUCTIVITY, listOf("obsidian", "notion", "卡片盒", "zettelkasten", "知识管理", "笔记", "双链", "记忆法", "费曼学习法")),
        FineTagRule("效率与写作表达", KnowledgeDomain.PRODUCTIVITY, listOf("效率", "时间管理", "复盘", "写作", "表达", "演讲", "逻辑表达", "学习方法", "论文写作", "科研", "ppt")),

        // ACG & Media
        FineTagRule("单机与主机游戏", KnowledgeDomain.ACG_ENTERTAINMENT, listOf("单机", "steam", "黑神话", "艾尔登法环", "塞尔达", "任天堂", "ps5", "魂系", "独立游戏", "剧情向", "速通", "游戏设计")),
        FineTagRule("网游与手游攻略", KnowledgeDomain.ACG_ENTERTAINMENT, listOf("原神", "星穹铁道", "明日方舟", "王者荣耀", "英雄联盟", "lol", "瓦罗兰特", "csgo", "cs2", "攻略", "上分", "实况")),
        FineTagRule("番剧与动画", KnowledgeDomain.ACG_ENTERTAINMENT, listOf("番剧", "动漫", "新番", "动画", "二次元", "作画", "手办", "漫画", "国创", "漫评")),
        FineTagRule("电影与剧集拉片", KnowledgeDomain.ACG_ENTERTAINMENT, listOf("电影", "影评", "拉片", "美剧", "日剧", "英剧", "韩剧", "导演", "剧本", "影视解说")),
        FineTagRule("音乐与乐器演奏", KnowledgeDomain.ACG_ENTERTAINMENT, listOf("音乐", "吉他", "钢琴", "指弹", "编曲", "乐理", "翻唱", "演奏", "爵士", "古典音乐", "现场live")),
        FineTagRule("轻松娱乐与鬼畜", KnowledgeDomain.ACG_ENTERTAINMENT, listOf("鬼畜", "搞笑", "脱口秀", "播客", "相声", "虚拟主播", "vtb")),

        // Food & Travel
        FineTagRule("家常烹饪", KnowledgeDomain.FOOD_TRAVEL, listOf("做饭", "烹饪", "家常菜", "食谱", "炒菜", "炖肉", "面条", "拉面", "料理", "下厨")),
        FineTagRule("烘焙与甜点", KnowledgeDomain.FOOD_TRAVEL, listOf("烘焙", "蛋糕", "面包", "甜点", "披萨", "曲奇", "烤箱")),
        FineTagRule("咖啡与茶饮", KnowledgeDomain.FOOD_TRAVEL, listOf("咖啡", "手冲", "意式", "拿铁", "奶茶", "茶道", "精酿", "调酒")),
        FineTagRule("美食探店", KnowledgeDomain.FOOD_TRAVEL, listOf("探店", "夜市", "街头美食", "火锅", "烧烤", "日料", "地方美食", "美食")),
        FineTagRule("户外徒步与露营", KnowledgeDomain.FOOD_TRAVEL, listOf("徒步", "登山", "露营", "野营", "川西", "新疆", "西藏", "自驾游", "自驾", "户外")),
        FineTagRule("城市漫游与旅行", KnowledgeDomain.FOOD_TRAVEL, listOf("旅行", "旅游", "游记", "日本", "欧洲", "攻略", "citywalk", "酒店", "风景", "航拍")),

        // Fitness & Health
        FineTagRule("力量训练与增肌", KnowledgeDomain.FITNESS_HEALTH, listOf("健身", "增肌", "深蹲", "卧推", "硬拉", "引体向上", "力量训练", "哑铃", "核心训练")),
        FineTagRule("跑步与有氧减脂", KnowledgeDomain.FITNESS_HEALTH, listOf("跑步", "马拉松", "减脂", "有氧", "跳绳", "骑行", "游泳", "燃脂")),
        FineTagRule("体态拉伸与康复", KnowledgeDomain.FITNESS_HEALTH, listOf("拉伸", "瑜伽", "体态", "肩颈", "腰椎", "康复", "护眼", "睡眠", "作息", "营养饮食")),
        FineTagRule("球类运动", KnowledgeDomain.FITNESS_HEALTH, listOf("篮球", "nba", "足球", "羽毛球", "乒乓球", "网球", "排球", "台球")),

        // Daily Life
        FineTagRule("萌宠日常", KnowledgeDomain.LIFE_GROWTH, listOf("猫", "猫咪", "小猫", "狗", "小狗", "宠物", "萌宠", "铲屎官")),
        FineTagRule("家居与极简收纳", KnowledgeDomain.LIFE_GROWTH, listOf("家居", "收纳", "整理", "极简", "租房改造", "装修", "断舍离", "好物")),
        FineTagRule("穿搭与个人风格", KnowledgeDomain.LIFE_GROWTH, listOf("穿搭", "服装", "球鞋", "护肤", "造型", "理发")),
        FineTagRule("成长随笔与Vlog", KnowledgeDomain.LIFE_GROWTH, listOf("vlog", "自律", "成长", "独居", "日记", "随笔", "极简生活", "习惯"))
    )

    private val bracketTagRegex = Regex("[【\\[#《]([^】\\]#》\\s]{2,12})[】\\]》]?")
    private val hashTagRegex = Regex("#([^#\\s，。！？、,.;:]{2,12})")

    fun parseTagsJson(rawTagsJson: String?): List<String> {
        if (rawTagsJson.isNullOrBlank()) return emptyList()
        val inner = rawTagsJson.trim().removePrefix("[").removeSuffix("]")
        if (inner.isBlank()) return emptyList()
        return inner.split(',')
            .map { cleanTag(it.trim().trim('"', '\'')) }
            .filter { isUsefulTag(it) }
            .distinct()
    }

    fun cleanTag(raw: String): String {
        return raw.trim()
            .removePrefix("#")
            .removeSuffix("#")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(14)
    }

    fun isUsefulTag(tag: String): Boolean {
        if (tag.length < 2 || tag.length > 14) return false
        val low = tag.lowercase()
        if (low in genericNoiseTags) return false
        if (Regex("^\\d+[.\\d]*[万亿]?$").matches(tag)) return false
        if (Regex("^\\d{1,2}:\\d{2}$").matches(tag)) return false
        return true
    }

    /**
     * 综合「页面真实提取 Tag + 历史保存 tagsJson + 标题/作者细粒度词典命中 + 标题括号/话题标签」生成精准 Tag 列表。
     */
    fun extractFineTags(
        title: String,
        author: String = "",
        topicLabel: String = "",
        rawTagsJson: String = "[]",
        pageTags: List<String> = emptyList()
    ): List<String> {
        val out = LinkedHashSet<String>()

        // 1. Real tags captured directly from Bilibili/Zhihu detail page have top priority!
        for (raw in pageTags) {
            val cleaned = cleanTag(raw)
            if (isUsefulTag(cleaned)) out.add(cleaned)
            if (out.size >= 5) break
        }

        // 2. Stored structured tags (from LLM or previous capture)
        for (stored in parseTagsJson(rawTagsJson)) {
            if (isUsefulTag(stored)) out.add(stored)
            if (out.size >= 6) break
        }

        // 3. Fine-grained 80+ taxonomy rule matches (ranked by keyword hit count & length)
        val combined = "$title $topicLabel $author ${pageTags.joinToString(" ")}".lowercase()
        val scoredRules = fineTagRules.mapNotNull { rule ->
            val hits = rule.keywords.filter { combined.contains(it.lowercase()) }
            if (hits.isEmpty()) null else Triple(rule, hits.size, hits.maxOf { it.length })
        }.sortedWith(compareByDescending<Triple<FineTagRule, Int, Int>> { it.second }.thenByDescending { it.third })

        for ((rule, _, _) in scoredRules) {
            out.add(rule.tag)
            if (out.size >= 6) break
        }

        // 4. Explicit #hashtags and 【bracket】 tags inside title
        for (m in hashTagRegex.findAll(title)) {
            val t = cleanTag(m.groupValues[1])
            if (isUsefulTag(t)) out.add(t)
        }
        for (m in bracketTagRegex.findAll(title)) {
            val t = cleanTag(m.groupValues[1])
            if (isUsefulTag(t) && t.length <= 10) out.add(t)
        }

        // 5. Stored topicLabel if specific
        val cleanedTopic = cleanTag(topicLabel)
        if (isUsefulTag(cleanedTopic)) {
            out.add(cleanedTopic)
        }

        return out.take(6).toList()
    }

    /**
     * 对历史数据库记录无损细分领域：结合标题、标签与 80+ 细粒度词典自动归入最精准的 12 个知识域之一。
     */
    fun resolveDomain(
        rawDomain: String?,
        title: String,
        topicLabel: String = "",
        author: String = "",
        rawTagsJson: String = "[]"
    ): KnowledgeDomain {
        val parsed = KnowledgeDomain.fromRaw(rawDomain)
        val text = "$title $topicLabel $author ${parseTagsJson(rawTagsJson).joinToString(" ")}".lowercase()

        var bestDomain: KnowledgeDomain? = null
        var bestScore = 0
        for (rule in fineTagRules) {
            val hits = rule.keywords.count { text.contains(it.lowercase()) }
            if (hits > bestScore) {
                bestScore = hits
                bestDomain = rule.domain
            }
        }
        if (parsed != KnowledgeDomain.LIFE_GROWTH) {
            return parsed
        }
        return bestDomain ?: KnowledgeDomain.LIFE_GROWTH
    }

    /**
     * 优先基于真实 Tag / 80+ 细分词典决定该条目的主标签（Primary Tag），绝不落入宽泛的「生活 / 日常 / 其他」。
     */
    fun refineSubTopic(
        rawTopic: String,
        title: String,
        author: String,
        resolvedDomain: KnowledgeDomain,
        rawTagsJson: String = "[]",
        pageTags: List<String> = emptyList()
    ): String {
        val cleanedTopic = cleanTag(rawTopic)
        val fineTags = extractFineTags(
            title = title,
            author = author,
            topicLabel = rawTopic,
            rawTagsJson = rawTagsJson,
            pageTags = pageTags
        )

        // If rawTopic is already a specific non-generic tag (not just the coarse domain name), prefer it or the matched fine taxonomy tag
        val isCoarse = cleanedTopic.isBlank() ||
            cleanedTopic.lowercase() in genericNoiseTags ||
            KnowledgeDomain.entries.any { it.displayName == cleanedTopic }

        if (!isCoarse) {
            return cleanedTopic
        }

        // First pick any real pageTag or taxonomy rule tag!
        val bestTag = fineTags.firstOrNull { tag ->
            KnowledgeDomain.entries.none { it.displayName == tag }
        } ?: fineTags.firstOrNull()

        return bestTag ?: resolvedDomain.displayName
    }

    fun classify(
        title: String,
        author: String,
        pageTags: List<String> = emptyList()
    ): WatchedVideoInsight {
        val combined = "$title $author ${pageTags.joinToString(" ")}".lowercase()
        val domainScores = LinkedHashMap<KnowledgeDomain, Int>()
        val matchedRules = mutableListOf<Pair<FineTagRule, Int>>()

        for (rule in fineTagRules) {
            val hits = rule.keywords.count { combined.contains(it.lowercase()) }
            if (hits > 0) {
                matchedRules.add(rule to hits)
                domainScores[rule.domain] = (domainScores[rule.domain] ?: 0) + hits
            }
        }

        val bestDomain = domainScores.maxByOrNull { it.value }?.key ?: KnowledgeDomain.LIFE_GROWTH
        val fineTags = extractFineTags(
            title = title,
            author = author,
            pageTags = pageTags
        )
        val primaryTag = matchedRules
            .sortedByDescending { it.second }
            .firstOrNull { it.first.domain == bestDomain }?.first?.tag
            ?: fineTags.firstOrNull()
            ?: bestDomain.displayName

        val finalTags = LinkedHashSet<String>().apply {
            add(primaryTag)
            addAll(fineTags)
        }.take(6).toList()

        return WatchedVideoInsight(
            domain = bestDomain,
            topicLabel = primaryTag,
            tags = finalTags.ifEmpty { listOf(bestDomain.displayName) },
            isProductive = matchedRules.isNotEmpty() || pageTags.isNotEmpty() || title.length >= 6
        )
    }
}
