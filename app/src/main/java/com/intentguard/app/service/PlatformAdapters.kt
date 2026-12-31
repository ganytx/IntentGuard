package com.intentguard.app.service

import android.content.Context
import android.content.Intent
import android.net.Uri
import com.intentguard.app.data.model.CardSnapshot
import com.intentguard.app.data.model.SupportedApp
import java.net.URLEncoder

/**
 * 跨应用内容平台解析器统一抽象（B 站 / 知乎 / 未来扩展小红书、X 等）：
 * 任何新增平台只需实现本接口并在 PlatformRegistry 注册，即可自动接入全套遮罩、推荐流过滤与记忆海沉淀。
 */
interface ContentPlatformParser {
    val app: SupportedApp

    fun matchesPackage(pkg: String?): Boolean = app.matchesPackage(pkg)

    fun detectScene(
        root: UiNodeSnapshot,
        activityClassName: String,
        screenWidth: Int,
        screenHeight: Int
    ): BilibiliScene

    fun extractFeedWithNodes(
        root: UiNodeSnapshot,
        screenWidth: Int,
        screenHeight: Int,
        density: Float
    ): FeedExtractionResult

    fun extractDetailContent(
        root: UiNodeSnapshot,
        screenWidth: Int = 1080,
        screenHeight: Int = 2400
    ): PlayingVideoInfo?

    fun extractDetailRecommendations(
        root: UiNodeSnapshot,
        playingTitle: String?,
        screenWidth: Int,
        screenHeight: Int,
        density: Float
    ): FeedExtractionResult

    fun isFastCardGeometry(
        w: Int,
        h: Int,
        screenWidth: Int,
        screenHeight: Int,
        isDetailScene: Boolean
    ): Pair<Boolean, Boolean>

    fun parseFastCardTexts(
        tokens: List<String>,
        preferredTitle: String? = null
    ): BilibiliNodeParser.ParsedCardText?

    fun buildCardKey(title: String, author: String = ""): String

    fun isDetailActivityClass(activityClassName: String): Boolean
}

object BilibiliPlatformParser : ContentPlatformParser {
    override val app: SupportedApp = SupportedApp.BILIBILI

    override fun detectScene(
        root: UiNodeSnapshot,
        activityClassName: String,
        screenWidth: Int,
        screenHeight: Int
    ): BilibiliScene = BilibiliNodeParser.detectScene(root, activityClassName, screenWidth, screenHeight)

    override fun extractFeedWithNodes(
        root: UiNodeSnapshot,
        screenWidth: Int,
        screenHeight: Int,
        density: Float
    ): FeedExtractionResult = BilibiliNodeParser.extractFeedWithNodes(root, screenWidth, screenHeight, density)

    override fun extractDetailContent(
        root: UiNodeSnapshot,
        screenWidth: Int,
        screenHeight: Int
    ): PlayingVideoInfo? = BilibiliNodeParser.extractPlayingVideo(root, screenWidth, screenHeight)

    override fun extractDetailRecommendations(
        root: UiNodeSnapshot,
        playingTitle: String?,
        screenWidth: Int,
        screenHeight: Int,
        density: Float
    ): FeedExtractionResult = BilibiliNodeParser.extractDetailRecommendations(
        root = root,
        playingTitle = playingTitle,
        screenWidth = screenWidth,
        screenHeight = screenHeight,
        density = density
    )

    override fun isFastCardGeometry(
        w: Int,
        h: Int,
        screenWidth: Int,
        screenHeight: Int,
        isDetailScene: Boolean
    ): Pair<Boolean, Boolean> {
        return if (isDetailScene) {
            BilibiliNodeParser.isTwoColRelatedCardGeometry(w, h, screenWidth, screenHeight) to
                BilibiliNodeParser.isRelatedVideoCardGeometry(w, h, screenWidth, screenHeight)
        } else {
            BilibiliNodeParser.isTwoColCardGeometry(w, h, screenWidth, screenHeight) to
                BilibiliNodeParser.isSpanningCardGeometry(w, h, screenWidth, screenHeight)
        }
    }

    override fun parseFastCardTexts(
        tokens: List<String>,
        preferredTitle: String?
    ): BilibiliNodeParser.ParsedCardText? = BilibiliNodeParser.parseCardTextsPublic(tokens, preferredTitle)

    override fun buildCardKey(title: String, author: String): String =
        BilibiliNodeParser.buildCardKey(title, author)

