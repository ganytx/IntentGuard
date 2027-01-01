package com.intentguard.app.service

import com.intentguard.app.data.model.CardSnapshot
import com.intentguard.app.engine.LocalTopicClassifier

/**
 * 知乎（com.zhihu.android）纯 Kotlin 无障碍节点解析器：
 * - 首页推荐 / 关注 / 热榜信息流卡片识别与坐标裁剪；
 * - 问题 / 回答 / 专栏详情页识别、阅读标题/作者/话题标签/链接提取；
 * - 详情页内「更多回答 / 相关推荐 / 相关问题」列表的独立屏蔽卡片提取（绝不误伤正在阅读的正文与评论框）。
 */
object ZhihuNodeParser {

    private val countMetaRegex = Regex(
        "^[\\d.]+[万亿kK]?\\s*(赞同|赞|喜欢|评论|收藏|关注|回答|浏览|热度|万热度|人赞同|人关注|条评论|个回答)?$"
    )
    private val pureUiNoise = setOf(
        "首页", "关注", "推荐", "热榜", "视频", "想法", "会员", "盐选", "消息", "我的",
        "赞同", "反对", "评论", "收藏", "喜欢", "分享", "转发", "感谢", "举报", "不感兴趣",
        "写回答", "邀请回答", "关注问题", "已关注", "好问题", "添加评论", "查看全部", "展开阅读全文",
        "阅读全文", "全部回答", "默认", "最新", "最热", "按热度", "按时间", "搜索", "返回",
        "更多", "创作", "发布", "设置", "历史", "热搜", "广告", "推广", "知乎"
    )

    fun isDetailActivityClass(activityClassName: String): Boolean {
        val low = activityClassName.lowercase()
        return low.contains("question") ||
            low.contains("answer") ||
            low.contains("article") ||
            low.contains("column") ||
            low.contains("contentdetail") ||
            low.contains("mixshort") ||
            low.contains("zvideo") ||
            low.contains("pin")
    }

    fun detectScene(
        root: UiNodeSnapshot,
        activityClassName: String,
        screenWidth: Int = 1080,
        screenHeight: Int = 2400
    ): BilibiliScene {
        val cls = activityClassName.lowercase()
        if (cls.contains("setting") || cls.contains("login") || cls.contains("search")) {
            return BilibiliScene.OTHER
        }

        val allIds = mutableListOf<String>()
        collectViewIds(root, allIds, limit = 240)
        val screenTexts = mutableListOf<String>()
        collectTexts(root, screenTexts, limit = 220)

        val hasBottomHomeTabs = listOf("首页", "会员", "消息", "我的", "想法", "关注", "推荐", "热榜").count { tab ->
            screenTexts.any { it.trim() == tab }
        } >= 3

        val hasDetailMarkerById = allIds.any {
            it.contains("question_title") ||
                it.contains("answer_pager") ||
                it.contains("answer_content") ||
                it.contains("article_title") ||
                it.contains("vote_up") ||
                it.contains("write_answer")
        }
        val hasDetailMarkerByText = listOf("写回答", "邀请回答", "关注问题", "查看全部回答", "全部回答", "添加评论").any { m ->
            screenTexts.any { it.trim().contains(m) }
        } || (screenTexts.any { it.trim().startsWith("赞同") } && !hasBottomHomeTabs)

        if (!hasBottomHomeTabs && (isDetailActivityClass(cls) || hasDetailMarkerById || hasDetailMarkerByText)) {
            return BilibiliScene.VIDEO_PLAYER
        }

        if (hasBottomHomeTabs) {
            return BilibiliScene.FEED
        }

        val container = findFeedScrollContainer(root, screenWidth, screenHeight)
        if (container != null) {
            val cards = extractFeedWithNodes(root, screenWidth, screenHeight, density = 3.0f).items
            if (cards.size >= 2) return BilibiliScene.FEED
        }

        return BilibiliScene.OTHER
    }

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
        val chrome = findHomeChromeAnchors(root, screenWidth, screenHeight, density, feedContainer)
        val chromeTop = chrome.clipTop
        val chromeBottom = chrome.clipBottom

