package com.intentguard.app.service

import com.intentguard.app.data.model.CardSnapshot
import com.intentguard.app.engine.LocalTopicClassifier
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
    val author: String = "",
    val sourceApp: String = "Bilibili",
    val sourceUrl: String = "",
    val tags: List<String> = emptyList()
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
    val feedContainerBounds: NodeRect? = null,
    val headerAnchorRef: Any? = null,
    val headerAnchorOffsetPx: Int = 0,
    val footerAnchorRef: Any? = null,
    val footerAnchorOffsetPx: Int = 0,
    val subHeaderGuardRef: Any? = null,
    val subHeaderGuardOffsetPx: Int = 0
)

object BilibiliNodeParser {

    val TARGET_PACKAGES: Set<String> = setOf(
        "tv.danmaku.bili",
        "com.bilibili.app.in",
        "tv.danmaku.bilibilihd",
        "com.bilibili.app.blue"
    )

    private val durationRegex = Regex("^\\d{1,2}:\\d{2}(?::\\d{2})?$")
    private val countRegex = Regex("^[\\d.]+[万亿]?\\s*(观看|播放|弹幕|赞|点赞|投币|收藏|评论|粉丝|视频)?$")
    private val commentDateIpRegex = Regex(
        "^(?:刚刚|\\d+分钟前|\\d+小时前|\\d+天前|昨天\\s*\\d{1,2}:\\d{2}|前天\\s*\\d{1,2}:\\d{2}|\\d{1,2}-\\d{1,2}|\\d{4}-\\d{1,2}-\\d{1,2}|\\d{1,2}月\\d{1,2}日)(?:\\s+[\\u4e00-\\u9fa5]{2,8})?$"
    )
    private val commentEmoteRegex = Regex("\\[(?:笑哭|doge|脱单doge|藏狐|星星眼|吃瓜|捂脸|撇嘴|大哭|滑稽|偷笑|微笑|疑惑|生气|点赞|支持|酷|阴险|抓狂|裂开|思考|保佑|热词系列_[^\\]]+|tv_[^\\]]+)\\]")
    private val replyCountRegex = Regex("^(?:共|展开|查看全部|查看|相关回复共|全部回复共)\\s*\\d+\\s*条?(?:回复|评论|回答).*$")
    private val commentHeaderRegex = Regex(
        "^(?:全部|热门|精选|最新|最热|相关)?\\s*(?:评论|回复|回答|讨论|弹幕|点赞|赞同|转发|收藏)(?:区|列表|详情)?(?:\\s*[（(【\\[]?\\s*[\\d.+万亿kK]+\\s*[）)】\\]]?|\\s*共?\\s*[\\d.+万亿kK]+\\s*条?.*)?$"
    )
    private val replyPrefixRegex = Regex(
        "^(?:回复\\s*[@：:]|查看.*(?:回复|对话|评论)|展开.*(?:回复|评论)|收起.*(?:回复|评论)|相关回复.*|全部评论.*|热门评论.*|精选评论.*|共\\s*\\d+\\s*条(?:评论|回复|回答)).*$"
    )
    private val upProfileDescRegex = Regex("^up主.*(粉丝|视频|空间页).*$", RegexOption.IGNORE_CASE)
    private val upPrefixOnlyRegex = Regex("^up主\\s*[^\\s，,。！？]{1,24}$", RegexOption.IGNORE_CASE)
    private val bvidStartRegex = Regex("^BV[0-9A-Za-z]{10}\\b.*", RegexOption.IGNORE_CASE)
    private val trailingPlayMetaRegex = Regex("(?:\\s|\\u200e|\\u200f|\\n)+[\\d.]+[万亿]?\\s*(播放|观看|弹幕).*$")
    private val leadingCollectionPrefixRegex = Regex("^合集\\s*[·•]\\s*第\\d+集\\s+")
    private val pureAsciiHandleRegex = Regex("^[A-Za-z0-9_.-]{2,16}$")

    private val invalidTitleExact = setOf(
        "继续播放", "点击播放", "暂停播放", "重新播放", "下一集", "自动连播",
        "视频同款", "立即购买", "视频同款 立即购买", "去看看", "查看详情", "立即下载",
        "点击重试", "正在加载", "加载中", "后台播放", "听视频", "小窗播放", "投屏",
        "打开App", "登录查看更多", "查看更多", "展开全部", "收起", "倍速", "清晰度",
        "相关回复", "全部回复", "热门评论", "全部评论", "精选评论", "评论详情", "评论区",
        "查看对话", "展开更多回复", "收起回复", "按热度", "按时间", "相关评论"
    )

    private val invalidTitleSubstrings = listOf(
        "视频同款", "立即购买", "点击进入空间页", "未经作者授权", "禁止转载",
        "发条友善的评论", "发一条友善的评论", "友善的评论", "点我发弹幕", "弹幕礼仪", "领券购买",
        "点击屏幕继续", "继续播放", "打开哔哩哔哩", "开启小窗", "升级大会员", "开通大会员",
        "相关回复共", "查看全部回复", "展开更多回复"
    )

    private val pureUiNoise = setOf(
        "首页", "动态", "会员购", "我的", "推荐", "热门", "追番", "影视", "直播",
        "更多", "不感兴趣", "稍后再看", "点赞", "不喜欢", "投币", "收藏", "转发", "评论",
        "关注", "已关注", "+ 关注", "发送", "弹幕", "全屏", "返回", "搜索", "分享", "简介",
        "动画", "番剧", "国创", "音乐", "舞蹈", "游戏", "知识", "科技", "运动",
        "汽车", "生活", "美食", "动物圈", "鬼畜", "时尚", "娱乐", "竖屏", "新发布",
        "全部", "综合", "筛选", "发布", "消息", "历史", "缓存", "设置", "继续播放",
        "选集", "合集", "清晰度", "倍速", "投屏", "听视频", "笔记", "字幕"
    )

