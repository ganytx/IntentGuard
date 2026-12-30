package com.intentguard.app.service

import com.intentguard.app.data.model.CardSnapshot
import kotlin.math.abs

/**
 * 纯 Kotlin 无障碍节点抽象快照，与 Android AccessibilityNodeInfo 解耦。
 */
data class NodeRect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2
}

interface UiNodeSnapshot {
    val className: String
    val viewId: String
    val text: String
    val contentDescription: String
    val bounds: NodeRect
    val isClickable: Boolean
    val isScrollable: Boolean
    val children: List<UiNodeSnapshot>
    val rawRef: Any? get() = null
}

enum class BilibiliScene(val label: String) {
    FEED("首页推荐"),
    VIDEO_PLAYER("播放页"),
    OTHER("其他页面")
}

data class PlayingVideoInfo(
    val title: String,
    val author: String
)

data class ExtractedCardNode(
    val snapshot: CardSnapshot,
    val rawNodeRef: Any?
)

data class FeedExtractionResult(
    val items: List<ExtractedCardNode>,
    val viewportClipTop: Int,
    val viewportClipBottom: Int,
    val feedContainerRef: Any?,
    val feedContainerBounds: NodeRect? = null
)

object BilibiliNodeParser {

    val TARGET_PACKAGES: Set<String> = setOf(
        "tv.danmaku.bili",
        "com.bilibili.app.in",
        "tv.danmaku.bilibilihd",
        "com.bilibili.app.blue"
    )

    private val durationRegex = Regex("^\\d{1,2}:\\d{2}(?::\\d{2})?$")
    private val countRegex = Regex("^[\\d.]+[万亿]?\\s*(观看|播放|弹幕|赞|点赞|投币|收藏|评论|粉丝)?$")
    private val pureUiNoise = setOf(
        "首页", "动态", "会员购", "我的", "推荐", "热门", "追番", "影视", "直播",
        "更多", "不感兴趣", "稍后再看", "点赞", "投币", "收藏", "转发", "评论",
        "关注", "已关注", "发送", "弹幕", "全屏", "返回", "搜索", "分享", "简介",
        "动画", "番剧", "国创", "音乐", "舞蹈", "游戏", "知识", "科技", "运动",
        "汽车", "生活", "美食", "动物圈", "鬼畜", "时尚", "娱乐", "竖屏", "新发布",
        "全部", "综合", "筛选", "发布", "消息", "历史", "缓存", "设置"
    )

    fun isTargetPackage(pkg: String?): Boolean {
        if (pkg.isNullOrBlank()) return false
        return pkg in TARGET_PACKAGES ||
            pkg.contains("bilibili", ignoreCase = true) ||
            pkg.contains("danmaku.bili", ignoreCase = true)
    }

