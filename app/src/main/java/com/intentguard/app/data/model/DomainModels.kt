package com.intentguard.app.data.model

import kotlinx.serialization.Serializable

@Serializable
data class FocusModeProfile(
    val id: String,
    val name: String,
    val description: String,
    val allowKeywords: String = "",
    val strictExclusive: Boolean = false,
    val isBuiltIn: Boolean = false
)

object BuiltInModes {
    const val ID_STANDARD = "mode_standard"
    const val ID_CS_STUDY = "mode_cs_study"
    const val ID_EXAM_STUDY = "mode_exam_study"

    val defaults: List<FocusModeProfile> = listOf(
        FocusModeProfile(
            id = ID_STANDARD,
            name = "常规",
            description = "保留正常兴趣内容，仅过滤对立、焦虑、猎奇标题与低质搬运",
            allowKeywords = "",
            strictExclusive = false,
            isBuiltIn = true
        ),
        FocusModeProfile(
            id = ID_CS_STUDY,
            name = "学计算机",
            description = "仅放行编程、算法、系统、网络、AI 原理与硬件相关内容，屏蔽其余无关视频",
            allowKeywords = "计算机,编程,算法,数据结构,操作系统,计网,网络,数据库,编译,Linux,C++,Java,Kotlin,Python,Rust,Android,前端,后端,架构,源码,AI,大模型,深度学习,机器学习,芯片,硬件,408",
            strictExclusive = true,
            isBuiltIn = false
        ),
        FocusModeProfile(
            id = ID_EXAM_STUDY,
            name = "考研备考",
            description = "仅放行考研数学、英语、政治、专业课与真题讲解，屏蔽其余无关视频",
            allowKeywords = "考研,高数,线代,概率论,数学,英语,政治,肖秀荣,张宇,武忠祥,汤家凤,408,专业课,真题,复试,学习方法",
            strictExclusive = true,
            isBuiltIn = false
        )
    )
}

enum class SupportedApp(
    val displayName: String,
    val shortLabel: String,
    val packages: Set<String>,
    val primaryPackage: String,
    val contentUnitLabel: String
) {
    BILIBILI(
        displayName = "哔哩哔哩",
        shortLabel = "B 站",
        packages = setOf(
            "tv.danmaku.bili",
            "com.bilibili.app.in",
            "tv.danmaku.bilibilihd",
            "com.bilibili.app.blue"
        ),
        primaryPackage = "tv.danmaku.bili",
        contentUnitLabel = "视频"
    ),
    ZHIHU(
        displayName = "知乎",
        shortLabel = "知乎",
        packages = setOf(
            "com.zhihu.android",
            "com.zhihu.android.lite"
        ),
        primaryPackage = "com.zhihu.android",
        contentUnitLabel = "问答"
    );

    fun matchesPackage(pkg: String?): Boolean {
        if (pkg.isNullOrBlank()) return false
        if (pkg in packages) return true
        return when (this) {
            BILIBILI -> pkg.contains("bilibili", ignoreCase = true) || pkg.contains("danmaku.bili", ignoreCase = true)
            ZHIHU -> pkg.contains("zhihu", ignoreCase = true)
        }
    }

    companion object {
        val defaultEnabled: Set<SupportedApp> = setOf(BILIBILI, ZHIHU)

        fun fromPackage(pkg: String?): SupportedApp? {
            if (pkg.isNullOrBlank()) return null
            return entries.firstOrNull { it.matchesPackage(pkg) }
        }

        fun fromRaw(raw: String?): SupportedApp? {
            if (raw.isNullOrBlank()) return null
            return entries.firstOrNull {
                it.name.equals(raw.trim(), ignoreCase = true) ||
                    it.displayName == raw.trim() ||
                    it.shortLabel == raw.trim()
            }
        }
    }
}