    /**
     * 清洗视频/内容标题：去除不可见方向字符、尾部混入的「9.6万播放」等统计尾巴及冗余空白。
     */
    fun sanitizeContentTitle(raw: String): String {
        var s = raw
            .replace("\u200e", "")
            .replace("\u200f", "")
            .replace("\u200b", "")
            .replace('\r', '\n')
            .trim()
        // Drop trailing metadata lines like "\n9.6万播放  0"
        val lines = s.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.size > 1) {
            val firstClean = lines.firstOrNull { line ->
                !countRegex.matches(line) &&
                    !durationRegex.matches(line) &&
                    !isMetaSentence(line) &&
                    !bvidStartRegex.matches(line)
            }
            if (firstClean != null) s = firstClean
        }
        s = trailingPlayMetaRegex.replace(s, "")
        s = leadingCollectionPrefixRegex.replace(s, "")
        return cleanToken(s)
    }

    /**
     * 严格判定一段文本是否为无意义的播放器/广告/UP主空间提示，防止污染记忆海或误入缓存键！
     */
    fun isInvalidContentTitle(raw: String): Boolean {
        val cleaned = sanitizeContentTitle(raw)
        if (cleaned.length < 4) return true
        if (cleaned in pureUiNoise || cleaned in invalidTitleExact) return true
        if (countRegex.matches(cleaned) || durationRegex.matches(cleaned) || isMetaSentence(cleaned)) return true
        if (replyCountRegex.matches(cleaned) || commentHeaderRegex.matches(cleaned) || replyPrefixRegex.matches(cleaned)) return true
        if (commentDateIpRegex.matches(cleaned)) return true
        if (upProfileDescRegex.matches(cleaned) || upPrefixOnlyRegex.matches(cleaned)) return true
        if (bvidStartRegex.matches(cleaned)) return true
        if (invalidTitleSubstrings.any { cleaned.contains(it, ignoreCase = true) }) return true
        // Single short ASCII handle without spaces (e.g. "aleck099") is an author username, not a video title
        if (pureAsciiHandleRegex.matches(cleaned)) return true
        return false
    }

    fun isNoiseOrMetaForTitle(raw: String): Boolean = isInvalidContentTitle(raw)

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
        if (cls.contains("videodetail") ||
            cls.contains("unitedvideodetail") ||
            cls.contains("unitedbizdetail") ||
            cls.contains("theseus.detail") ||
            cls.contains("storyactivity") ||
            cls.contains("storydetail") ||
            cls.contains("playeractivity")
        ) {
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
                it.contains("comment_container") ||
                it.contains("reply_list") ||
                it.contains("comment_recycler") ||
                it.contains("tabs_back_board")
        }
        val hasPlayerMarker = allIds.any {
            it.contains("player_container") ||
                it.contains("video_player") ||
                it.contains("video_container") ||
                it.contains("video_area_float_layer_container") ||
                it.contains("danmaku_view") ||
                it.contains("play_pause") ||
                it.contains("story_video") ||
                it.contains("story_player")
        }
        if ((hasDetailMarker && hasPlayerMarker) || allIds.any { it.contains("comment_input") || it.contains("comment_edit") || it.contains("reply_input") || it.contains("comment_container") }) {
            return BilibiliScene.VIDEO_PLAYER
        }

        val screenTexts = mutableListOf<String>()
        collectTexts(root, screenTexts, limit = 240)
        val hasCommentOrPlayerInput = screenTexts.any { raw ->
            val t = raw.trim()
            t.contains("发条友善的评论") ||
                t.contains("友善的评论") ||
                t.contains("点我发弹幕") ||
                t.contains("弹幕礼仪") ||
                t.contains("发一条友善的评论") ||
                t == "评论详情" ||
                t == "相关视频" ||
                t.startsWith("回复 @") ||
                Regex("^共\\d+条回复$").matches(t)
        }
        val hasDetailIntroCommentTabs = screenTexts.any { it.trim() == "简介" } &&
            screenTexts.any { it.trim() == "评论" || it.trim().startsWith("评论 ") || Regex("^评论\\d+").matches(it.trim()) }
        val hasCommentSortBar = screenTexts.any { it.trim() == "按热度" || it.trim() == "最热" } &&
            screenTexts.any { it.trim() == "按时间" || it.trim() == "最新" || it.trim() == "相关评论" || it.trim() == "热门评论" }
        if (hasCommentOrPlayerInput || hasCommentSortBar || hasDetailIntroCommentTabs) {
            return BilibiliScene.VIDEO_PLAYER
        }

        val hasBottomHomeTabs = listOf("首页", "关注", "动态", "会员购", "我的", "推荐", "热门").count { tab ->
            screenTexts.any { it.trim() == tab }
        } >= 2

        if (findFeedScrollContainer(root, screenWidth, screenHeight) != null) {
            if (hasBottomHomeTabs) return BilibiliScene.FEED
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
        val chrome = findHomeChromeAnchors(root, screenWidth, screenHeight, density, feedContainer)
        val chromeTop = chrome.clipTop
        val chromeBottom = chrome.clipBottom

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
            feedContainerBounds = feedContainer?.bounds,
            headerAnchorRef = chrome.headerAnchorRef,
            headerAnchorOffsetPx = chrome.headerAnchorOffsetPx,
            footerAnchorRef = chrome.footerAnchorRef,
            footerAnchorOffsetPx = chrome.footerAnchorOffsetPx
        )
    }

    fun extractPlayingVideo(
        root: UiNodeSnapshot,
        screenWidth: Int = 1080,
        screenHeight: Int = 2400
    ): PlayingVideoInfo? {
        val allTexts = mutableListOf<String>()
        collectTexts(root, allTexts, limit = 120)

        // Extract UP author (from explicit author viewId OR from accessibility description "up主xxx，8954粉丝...")
        val byIdAuthor = findTextByIdHints(root, listOf("up_name", "author_name", "owner_name", "upper_name", "author", "owner", "upper"))
            ?.let { cleanToken(it) }
            ?.takeIf { it.isNotBlank() && it !in pureUiNoise && !upProfileDescRegex.matches(it) }
        val descAuthor = allTexts.firstNotNullOfOrNull { t ->
            Regex("^up主([^，,。\\s]{1,24})[，,]\\s*[\\d.]+[万亿]?粉丝", RegexOption.IGNORE_CASE)
                .find(cleanToken(t))?.groupValues?.get(1)?.trim()
        }
        val author = (byIdAuthor ?: descAuthor).orEmpty().take(30)
        val normAuthor = normalizeForCompare(author)

        val playerBottom = findPlayerOnlyBottom(root, screenWidth, screenHeight)
        val actionBarTop = findTripleActionBarTop(root, screenHeight, playerBottom)

        // Priority 1: Explicit video-detail title viewId (strictly excluding ad/goods/player/up/relate IDs!)
        val strictIdTitle = findValidPlayingTitleById(
            root = root,
            hints = listOf("detail_title", "video_info_title", "video_title", "media_title", "desc_title"),
            minTop = playerBottom - 20,
            maxBottom = if (actionBarTop > playerBottom) actionBarTop + 40 else screenHeight,
            normAuthor = normAuthor
        )

        // Priority 2: Prominent visible TextView.text strictly inside the header band [playerBottom .. actionBarTop]
        // (ignores contentDescription so "up主xxx，8954粉丝..." NEVER hijacks the real video title!)
        val headerBandTitle = if (strictIdTitle == null && actionBarTop > playerBottom + 40) {
            findBestTextInBand(
                root = root,
                minTop = playerBottom - 10,
                maxBottom = actionBarTop + 16,
                screenWidth = screenWidth,
                normAuthor = normAuthor
            )
        } else null

        // Priority 3: Generic "title" viewId inside the upper detail region (excluding ad/player/goods/relate)
        val genericIdTitle = strictIdTitle ?: headerBandTitle ?: findValidPlayingTitleById(
            root = root,
            hints = listOf("title"),
            minTop = playerBottom - 20,
            maxBottom = if (actionBarTop > playerBottom) actionBarTop + 40 else (screenHeight * 0.68f).toInt(),
            normAuthor = normAuthor
        )

        // Priority 4: Clean TextView.text fallback (STRICTLY node.text only — never UP card contentDescription!)
        val fallbackTextTitle = genericIdTitle ?: run {
            val plainTexts = mutableListOf<String>()
            collectVisibleNodeTextsOnly(root, plainTexts, minTop = playerBottom - 10, maxBottom = (screenHeight * 0.72f).toInt(), limit = 60)
            plainTexts
                .map { sanitizeContentTitle(it) }
                .firstOrNull { cand ->
                    cand.length >= 6 &&
                        !isInvalidContentTitle(cand) &&
                        (normAuthor.isBlank() || normalizeForCompare(cand) != normAuthor)
                }
        }

        val chosenTitle = (fallbackTextTitle ?: return null)
            .let { sanitizeContentTitle(it) }
            .takeIf { !isInvalidContentTitle(it) }
            ?: return null

        // Only keep a VERIFIED direct BV URL from screen; NEVER fabricate a search URL as a video link!
        val directUrl = allTexts.firstNotNullOfOrNull { ContentUrlHelper.extractBilibiliDirectUrl(it) }.orEmpty()
        val pageTags = extractDetailPageTags(root, chosenTitle, author, screenWidth, screenHeight)

        return PlayingVideoInfo(
            title = chosenTitle.take(86),
            author = author,
            sourceApp = "Bilibili",
            sourceUrl = directUrl,
            tags = pageTags
        )
    }

    private fun findPlayerOnlyBottom(root: UiNodeSnapshot, screenWidth: Int, screenHeight: Int): Int {
        var bottom = 0
        fun walk(n: UiNodeSnapshot, depth: Int) {
            if (depth > 14) return
            val entryId = n.viewId.lowercase().substringAfter(":id/", n.viewId.lowercase())
            val b = n.bounds
            if ((entryId.contains("player_container") || entryId.contains("video_player") || entryId.contains("video_surface")) &&
                b.width >= screenWidth * 0.65f &&
                b.bottom in (screenHeight * 0.16f).toInt()..(screenHeight * 0.50f).toInt()
            ) {
                if (b.bottom > bottom) bottom = b.bottom
            }
            val t = n.text.trim()
            if ((t == "简介" || t.contains("点我发弹幕")) &&
                b.bottom in (screenHeight * 0.22f).toInt()..(screenHeight * 0.50f).toInt() &&
                b.height in 1..200
            ) {
                if (b.bottom > bottom) bottom = b.bottom
            }
            for (c in n.children) walk(c, depth + 1)
        }
        walk(root, 0)
        return bottom
    }

    private fun findTripleActionBarTop(root: UiNodeSnapshot, screenHeight: Int, minTop: Int): Int {
        var top = Int.MAX_VALUE
        val actionWords = setOf("点赞", "不喜欢", "投币", "收藏", "转发", "分享")
        fun walk(n: UiNodeSnapshot, depth: Int) {
            if (depth > 16) return
            val entryId = n.viewId.lowercase().substringAfter(":id/", n.viewId.lowercase())
            val t = n.text.trim()
            val d = n.contentDescription.trim()
            val b = n.bounds
            val isAction = entryId.contains("like_layout") || entryId.contains("coin_layout") || entryId.contains("fav_layout") ||
                t in actionWords || d in actionWords
            if (isAction && b.top > minTop + 40 && b.top < (screenHeight * 0.85f).toInt() && b.height in 1..260) {
                if (b.top < top) top = b.top
            }
            for (c in n.children) walk(c, depth + 1)
        }
        walk(root, 0)
        return if (top == Int.MAX_VALUE) 0 else top
    }

    private data class DetailChromeAnchor(
        val clipTop: Int,
        val anchorRef: Any?,
        val offsetPx: Int
    )

    private fun findDetailIntroAndActionBottomAnchor(
        root: UiNodeSnapshot,
        screenWidth: Int,
        screenHeight: Int,
        minTop: Int,
        density: Float
    ): DetailChromeAnchor {
        var lowestHeaderBottom = minTop
        var lowestRef: Any? = null
        val padPx = (6f * density).toInt()
        val actionWords = setOf("点赞", "不喜欢", "投币", "收藏", "转发", "分享", "缓存")
        fun walk(n: UiNodeSnapshot, depth: Int) {
            if (depth > 18) return
            val entryId = n.viewId.lowercase().substringAfter(":id/", n.viewId.lowercase())
            val b = n.bounds
            if (b.bottom <= minTop || b.top >= (screenHeight * 0.88f).toInt()) {
                for (c in n.children) walk(c, depth + 1)
                return
            }
            val t = n.text.trim()
            val d = n.contentDescription.trim()

            // 1. Triple-action bar (点赞 / 投币 / 收藏 / 转发)
            val isActionBar = entryId.contains("like_layout") ||
                entryId.contains("coin_layout") ||
                entryId.contains("fav_layout") ||
                entryId.contains("share_layout") ||
                entryId.contains("action_bar") ||
                ((t in actionWords || d in actionWords) && b.height < (95f * density).toInt())

            // 2. Expanded video intro / BV / copyright / tags header (NEVER veil!)
            val isIntroDesc = entryId.contains("desc_tv") ||
                entryId.contains("detail_desc") ||
                entryId.contains("detail_title") ||
                entryId.contains("video_info") ||
                entryId.contains("tag_layout") ||
                entryId.contains("tags_layout") ||
                t.contains("未经作者授权") ||
                t.contains("禁止转载") ||
                bvidStartRegex.matches(t) ||
                t.contains("视频同款") ||
                d.contains("点击进入空间页")

            if ((isActionBar || isIntroDesc) && b.height < (screenHeight * 0.42f).toInt()) {
                val candBottom = b.bottom + padPx
                if (candBottom > lowestHeaderBottom && candBottom < (screenHeight * 0.84f).toInt()) {
                    lowestHeaderBottom = candBottom
                    lowestRef = n.rawRef
                }
            }
            for (c in n.children) walk(c, depth + 1)
        }
        walk(root, 0)
        return DetailChromeAnchor(lowestHeaderBottom, lowestRef, padPx)
    }

    private fun findValidPlayingTitleById(
        root: UiNodeSnapshot,
        hints: List<String>,
        minTop: Int,
        maxBottom: Int,
        normAuthor: String
    ): String? {
        val blockedIdParts = listOf("ad_", "goods", "shop", "player", "toast", "up_", "owner", "author", "relate", "rcmd", "banner", "comment", "reply")
        fun walk(n: UiNodeSnapshot, depth: Int): String? {
            if (depth > 18) return null
            val entryId = n.viewId.lowercase().substringAfter(":id/", n.viewId.lowercase())
            if (entryId.isNotEmpty() && hints.any { entryId.contains(it) } && blockedIdParts.none { entryId.contains(it) }) {
                val hasBounds = n.bounds.width > 0 && n.bounds.height > 0
                val inBand = !hasBounds || (n.bounds.top >= minTop && n.bounds.bottom <= maxBottom)
                if (inBand && n.text.isNotBlank()) {
                    val cleaned = sanitizeContentTitle(n.text)
                    if (!isInvalidContentTitle(cleaned) && (normAuthor.isBlank() || normalizeForCompare(cleaned) != normAuthor)) {
                        return cleaned
                    }
                }
            }
            for (c in n.children) {
                walk(c, depth + 1)?.let { return it }
            }
            return null
        }
        return walk(root, 0)
    }

    private fun findBestTextInBand(
        root: UiNodeSnapshot,
        minTop: Int,
        maxBottom: Int,
        screenWidth: Int,
        normAuthor: String
    ): String? {
        val candidates = mutableListOf<Pair<Int, String>>() // top to cleaned text
        fun walk(n: UiNodeSnapshot, depth: Int) {
            if (depth > 18) return
            val entryId = n.viewId.lowercase().substringAfter(":id/", n.viewId.lowercase())
            if (entryId.contains("danmaku") || entryId.contains("ad_") || entryId.contains("goods") || entryId.contains("shop")) return
            val b = n.bounds
            if (n.text.isNotBlank() && b.top >= minTop && b.bottom <= maxBottom && b.width >= screenWidth * 0.30f) {
                val cleaned = sanitizeContentTitle(n.text)
                if (!isInvalidContentTitle(cleaned) && (normAuthor.isBlank() || normalizeForCompare(cleaned) != normAuthor)) {
                    candidates.add(b.top to cleaned)
                }
            }
            for (c in n.children) walk(c, depth + 1)
        }
        walk(root, 0)
        // Highest (closest below UP bar) substantial video title wins
        return candidates.sortedWith(compareBy<Pair<Int, String>> { it.first / 60 }.thenByDescending { it.second.length })
            .firstOrNull()?.second
    }

    private fun collectVisibleNodeTextsOnly(
        node: UiNodeSnapshot,
        out: MutableList<String>,
        minTop: Int,
        maxBottom: Int,
        limit: Int
    ) {
        if (out.size >= limit) return
        val entryId = node.viewId.lowercase().substringAfter(":id/", node.viewId.lowercase())
        if (entryId.contains("danmaku") || entryId.contains("ad_") || entryId.contains("goods") || entryId.contains("shop")) return
        val hasBounds = node.bounds.width > 0 && node.bounds.height > 0
        val inBand = !hasBounds || (node.bounds.top >= minTop && node.bounds.bottom <= maxBottom)
        if (inBand && node.text.isNotBlank()) {
            out.add(node.text)
        }
        for (c in node.children) {
            if (out.size >= limit) return
            collectVisibleNodeTextsOnly(c, out, minTop, maxBottom, limit)
        }
    }

    /**
     * 提取 B 站播放页下方「相关推荐」视频卡片（同时支持传统横排单列与新版竖屏/简介页双列网格！），
     * 严格裁剪在播放器/简介栏、当前视频简介（含展开状态）与三连操作栏下方，
     * 绝不遮挡正在播放的视频画面、当前视频标题/简介/三连区/标签，也绝不在评论区误触发遮挡。
     */
    fun extractDetailRecommendations(
        root: UiNodeSnapshot,
        playingTitle: String?,
        screenWidth: Int,
        screenHeight: Int,
        density: Float = 2.75f
    ): FeedExtractionResult {
        if (screenWidth <= 0 || screenHeight <= 0) {
            return FeedExtractionResult(emptyList(), 0, screenHeight, null)
        }
        if (isViewingDetailCommentsTab(root)) {
            return FeedExtractionResult(emptyList(), 0, screenHeight, null)
        }

        val playerChrome = findVideoPlayerClipTopAnchor(root, screenWidth, screenHeight, density)
        val playerClipTop = playerChrome.clipTop
        val introAnchor = findDetailIntroAndActionBottomAnchor(root, screenWidth, screenHeight, playerClipTop, density)
        val headerSafeTop = introAnchor.clipTop
        val recContainer = findDetailRelatedScrollContainer(root, screenWidth, screenHeight, playerClipTop)
        val clipTop = maxOf(playerClipTop, headerSafeTop, recContainer?.bounds?.top ?: 0)
        val clipBottom = (recContainer?.bounds?.bottom ?: screenHeight).coerceAtLeast(clipTop + (80f * density).toInt())

        val normPlaying = playingTitle?.let { normalizeForCompare(it) }?.takeIf { it.length >= 4 }
        val twoColCandidates = mutableListOf<Pair<UiNodeSnapshot, ParsedCardText>>()
        val singleColCandidates = mutableListOf<Pair<UiNodeSnapshot, ParsedCardText>>()

        collectDetailRelatedCards(
            node = recContainer ?: root,
            screenWidth = screenWidth,
            screenHeight = screenHeight,
            clipTop = clipTop,
            clipBottom = clipBottom,
            excludeNormTitle = normPlaying,
            twoColOut = twoColCandidates,
            singleColOut = singleColCandidates
        )

        if (twoColCandidates.isEmpty() && singleColCandidates.isEmpty() && recContainer != null) {
            collectDetailRelatedCards(
                node = root,
                screenWidth = screenWidth,
                screenHeight = screenHeight,
                clipTop = clipTop,
                clipBottom = clipBottom,
                excludeNormTitle = normPlaying,
                twoColOut = twoColCandidates,
                singleColOut = singleColCandidates
            )
        }

        val candidates = if (twoColCandidates.isNotEmpty()) {
            val nonOverlappingSingle = singleColCandidates.filter { (sn, _) ->
                val sb = sn.bounds
                twoColCandidates.none { (tn, _) ->
                    val tb = tn.bounds
                    val iw = (minOf(sb.right, tb.right) - maxOf(sb.left, tb.left)).coerceAtLeast(0)
                    val ih = (minOf(sb.bottom, tb.bottom) - maxOf(sb.top, tb.top)).coerceAtLeast(0)
                    val inter = iw.toLong() * ih.toLong()
                    val minArea = minOf(sb.width.toLong() * sb.height.toLong(), tb.width.toLong() * tb.height.toLong()).coerceAtLeast(1L)
                    inter > minArea * 0.25
                }
            }
            twoColCandidates + nonOverlappingSingle
        } else {
            singleColCandidates
        }

        val results = mutableListOf<ExtractedCardNode>()
        val usedKeys = mutableSetOf<String>()
        val usedRects = mutableListOf<NodeRect>()

        val ordered = candidates.sortedWith(
            compareBy<Pair<UiNodeSnapshot, ParsedCardText>> { it.first.bounds.top / 120 }
                .thenBy { it.first.bounds.left }
                .thenBy { it.first.bounds.width.toLong() * it.first.bounds.height.toLong() }
        )

        for ((node, parsed) in ordered) {
            val rect = node.bounds
            val visTop = rect.top.coerceAtLeast(clipTop)
            val visBottom = rect.bottom.coerceAtMost(clipBottom)
            val visH = (visBottom - visTop).coerceAtLeast(0)
            if (rect.height <= 0 || visH < rect.height * 0.14f) continue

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
            if (results.size >= 14) break
        }

        return FeedExtractionResult(
            items = results,
            viewportClipTop = clipTop,
            viewportClipBottom = clipBottom,
            feedContainerRef = recContainer?.rawRef,
            feedContainerBounds = recContainer?.bounds,
            headerAnchorRef = playerChrome.anchorRef,
            headerAnchorOffsetPx = playerChrome.offsetPx,
            subHeaderGuardRef = introAnchor.anchorRef,
            subHeaderGuardOffsetPx = introAnchor.offsetPx
        )
    }

    fun isRelatedVideoCardGeometry(w: Int, h: Int, screenWidth: Int, screenHeight: Int): Boolean {
        if (w <= 0 || h <= 0 || screenWidth <= 0 || screenHeight <= 0) return false
        val wRatio = w.toFloat() / screenWidth.toFloat()
        val hRatio = h.toFloat() / screenHeight.toFloat()
        val aspectHOverW = h.toFloat() / w.toFloat()
        // Horizontal related video rows under player (left thumbnail + right title/meta)
        return wRatio in 0.80f..1.00f && hRatio in 0.072f..0.24f && aspectHOverW in 0.16f..0.48f
    }

    fun isTwoColRelatedCardGeometry(w: Int, h: Int, screenWidth: Int, screenHeight: Int): Boolean {
        if (w <= 0 || h <= 0 || screenWidth <= 0 || screenHeight <= 0) return false
        val wRatio = w.toFloat() / screenWidth.toFloat()
        val hRatio = h.toFloat() / screenHeight.toFloat()
        val aspectHOverW = h.toFloat() / w.toFloat()
        // Modern Bilibili portrait/detail 2-column related video grid cards (under 简介 -> 相关视频)
        return wRatio in 0.36f..0.55f && hRatio in 0.115f..0.46f && aspectHOverW in 0.68f..2.05f
    }

    fun isCommentSignalText(raw: String): Boolean {
        val t = raw.trim()
        if (t.isEmpty()) return false
        return t.contains("发条友善的评论") ||
            t.contains("友善的评论") ||
            t.contains("发一条友善的评论") ||
            t.contains("善语结善缘") ||
            t.contains("爱评论的人") ||
            t.contains("评论详情") ||
            t.contains("相关回复共") ||
            t.contains("UP主觉得很赞") ||
            t.contains("IP属地") ||
            t.contains("解锁「专属视频」") ||
            t == "点踩" ||
            t == "查看对话" ||
            t.startsWith("回复 @") ||
            replyCountRegex.matches(t) ||
            commentDateIpRegex.matches(t) ||
            commentEmoteRegex.containsMatchIn(t)
    }

    fun hasStrictVideoPlaybackMeta(tokens: List<String>): Boolean {
        return tokens.any { raw ->
            val t = cleanToken(raw)
            durationRegex.matches(t) ||
                t.startsWith("时长") ||
                t.endsWith("播放") ||
                t.endsWith("观看") ||
                t.endsWith("弹幕") ||
                Regex("^\\d+分\\d+秒$").matches(t)
        }
    }

    private fun isViewingDetailCommentsTab(root: UiNodeSnapshot): Boolean {
        val ids = mutableListOf<String>()
        collectViewIds(root, ids, limit = 220)
        if (ids.any {
                it.contains("comment_list") ||
                    it.contains("reply_list") ||
                    it.contains("comment_recycler") ||
                    it.contains("comment_input") ||
                    it.contains("comment_edit") ||
                    it.contains("reply_input") ||
                    it.contains("comment_detail") ||
                    it.contains("floor_recycler")
            }
        ) {
            return true
        }
        val texts = mutableListOf<String>()
        collectTexts(root, texts, limit = 200)
        val hasCommentPrompt = texts.any { raw ->
            val t = raw.trim()
            t.contains("发条友善的评论") ||
                t.contains("友善的评论") ||
                t.contains("发一条友善的评论") ||
                t.contains("善语结善缘") ||
                t.contains("爱评论的人") ||
                t.contains("评论详情") ||
                t.contains("相关回复共") ||
                t.contains("UP主觉得很赞") ||
                t.contains("解锁「专属视频」") ||
                t == "查看对话" ||
                t.startsWith("回复 @") ||
                replyCountRegex.matches(t)
        }
        val hasSortBar = texts.any { it.trim() == "按热度" || it.trim() == "最热" || it.trim() == "热门评论" } &&
            texts.any { it.trim() == "按时间" || it.trim() == "按最新" || it.trim() == "最新" || it.trim() == "最新评论" || it.trim() == "热门评论" }
        val commentDateHits = texts.count { commentDateIpRegex.matches(it.trim()) }
        val emoteHits = texts.count { commentEmoteRegex.containsMatchIn(it) }
        val dislikeHits = texts.count { it.trim() == "点踩" }
        return hasCommentPrompt || hasSortBar || commentDateHits >= 2 || dislikeHits >= 2 || (commentDateHits >= 1 && (emoteHits >= 1 || dislikeHits >= 1))
    }

    private fun findVideoPlayerClipTopAnchor(
        root: UiNodeSnapshot,
        screenWidth: Int,
        screenHeight: Int,
        density: Float
    ): DetailChromeAnchor {
        var bottom = 0
        var bestRef: Any? = null
        var bestOffset = 0
        val tabPad = (6f * density).toInt()

        fun walk(n: UiNodeSnapshot, depth: Int) {
            if (depth > 16) return
            val entryId = n.viewId.lowercase().substringAfter(":id/", n.viewId.lowercase())
            val b = n.bounds
            if ((entryId.contains("player_container") || entryId.contains("video_player") || entryId.contains("video_surface") || entryId == "tabs_back_board") &&
                b.width >= screenWidth * 0.65f &&
                b.bottom in (screenHeight * 0.06f).toInt()..(screenHeight * 0.54f).toInt()
            ) {
                if (b.bottom > bottom) {
                    bottom = b.bottom
                    bestRef = n.rawRef
                    bestOffset = 0
                }
            }
            val t = n.text.trim()
            if ((t == "简介" || t == "评论" || t.startsWith("评论 ") || t.contains("点我发弹幕")) &&
                b.bottom in (screenHeight * 0.04f).toInt()..(screenHeight * 0.55f).toInt() &&
                b.height in 1..(72f * density).toInt()
            ) {
                val cand = b.bottom + tabPad
                if (cand > bottom) {
                    bottom = cand
                    bestRef = n.rawRef
                    bestOffset = tabPad
                }
            }
            for (c in n.children) walk(c, depth + 1)
        }
        walk(root, 0)
        val finalTop = if (bottom > 0) bottom else (screenHeight * 0.14f).toInt()
        return DetailChromeAnchor(finalTop, bestRef, bestOffset)
    }

    private fun findDetailRelatedScrollContainer(
        root: UiNodeSnapshot,
        screenWidth: Int,
        screenHeight: Int,
        minTop: Int
    ): UiNodeSnapshot? {
        var best: UiNodeSnapshot? = null
        var bestScore = 0L
        fun walk(n: UiNodeSnapshot) {
            val cls = n.className.lowercase()
            val id = n.viewId.lowercase()
            val isListLike = n.isScrollable || cls.contains("recyclerview") || cls.contains("listview")
            if (isListLike &&
                !cls.contains("viewpager") &&
                !id.contains("tab") &&
                !id.contains("comment") &&
                !id.contains("tag") &&
                n.bounds.width >= screenWidth * 0.78f &&
                n.bounds.bottom > minTop + 120 &&
                n.bounds.height >= screenHeight * 0.28f
            ) {
                val area = n.bounds.width.toLong() * n.bounds.height.toLong()
                // Prefer deeper/inner RecyclerView (if same or slightly smaller area, deeper wins)
                val score = area
                if (best == null || score <= bestScore) {
                    best = n
                    bestScore = score
                }
            }
            for (c in n.children) walk(c)
        }
        walk(root)
        return best
    }

    private fun collectDetailRelatedCards(
        node: UiNodeSnapshot,
        screenWidth: Int,
        screenHeight: Int,
        clipTop: Int,
        clipBottom: Int,
        excludeNormTitle: String?,
        twoColOut: MutableList<Pair<UiNodeSnapshot, ParsedCardText>>,
        singleColOut: MutableList<Pair<UiNodeSnapshot, ParsedCardText>>
    ): Int {
        val twoStart = twoColOut.size
        val singleStart = singleColOut.size
        var childMatched = 0
        for (child in node.children) {
            childMatched += collectDetailRelatedCards(
                child, screenWidth, screenHeight, clipTop, clipBottom, excludeNormTitle, twoColOut, singleColOut
            )
        }

        val b = node.bounds
        if (b.bottom <= clipTop || b.top >= clipBottom) return childMatched
        if (node.isScrollable) return childMatched

        val entryId = node.viewId.lowercase().substringAfter(":id/", node.viewId.lowercase())
        if (entryId.contains("danmaku") || entryId.contains("barrage") || entryId.contains("player") ||
            entryId.contains("toolbar") || entryId.contains("action_bar") || entryId.contains("owner") ||
            entryId.contains("up_info") || entryId.contains("tag") || entryId.contains("desc_tv") ||
            entryId.contains("detail_desc") || entryId.contains("intro") || entryId.contains("goods") ||
            entryId.contains("shop") || entryId.contains("comment") || entryId.contains("reply") ||
            entryId.contains("floor")
        ) {
            return childMatched
        }

        val isTwoCol = isTwoColRelatedCardGeometry(b.width, b.height, screenWidth, screenHeight)
        val isSingleCol = !isTwoCol && isRelatedVideoCardGeometry(b.width, b.height, screenWidth, screenHeight)

        // Upgrade single matched inner sub-container to its true outer card root (e.g. including author row / padding),
        // while NEVER collapsing a 2-column row wrapper that holds 2 distinct cards!
        if (childMatched > 0) {
            val singleTwoColChild = childMatched == 1 && (twoColOut.size - twoStart) == 1 && (singleColOut.size - singleStart) == 0
            val singleRowChild = childMatched == 1 && (singleColOut.size - singleStart) == 1 && (twoColOut.size - twoStart) == 0
            if ((isTwoCol && singleTwoColChild) || (isSingleCol && singleRowChild)) {
                val upgraded = tryParseDetailRelatedCard(node, entryId, screenWidth, excludeNormTitle)
                if (upgraded != null) {
                    if (isTwoCol) {
                        twoColOut[twoColOut.lastIndex] = node to upgraded
                    } else {
                        singleColOut[singleColOut.lastIndex] = node to upgraded
                    }
                }
            }
            return childMatched
        }

        if (!isTwoCol && !isSingleCol) return 0
        val parsed = tryParseDetailRelatedCard(node, entryId, screenWidth, excludeNormTitle) ?: return 0

        if (isTwoCol) {
            twoColOut.add(node to parsed)
        } else {
            singleColOut.add(node to parsed)
        }
        return 1
    }

    private fun tryParseDetailRelatedCard(
        node: UiNodeSnapshot,
        entryId: String,
        screenWidth: Int,
        excludeNormTitle: String?
    ): ParsedCardText? {
        val preferredTitle = findTextByIdHints(node, listOf("title", "desc"))
            ?.let { sanitizeContentTitle(it) }
            ?.takeIf { !isInvalidContentTitle(it) }

        val tokens = mutableListOf<String>()
        collectTextsSkippingDanmaku(node, tokens, limit = 16)

        // Exclude triple-action bar, expanded intro/BV copyright, UP profile, shopping strip, AND ANY comment item!
        val hasActionRow = listOf("点赞", "投币", "收藏", "转发", "不喜欢").count { act ->
            tokens.any { it.contains(act) }
        } >= 2
        if (hasActionRow || tokens.any { raw ->
                val t = raw.trim()
                t == "+ 关注" || t == "已关注" || t == "简介" || t == "回复" || t == "热评" || t == "置顶" ||
                    t.contains("未经作者授权") || t.contains("禁止转载") ||
                    t.contains("点击进入空间页") || t.contains("视频同款") ||
                    t.contains("立即购买") || bvidStartRegex.matches(t) ||
                    isCommentSignalText(t)
            }
        ) {
            return null
        }

        val parsed = parseCardTexts(tokens, preferredTitle = preferredTitle) ?: return null

        // Require STRICT video-card signal on detail page:
        // EITHER genuine video playback metadata (播放/观看/弹幕/时长/mm:ss — NOT bare comment like counts or "昨天 03:32"!),
        // OR a true landscape video cover (w >= h * 1.25f — rejects 1:1 user avatars!), OR explicit relate/rcmd viewId!
        val looksLikeRelatedCard = hasStrictVideoPlaybackMeta(tokens) ||
            entryId.contains("relate") ||
            entryId.contains("rcmd") ||
            entryId.contains("recommend") ||
            hasLandscapeVideoCoverChild(node, screenWidth)
        if (!looksLikeRelatedCard) return null

        if (excludeNormTitle != null) {
            val normCard = normalizeForCompare(parsed.title)
            if (normCard == excludeNormTitle ||
                (normCard.length >= 8 && excludeNormTitle.contains(normCard.take(12))) ||
                (excludeNormTitle.length >= 8 && normCard.contains(excludeNormTitle.take(12)))
            ) {
                return null
            }
        }
        return parsed
    }

    private fun hasLandscapeVideoCoverChild(node: UiNodeSnapshot, screenWidth: Int, depth: Int = 0): Boolean {
        if (depth > 4) return false
        val isImg = node.className.contains("Image", ignoreCase = true) ||
            node.className.contains("Drawee", ignoreCase = true)
        val w = node.bounds.width
        val h = node.bounds.height
        // Real Bilibili related video covers are landscape (~16:10), whereas comment user avatars are 1:1 squares!
        if (isImg && w >= (screenWidth * 0.22f).toInt().coerceAtLeast(180) && h >= 80 && w >= (h * 1.25f).toInt()) {
            return true
        }
        for (c in node.children) {
            if (hasLandscapeVideoCoverChild(c, screenWidth, depth + 1)) return true
        }
        return false
    }

    private fun extractDetailPageTags(
        root: UiNodeSnapshot,
        playingTitle: String,
        author: String,
        screenWidth: Int,
        screenHeight: Int
    ): List<String> {
        val out = LinkedHashSet<String>()
        val normTitle = normalizeForCompare(playingTitle)
        val normAuthor = normalizeForCompare(author)

        fun walk(n: UiNodeSnapshot, depth: Int) {
            if (depth > 18 || out.size >= 10) return
            val entryId = n.viewId.lowercase().substringAfter(":id/", n.viewId.lowercase())
            if (entryId.contains("danmaku") || entryId.contains("comment") || entryId.contains("reply")) return

            val rawText = cleanToken(n.text)
            if (rawText.length in 2..14 && !isNoiseToken(rawText) && !isMetaSentence(rawText)) {
                val norm = normalizeForCompare(rawText)
                val notSelf = norm != normTitle && (normAuthor.isBlank() || norm != normAuthor)
                if (notSelf) {
                    val isTagId = entryId.contains("tag") ||
                        entryId.contains("channel") ||
                        entryId.contains("topic") ||
                        entryId.contains("label")
                    val isHashChip = rawText.startsWith("#") && rawText.length >= 3
                    val isTagChipShape = n.isClickable &&
                        n.bounds.width in 1..(screenWidth * 0.40f).toInt() &&
                        n.bounds.height in 1..(screenHeight * 0.048f).toInt() &&
                        n.bounds.top in (screenHeight * 0.30f).toInt()..(screenHeight * 0.72f).toInt()

                    if ((isTagId || isHashChip || isTagChipShape) && LocalTopicClassifier.isUsefulTag(rawText)) {
                        val cleaned = LocalTopicClassifier.cleanTag(rawText)
                        if (cleaned !in pureUiNoise && cleaned.length in 2..12) {
                            out.add(cleaned)
                        }
                    }
                }
            }
            for (c in n.children) walk(c, depth + 1)
        }
        walk(root, 0)
        return out.toList()
    }

    private fun normalizeForCompare(raw: String): String = raw.trim()
        .lowercase()
        .replace(Regex("[\\s\\p{Punct}，。！？、：；“”‘’【】（）《》…]+"), "")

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
     * 关键修正（v4.9）：
     * 1. 只有同时满足卡片尺寸 AND 成功解析出有效标题的节点才会被认定为卡片；
     * 2. 若一个合法的单卡片外层容器（如双列 CardView）只包裹了 1 个匹配的子容器（如不含作者行的内层包装），
     *    自动升级为外层 CardView，彻底杜绝遮罩漏盖卡片底部 UP 主行或左右留白！
     * 3. 若外层是横跨双列的 RowWrapper（包裹 2 张卡），保留各自独立的双列卡绝不合并。
     */
    private fun collectValidLeafCards(
        node: UiNodeSnapshot,
        screenWidth: Int,
        screenHeight: Int,
        clipTop: Int,
        clipBottom: Int,
        twoColOut: MutableList<Pair<UiNodeSnapshot, ParsedCardText>>,
        singleColOut: MutableList<Pair<UiNodeSnapshot, ParsedCardText>>
    ): Int {
        val twoStart = twoColOut.size
        val singleStart = singleColOut.size
        var childMatchedCount = 0
        for (child in node.children) {
            childMatchedCount += collectValidLeafCards(child, screenWidth, screenHeight, clipTop, clipBottom, twoColOut, singleColOut)
        }

        val b = node.bounds
        val wRatio = b.width.toFloat() / screenWidth.toFloat()
        val hRatio = b.height.toFloat() / screenHeight.toFloat()
        val aspectHOverW = if (b.width > 0) b.height.toFloat() / b.width.toFloat() else 0f
        val insideViewport = b.bottom > clipTop && b.top < clipBottom
        if (!insideViewport) return childMatchedCount
        if (node.isScrollable && hRatio >= 0.45f) return childMatchedCount

        val entryId = node.viewId.lowercase().substringAfter(":id/", node.viewId.lowercase())
        if (entryId.contains("danmaku") || entryId.contains("barrage") || entryId.contains("video_surface") || entryId.contains("media_player")) {
            return childMatchedCount
        }

        val isTwoCol = !node.isScrollable && wRatio in 0.36f..0.55f && hRatio in 0.13f..0.48f && aspectHOverW in 0.72f..2.10f
        val isSingleCol = wRatio in 0.80f..1.00f && hRatio in 0.11f..0.46f && aspectHOverW in 0.28f..1.20f

        if (childMatchedCount > 0) {
            val singleTwoColChild = childMatchedCount == 1 && (twoColOut.size - twoStart) == 1 && (singleColOut.size - singleStart) == 0
            val singleSpanChild = childMatchedCount == 1 && (singleColOut.size - singleStart) == 1 && (twoColOut.size - twoStart) == 0
            if ((isTwoCol && singleTwoColChild) || (isSingleCol && singleSpanChild)) {
                val upgraded = parseNodeCardText(node)
                if (upgraded != null) {
                    if (isTwoCol) {
                        twoColOut[twoColOut.lastIndex] = node to upgraded
                    } else {
                        singleColOut[singleColOut.lastIndex] = node to upgraded
                    }
                }
            }
            return childMatchedCount
        }

        if (!isTwoCol && !isSingleCol) return 0
        val parsed = parseNodeCardText(node) ?: return 0

        if (isTwoCol) {
            twoColOut.add(node to parsed)
        } else {
            singleColOut.add(node to parsed)
        }
        return 1
    }

    private fun parseNodeCardText(node: UiNodeSnapshot): ParsedCardText? {
        val preferredTitle = findTextByIdHints(node, listOf("title", "desc"))
            ?.let { cleanToken(it) }
            ?.takeIf { it.length >= 4 && !isNoiseToken(it) && !countRegex.matches(it) && !durationRegex.matches(it) }

        val textTokens = mutableListOf<String>()
        collectTextsSkippingDanmaku(node, textTokens, limit = 24)
        return parseCardTexts(textTokens, preferredTitle = preferredTitle)
    }

    private data class HomeChromeAnchors(
        val clipTop: Int,
        val clipBottom: Int,
        val headerAnchorRef: Any?,
        val headerAnchorOffsetPx: Int,
        val footerAnchorRef: Any?,
        val footerAnchorOffsetPx: Int
    )

    /**
     * 精准定位 B 站顶部「直播 / 推荐 / 热门 / 动画 / 影视」标签栏底边与底部「首页 / 关注 / 我的」导航栏顶边，
     * 并返回实时锚点引用供 VeilTrackThread 120Hz 跟随搜索栏折叠/展开动态裁剪！
     */
    fun findHomeChromeBounds(
        root: UiNodeSnapshot,
        screenWidth: Int,
        screenHeight: Int,
        density: Float
    ): Pair<Int, Int> {
        val res = findHomeChromeAnchors(root, screenWidth, screenHeight, density)
        return res.clipTop to res.clipBottom
    }

    private fun findHomeChromeAnchors(
        root: UiNodeSnapshot,
        screenWidth: Int,
        screenHeight: Int,
        density: Float,
        feedContainer: UiNodeSnapshot? = null
    ): HomeChromeAnchors {
        val topTabLabels = setOf("推荐", "热门", "直播", "动画", "影视", "追番")
        val bottomTabLabels = setOf("首页", "关注", "动态", "会员购", "我的")

        val topCandidates = mutableListOf<Pair<String, UiNodeSnapshot>>()
        var detectedFooterTop = screenHeight
        var footerRef: Any? = null

        fun walk(n: UiNodeSnapshot, depth: Int) {
            if (depth > 16) return
            // CRITICAL: Skip scrolling feed RecyclerView so card badges ("直播"/"动画"/"热门") NEVER hijack top tab bar!
            if (feedContainer != null && n === feedContainer) return
            val t = n.text.trim()
            if (t.isNotEmpty() && t.length <= 4) {
                val b = n.bounds
                if (t in topTabLabels && b.bottom in (screenHeight * 0.04f).toInt()..(screenHeight * 0.20f).toInt() && b.height in 1..(80f * density).toInt()) {
                    topCandidates.add(t to n)
                } else if (t in bottomTabLabels && b.top in (screenHeight * 0.82f).toInt()..(screenHeight * 0.98f).toInt() && b.height in 1..(90f * density).toInt()) {
                    if (b.top < detectedFooterTop) {
                        detectedFooterTop = b.top
                        footerRef = n.rawRef
                    }
                }
            }
            for (c in n.children) walk(c, depth + 1)
        }
        walk(root, 0)

        // Require horizontal multi-tab alignment (>= 2 distinct top tabs on same Y row) to reject stray card badges!
        val rowTolPx = (24f * density).toInt()
        val bestTopRow = topCandidates
            .groupBy { (_, node) -> node.bounds.centerY / rowTolPx.coerceAtLeast(1) }
            .values
            .filter { grp -> grp.map { it.first }.distinct().size >= 2 }
            .minByOrNull { grp -> grp.minOf { it.second.bounds.top } }
            ?: topCandidates.takeIf { it.isNotEmpty() }?.let { listOf(it.minBy { c -> c.second.bounds.top }) }

        val bestTopNode = bestTopRow?.maxByOrNull { it.second.bounds.bottom }?.second
        val detectedHeaderBottom = bestTopNode?.bounds?.bottom ?: 0
        val headerRef = bestTopNode?.rawRef

        val headerPad = (5f * density).toInt()
        val footerPad = -(22f * density).toInt()
        val clipTop = if (detectedHeaderBottom > 0) {
            detectedHeaderBottom + headerPad
        } else {
            (116f * density).toInt().coerceAtMost((screenHeight * 0.16f).toInt())
        }
        val clipBottom = if (detectedFooterTop < screenHeight) {
            (detectedFooterTop + footerPad).coerceAtLeast((screenHeight * 0.82f).toInt())
        } else {
            screenHeight - (60f * density).toInt()
        }
        return HomeChromeAnchors(
            clipTop = clipTop,
            clipBottom = clipBottom,
            headerAnchorRef = headerRef,
            headerAnchorOffsetPx = headerPad,
            footerAnchorRef = footerRef,
            footerAnchorOffsetPx = footerPad
        )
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

        // Preserve video playback counts & durations for metaText BEFORE stripping noise for title selection!
        val metaParts = expanded
            .distinct()
            .filter { countRegex.matches(it) || durationRegex.matches(it) || isMetaSentence(it) }

        val cleaned = expanded
            .map { it.removePrefix("视频").trim() }
            .filter { it.isNotBlank() && !isNoiseToken(it) }
            .distinct()

        val title = preferredTitle
            ?.let { sanitizeContentTitle(it) }
            ?.takeIf { !isInvalidContentTitle(it) }
            ?: cleaned
                .map { sanitizeContentTitle(it) }
                .filter { !isInvalidContentTitle(it) }
                .maxByOrNull { it.length }
            ?: return null

        val others = cleaned.filter { sanitizeContentTitle(it) != title }
        val author = others
            .firstOrNull { !countRegex.matches(it) && !durationRegex.matches(it) && !isMetaSentence(it) && it.length in 2..24 }
            .orEmpty()
            .removePrefix("UP主")
            .removePrefix("up主")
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
            token.startsWith("时长") ||
            token.startsWith("轻点两下") ||
            token == "竖版视频" ||
            token == "立即查看>>" ||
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