    fun detectScene(
        root: UiNodeSnapshot,
        activityClassName: String,
        screenWidth: Int = 1080,
        screenHeight: Int = 2400
    ): BilibiliScene {
        val cls = activityClassName.lowercase()
        if (cls.contains("videodetail") || cls.contains("unitedvideodetail") || cls.contains("playeractivity")) {
            return BilibiliScene.VIDEO_PLAYER
        }
        if (cls.contains("setting") || cls.contains("login")) {
            return BilibiliScene.OTHER
        }

        val allIds = mutableListOf<String>()
        collectViewIds(root, allIds, limit = 260)
        val hasDetailMarker = allIds.any {
            it.contains("detail_title") ||
                it.contains("fav_layout") ||
                it.contains("coin_layout") ||
                it.contains("desc_tv") ||
                it.contains("video_info_title") ||
                it.contains("comment_list") ||
                it.contains("reply_list") ||
                it.contains("comment_recycler")
        }
        val hasPlayerMarker = allIds.any {
            it.contains("player_container") ||
                it.contains("video_player") ||
                it.contains("danmaku_view") ||
                it.contains("play_pause") ||
                it.contains("story_video") ||
                it.contains("story_player")
        }
        if ((hasDetailMarker && hasPlayerMarker) || allIds.any { it.contains("comment_input") || it.contains("comment_edit") || it.contains("reply_input") }) {
            return BilibiliScene.VIDEO_PLAYER
        }

        // Strict comment/player text detection so Bilibili comment sections & drawers are NEVER mistaken for home feed!
        val screenTexts = mutableListOf<String>()
        collectTexts(root, screenTexts, limit = 240)
        val hasCommentOrPlayerInput = screenTexts.any { raw ->
            val t = raw.trim()
            t.contains("发条友善的评论") ||
                t.contains("友善的评论") ||
                t.contains("点我发弹幕") ||
                t.contains("弹幕礼仪") ||
                t.contains("发一条友善的评论") ||
                t.startsWith("回复 @") ||
                Regex("^共\\d+条回复$").matches(t)
        }
        val hasCommentSortBar = screenTexts.any { it.trim() == "按热度" || it.trim() == "最热" } &&
            screenTexts.any { it.trim() == "按时间" || it.trim() == "最新" || it.trim() == "相关评论" || it.trim() == "热门评论" }
        if (hasCommentOrPlayerInput || hasCommentSortBar) {
            return BilibiliScene.VIDEO_PLAYER
        }

        // Verify home nav chrome (supports both 首页/关注/会员购/我的 and 首页/动态/我的 plus 推荐/热门 tabs)
        val hasBottomHomeTabs = listOf("首页", "关注", "动态", "会员购", "我的", "推荐", "热门").count { tab ->
            screenTexts.any { it.trim() == tab }
        } >= 2

        if (findFeedScrollContainer(root, screenWidth, screenHeight) != null) {
            if (hasBottomHomeTabs) return BilibiliScene.FEED
            // Allow feed if 2-column video grid exists (supports unit tests & tablet / search 2-col feed)
            val quickTwoCol = extractFeedCards(root, screenWidth, screenHeight, density = 3.0f)
                .count { it.width < screenWidth * 0.60f }
            if (quickTwoCol >= 2) return BilibiliScene.FEED
            return BilibiliScene.OTHER
        }

        val quickCards = extractFeedCards(root, screenWidth, screenHeight, density = 3.0f)
        if (quickCards.size >= 2 && (hasBottomHomeTabs || quickCards.any { it.width < screenWidth * 0.60f })) {
            return BilibiliScene.FEED
        }

        return if (cls.contains("mainactivity") && hasBottomHomeTabs) BilibiliScene.FEED else BilibiliScene.OTHER
    }

    fun extractFeedCards(
        root: UiNodeSnapshot,
        screenWidth: Int,
        screenHeight: Int,
        density: Float = 2.75f
    ): List<CardSnapshot> = extractFeedWithNodes(root, screenWidth, screenHeight, density).items.map { it.snapshot }