        val clipTop = maxOf(feedContainer?.bounds?.top ?: 0, chromeTop)
        val clipBottom = minOf(feedContainer?.bounds?.bottom ?: screenHeight, chromeBottom)
            .coerceAtLeast(clipTop + (120f * density).toInt())

        val candidates = mutableListOf<Pair<UiNodeSnapshot, BilibiliNodeParser.ParsedCardText>>()
        collectValidCards(
            node = feedContainer ?: root,
            screenWidth = screenWidth,
            screenHeight = screenHeight,
            clipTop = clipTop,
            clipBottom = clipBottom,
            isDetailScene = false,
            excludeNormTitle = null,
            out = candidates
        )

        if (candidates.isEmpty() && feedContainer != null) {
            collectValidCards(
                node = root,
                screenWidth = screenWidth,
                screenHeight = screenHeight,
                clipTop = clipTop,
                clipBottom = clipBottom,
                isDetailScene = false,
                excludeNormTitle = null,
                out = candidates
            )
        }

        return finalizeCardNodes(
            candidates, screenWidth, clipTop, clipBottom,
            feedContainer?.rawRef, feedContainer?.bounds,
            headerRef = chrome.headerRef,
            headerOffsetPx = chrome.headerOffsetPx,
            footerRef = chrome.footerRef,
            footerOffsetPx = chrome.footerOffsetPx
        )
    }

    fun extractDetailContent(
        root: UiNodeSnapshot,
        screenWidth: Int = 1080,
        screenHeight: Int = 2400
    ): PlayingVideoInfo? {
        val byIdTitle = findTextByIdHints(root, listOf("question_title", "article_title", "detail_title", "content_title", "title"))
        val byIdAuthor = findTextByIdHints(root, listOf("author_name", "user_name", "author", "headline_author"))

        val texts = mutableListOf<String>()
        collectTexts(root, texts, limit = 80)

        val chosenTitle = byIdTitle?.let { cleanToken(it) }
            ?.takeIf { it.length >= 5 && !isNoiseToken(it) && !BilibiliNodeParser.isInvalidContentTitle(it) }
            ?: texts.map { cleanToken(it) }
                .firstOrNull { (it.endsWith("？") || it.endsWith("?")) && it.length in 6..90 && !isNoiseToken(it) && !BilibiliNodeParser.isInvalidContentTitle(it) }
            ?: texts.map { cleanToken(it) }
                .firstOrNull { it.length in 8..90 && !isNoiseToken(it) && !isMetaSentence(it) && !BilibiliNodeParser.isInvalidContentTitle(it) }
            ?: return null

        // Only attach a verified direct Zhihu question/article URL if present; never store fake search links
        val directUrl = texts.firstNotNullOfOrNull { ContentUrlHelper.extractZhihuDirectUrl(it) }.orEmpty()

        val extractedTags = extractZhihuPageTags(root, chosenTitle, screenWidth, screenHeight)

        return PlayingVideoInfo(
            title = chosenTitle.take(90),
            author = byIdAuthor?.let { cleanToken(it).take(30) }.orEmpty(),
            sourceApp = "知乎",
            sourceUrl = directUrl,
            tags = extractedTags
        )
    }

    /**
     * 知乎仅在主页信息流/热榜执行屏蔽过滤；点开具体回答/问题详情页后不做遮挡，保持纯净阅读体验。
     */
    fun extractDetailRecommendations(
        root: UiNodeSnapshot,
        playingTitle: String?,
        screenWidth: Int,
        screenHeight: Int,
        density: Float = 2.75f
    ): FeedExtractionResult {
        return FeedExtractionResult(emptyList(), 0, screenHeight, null)
    }

    fun isFeedOrRecCardGeometry(
        w: Int,
        h: Int,
        screenWidth: Int,
        screenHeight: Int,
        isDetailScene: Boolean
    ): Boolean {
        if (w <= 0 || h <= 0 || screenWidth <= 0 || screenHeight <= 0) return false
        val wRatio = w.toFloat() / screenWidth.toFloat()
        val hRatio = h.toFloat() / screenHeight.toFloat()
        val aspect = h.toFloat() / w.toFloat()
        return if (isDetailScene) {
            // Related recommendation / question cards below answer: compact-to-medium single-column rows (never full-screen answer body!)
            wRatio in 0.80f..1.00f && hRatio in 0.075f..0.34f && aspect in 0.14f..0.85f
        } else {
            wRatio in 0.82f..1.00f && hRatio in 0.085f..0.52f && aspect in 0.16f..1.45f
        }
    }

    fun parseCardTexts(
        rawTokens: List<String>,
        preferredTitle: String? = null
    ): BilibiliNodeParser.ParsedCardText? {
        val expanded = mutableListOf<String>()
        for (raw in rawTokens) {
            val cleaned = cleanToken(raw)
            if (cleaned.isBlank()) continue
            if (cleaned.contains("\n")) {
                expanded.addAll(cleaned.split('\n').map { cleanToken(it) }.filter { it.isNotBlank() })
            } else {
                expanded.add(cleaned)
            }
        }

        val cleaned = expanded
            .filter { it.isNotBlank() && !isNoiseToken(it) }
            .distinct()

        // Zhihu titles are often questions ending in '?'/'？' or first substantial line (not pure赞同/热度 meta)
        val nonMeta = cleaned.filter { it.length >= 4 && !countMetaRegex.matches(it) && !isMetaSentence(it) }
        val title = preferredTitle?.takeIf { it.length >= 4 && !isNoiseToken(it) }
            ?: nonMeta.firstOrNull { (it.endsWith("？") || it.endsWith("?")) && it.length in 5..95 }
            ?: nonMeta.firstOrNull { it.length in 6..95 }
            ?: nonMeta.maxByOrNull { it.length }
            ?: return null

        val others = cleaned.filter { it != title }
        val metaParts = others.filter { countMetaRegex.matches(it) || isMetaSentence(it) }
        val author = others
            .firstOrNull { !countMetaRegex.matches(it) && !isMetaSentence(it) && it.length in 2..18 }
            .orEmpty()
        val excerpt = others
            .firstOrNull { it != author && !countMetaRegex.matches(it) && !isMetaSentence(it) && it.length >= 12 }
            ?.take(60)
            .orEmpty()

        val combinedMeta = buildList {
            if (excerpt.isNotBlank()) add(excerpt)
            addAll(metaParts.take(2))
        }.joinToString(" · ")

        return BilibiliNodeParser.ParsedCardText(
            title = title.take(96),
            author = author.take(28),
            metaText = combinedMeta.take(90)
        )
    }

    fun buildCardKey(title: String, author: String = ""): String {
        val core = normalizeTitle(title).take(36)
        val seed = if (core.isNotEmpty()) core else author.trim().lowercase()
        val hash = seed.hashCode().toUInt().toString(16)
        return "zhihu_$hash"
    }

    private fun extractZhihuPageTags(
        root: UiNodeSnapshot,
        title: String,
        screenWidth: Int,
        screenHeight: Int
    ): List<String> {
        val out = LinkedHashSet<String>()
        fun walk(n: UiNodeSnapshot, depth: Int) {
            if (depth > 16 || out.size >= 8) return
            val entryId = n.viewId.lowercase().substringAfter(":id/", n.viewId.lowercase())
            val t = cleanToken(n.text)
            if (t.length in 2..14 && !isNoiseToken(t) && !isMetaSentence(t) && t != title) {
                val isTopicById = entryId.contains("topic") || entryId.contains("tag") || entryId.contains("label")
                val isChipGeometry = n.bounds.width in 1..(screenWidth * 0.42f).toInt() &&
                    n.bounds.height in 1..(screenHeight * 0.055f).toInt() &&
                    n.bounds.top in (screenHeight * 0.05f).toInt()..(screenHeight * 0.42f).toInt()
                if ((isTopicById || (n.isClickable && isChipGeometry && t.startsWith("#"))) && LocalTopicClassifier.isUsefulTag(t)) {
                    out.add(LocalTopicClassifier.cleanTag(t))
                }
            }
            for (c in n.children) walk(c, depth + 1)
        }
        walk(root, 0)
        return out.toList()
    }

    private fun isViewingCommentsDrawer(root: UiNodeSnapshot): Boolean {
        val ids = mutableListOf<String>()
        collectViewIds(root, ids, limit = 180)
        if (ids.any {
                it.contains("comment_list") ||
                    it.contains("comment_recycler") ||
                    it.contains("comment_editor") ||
                    it.contains("comment_detail") ||
                    it.contains("comment_item") ||
                    it.contains("reply_list")
            }
        ) {
            return true
        }
        val texts = mutableListOf<String>()
        collectTexts(root, texts, limit = 150)
        val hasCommentHeader = texts.any {
            val t = it.trim()
            t.startsWith("全部评论") || t == "评论区" || t == "评论详情" || Regex("^评论\\s*\\d+").matches(t)
        }
        val hasCommentInput = texts.any {
            val t = it.trim()
            t.contains("理性发言") || t.contains("写评论") || t.contains("友善发言") || t.contains("写下你的评论")
        }
        val hasCommentSort = texts.any { it.trim() == "默认" || it.trim() == "按热度" } &&
            texts.any { it.trim() == "最新" || it.trim() == "按时间" }
        val ipHits = texts.count { it.contains("IP 属地") || it.contains("IP属地") }
        return (hasCommentHeader && (hasCommentInput || hasCommentSort)) || ipHits >= 2 || hasCommentInput
    }

    private fun collectValidCards(
        node: UiNodeSnapshot,
        screenWidth: Int,
        screenHeight: Int,
        clipTop: Int,
        clipBottom: Int,
        isDetailScene: Boolean,
        excludeNormTitle: String?,
        out: MutableList<Pair<UiNodeSnapshot, BilibiliNodeParser.ParsedCardText>>
    ): Int {
        val startSize = out.size
        var childMatchedCount = 0
        for (child in node.children) {
            childMatchedCount += collectValidCards(child, screenWidth, screenHeight, clipTop, clipBottom, isDetailScene, excludeNormTitle, out)
        }

        val b = node.bounds
        if (b.bottom <= clipTop || b.top >= clipBottom) return childMatchedCount
        if (node.isScrollable && b.height >= screenHeight * 0.42f) return childMatchedCount

        val geomOk = isFeedOrRecCardGeometry(b.width, b.height, screenWidth, screenHeight, isDetailScene)

        // If an outer single Zhihu card container wraps a single matched inner sub-view (e.g. excerpt/image body
        // below the question title), upgrade to the outer card root so the ENTIRE card including title is veiled!
        if (childMatchedCount > 0) {
            if (childMatchedCount == 1 && (out.size - startSize) == 1 && geomOk) {
                val upgraded = tryParseZhihuCard(node, isDetailScene, excludeNormTitle)
                if (upgraded != null) {
                    out[out.lastIndex] = node to upgraded
                }
            }
            return childMatchedCount
        }

        if (!geomOk) return 0
        val parsed = tryParseZhihuCard(node, isDetailScene, excludeNormTitle) ?: return 0

        out.add(node to parsed)
        return 1
    }

    private fun tryParseZhihuCard(
        node: UiNodeSnapshot,
        isDetailScene: Boolean,
        excludeNormTitle: String?
    ): BilibiliNodeParser.ParsedCardText? {
        val preferredTitle = findTextByIdHints(node, listOf("title", "question", "headline"))
            ?.let { cleanToken(it) }
            ?.takeIf { it.length >= 4 && !isNoiseToken(it) && !countMetaRegex.matches(it) }

        val tokens = mutableListOf<String>()
        collectTexts(node, tokens, limit = 20)

        if (isDetailScene && tokens.any { raw ->
                val t = raw.trim()
                t == "写回答" || t == "邀请回答" || t == "关注问题" ||
                    t == "回复" || t.contains("IP 属地") || t.contains("IP属地") ||
                    BilibiliNodeParser.isCommentSignalText(t)
            }
        ) {
            return null
        }

        val parsed = parseCardTexts(tokens, preferredTitle = preferredTitle) ?: return null

        if (excludeNormTitle != null) {
            val normCard = normalizeTitle(parsed.title)
            if (normCard == excludeNormTitle ||
                (normCard.length >= 8 && excludeNormTitle.contains(normCard.take(12))) ||
                (excludeNormTitle.length >= 8 && normCard.contains(excludeNormTitle.take(12)))
            ) {
                return null
            }
        }
        return parsed
    }

    private fun finalizeCardNodes(
        chosen: List<Pair<UiNodeSnapshot, BilibiliNodeParser.ParsedCardText>>,
        screenWidth: Int,
        clipTop: Int,
        clipBottom: Int,
        containerRef: Any?,
        containerBounds: NodeRect? = null,
        headerRef: Any? = null,
        headerOffsetPx: Int = 0,
        footerRef: Any? = null,
        footerOffsetPx: Int = 0
    ): FeedExtractionResult {
        val results = mutableListOf<ExtractedCardNode>()
        val usedKeys = mutableSetOf<String>()
        val usedRects = mutableListOf<NodeRect>()

        val ordered = chosen.sortedWith(
            compareBy<Pair<UiNodeSnapshot, BilibiliNodeParser.ParsedCardText>> { it.first.bounds.top }
                .thenBy { it.first.bounds.width.toLong() * it.first.bounds.height.toLong() }
        )

        for ((node, parsed) in ordered) {
            val rect = node.bounds
            val visibleTop = rect.top.coerceAtLeast(clipTop)
            val visibleBottom = rect.bottom.coerceAtMost(clipBottom)
            val visibleH = (visibleBottom - visibleTop).coerceAtLeast(0)
            if (rect.height <= 0 || visibleH < rect.height * 0.16f) continue

            val fullRect = NodeRect(
                left = rect.left.coerceAtLeast(0),
                top = rect.top,
                right = rect.right.coerceAtMost(screenWidth),
                bottom = rect.bottom
            )

            val overlaps = usedRects.any { ex ->
                val iw = (minOf(ex.right, fullRect.right) - maxOf(ex.left, fullRect.left)).coerceAtLeast(0)
                val ih = (minOf(ex.bottom, fullRect.bottom) - maxOf(ex.top, fullRect.top)).coerceAtLeast(0)
                val inter = iw.toLong() * ih.toLong()
                val minArea = minOf(ex.width.toLong() * ex.height.toLong(), fullRect.width.toLong() * fullRect.height.toLong()).coerceAtLeast(1L)
                inter > minArea * 0.35
            }
            if (overlaps) continue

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
            if (results.size >= 12) break
        }

        return FeedExtractionResult(
            items = results,
            viewportClipTop = clipTop,
            viewportClipBottom = clipBottom,
            feedContainerRef = containerRef,
            feedContainerBounds = containerBounds,
            headerAnchorRef = headerRef,
            headerAnchorOffsetPx = headerOffsetPx,
            footerAnchorRef = footerRef,
            footerAnchorOffsetPx = footerOffsetPx
        )
    }

    private data class ZhihuChromeAnchors(
        val clipTop: Int,
        val clipBottom: Int,
        val headerRef: Any?,
        val headerOffsetPx: Int,
        val footerRef: Any?,
        val footerOffsetPx: Int
    )

    private fun findHomeChromeAnchors(
        root: UiNodeSnapshot,
        screenWidth: Int,
        screenHeight: Int,
        density: Float,
        feedContainer: UiNodeSnapshot? = null
    ): ZhihuChromeAnchors {
        val topTabs = setOf("关注", "推荐", "热榜", "视频", "故事")
        val bottomTabs = setOf("首页", "看山", "想法", "会员", "消息", "我的")
        val topCandidates = mutableListOf<Pair<String, UiNodeSnapshot>>()
        var footerTop = screenHeight
        var footerRef: Any? = null

        fun walk(n: UiNodeSnapshot, depth: Int) {
            if (depth > 16) return
            // CRITICAL: Never descend into the scrolling feed RecyclerView when looking for fixed top/bottom chrome!
            // Otherwise a "关注" or "视频" button inside a feed card hijacks headerAnchorNode and slices top cards in half!
            if (feedContainer != null && n === feedContainer) return
            val t = n.text.trim()
            if (t.length in 2..4) {
                val b = n.bounds
                if (t in topTabs && b.bottom in (screenHeight * 0.04f).toInt()..(screenHeight * 0.19f).toInt() && b.height in 1..(85f * density).toInt()) {
                    topCandidates.add(t to n)
                } else if (t in bottomTabs && b.top in (screenHeight * 0.82f).toInt()..(screenHeight * 0.98f).toInt() && b.height in 1..(90f * density).toInt()) {
                    if (b.top < footerTop) {
                        footerTop = b.top
                        footerRef = n.rawRef
                    }
                }
            }
            for (c in n.children) walk(c, depth + 1)
        }
        walk(root, 0)

        // Pick a genuine horizontal tab-bar row containing >= 2 distinct tab labels at the same Y!
        val rowTolPx = (24f * density).toInt()
        val bestTopRow = topCandidates
            .groupBy { (_, node) -> node.bounds.centerY / rowTolPx.coerceAtLeast(1) }
            .values
            .filter { grp -> grp.map { it.first }.distinct().size >= 2 }
            .minByOrNull { grp -> grp.minOf { it.second.bounds.top } }
            ?: topCandidates.takeIf { it.isNotEmpty() }?.let { listOf(it.minBy { c -> c.second.bounds.top }) }

        val bestTopNode = bestTopRow?.maxByOrNull { it.second.bounds.bottom }?.second
        val headerBottom = bestTopNode?.bounds?.bottom ?: 0
        val headerRef = bestTopNode?.rawRef

        val headerPad = (4f * density).toInt()
        val footerPad = -(22f * density).toInt()
        val clipTop = if (headerBottom > 0) headerBottom + headerPad
        else (108f * density).toInt().coerceAtMost((screenHeight * 0.15f).toInt())

        val clipBottom = if (footerTop < screenHeight) (footerTop + footerPad).coerceAtLeast((screenHeight * 0.82f).toInt())
        else screenHeight - (60f * density).toInt()

        return ZhihuChromeAnchors(clipTop, clipBottom, headerRef, headerPad, footerRef, footerPad)
    }

    private fun findDetailChromeBounds(
        root: UiNodeSnapshot,
        playingTitle: String?,
        screenWidth: Int,
        screenHeight: Int,
        density: Float
    ): Pair<Int, Int> {
        var headerBottom = (84f * density).toInt()
        var footerTop = screenHeight - (64f * density).toInt()
        val normPlaying = playingTitle?.let { normalizeTitle(it) }?.take(14)

        fun walk(n: UiNodeSnapshot, depth: Int) {
            if (depth > 16) return
            val t = n.text.trim()
            val b = n.bounds
            if (t in setOf("写回答", "邀请回答", "关注问题", "相关推荐", "相关问题") &&
                b.bottom in (screenHeight * 0.10f).toInt()..(screenHeight * 0.55f).toInt()
            ) {
                if (b.bottom > headerBottom) headerBottom = b.bottom + (4f * density).toInt()
            } else if (!normPlaying.isNullOrBlank() && t.length >= 6 &&
                normalizeTitle(t).contains(normPlaying) &&
                b.bottom < (screenHeight * 0.40f).toInt()
            ) {
                if (b.bottom > headerBottom) headerBottom = b.bottom + (6f * density).toInt()
            } else if ((t.startsWith("赞同") || t == "喜欢" || t == "收藏" || t == "评论") &&
                b.top in (screenHeight * 0.84f).toInt()..(screenHeight * 0.99f).toInt()
            ) {
                if (b.top < footerTop) footerTop = b.top - (10f * density).toInt()
            }
            for (c in n.children) walk(c, depth + 1)
        }
        walk(root, 0)
        return headerBottom to footerTop.coerceAtLeast(headerBottom + (120f * density).toInt())
    }

    private fun findFeedScrollContainer(
        node: UiNodeSnapshot,
        screenWidth: Int,
        screenHeight: Int
    ): UiNodeSnapshot? {
        var bestChild: UiNodeSnapshot? = null
        var bestArea = 0L
        for (child in node.children) {
            val found = findFeedScrollContainer(child, screenWidth, screenHeight) ?: continue
            val area = found.bounds.width.toLong() * found.bounds.height.toLong()
            if (area > bestArea) {
                bestArea = area
                bestChild = found
            }
        }
        if (bestChild != null) return bestChild

        val cls = node.className.lowercase()
        val id = node.viewId.lowercase()
        val isListLike = node.isScrollable ||
            cls.contains("recyclerview") ||
            cls.contains("listview")
        if (isListLike &&
            !cls.contains("viewpager") &&
            node.bounds.width >= screenWidth * 0.78 &&
            node.bounds.height >= screenHeight * 0.32 &&
            !id.contains("tab") &&
            !id.contains("comment")
        ) {
            return node
        }
        return null
    }

    private fun isMetaSentence(token: String): Boolean {
        return token.endsWith("赞同") ||
            token.endsWith("评论") ||
            token.endsWith("收藏") ||
            token.endsWith("热度") ||
            token.endsWith("回答") ||
            token.endsWith("人关注") ||
            token.endsWith("小时前") ||
            token.endsWith("分钟前") ||
            token.endsWith("天前") ||
            token.contains("万热度") ||
            token.contains("条评论")
    }

    private fun isNoiseToken(token: String): Boolean {
        if (token.length <= 1) return true
        if (token in pureUiNoise) return true
        if (countMetaRegex.matches(token)) return true
        if (Regex("^\\d{1,2}$").matches(token)) return true // Hot list rank badge "1", "2", ...
        return false
    }

    private fun cleanToken(raw: String): String =
        raw.replace(Regex("\\s+"), " ").trim()

    private fun normalizeTitle(raw: String): String = raw.trim()
        .lowercase()
        .replace(Regex("[\\s\\p{Punct}，。！？、：；“”‘’【】（）《》…]+"), "")

    private fun collectTexts(node: UiNodeSnapshot, out: MutableList<String>, limit: Int) {
        if (out.size >= limit) return
        if (node.text.isNotBlank()) out.add(node.text)
        if (node.contentDescription.isNotBlank() && node.contentDescription != node.text) {
            out.add(node.contentDescription)
        }
        for (c in node.children) {
            if (out.size >= limit) return
            collectTexts(c, out, limit)
        }
    }

    private fun collectViewIds(node: UiNodeSnapshot, out: MutableList<String>, limit: Int) {
        if (out.size >= limit) return
        if (node.viewId.isNotBlank()) out.add(node.viewId.lowercase())
        for (c in node.children) {
            if (out.size >= limit) return
            collectViewIds(c, out, limit)
        }
    }

    private fun findTextByIdHints(node: UiNodeSnapshot, hints: List<String>): String? {
        val entryId = node.viewId.lowercase().substringAfter(":id/", node.viewId.lowercase())
        if (node.text.isNotBlank() && hints.any { entryId.contains(it) }) {
            return node.text
        }
        for (c in node.children) {
            val found = findTextByIdHints(c, hints)
            if (found != null) return found
        }
        return null
    }
}