    override fun isDetailActivityClass(activityClassName: String): Boolean {
        val low = activityClassName.lowercase()
        return low.contains("videodetail") ||
            low.contains("unitedvideodetail") ||
            low.contains("unitedbizdetail") ||
            low.contains("theseus.detail") ||
            low.contains("playeractivity") ||
            low.contains("story")
    }
}

object ZhihuPlatformParserAdapter : ContentPlatformParser {
    override val app: SupportedApp = SupportedApp.ZHIHU

    override fun detectScene(
        root: UiNodeSnapshot,
        activityClassName: String,
        screenWidth: Int,
        screenHeight: Int
    ): BilibiliScene = ZhihuNodeParser.detectScene(root, activityClassName, screenWidth, screenHeight)

    override fun extractFeedWithNodes(
        root: UiNodeSnapshot,
        screenWidth: Int,
        screenHeight: Int,
        density: Float
    ): FeedExtractionResult = ZhihuNodeParser.extractFeedWithNodes(root, screenWidth, screenHeight, density)

    override fun extractDetailContent(
        root: UiNodeSnapshot,
        screenWidth: Int,
        screenHeight: Int
    ): PlayingVideoInfo? = ZhihuNodeParser.extractDetailContent(root, screenWidth, screenHeight)

    override fun extractDetailRecommendations(
        root: UiNodeSnapshot,
        playingTitle: String?,
        screenWidth: Int,
        screenHeight: Int,
        density: Float
    ): FeedExtractionResult = ZhihuNodeParser.extractDetailRecommendations(
        root = root,
        playingTitle = playingTitle,
        screenWidth = screenWidth,
        screenHeight = screenHeight,
        density = density
    )

    override fun isFastCardGeometry(
        w: Int,
        h: Int,
        screenWidth: Int,
        screenHeight: Int,
        isDetailScene: Boolean
    ): Pair<Boolean, Boolean> {
        return false to ZhihuNodeParser.isFeedOrRecCardGeometry(w, h, screenWidth, screenHeight, isDetailScene)
    }

    override fun parseFastCardTexts(
        tokens: List<String>,
        preferredTitle: String?
    ): BilibiliNodeParser.ParsedCardText? = ZhihuNodeParser.parseCardTexts(tokens, preferredTitle)

    override fun buildCardKey(title: String, author: String): String =
        ZhihuNodeParser.buildCardKey(title, author)

    override fun isDetailActivityClass(activityClassName: String): Boolean =
        ZhihuNodeParser.isDetailActivityClass(activityClassName)
}

object PlatformRegistry {
    private val parsers: List<ContentPlatformParser> = listOf(
        BilibiliPlatformParser,
        ZhihuPlatformParserAdapter
    )

    fun allParsers(): List<ContentPlatformParser> = parsers

    fun findParser(
        pkg: String?,
        enabledApps: Set<SupportedApp> = SupportedApp.defaultEnabled
    ): ContentPlatformParser? {
        if (pkg.isNullOrBlank()) return null
        return parsers.firstOrNull { it.app in enabledApps && it.matchesPackage(pkg) }
    }

    fun isGuardedPackage(
        pkg: String?,
        enabledApps: Set<SupportedApp> = SupportedApp.defaultEnabled
    ): Boolean = findParser(pkg, enabledApps) != null
}

/**
 * 统一内容直达链接构建与拉起工具：
 * - 优先使用抓取到的直链（如 https://www.bilibili.com/video/BV... 或 https://www.zhihu.com/question/...）；
 * - 无直链时自动构建一键直达搜索/详情链接，打开时优先唤起原 App 原生协议，失败平滑回退浏览器。
 */
object ContentUrlHelper {
    private val bvidRegex = Regex("\\b(BV[0-9A-Za-z]{10})\\b")
    private val biliVideoUrlRegex = Regex("https?://(?:www\\.|m\\.)?bilibili\\.com/video/(BV[0-9A-Za-z]{10}|av\\d+)", RegexOption.IGNORE_CASE)
    private val b23UrlRegex = Regex("https?://b23\\.tv/[0-9A-Za-z]+", RegexOption.IGNORE_CASE)
    private val zhihuUrlRegex = Regex("https?://(?:www\\.|zhuanlan\\.)?zhihu\\.com/(?:question/\\d+(?:/answer/\\d+)?|p/\\d+|zvideo/\\d+)", RegexOption.IGNORE_CASE)

    fun extractBvid(text: String): String? = bvidRegex.find(text)?.groupValues?.get(1)