    /**
     * 关键修复（v2.4）：
     * 只有「真正包含有效视频标题（parseCardTexts != null）」的节点才会被认定为叶子卡片！
     * 彻底杜绝 B 站卡片内部的封面子容器（仅含播放量/时长、不含标题）截胡匹配，
     * 确保屏幕内所有双列/单列视频卡片的完整标题都能准确提取并送给 LLM。
     */
    fun extractFeedWithNodes(
        root: UiNodeSnapshot,
        screenWidth: Int,
        screenHeight: Int,
        density: Float = 2.75f
    ): FeedExtractionResult {
        if (screenWidth <= 0 || screenHeight <= 0) {
            return FeedExtractionResult(emptyList(), 0, screenHeight, null)
        }

        val feedContainer = findFeedScrollContainer(root, screenWidth, screenHeight)
        val (chromeTop, chromeBottom) = findHomeChromeBounds(root, screenWidth, screenHeight, density)

        val clipTop = maxOf(feedContainer?.bounds?.top ?: 0, chromeTop)
        val clipBottom = minOf(feedContainer?.bounds?.bottom ?: screenHeight, chromeBottom)
            .coerceAtLeast(clipTop + (120f * density).toInt())

        val twoColCandidates = mutableListOf<Pair<UiNodeSnapshot, ParsedCardText>>()
        val singleColCandidates = mutableListOf<Pair<UiNodeSnapshot, ParsedCardText>>()

        val searchRoot = feedContainer ?: root
        collectValidLeafCards(
            node = searchRoot,
            screenWidth = screenWidth,
            screenHeight = screenHeight,
            clipTop = clipTop,
            clipBottom = clipBottom,
            twoColOut = twoColCandidates,
            singleColOut = singleColCandidates
        )

        if (twoColCandidates.isEmpty() && singleColCandidates.isEmpty() && feedContainer != null) {
            collectValidLeafCards(
                node = root,
                screenWidth = screenWidth,
                screenHeight = screenHeight,
                clipTop = clipTop,
                clipBottom = clipBottom,
                twoColOut = twoColCandidates,
                singleColOut = singleColCandidates
            )
        }

        // Keep all 2-col cards AND also retain non-overlapping tall full-width featured video cards (e.g. top 2-column-spanning video/banner).
        // When NO 2-col cards exist, do NOT blindly treat thin comment/reply text rows as video cards!
        val chosen = if (twoColCandidates.isNotEmpty()) {
            val nonOverlappingSingle = singleColCandidates.filter { (singleNode, _) ->
                val sb = singleNode.bounds
                val hRatio = sb.height.toFloat() / screenHeight.toFloat()
                if (hRatio < 0.16f) return@filter false
                twoColCandidates.none { (twoNode, _) ->
                    val tb = twoNode.bounds
                    val interW = (minOf(sb.right, tb.right) - maxOf(sb.left, tb.left)).coerceAtLeast(0)
                    val interH = (minOf(sb.bottom, tb.bottom) - maxOf(sb.top, tb.top)).coerceAtLeast(0)
                    val interArea = interW.toLong() * interH.toLong()
                    val minArea = minOf(
                        sb.width.toLong() * sb.height.toLong(),
                        tb.width.toLong() * tb.height.toLong()
                    ).coerceAtLeast(1L)
                    interArea > minArea * 0.25
                }
            }
            twoColCandidates + nonOverlappingSingle
        } else {
            // Standalone single-column feed cards (e.g. Hot/Popular list) MUST look like real video cards (tall >= 16% screen OR have video playback metadata)
            singleColCandidates.filter { (node, parsed) ->
                val hRatio = node.bounds.height.toFloat() / screenHeight.toFloat()
                hRatio >= 0.18f || parsed.metaText.isNotBlank()
            }
        }

        val results = mutableListOf<ExtractedCardNode>()
        val usedKeys = mutableSetOf<String>()
        val usedRects = mutableListOf<NodeRect>()

        // Order top-to-bottom, left-to-right so LLM receives cards in natural reading order
        val ordered = chosen.sortedWith(
            compareBy<Pair<UiNodeSnapshot, ParsedCardText>> { it.first.bounds.top / 120 }
                .thenBy { it.first.bounds.left }
                .thenBy { it.first.bounds.width.toLong() * it.first.bounds.height.toLong() }
        )

        for ((node, parsed) in ordered) {
            val rect = node.bounds
            val visibleTop = rect.top.coerceAtLeast(clipTop)
            val visibleBottom = rect.bottom.coerceAtMost(clipBottom)
            val visibleHeight = (visibleBottom - visibleTop).coerceAtLeast(0)

            if (rect.height <= 0 || visibleHeight < rect.height * 0.14f) continue

            val fullRect = NodeRect(
                left = rect.left.coerceAtLeast(0),
                top = rect.top,
                right = rect.right.coerceAtMost(screenWidth),
                bottom = rect.bottom
            )

            val overlapsExisting = usedRects.any { existing ->
                val interW = (minOf(existing.right, fullRect.right) - maxOf(existing.left, fullRect.left)).coerceAtLeast(0)
                val interH = (minOf(existing.bottom, fullRect.bottom) - maxOf(existing.top, fullRect.top)).coerceAtLeast(0)
                val interArea = interW.toLong() * interH.toLong()
                val minArea = minOf(
                    existing.width.toLong() * existing.height.toLong(),
                    fullRect.width.toLong() * fullRect.height.toLong()
                ).coerceAtLeast(1L)
                interArea > minArea * 0.35
            }
            if (overlapsExisting) continue

            val key = buildCardKey(parsed.title, parsed.author)
            if (!usedKeys.add(key)) continue
            usedRects.add(fullRect)

            results.add(
                ExtractedCardNode(
                    snapshot = CardSnapshot(
                        cardKey = key,
                        title = parsed.title,
                        author = parsed.author,
                        metaText = parsed.metaText,
                        boundsLeft = fullRect.left,
                        boundsTop = fullRect.top,
                        boundsRight = fullRect.right,
                        boundsBottom = fullRect.bottom
                    ),
                    rawNodeRef = node.rawRef
                )
            )
            if (results.size >= 16) break
        }

        return FeedExtractionResult(
            items = results,
            viewportClipTop = clipTop,
            viewportClipBottom = clipBottom,
            feedContainerRef = feedContainer?.rawRef,
            feedContainerBounds = feedContainer?.bounds
        )
    }