object DefaultPrompts {
    val BASE_SYSTEM_PROMPT: String = """
你是「净流」的跨应用屏幕信息流过滤判定引擎，适配哔哩哔哩视频、知乎问答与专栏等内容卡片。核心原则是「宁缺毋滥、精准识别真正的内容噪声、绝不误伤优质内容与正常表达」。

重要防误伤守则（必须严格遵守）：
1. 严禁仅凭感叹号（! / ！）、问号或激动语气就判定为猎奇标题党。例如「突破世界纪录！」「历时三年终于造出来了！」「开源发布！」或知乎正常提问「如何评价某某新技术？」属于正常表达，必须放行。
2. 只有当标题刻意隐瞒核心信息、信息密度极低、靠惊悚/低俗/荒诞噱头骗点击（如「千万别看，细思极恐」「居然干出这种事，看完沉默了」）时，才判为 CLICKBAIT_SENSATIONAL。
3. 只有主动挑动群体对立、男女/地域/饭圈引战、宣泄仇恨时，才判为 EMOTIONAL_POLARIZATION；客观温和的社会讨论应放行。
4. 只有刻意夸大危机制造恐慌收割流量时，才判为 ANXIETY_MONGERING；客观分析行业趋势或实用建议应放行。
5. 当处于「严格排他模式」（如「学计算机」）时，必须优先以该模式的目标范围为准：与该目标领域无关的内容（哪怕质量不错）应判为 block=true，category="OFF_STUDY_INTENT"。
""".trimIndent()
}

enum class BlockCategory(
    val displayName: String,
    val description: String,
    val dotColorHex: Long,
    val tintColorHex: Long,
    val isUserToggleable: Boolean = true
) {
    EMOTIONAL_POLARIZATION(
        displayName = "情绪对立",
        description = "群体对立、互撕与引战",
        dotColorHex = 0xFFB44C4C,
        tintColorHex = 0x12B44C4C
    ),
    ANXIETY_MONGERING(
        displayName = "焦虑贩卖",
        description = "制造恐慌、年龄与内卷焦虑",
        dotColorHex = 0xFFB46B1E,
        tintColorHex = 0x12B46B1E
    ),
    CLICKBAIT_SENSATIONAL(
        displayName = "猎奇标题",
        description = "空洞噱头与惊悚骗点击",
        dotColorHex = 0xFF6E5C8E,
        tintColorHex = 0x126E5C8E
    ),
    LOW_EFFORT_SLOP(
        displayName = "低质搬运",
        description = "洗稿拼凑与流水线视频",
        dotColorHex = 0xFF6B7280,
        tintColorHex = 0x126B7280
    ),
    OFF_STUDY_INTENT(
        displayName = "偏离模式",
        description = "与当前专注模式无关的内容",
        dotColorHex = 0xFF007AFF,
        tintColorHex = 0x12007AFF,
        isUserToggleable = false
    ),
    CUSTOM_RULE(
        displayName = "自定义屏蔽",
        description = "命中你设定的屏蔽词",
        dotColorHex = 0xFF52525B,
        tintColorHex = 0x1252525B,
        isUserToggleable = false
    ),
    PASS(
        displayName = "放行",
        description = "符合当前偏好",
        dotColorHex = 0xFF34C759,
        tintColorHex = 0x1234C759,
        isUserToggleable = false
    );

    companion object {
        fun fromRaw(raw: String?): BlockCategory {
            if (raw.isNullOrBlank()) return LOW_EFFORT_SLOP
            return entries.firstOrNull {
                it.name.equals(raw.trim(), ignoreCase = true) ||
                    it.displayName == raw.trim()
            } ?: LOW_EFFORT_SLOP
        }
    }
}

enum class VerdictSource(val displayLabel: String, val shortLabel: String) {
    USER_CALIBRATION("用户纠偏规则", "纠偏"),
    CACHE("本地判定缓存", "缓存"),
    LOCAL_RULE("本地快筛规则", "本地规则"),
    LLM_API("大模型精判", "LLM");

    companion object {
        fun fromRaw(raw: String?): VerdictSource =
            entries.firstOrNull { it.name == raw } ?: LOCAL_RULE
    }
}

enum class BlurIntensity(
    val displayName: String,
    val blurRadiusPx: Int,
    val overlayAlphaWithBlur: Float,
    val overlayAlphaFallback: Float,
    val composeBlurDp: Int
) {
    SOFT("柔和", 34, 0.91f, 0.93f, 16),
    STANDARD("标准", 56, 0.955f, 0.965f, 24),
    DEEP("深度", 82, 0.985f, 0.99f, 34);

    companion object {
        fun fromRaw(raw: String?): BlurIntensity =
            entries.firstOrNull { it.name == raw } ?: STANDARD
    }
}

