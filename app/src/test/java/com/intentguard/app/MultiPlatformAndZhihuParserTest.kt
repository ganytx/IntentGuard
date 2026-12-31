package com.intentguard.app

import com.intentguard.app.data.model.SupportedApp
import com.intentguard.app.service.BilibiliScene
import com.intentguard.app.service.ContentUrlHelper
import com.intentguard.app.service.NodeRect
import com.intentguard.app.service.PlatformRegistry
import com.intentguard.app.service.UiNodeSnapshot
import com.intentguard.app.service.ZhihuNodeParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MultiPlatformAndZhihuParserTest {

    private data class FakeNode(
        override val className: String = "android.view.ViewGroup",
        override val viewId: String = "",
        override val text: String = "",
        override val contentDescription: String = "",
        override val bounds: NodeRect = NodeRect(0, 0, 0, 0),
        override val isClickable: Boolean = false,
        override val isScrollable: Boolean = false,
        override val children: List<UiNodeSnapshot> = emptyList(),
        override val rawRef: Any? = null
    ) : UiNodeSnapshot

    @Test
    fun platformRegistryDispatchesBilibiliAndZhihuByEnabledApps() {
        val both = setOf(SupportedApp.BILIBILI, SupportedApp.ZHIHU)
        assertEquals(SupportedApp.BILIBILI, PlatformRegistry.findParser("tv.danmaku.bili", both)?.app)
        assertEquals(SupportedApp.ZHIHU, PlatformRegistry.findParser("com.zhihu.android", both)?.app)

        val onlyZhihu = setOf(SupportedApp.ZHIHU)
        assertNull(PlatformRegistry.findParser("tv.danmaku.bili", onlyZhihu))
        assertEquals(SupportedApp.ZHIHU, PlatformRegistry.findParser("com.zhihu.android", onlyZhihu)?.app)
    }

    @Test
    fun zhihuExtractsHomeFeedAndHotListCards() {
        val card1 = FakeNode(
            bounds = NodeRect(0, 420, 1080, 860),
            isClickable = true,
            children = listOf(
                FakeNode(viewId = "com.zhihu.android:id/title", text = "如何看待 35 岁程序员失业潮与内卷焦虑？"),
                FakeNode(text = "职场观察"),
                FakeNode(text = "1.2万 赞同 · 842 评论")
            )
        )
        val card2 = FakeNode(
            bounds = NodeRect(0, 880, 1080, 1340),
            isClickable = true,
            children = listOf(
                FakeNode(viewId = "com.zhihu.android:id/title", text = "Linux io_uring 相比 epoll 到底带来了哪些底层架构变革？"),
                FakeNode(text = "内核研究员"),
                FakeNode(text = "4820 赞同 · 195 评论")
            )
        )
        val recycler = FakeNode(
            className = "androidx.recyclerview.widget.RecyclerView",
            bounds = NodeRect(0, 320, 1080, 2180),
            isScrollable = true,
            children = listOf(card1, card2)
        )
        val root = FakeNode(
            bounds = NodeRect(0, 0, 1080, 2400),
            children = listOf(
                FakeNode(text = "关注", bounds = NodeRect(80, 180, 180, 260)),
                FakeNode(text = "推荐", bounds = NodeRect(240, 180, 340, 260)),
                FakeNode(text = "热榜", bounds = NodeRect(400, 180, 500, 260)),
                recycler,
                FakeNode(text = "首页", bounds = NodeRect(80, 2240, 180, 2320)),
                FakeNode(text = "会员", bounds = NodeRect(380, 2240, 480, 2320)),
                FakeNode(text = "我的", bounds = NodeRect(900, 2240, 1000, 2320))
            )
        )

        assertEquals(BilibiliScene.FEED, ZhihuNodeParser.detectScene(root, "com.zhihu.android.app.ui.activity.MainActivity", 1080, 2400))
        val res = ZhihuNodeParser.extractFeedWithNodes(root, 1080, 2400, density = 2.75f)
        assertEquals(2, res.items.size)
        assertTrue(res.items[0].snapshot.cardKey.startsWith("zhihu_"))
        assertTrue(res.items.any { it.snapshot.title.contains("35 岁程序员") })
        assertTrue(res.items.any { it.snapshot.title.contains("io_uring") })
    }

    @Test
    fun zhihuExtractsDetailQuestionTagsUrlAndRelatedRecommendations() {
        val currentHeader = FakeNode(
            bounds = NodeRect(0, 180, 1080, 540),
            children = listOf(
                FakeNode(viewId = "com.zhihu.android:id/topic_tag", text = "操作系统", bounds = NodeRect(32, 200, 220, 260)),
                FakeNode(viewId = "com.zhihu.android:id/topic_tag", text = "Linux内核", bounds = NodeRect(240, 200, 440, 260)),
                FakeNode(viewId = "com.zhihu.android:id/question_title", text = "如何从零理解操作系统虚拟内存？", bounds = NodeRect(32, 280, 1048, 390)),
                FakeNode(text = "写回答", bounds = NodeRect(32, 420, 320, 490)),
                FakeNode(text = "关注问题", bounds = NodeRect(340, 420, 620, 490))
            )
        )
        val relatedRec = FakeNode(
            bounds = NodeRect(0, 1320, 1080, 1680),
            isClickable = true,
            children = listOf(
                FakeNode(viewId = "com.zhihu.android:id/title", text = "震惊！看完沉默了，普通人为什么越来越难？"),
                FakeNode(text = "1280 赞同")
            )
        )
        val list = FakeNode(
            className = "androidx.recyclerview.widget.RecyclerView",
            bounds = NodeRect(0, 520, 1080, 2200),
            isScrollable = true,
            children = listOf(relatedRec)
        )
        val root = FakeNode(
            bounds = NodeRect(0, 0, 1080, 2400),
            children = listOf(
                currentHeader,
                list,
                FakeNode(text = "赞同 340", bounds = NodeRect(32, 2240, 260, 2340)),
                FakeNode(text = "评论 56", bounds = NodeRect(680, 2240, 880, 2340))
            )
        )

        assertEquals(BilibiliScene.VIDEO_PLAYER, ZhihuNodeParser.detectScene(root, "com.zhihu.android.question.QuestionActivity", 1080, 2400))
        val detail = ZhihuNodeParser.extractDetailContent(root, 1080, 2400)
        assertNotNull(detail)
        assertEquals("知乎", detail!!.sourceApp)
        assertEquals("如何从零理解操作系统虚拟内存？", detail.title)
        assertTrue(detail.tags.contains("操作系统"))
        assertTrue(detail.tags.contains("Linux内核"))
        // Must NOT fabricate a fake search URL when no direct Zhihu URL is on screen!
        assertEquals("", detail.sourceUrl)

        // Zhihu ONLY shields the home feed; opened question/answer detail pages must NEVER be veiled!
        val recs = ZhihuNodeParser.extractDetailRecommendations(root, detail.title, 1080, 2400, density = 2.75f)
        assertTrue("Zhihu answer detail page must not return veiled recommendation cards", recs.items.isEmpty())
    }

    @Test
    fun zhihuTopHeaderAnchorIgnoresStrayFollowButtonsInsideFeedCardsAndCoversFullCard() {
        val tabRef = "ZHIHU_REC_TAB"
        val innerBody = FakeNode(
            bounds = NodeRect(0, 560, 1080, 1040),
            children = listOf(
                FakeNode(text = "玻尔兹曼一生的大部分时间都致力于研究统计力学，于1906年自尽"),
                FakeNode(text = "37 赞同")
            )
        )
        val fullCard = FakeNode(
            bounds = NodeRect(0, 380, 1080, 1060),
            isClickable = true,
            children = listOf(
                FakeNode(text = "关注", bounds = NodeRect(860, 420, 1020, 490)), // stray Follow button inside feed card!
                FakeNode(viewId = "com.zhihu.android:id/title", text = "那就不得不请出这个了：玻尔兹曼统计力学名场面", bounds = NodeRect(32, 390, 1048, 520)),
                innerBody
            )
        )
        val recycler = FakeNode(
            className = "androidx.recyclerview.widget.RecyclerView",
            bounds = NodeRect(0, 360, 1080, 2180),
            isScrollable = true,
            children = listOf(fullCard)
        )
        val root = FakeNode(
            bounds = NodeRect(0, 0, 1080, 2400),
            children = listOf(
                FakeNode(text = "关注", bounds = NodeRect(120, 240, 220, 320)),
                FakeNode(text = "推荐", bounds = NodeRect(260, 240, 360, 320), rawRef = tabRef),
                FakeNode(text = "热榜", bounds = NodeRect(400, 240, 500, 320)),
                recycler,
                FakeNode(text = "首页", bounds = NodeRect(80, 2240, 180, 2320)),
                FakeNode(text = "我的", bounds = NodeRect(900, 2240, 1000, 2320))
            )
        )
        val res = ZhihuNodeParser.extractFeedWithNodes(root, 1080, 2400, density = 2.75f)
        assertTrue("clipTop must stay at top tab bar (~331..360), NOT dragged down by card button at 490!", res.viewportClipTop <= 365)
        assertEquals(1, res.items.size)
        assertEquals("Outer full card top (380) must be veiled, not half-masked from 560!", 380, res.items.first().snapshot.boundsTop)
        assertEquals(1060, res.items.first().snapshot.boundsBottom)
    }

    @Test
    fun contentUrlHelperExtractsBvAndKeepsDirectUrlsHonest() {
        assertEquals("https://www.bilibili.com/video/BV1Ab411c7De", ContentUrlHelper.extractBilibiliDirectUrl("视频 BV1Ab411c7De 欢迎三连"))
        assertTrue(ContentUrlHelper.isExactContentUrl("https://www.bilibili.com/video/BV1Ab411c7De"))
        assertTrue(ContentUrlHelper.isExactContentUrl("https://www.zhihu.com/question/12345678"))
        // Must NOT pretend a fake search URL is a direct link!
        assertEquals("", ContentUrlHelper.resolveDisplayUrl("", "Bilibili", "深入理解操作系统", "内核笔记"))
        assertEquals("", ContentUrlHelper.resolveDisplayUrl("https://search.bilibili.com/all?keyword=foo", "Bilibili", "foo"))
        assertEquals("https://www.bilibili.com/video/BV1Ab411c7De", ContentUrlHelper.resolveDisplayUrl("https://www.bilibili.com/video/BV1Ab411c7De", "Bilibili", "foo"))
        val biliSearch = ContentUrlHelper.buildFallbackSearchUrl("Bilibili", "深入理解操作系统", "内核笔记")
        assertTrue(biliSearch.startsWith("https://search.bilibili.com/all?keyword="))
    }

    @Test
    fun bilibiliLinkResolverVerifiesExactMatchAndRejectsUnrelatedVideos() {
        val candidates = listOf(
            com.intentguard.app.service.BilibiliLinkResolver.SearchCandidate("BV1wrong11111", "完全不相关的搞笑剪辑合集", "路人甲"),
            com.intentguard.app.service.BilibiliLinkResolver.SearchCandidate("BV1v1CCzCEQX", "我的世界马赫飞行", "孑孑雨不是牢孑")
        )
        val matched = com.intentguard.app.service.BilibiliLinkResolver.pickVerifiedMatch("我的世界马赫飞行", "", candidates)
        assertNotNull(matched)
        assertEquals("BV1v1CCzCEQX", matched!!.bvid)

        val noMatch = com.intentguard.app.service.BilibiliLinkResolver.pickVerifiedMatch("初冬周末别排太满找个温泉酒店好好放松", "", listOf(
            com.intentguard.app.service.BilibiliLinkResolver.SearchCandidate("BV1KST76EEtr", "海口公交G90路新温泉酒店到海大北门", "公交迷")
        ))
        assertNull("Unrelated search result must NEVER be bound as a fake video link", noMatch)

        val tags = com.intentguard.app.service.BilibiliLinkResolver.parseOfficialTagsFromHtml(
            """{"tag_name":"Linux内核"},{"tag_name":"操作系统"},{"tag_name":"发现《某首歌》"}"""
        )
        assertEquals(listOf("Linux内核", "操作系统"), tags)
    }
}