    fun extractPlayingVideo(root: UiNodeSnapshot): PlayingVideoInfo? {
        val byIdTitle = findTextByIdHints(root, listOf("detail_title", "video_info_title", "video_title", "title"))
        val byIdAuthor = findTextByIdHints(root, listOf("up_name", "author", "owner", "upper"))

        if (!byIdTitle.isNullOrBlank() && byIdTitle.length >= 4 && byIdTitle !in pureUiNoise) {
            return PlayingVideoInfo(
                title = byIdTitle.trim().take(80),
                author = byIdAuthor?.trim()?.take(30).orEmpty()
            )
        }

        val texts = mutableListOf<String>()
        collectTexts(root, texts, limit = 36)
        val candidateTitle = texts
            .map { cleanToken(it) }
            .firstOrNull { it.length >= 8 && !isNoiseToken(it) }
            ?: return null
        return PlayingVideoInfo(
            title = candidateTitle.take(80),
            author = byIdAuthor?.trim()?.take(30).orEmpty()
        )
    }

    fun buildCardKey(title: String, author: String = ""): String {
        val core = title.trim()
            .lowercase()
            .replace(Regex("[\\s\\p{Punct}，。！？、：；“”‘’【】（）《》]+"), "")
            .take(36)
        val seed = if (core.isNotEmpty()) core else author.trim().lowercase()
        val hash = seed.hashCode().toUInt().toString(16)
        return "bili_$hash"
    }

    fun collectRawVisibleTexts(root: UiNodeSnapshot, limit: Int = 90): List<String> {
        val out = LinkedHashSet<String>()
        fun walk(n: UiNodeSnapshot) {
            if (out.size >= limit) return
            val t = cleanToken(n.text)
            if (t.length >= 2) out.add(t.take(72))
            val d = cleanToken(n.contentDescription)
            if (d.length >= 2 && d != t) out.add("[desc] ${d.take(72)}")
            for (c in n.children) {
                if (out.size >= limit) return
                walk(c)
            }
        }
        walk(root)
        return out.toList()
    }

    fun buildDiagnosticSummary(root: UiNodeSnapshot, pkg: String, activity: String, cards: List<CardSnapshot>): String {
        var nodeCount = 0
        var scrollableCount = 0
        fun walk(n: UiNodeSnapshot) {
            nodeCount++
            if (n.isScrollable) scrollableCount++
            if (nodeCount > 600) return
            for (c in n.children) walk(c)
        }
        walk(root)
        return buildString {
            appendLine("包名: $pkg")
            appendLine("页面: ${activity.ifBlank { "未知" }}")
            appendLine("节点总数: $nodeCount (可滚动: $scrollableCount)")
            appendLine("识别卡片: ${cards.size}")
            cards.take(8).forEachIndexed { idx, c ->
                appendLine("${idx + 1}. ${c.title.take(28)} [${c.boundsLeft},${c.boundsTop},${c.boundsRight},${c.boundsBottom}]")
            }
        }
    }