enum class ApiProviderPreset(
    val displayName: String,
    val defaultBaseUrl: String,
    val defaultModel: String,
    val hint: String
) {
    DEEPSEEK(
        displayName = "DeepSeek",
        defaultBaseUrl = "https://api.deepseek.com/v1",
        defaultModel = "deepseek-chat",
        hint = "性价比高，中文语义判断准确"
    ),
    QWEN(
        displayName = "通义千问",
        defaultBaseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1",
        defaultModel = "qwen-turbo",
        hint = "国内直连速度快，适合实时卡片精判"
    ),
    DOUBAO(
        displayName = "豆包",
        defaultBaseUrl = "https://ark.cn-beijing.volces.com/api/v3",
        defaultModel = "doubao-1-5-lite-32k-250115",
        hint = "低延迟，注意填写你的接入点 Model ID"
    ),
    OPENAI(
        displayName = "OpenAI",
        defaultBaseUrl = "https://api.openai.com/v1",
        defaultModel = "gpt-4o-mini",
        hint = "结构化 JSON 输出稳定"
    ),
    GEMINI(
        displayName = "Gemini",
        defaultBaseUrl = "https://generativelanguage.googleapis.com/v1beta/openai",
        defaultModel = "gemini-2.5-flash",
        hint = "OpenAI 兼容端点，响应敏捷"
    ),
    CUSTOM(
        displayName = "自定义",
        defaultBaseUrl = "",
        defaultModel = "",
        hint = "支持任意 OpenAI 兼容接口（含本地 Ollama / vLLM）"
    );

    companion object {
        fun fromRaw(raw: String?): ApiProviderPreset =
            entries.firstOrNull { it.name == raw } ?: DEEPSEEK
    }
}

enum class KnowledgeDomain(
    val displayName: String,
    val colorHex: Long,
    val softBgHex: Long,
    val anchorAngleDeg: Float
) {
    CS_ENGINEERING("计算机", 0xFF007AFF, 0x14007AFF, -90f),
    SCIENCE_MATH("数理", 0xFF0D9488, 0x140D9488, -60f),
    TECH_DIGITAL("数码", 0xFF2563EB, 0x142563EB, -30f),
    POP_SCIENCE("科普", 0xFF0284C7, 0x140284C7, 0f),
    DESIGN_AESTHETICS("设计", 0xFF5856D6, 0x145856D6, 30f),
    HUMANITIES("人文", 0xFFD97706, 0x14D97706, 60f),
    ECONOMICS_SOCIETY("经济", 0xFFBE5A6E, 0x14BE5A6E, 90f),
    PRODUCTIVITY("方法", 0xFF2E8555, 0x142E8555, 120f),
    ACG_ENTERTAINMENT("影音", 0xFF7C3AED, 0x147C3AED, 150f),
    FOOD_TRAVEL("食旅", 0xFFEA580C, 0x14EA580C, 180f),
    FITNESS_HEALTH("健康", 0xFF16A34A, 0x1416A34A, 210f),
    LIFE_GROWTH("日常", 0xFF64748B, 0x1464748B, 240f);

    companion object {
        fun fromRaw(raw: String?): KnowledgeDomain {
            if (raw.isNullOrBlank()) return LIFE_GROWTH
            val cleaned = raw.trim()
            if (cleaned == "生活") return LIFE_GROWTH
            return entries.firstOrNull {
                it.name.equals(cleaned, ignoreCase = true) ||
                    it.displayName == cleaned
            } ?: LIFE_GROWTH
        }
    }
}

enum class GuardEventAction(val displayLabel: String) {
    BLOCKED_SKIPPED("已遮挡"),
    UNVEILED_HOLD("长按解锁"),
    CALIBRATED_FALSE_POSITIVE("误判放行"),
    CALIBRATED_CONFIRMED("确认精准"),
    PASSED("正常放行")
}

@Serializable
data class CardSnapshot(
    val cardKey: String,
    val title: String,
    val author: String = "",
    val metaText: String = "",
    val boundsLeft: Int = 0,
    val boundsTop: Int = 0,
    val boundsRight: Int = 0,
    val boundsBottom: Int = 0
) {
    val width: Int get() = (boundsRight - boundsLeft).coerceAtLeast(0)
    val height: Int get() = (boundsBottom - boundsTop).coerceAtLeast(0)
}