    fun extractBilibiliDirectUrl(text: String): String? {
        biliVideoUrlRegex.find(text)?.value?.let { return it }
        b23UrlRegex.find(text)?.value?.let { return it }
        extractBvid(text)?.let { return "https://www.bilibili.com/video/$it" }
        return null
    }

    fun extractZhihuDirectUrl(text: String): String? {
        return zhihuUrlRegex.find(text)?.value
    }

    fun isExactContentUrl(url: String): Boolean {
        val low = url.trim().lowercase()
        return low.contains("bilibili.com/video/") ||
            low.contains("b23.tv/") ||
            low.contains("zhihu.com/question/") ||
            low.contains("zhuanlan.zhihu.com/p/") ||
            low.contains("zhihu.com/zvideo/")
    }

    fun buildBilibiliFallbackUrl(title: String, author: String = ""): String {
        val query = buildString {
            append(title.trim().take(42))
            if (author.isNotBlank() && length < 36) {
                append(' ')
                append(author.trim().take(16))
            }
        }.trim()
        if (query.isEmpty()) return ""
        val encoded = URLEncoder.encode(query, "UTF-8")
        return "https://search.bilibili.com/all?keyword=$encoded"
    }

    fun buildZhihuFallbackUrl(title: String): String {
        val query = title.trim().take(44)
        if (query.isEmpty()) return ""
        val encoded = URLEncoder.encode(query, "UTF-8")
        return "https://www.zhihu.com/search?type=content&q=$encoded"
    }

    fun resolveDisplayUrl(sourceUrl: String, sourceApp: String, title: String, author: String = ""): String {
        val trimmed = sourceUrl.trim()
        // ONLY treat real direct URLs (or user-pasted custom http(s) URLs that aren't fake search fallbacks) as direct links!
        if (trimmed.isNotBlank() && !isSearchFallbackUrl(trimmed)) return trimmed
        return ""
    }

    fun isSearchFallbackUrl(url: String): Boolean {
        val low = url.trim().lowercase()
        return low.contains("search.bilibili.com/") || low.contains("zhihu.com/search?")
    }

    fun buildFallbackSearchUrl(sourceApp: String, title: String, author: String = ""): String {
        val appLow = sourceApp.lowercase()
        return when {
            appLow.contains("bili") || appLow.contains("b 站") || appLow.contains("b站") ->
                buildBilibiliFallbackUrl(title, author)
            appLow.contains("知乎") || appLow.contains("zhihu") ->
                buildZhihuFallbackUrl(title)
            else -> ""
        }
    }

    fun openContentUrl(
        context: Context,
        sourceUrl: String,
        sourceApp: String,
        title: String,
        author: String = ""
    ): Boolean {
        val direct = resolveDisplayUrl(sourceUrl, sourceApp, title, author)
        val target = direct.ifBlank { buildFallbackSearchUrl(sourceApp, title, author) }
        if (target.isBlank()) return false

        // 1. Native direct video player deep link for verified Bilibili BV!
        val bvid = extractBvid(target)
        if (bvid != null) {
            if (tryLaunchUri(context, "bilibili://video/$bvid", pkgHint = "tv.danmaku.bili")) return true
            if (tryLaunchUri(context, "bilibili://video/$bvid")) return true
            if (tryLaunchUri(context, "https://www.bilibili.com/video/$bvid", pkgHint = "tv.danmaku.bili")) return true
            return tryLaunchUri(context, "https://www.bilibili.com/video/$bvid")
        }

        // 2. Fallback Bilibili in-app search (only when explicitly opened as search)
        if (target.contains("search.bilibili.com/all?keyword=")) {
            val encodedKw = target.substringAfter("keyword=", "")
            if (encodedKw.isNotBlank() && tryLaunchUri(context, "bilibili://search?keyword=$encodedKw", pkgHint = "tv.danmaku.bili")) {
                return true
            }
        }

        // 3. Native deep-link fast path for Zhihu questions / articles
        val zhihuQ = Regex("zhihu\\.com/question/(\\d+)").find(target)?.groupValues?.get(1)
        if (zhihuQ != null) {
            if (tryLaunchUri(context, "zhihu://question/$zhihuQ", pkgHint = "com.zhihu.android")) return true
            if (tryLaunchUri(context, "zhihu://question/$zhihuQ")) return true
        }

        return tryLaunchUri(context, target)
    }

    private fun tryLaunchUri(context: Context, uriString: String, pkgHint: String? = null): Boolean {
        return try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(uriString)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (!pkgHint.isNullOrBlank()) setPackage(pkgHint)
            }
            context.startActivity(intent)
            true
        } catch (_: Throwable) {
            false
        }
    }
}