    /**
     * 关键修正：递归检查子节点时，只有子节点**同时满足卡片尺寸 AND 成功解析出标题**才算匹配，
     * 避免封面子 View（无标题）抢先返回 true 导致真正带标题的卡片父容器被漏掉！
     */
    private fun collectValidLeafCards(
        node: UiNodeSnapshot,
        screenWidth: Int,
        screenHeight: Int,
        clipTop: Int,
        clipBottom: Int,
        twoColOut: MutableList<Pair<UiNodeSnapshot, ParsedCardText>>,
        singleColOut: MutableList<Pair<UiNodeSnapshot, ParsedCardText>>
    ): Boolean {
        var childMatchedValidCard = false
        for (child in node.children) {
            if (collectValidLeafCards(child, screenWidth, screenHeight, clipTop, clipBottom, twoColOut, singleColOut)) {
                childMatchedValidCard = true
            }
        }
        if (childMatchedValidCard) return true

        val b = node.bounds
        val wRatio = b.width.toFloat() / screenWidth.toFloat()
        val hRatio = b.height.toFloat() / screenHeight.toFloat()
        val aspectHOverW = if (b.width > 0) b.height.toFloat() / b.width.toFloat() else 0f
        val insideViewport = b.bottom > clipTop && b.top < clipBottom
        if (!insideViewport) return false
        // Reject vertical full-screen list scrollers, but allow compact horizontal top-banner / carousel cards (< 45% screen height)
        if (node.isScrollable && hRatio >= 0.45f) return false

        // Extract ONLY resource entry name after ":id/" (package prefix "tv.danmaku.bili:id/..." itself contains "danmaku"!)
        val entryId = node.viewId.lowercase().substringAfter(":id/", node.viewId.lowercase())
        if (entryId.contains("danmaku") || entryId.contains("barrage") || entryId.contains("video_surface") || entryId.contains("media_player")) {
            return false
        }

        // 2-col Bilibili video cards (including taller portrait 竖屏 / 国创 OGV cards!)
        val isTwoCol = !node.isScrollable && wRatio in 0.36f..0.55f && hRatio in 0.13f..0.48f && aspectHOverW in 0.72f..2.10f
        // Full-width / 2-column-spanning featured video card or top banner card
        val isSingleCol = wRatio in 0.80f..1.00f && hRatio in 0.11f..0.46f && aspectHOverW in 0.28f..1.20f
        if (!isTwoCol && !isSingleCol) return false

        // Prefer explicit title TextView (viewId containing "title") so floating danmaku never hijacks an auto-play card's title!
        val preferredTitle = findTextByIdHints(node, listOf("title", "desc"))
            ?.let { cleanToken(it) }
            ?.takeIf { it.length >= 4 && !isNoiseToken(it) && !countRegex.matches(it) && !durationRegex.matches(it) }

        val textTokens = mutableListOf<String>()
        collectTextsSkippingDanmaku(node, textTokens, limit = 24)
        val parsed = parseCardTexts(textTokens, preferredTitle = preferredTitle) ?: return false

        if (isTwoCol) {
            twoColOut.add(node to parsed)
        } else {
            singleColOut.add(node to parsed)
        }
        return true
    }

    /**
     * 精准定位 B 站顶部「直播 / 推荐 / 热门 / 动画 / 影视」标签栏底边与底部「首页 / 关注 / 我的」导航栏顶边，
     * 使遮罩裁剪线刀切般紧贴标签栏下方与导航栏上方，彻底杜绝遮罩越界盖住搜索框或顶栏文字！
     */
    fun findHomeChromeBounds(
        root: UiNodeSnapshot,
        screenWidth: Int,
        screenHeight: Int,
        density: Float
    ): Pair<Int, Int> {
        val topTabLabels = setOf("推荐", "热门", "直播", "动画", "影视", "追番")
        val bottomTabLabels = setOf("首页", "关注", "动态", "会员购", "我的")

        var detectedHeaderBottom = 0
        var detectedFooterTop = screenHeight

        fun walk(n: UiNodeSnapshot, depth: Int) {
            if (depth > 16) return
            val t = n.text.trim()
            if (t.isNotEmpty() && t.length <= 4) {
                val b = n.bounds
                if (t in topTabLabels && b.bottom in (screenHeight * 0.06f).toInt()..(screenHeight * 0.18f).toInt() && b.height > 0 && b.height < (80f * density).toInt()) {
                    if (b.bottom > detectedHeaderBottom) detectedHeaderBottom = b.bottom
                } else if (t in bottomTabLabels && b.top in (screenHeight * 0.82f).toInt()..(screenHeight * 0.98f).toInt() && b.height > 0 && b.height < (90f * density).toInt()) {
                    if (b.top < detectedFooterTop) detectedFooterTop = b.top
                }
            }
            for (c in n.children) walk(c, depth + 1)
        }
        walk(root, 0)

        val clipTop = if (detectedHeaderBottom > 0) {
            // Add 6dp below "推荐" text bottom for the pink underline indicator
            detectedHeaderBottom + (6f * density).toInt()
        } else {
            (116f * density).toInt().coerceAtMost((screenHeight * 0.16f).toInt())
        }
        val clipBottom = if (detectedFooterTop < screenHeight) {
            // Subtract 20dp above "首页/我的" text label so bottom bar icons stay 100% uncovered
            (detectedFooterTop - (22f * density).toInt()).coerceAtLeast((screenHeight * 0.82f).toInt())
        } else {
            screenHeight - (60f * density).toInt()
        }
        return clipTop to clipBottom
    }