data class CardVerdict(
    val cardKey: String,
    val shouldBlock: Boolean,
    val category: BlockCategory,
    val confidence: Float,
    val reason: String,
    val source: VerdictSource,
    val latencyMs: Long
)

data class WatchedVideoInsight(
    val domain: KnowledgeDomain,
    val topicLabel: String,
    val tags: List<String>,
    val isProductive: Boolean
)

data class ConnectionTestResult(
    val success: Boolean,
    val latencyMs: Long,
    val modelEcho: String = "",
    val message: String
)

@Serializable
data class ManualEdgeOverride(
    val fromKey: String,
    val toKey: String,
    val removed: Boolean = false
) {
    fun matches(a: String, b: String): Boolean =
        (fromKey == a && toKey == b) || (fromKey == b && toKey == a)
}

data class GuardSettings(
    val guardEnabled: Boolean = true,
    val pausedUntilEpochMs: Long = 0L,
    val studyMode: Boolean = false,
    val activeModeId: String = BuiltInModes.ID_STANDARD,
    val modes: List<FocusModeProfile> = BuiltInModes.defaults,
    val currentIntent: String = "",
    val enabledCategories: Set<BlockCategory> = setOf(
        BlockCategory.EMOTIONAL_POLARIZATION,
        BlockCategory.ANXIETY_MONGERING,
        BlockCategory.CLICKBAIT_SENSATIONAL,
        BlockCategory.LOW_EFFORT_SLOP
    ),
    val enabledApps: Set<SupportedApp> = SupportedApp.defaultEnabled,
    val customRulesText: String = "",
    val customSystemPrompt: String = "",
    val blurIntensity: BlurIntensity = BlurIntensity.STANDARD,
    val holdToUnveilMs: Long = 1200L,
    val hapticsEnabled: Boolean = true,
    val floatingPillEnabled: Boolean = true,
    val autoExitBlockedVideo: Boolean = true,
    val gentleDriftReminderEnabled: Boolean = true,
    val minWatchRecordSeconds: Int = 10,
    val apiPreset: ApiProviderPreset = ApiProviderPreset.DEEPSEEK,
    val apiBaseUrl: String = ApiProviderPreset.DEEPSEEK.defaultBaseUrl,
    val apiKey: String = "",
    val apiModel: String = ApiProviderPreset.DEEPSEEK.defaultModel,
    val showDemoConstellation: Boolean = true,
    val showBlockedOrbitDust: Boolean = true,
    val debugModeEnabled: Boolean = false,
    val pillYFraction: Float = 0.28f,
    val pillOnRight: Boolean = true,
    val manualEdgeOverrides: List<ManualEdgeOverride> = emptyList()
) {
    val hasValidApiConfig: Boolean
        get() = apiKey.isNotBlank() && apiBaseUrl.isNotBlank() && apiModel.isNotBlank()

    val activeMode: FocusModeProfile
        get() = modes.firstOrNull { it.id == activeModeId }
            ?: modes.firstOrNull()
            ?: BuiltInModes.defaults.first()

    val isStrictModeActive: Boolean
        get() = studyMode || activeMode.strictExclusive

    val effectiveBasePrompt: String
        get() = customSystemPrompt.trim().ifBlank { DefaultPrompts.BASE_SYSTEM_PROMPT }

    fun isCurrentlyPaused(nowMs: Long = System.currentTimeMillis()): Boolean {
        return !guardEnabled || pausedUntilEpochMs > nowMs
    }

    fun policyFingerprint(): String {
        val cats = enabledCategories.map { it.name }.sorted().joinToString(",")
        val modeSig = "${activeMode.id}:${activeMode.strictExclusive}:${activeMode.description.hashCode()}:${activeMode.allowKeywords.hashCode()}"
        val promptHash = effectiveBasePrompt.hashCode()
        return "sm=$studyMode|md=$modeSig|in=${currentIntent.trim().lowercase()}|cat=$cats|cr=${customRulesText.trim().lowercase()}|pr=$promptHash|api=${hasValidApiConfig}|m=${apiModel.trim()}"
    }
}

object IntentPresets {
    val quickIntents = listOf(
        "专业课" to "操作系统、数据结构、计算机网络与高数",
        "技术科普" to "编程架构、AI 原理、硬件工程",
        "人文纪录片" to "历史、哲学、文学与纪录片",
        "清净浏览" to "过滤对立、焦虑与低密度标题"
    )
}
