package com.intentguard.app

import com.intentguard.app.service.BilibiliNodeParser
import com.intentguard.app.service.BilibiliScene
import com.intentguard.app.service.NodeRect
import com.intentguard.app.service.UiNodeSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BilibiliNodeParserTest {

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
    fun extractsTwoColumnFeedCardsInsideViewport() {
        val cardLeft = FakeNode(
            bounds = NodeRect(16, 400, 530, 1020),
            isClickable = true,
            children = listOf(
                FakeNode(className = "android.widget.TextView", text = "操作系统虚拟内存可视化精讲"),
                FakeNode(className = "android.widget.TextView", text = "CS实验室"),
                FakeNode(className = "android.widget.TextView", text = "12.4万播放"),
                FakeNode(className = "android.widget.TextView", text = "18:24")
            )
        )
        val cardRight = FakeNode(
            bounds = NodeRect(550, 400, 1064, 1020),
            isClickable = true,
            children = listOf(
                FakeNode(className = "android.widget.TextView", text = "震惊！千万别看这背后细思极恐"),
                FakeNode(className = "android.widget.TextView", text = "猎奇号"),
                FakeNode(className = "android.widget.TextView", text = "38万播放")
            )
        )
        val recycler = FakeNode(
            className = "androidx.recyclerview.widget.RecyclerView",
            bounds = NodeRect(0, 280, 1080, 2240),
            isScrollable = true,
            children = listOf(cardLeft, cardRight)
        )
        val root = FakeNode(
            bounds = NodeRect(0, 0, 1080, 2400),
            children = listOf(recycler)
        )

        assertEquals(BilibiliScene.FEED, BilibiliNodeParser.detectScene(root, "tv.danmaku.bili.MainActivityV2"))

        val extracted = BilibiliNodeParser.extractFeedCards(root, screenWidth = 1080, screenHeight = 2400, density = 2.75f)
        assertEquals(2, extracted.size)
        assertEquals("操作系统虚拟内存可视化精讲", extracted[0].title)
        assertEquals("CS实验室", extracted[0].author)
        assertTrue(extracted[1].title.contains("震惊"))
    }

    @Test
    fun detectsVideoPlayerAndExtractsTitle() {
        val root = FakeNode(
            bounds = NodeRect(0, 0, 1080, 2400),
            children = listOf(
                FakeNode(viewId = "tv.danmaku.bili:id/video_player"),
                FakeNode(viewId = "tv.danmaku.bili:id/detail_title", text = "Attention 机制几何直觉精讲"),
                FakeNode(viewId = "tv.danmaku.bili:id/up_name", text = "3Blue1Brown")
            )
        )

        assertEquals(BilibiliScene.VIDEO_PLAYER, BilibiliNodeParser.detectScene(root, "com.bilibili.video.videodetail.VideoDetailsActivity"))
        val info = BilibiliNodeParser.extractPlayingVideo(root)
        assertNotNull(info)
        assertEquals("Attention 机制几何直觉精讲", info!!.title)
        assertEquals("3Blue1Brown", info.author)
    }

    @Test
    fun extractsCompositeContentDescriptionCard() {
        val card = FakeNode(
            bounds = NodeRect(16, 400, 520, 920),
            isClickable = true,
            contentDescription = "视频, 深入理解 Linux 进程调度与 CFS 算法, UP主内核笔记, 8.4万观看, 14分20秒"
        )
        val root = FakeNode(
            bounds = NodeRect(0, 0, 1080, 2400),
            children = listOf(card)
        )
        val extracted = BilibiliNodeParser.extractFeedCards(root, 1080, 2400, density = 2.75f)
        assertEquals(1, extracted.size)
        assertEquals("深入理解 Linux 进程调度与 CFS 算法", extracted[0].title)
        assertEquals("内核笔记", extracted[0].author)
    }

    @Test
    fun ignoresTwoColumnRowWrapperAndExtractsIndividualCardsOnly() {
        val left = FakeNode(
            bounds = NodeRect(18, 420, 526, 980),
            children = listOf(FakeNode(text = "操作系统死锁与信号量可视化讲解"))
        )
        val right = FakeNode(
            bounds = NodeRect(554, 420, 1062, 980),
            children = listOf(FakeNode(text = "震惊！男女对立彻底破防！！"))
        )
        // Row container spanning full width wrapping both cards
        val rowWrapper = FakeNode(
            bounds = NodeRect(0, 410, 1080, 990),
            children = listOf(left, right)
        )
        val recycler = FakeNode(
            className = "androidx.recyclerview.widget.RecyclerView",
            bounds = NodeRect(0, 280, 1080, 2240),
            isScrollable = true,
            children = listOf(rowWrapper)
        )
        val root = FakeNode(bounds = NodeRect(0, 0, 1080, 2400), children = listOf(recycler))

        val extracted = BilibiliNodeParser.extractFeedCards(root, 1080, 2400, density = 2.75f)
        assertEquals(2, extracted.size)
        assertTrue(extracted.all { it.width < 600 })
    }

    @Test
    fun coverSubContainerDoesNotHijackRealVideoCardParent() {
        val coverSub = FakeNode(
            bounds = NodeRect(18, 420, 526, 760), // matches 2-col width & 14% height, but has NO title!
            children = listOf(
                FakeNode(text = "12.8万"),
                FakeNode(text = "09:15")
            )
        )
        val realCard = FakeNode(
            bounds = NodeRect(18, 420, 526, 980),
            children = listOf(
                coverSub,
                FakeNode(text = "从零实现操作系统内存分配器精讲"),
                FakeNode(text = "硬核系统")
            )
        )
        val root = FakeNode(bounds = NodeRect(0, 0, 1080, 2400), children = listOf(realCard))
        val extracted = BilibiliNodeParser.extractFeedCards(root, 1080, 2400, density = 2.75f)
        assertEquals(1, extracted.size)
        assertEquals("从零实现操作系统内存分配器精讲", extracted[0].title)
        assertEquals(980, extracted[0].boundsBottom)
    }

    @Test
    fun titleBottomStripDoesNotHijackFullCardWithCover() {
        // Cover occupies top half (y=420..730), title strip occupies bottom (y=730..960, height=230 < width*0.78)
        val coverSub = FakeNode(bounds = NodeRect(18, 420, 526, 730))
        val titleBottomStrip = FakeNode(
            bounds = NodeRect(18, 730, 526, 960),
            children = listOf(
                FakeNode(text = "男女对立彻底破防，评论区吵翻天"),
                FakeNode(text = "情绪观察")
            )
        )
        val fullCard = FakeNode(
            bounds = NodeRect(18, 420, 526, 960), // width=508, height=540 -> aspect 1.06 (full card!)
            children = listOf(coverSub, titleBottomStrip)
        )
        val root = FakeNode(bounds = NodeRect(0, 0, 1080, 2400), children = listOf(fullCard))
        val extracted = BilibiliNodeParser.extractFeedCards(root, 1080, 2400, density = 2.75f)
        assertEquals(1, extracted.size)
        // Must cover the ENTIRE card including cover (top=420, NOT top=730!)
        assertEquals(420, extracted[0].boundsTop)
        assertEquals(960, extracted[0].boundsBottom)
    }

    @Test
    fun extractsTopFullWidthSpanningVideoCardAlongsideTwoColumnCards() {
        // Top 2-column-spanning featured video / banner card (width ~96%, height ~24%)
        val topSpanCard = FakeNode(
            bounds = NodeRect(20, 320, 1060, 900),
            isClickable = true,
            children = listOf(
                FakeNode(text = "【重磅】震惊全网的年度大瓜合集盘点"),
                FakeNode(text = "热门精选")
            )
        )
        // Two regular 2-column cards below it
        val left = FakeNode(
            bounds = NodeRect(18, 920, 526, 1500),
            children = listOf(FakeNode(text = "深入理解计算机系统 CSAPP 精讲"))
        )
        val right = FakeNode(
            bounds = NodeRect(554, 920, 1062, 1500),
            children = listOf(FakeNode(text = "男女对立又吵翻了评论区彻底破防"))
        )
        val recycler = FakeNode(
            className = "androidx.recyclerview.widget.RecyclerView",
            bounds = NodeRect(0, 280, 1080, 2240),
            isScrollable = true,
            children = listOf(topSpanCard, left, right)
        )
        val root = FakeNode(bounds = NodeRect(0, 0, 1080, 2400), children = listOf(recycler))

        val extracted = BilibiliNodeParser.extractFeedCards(root, 1080, 2400, density = 2.75f)
        assertEquals(3, extracted.size)
        assertTrue(extracted.any { it.title.contains("年度大瓜合集盘点") && it.width > 900 })
        assertTrue(extracted.any { it.title.contains("CSAPP") && it.width < 600 })
        assertTrue(extracted.any { it.title.contains("彻底破防") && it.width < 600 })
    }

    @Test
    fun detectsCommentSectionAsVideoPlayerNotFeed() {
        val commentItem = FakeNode(
            bounds = NodeRect(0, 600, 1080, 900),
            children = listOf(
                FakeNode(text = "这个视频讲得太清楚了，建议反复看三遍"),
                FakeNode(text = "路人甲")
            )
        )
        val commentList = FakeNode(
            className = "androidx.recyclerview.widget.RecyclerView",
            bounds = NodeRect(0, 480, 1080, 2200),
            isScrollable = true,
            children = listOf(commentItem)
        )
        val root = FakeNode(
            bounds = NodeRect(0, 0, 1080, 2400),
            children = listOf(
                FakeNode(text = "按热度"),
                FakeNode(text = "按时间"),
                commentList,
                FakeNode(text = "发条友善的评论")
            )
        )

        assertEquals(
            BilibiliScene.VIDEO_PLAYER,
            BilibiliNodeParser.detectScene(root, "tv.danmaku.bili.MainActivityV2", 1080, 2400)
        )
    }

    @Test
    fun clipsViewportStrictlyBelowTopTabBarAndAboveBottomNav() {
        val root = FakeNode(
            bounds = NodeRect(0, 0, 1272, 2800),
            children = listOf(
                FakeNode(text = "推荐", bounds = NodeRect(240, 290, 360, 390)),
                FakeNode(text = "热门", bounds = NodeRect(380, 290, 500, 390)),
                FakeNode(text = "首页", bounds = NodeRect(60, 2650, 180, 2720)),
                FakeNode(text = "我的", bounds = NodeRect(1080, 2650, 1200, 2720))
            )
        )
        val (clipTop, clipBottom) = BilibiliNodeParser.findHomeChromeBounds(root, 1272, 2800, density = 3.5f)
        // Must clip BELOW the 推荐 tab bar (390 + 6dp ≈ 411) and ABOVE the 首页/我的 bar icons (< 2600)
        assertTrue(clipTop >= 405)
        assertTrue(clipBottom <= 2600)
    }

    @Test
    fun selectsInnerFeedRecyclerViewOverOuterViewPager() {
        val innerRef = "INNER_RECYCLER"
        val outerRef = "OUTER_VIEWPAGER"
        val card = FakeNode(
            bounds = NodeRect(18, 450, 526, 1020),
            children = listOf(FakeNode(text = "深入理解操作系统并发模型精讲"))
        )
        val innerRecycler = FakeNode(
            className = "androidx.recyclerview.widget.RecyclerView",
            bounds = NodeRect(0, 410, 1080, 2200),
            isScrollable = true,
            children = listOf(card),
            rawRef = innerRef
        )
        val outerPager = FakeNode(
            className = "androidx.viewpager2.widget.ViewPager2",
            bounds = NodeRect(0, 300, 1080, 2250),
            isScrollable = true,
            children = listOf(FakeNode(bounds = NodeRect(0, 410, 1080, 2200), children = listOf(innerRecycler))),
            rawRef = outerRef
        )
        val root = FakeNode(bounds = NodeRect(0, 0, 1080, 2400), children = listOf(outerPager))
        val res = BilibiliNodeParser.extractFeedWithNodes(root, 1080, 2400, density = 2.75f)
        assertEquals(innerRef, res.feedContainerRef)
        assertEquals(1, res.items.size)
    }

    @Test
    fun extractsBilibiliSmallCoverVerticalAndOgvCards() {
        val storyCard = FakeNode(
            viewId = "tv.danmaku.bili:id/vertical_cover_card",
            bounds = NodeRect(18, 450, 526, 1080),
            children = listOf(
                FakeNode(viewId = "tv.danmaku.bili:id/title", text = "懒洋洋声线 不是包赔~"),
                FakeNode(text = "洋洋小蒋-幸运版"),
                FakeNode(text = "竖屏")
            )
        )
        val ogvCard = FakeNode(
            viewId = "tv.danmaku.bili:id/ogv_cover_card",
            bounds = NodeRect(554, 450, 1062, 1080),
            children = listOf(
                FakeNode(viewId = "tv.danmaku.bili:id/title", text = "弥望渡？究竟渡了谁？"),
                FakeNode(text = "三体短篇集：平行之境")
            )
        )
        val recycler = FakeNode(
            className = "androidx.recyclerview.widget.RecyclerView",
            bounds = NodeRect(0, 410, 1080, 2200),
            isScrollable = true,
            children = listOf(storyCard, ogvCard)
        )
        val root = FakeNode(bounds = NodeRect(0, 0, 1080, 2400), children = listOf(recycler))
        val cards = BilibiliNodeParser.extractFeedCards(root, 1080, 2400, density = 2.75f)
        assertEquals(2, cards.size)
        assertTrue(cards.any { it.title.contains("懒洋洋声线") })
        assertTrue(cards.any { it.title.contains("弥望渡") })
    }

    @Test
    fun recognizesPartiallyClippedTwoColCardAtViewportEdges() {
        // 1272x2800 screen at 3.5 density: 2-col card width=596px, clipped at top edge (410..610, height=200px)
        assertTrue(
            BilibiliNodeParser.isClippedTwoColCardGeometry(
                w = 596,
                h = 200,
                rectTop = 410,
                rectBottom = 610,
                clipTop = 410,
                clipBottom = 2540,
                screenWidth = 1272,
                screenHeight = 2800,
                density = 3.5f
            )
        )
        // Clipped at bottom edge (2320..2540, height=220px)
        assertTrue(
            BilibiliNodeParser.isClippedTwoColCardGeometry(
                w = 596,
                h = 220,
                rectTop = 2320,
                rectBottom = 2540,
                clipTop = 410,
                clipBottom = 2540,
                screenWidth = 1272,
                screenHeight = 2800,
                density = 3.5f
            )
        )
        // Same height in the MIDDLE of the screen (not touching clip edge) must NOT be treated as clipped card!
        org.junit.Assert.assertFalse(
            BilibiliNodeParser.isClippedTwoColCardGeometry(
                w = 596,
                h = 200,
                rectTop = 1000,
                rectBottom = 1200,
                clipTop = 410,
                clipBottom = 2540,
                screenWidth = 1272,
                screenHeight = 2800,
                density = 3.5f
            )
        )
    }
}