    data class ParsedCardText(val title: String, val author: String, val metaText: String)

    fun parseCardTextsPublic(rawTokens: List<String>, preferredTitle: String? = null): ParsedCardText? =
        parseCardTexts(rawTokens, preferredTitle)

    fun isTwoColCardGeometry(w: Int, h: Int, screenWidth: Int, screenHeight: Int): Boolean {
        if (w <= 0 || h <= 0 || screenWidth <= 0 || screenHeight <= 0) return false
        val wRatio = w.toFloat() / screenWidth.toFloat()
        val hRatio = h.toFloat() / screenHeight.toFloat()
        val aspectHOverW = h.toFloat() / w.toFloat()
        return wRatio in 0.36f..0.55f && hRatio in 0.13f..0.48f && aspectHOverW in 0.72f..2.10f
    }

    /**
     * 识别正从视口顶部或底部进出屏幕、被 RecyclerView 裁短高度的双列视频卡片，
     * 以便第一时间命中内存缓存并通过 VeilMotionEngine 还原完整未裁切高度。
     */
    fun isClippedTwoColCardGeometry(
        w: Int,
        h: Int,
        rectTop: Int,
        rectBottom: Int,
        clipTop: Int,
        clipBottom: Int,
        screenWidth: Int,
        screenHeight: Int,
        density: Float
    ): Boolean {
        if (w <= 0 || h <= 0 || screenWidth <= 0 || screenHeight <= 0) return false
        if (clipBottom <= clipTop + 80) return false
        val wRatio = w.toFloat() / screenWidth.toFloat()
        if (wRatio !in 0.36f..0.55f) return false
        val touchesEdge = (rectTop <= clipTop + 14) || (rectBottom >= clipBottom - 14)
        if (!touchesEdge) return false
        val minVisibleH = (44f * density).toInt().coerceAtLeast(90)
        val maxH = (screenHeight * 0.48f).toInt()
        return h in minVisibleH..maxH
    }

    fun isSpanningCardGeometry(w: Int, h: Int, screenWidth: Int, screenHeight: Int): Boolean {
        if (w <= 0 || h <= 0 || screenWidth <= 0 || screenHeight <= 0) return false
        val wRatio = w.toFloat() / screenWidth.toFloat()
        val hRatio = h.toFloat() / screenHeight.toFloat()
        val aspectHOverW = h.toFloat() / w.toFloat()
        return wRatio in 0.80f..1.00f && hRatio in 0.14f..0.46f && aspectHOverW in 0.28f..1.20f
    }

    private fun parseCardTexts(rawTokens: List<String>, preferredTitle: String? = null): ParsedCardText? {
        val expanded = mutableListOf<String>()
        for (raw in rawTokens) {
            val cleaned = cleanToken(raw)
            if (cleaned.isBlank()) continue
            if (cleaned.contains(",") || cleaned.contains("，") || cleaned.contains("\n")) {
                expanded.addAll(
                    cleaned.split(',', '，', '\n')
                        .map { cleanToken(it) }
                        .filter { it.isNotBlank() }
                )
            } else {
                expanded.add(cleaned)
            }
        }

        val cleaned = expanded
            .map { it.removePrefix("视频").trim() }
            .filter { it.isNotBlank() && !isNoiseToken(it) }
            .distinct()

        val title = preferredTitle?.takeIf { it.length >= 4 }
            ?: cleaned
                .filter { it.length >= 4 && !countRegex.matches(it) && !durationRegex.matches(it) && !isMetaSentence(it) }
                .maxByOrNull { it.length }
            ?: return null

        val others = cleaned.filter { it != title }
        val metaParts = others.filter { countRegex.matches(it) || durationRegex.matches(it) || isMetaSentence(it) }
        val author = others
            .firstOrNull { !countRegex.matches(it) && !durationRegex.matches(it) && !isMetaSentence(it) && it.length in 2..20 }
            .orEmpty()
            .removePrefix("UP主")
            .trim()

        return ParsedCardText(
            title = title.take(90),
            author = author.take(28),
            metaText = metaParts.take(3).joinToString(" · ")
        )
    }

    private fun collectTextsSkippingDanmaku(node: UiNodeSnapshot, out: MutableList<String>, limit: Int) {
        if (out.size >= limit) return
        val rawId = node.viewId.lowercase()
        val entryId = rawId.substringAfter(":id/", rawId)
        if (entryId.contains("danmaku") || entryId.contains("barrage")) return
        if (node.text.isNotBlank()) out.add(node.text)
        if (node.contentDescription.isNotBlank() && node.contentDescription != node.text) {
            out.add(node.contentDescription)
        }
        for (child in node.children) {
            if (out.size >= limit) return
            collectTextsSkippingDanmaku(child, out, limit)
        }
    }

    private fun isMetaSentence(token: String): Boolean {
        return token.endsWith("观看") ||
            token.endsWith("播放") ||
            token.endsWith("弹幕") ||
            token.endsWith("小时前") ||
            token.endsWith("分钟前") ||
            token.endsWith("天前") ||
            Regex("^\\d+分\\d+秒$").matches(token)
    }

    private fun cleanToken(raw: String): String =
        raw.replace(Regex("\\s+"), " ").trim()

    private fun isNoiseToken(token: String): Boolean {
        if (token.length <= 1) return true
        if (token in pureUiNoise) return true
        if (durationRegex.matches(token)) return true
        if (countRegex.matches(token)) return true
        if (token == "广告" || token == "推广" || token == "直播中" || token == "竖屏") return true
        return false
    }

    /**
     * 优先返回最内层直接挂载卡片的 RecyclerView（跳过外层 ViewPager / SwipeRefreshLayout 包装），
     * 保证直扫引擎直接命中视频卡片子项！
     */
    private fun findFeedScrollContainer(
        node: UiNodeSnapshot,
        screenWidth: Int,
        screenHeight: Int
    ): UiNodeSnapshot? {
        var bestChild: UiNodeSnapshot? = null
        var bestChildArea = 0L
        for (child in node.children) {
            val found = findFeedScrollContainer(child, screenWidth, screenHeight) ?: continue
            val area = found.bounds.width.toLong() * found.bounds.height.toLong()
            if (area > bestChildArea) {
                bestChildArea = area
                bestChild = found
            }
        }
        if (bestChild != null) return bestChild

        val cls = node.className.lowercase()
        val id = node.viewId.lowercase()
        val isListLike = node.isScrollable ||
            cls.contains("recyclerview") ||
            cls.contains("listview") ||
            cls.contains("gridview")
        if (isListLike &&
            !cls.contains("viewpager") &&
            node.bounds.width >= screenWidth * 0.78 &&
            node.bounds.height >= screenHeight * 0.38 &&
            !id.contains("tab") &&
            !id.contains("comment")
        ) {
            return node
        }
        return null
    }

    private fun collectTexts(node: UiNodeSnapshot, out: MutableList<String>, limit: Int) {
        if (out.size >= limit) return
        if (node.text.isNotBlank()) out.add(node.text)
        if (node.contentDescription.isNotBlank() && node.contentDescription != node.text) {
            out.add(node.contentDescription)
        }
        for (child in node.children) {
            if (out.size >= limit) return
            collectTexts(child, out, limit)
        }
    }

    private fun collectViewIds(node: UiNodeSnapshot, out: MutableList<String>, limit: Int) {
        if (out.size >= limit) return
        if (node.viewId.isNotBlank()) out.add(node.viewId.lowercase())
        for (child in node.children) {
            if (out.size >= limit) return
            collectViewIds(child, out, limit)
        }
    }

    private fun findTextByIdHints(node: UiNodeSnapshot, hints: List<String>): String? {
        val id = node.viewId.lowercase()
        if (node.text.isNotBlank() && hints.any { id.contains(it) }) {
            return node.text
        }
        for (child in node.children) {
            val found = findTextByIdHints(child, hints)
            if (found != null) return found
        }
        return null
    }
}
