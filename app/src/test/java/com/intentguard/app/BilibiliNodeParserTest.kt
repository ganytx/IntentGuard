package com.intentguard.app

import com.intentguard.app.service.BilibiliNodeParser
import com.intentguard.app.service.BilibiliScene
import com.intentguard.app.service.NodeRect
import com.intentguard.app.service.UiNodeSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    @Test
    fun extractsPlayingVideoTagsAndDirectBvUrl() {
        val root = FakeNode(
            bounds = NodeRect(0, 0, 1080, 2400),
            children = listOf(
                FakeNode(viewId = "tv.danmaku.bili:id/video_player", bounds = NodeRect(0, 0, 1080, 680)),
                FakeNode(viewId = "tv.danmaku.bili:id/detail_title", text = "深入理解 Linux 虚拟内存与页表", bounds = NodeRect(24, 820, 1056, 920)),
                FakeNode(viewId = "tv.danmaku.bili:id/up_name", text = "内核笔记", bounds = NodeRect(24, 740, 300, 790)),
                FakeNode(viewId = "tv.danmaku.bili:id/desc_tv", text = "视频编号 BV1xx411c7mD 源码见评论区"),
                FakeNode(viewId = "tv.danmaku.bili:id/tag_name", text = "Linux内核", isClickable = true, bounds = NodeRect(24, 1020, 220, 1090)),
                FakeNode(viewId = "tv.danmaku.bili:id/tag_name", text = "操作系统", isClickable = true, bounds = NodeRect(240, 1020, 420, 1090))
            )
        )
        val info = BilibiliNodeParser.extractPlayingVideo(root, 1080, 2400)
        assertNotNull(info)
        assertEquals("https://www.bilibili.com/video/BV1xx411c7mD", info!!.sourceUrl)
        assertTrue(info.tags.contains("Linux内核"))
        assertTrue(info.tags.contains("操作系统"))
    }

    @Test
    fun extractsDetailRelatedRecommendationsWhileExcludingPlayerHeaderAndComments() {
        val player = FakeNode(viewId = "tv.danmaku.bili:id/player_container", bounds = NodeRect(0, 0, 1080, 660))
        val tabBar = FakeNode(text = "简介", bounds = NodeRect(40, 680, 180, 740))
        val headerTitle = FakeNode(
            bounds = NodeRect(0, 780, 1080, 1020),
            children = listOf(
                FakeNode(viewId = "tv.danmaku.bili:id/detail_title", text = "深入理解 Linux 虚拟内存与页表"),
                FakeNode(text = "点赞"),
                FakeNode(text = "投币"),
                FakeNode(text = "收藏")
            )
        )
        val relatedCard1 = FakeNode(
            bounds = NodeRect(24, 1180, 1056, 1460),
            isClickable = true,
            children = listOf(
                FakeNode(viewId = "tv.danmaku.bili:id/title", text = "震惊！男女对立又吵翻天彻底破防"),
                FakeNode(text = "情绪号"),
                FakeNode(text = "45万播放"),
                FakeNode(text = "06:12")
            )
        )
        val relatedCard2 = FakeNode(
            bounds = NodeRect(24, 1480, 1056, 1760),
            isClickable = true,
            children = listOf(
                FakeNode(viewId = "tv.danmaku.bili:id/title", text = "操作系统死锁与银行家算法动画详解"),
                FakeNode(text = "CS实验室"),
                FakeNode(text = "12万播放"),
                FakeNode(text = "14:08")
            )
        )
        val recycler = FakeNode(
            className = "androidx.recyclerview.widget.RecyclerView",
            bounds = NodeRect(0, 750, 1080, 2360),
            isScrollable = true,
            children = listOf(headerTitle, relatedCard1, relatedCard2)
        )
        val detailRoot = FakeNode(bounds = NodeRect(0, 0, 1080, 2400), children = listOf(player, tabBar, recycler))

        val recResult = BilibiliNodeParser.extractDetailRecommendations(
            root = detailRoot,
            playingTitle = "深入理解 Linux 虚拟内存与页表",
            screenWidth = 1080,
            screenHeight = 2400,
            density = 2.75f
        )
        assertEquals(2, recResult.items.size)
        assertTrue(recResult.viewportClipTop >= 740)
        assertTrue(recResult.items.any { it.snapshot.title.contains("男女对立") })
        assertTrue(recResult.items.any { it.snapshot.title.contains("银行家算法") })

        // Comments tab must return 0 recommendations so comments are NEVER masked!
        val commentsRoot = FakeNode(
            bounds = NodeRect(0, 0, 1080, 2400),
            children = listOf(player, tabBar, FakeNode(text = "发条友善的评论"), recycler)
        )
        val commentsRecs = BilibiliNodeParser.extractDetailRecommendations(
            root = commentsRoot,
            playingTitle = "深入理解 Linux 虚拟内存与页表",
            screenWidth = 1080,
            screenHeight = 2400,
            density = 2.75f
        )
        assertTrue(commentsRecs.items.isEmpty())
    }

    @Test
    fun rejectsPlayerControlsAdsAndUpProfileDescriptionsAsVideoTitle() {
        assertTrue(BilibiliNodeParser.isInvalidContentTitle("继续播放"))
        assertTrue(BilibiliNodeParser.isInvalidContentTitle("视频同款 立即购买"))
        assertTrue(BilibiliNodeParser.isInvalidContentTitle("up主阿绿学姐，8954粉丝，121视频，，点击进入空间页"))
        assertTrue(BilibiliNodeParser.isInvalidContentTitle("aleck099"))
        assertTrue(BilibiliNodeParser.isInvalidContentTitle("up主数_百米宽"))
        assertEquals(
            "太震撼了，感受灰测Claude5.6的审美吧",
            BilibiliNodeParser.sanitizeContentTitle("太震撼了，感受灰测Claude5.6的审美吧\n\u200e9.6万播放")
        )

        val root = FakeNode(
            bounds = NodeRect(0, 0, 1080, 2400),
            children = listOf(
                FakeNode(viewId = "tv.danmaku.bili:id/video_player", bounds = NodeRect(0, 0, 1080, 650), children = listOf(
                    FakeNode(viewId = "tv.danmaku.bili:id/player_title", text = "继续播放", bounds = NodeRect(400, 280, 680, 340))
                )),
                FakeNode(text = "简介", bounds = NodeRect(40, 660, 160, 720)),
                FakeNode(
                    bounds = NodeRect(24, 740, 1056, 840),
                    contentDescription = "up主阿绿学姐，8954粉丝，121视频，，点击进入空间页",
                    children = listOf(FakeNode(text = "阿绿学姐", bounds = NodeRect(140, 760, 340, 810)))
                ),
                FakeNode(
                    className = "android.widget.TextView",
                    text = "Turnitin升级版AI改写检测实测：GPThuman对比",
                    bounds = NodeRect(24, 860, 1056, 950)
                ),
                FakeNode(text = "点赞", bounds = NodeRect(60, 1040, 180, 1110)),
                FakeNode(text = "投币", bounds = NodeRect(300, 1040, 420, 1110)),
                FakeNode(text = "收藏", bounds = NodeRect(540, 1040, 660, 1110)),
                FakeNode(viewId = "tv.danmaku.bili:id/goods_title", text = "视频同款 立即购买", bounds = NodeRect(24, 1140, 1056, 1240))
            )
        )
        val info = BilibiliNodeParser.extractPlayingVideo(root, 1080, 2400)
        assertNotNull(info)
        assertEquals("Turnitin升级版AI改写检测实测：GPThuman对比", info!!.title)
        assertEquals("阿绿学姐", info.author)
    }

    @Test
    fun neverVeilsExpandedVideoIntroOrBvCopyrightBlock() {
        val player = FakeNode(viewId = "tv.danmaku.bili:id/player_container", bounds = NodeRect(0, 0, 1080, 650))
        val tabBar = FakeNode(text = "简介", bounds = NodeRect(40, 660, 160, 720))
        val expandedIntro = FakeNode(
            bounds = NodeRect(24, 920, 1056, 1220),
            children = listOf(
                FakeNode(text = "BV1YxpyzXESN  未经作者授权禁止转载 \nTurnitin宣布了其全新的升级版AI改写检测，效果如何？")
            )
        )
        val tripleAction = FakeNode(
            bounds = NodeRect(0, 1240, 1080, 1340),
            children = listOf(
                FakeNode(text = "点赞", bounds = NodeRect(60, 1250, 180, 1330)),
                FakeNode(text = "投币", bounds = NodeRect(300, 1250, 420, 1330)),
                FakeNode(text = "收藏", bounds = NodeRect(540, 1250, 660, 1330))
            )
        )
        val realRelated = FakeNode(
            bounds = NodeRect(24, 1460, 1056, 1740),
            isClickable = true,
            children = listOf(
                FakeNode(className = "android.widget.ImageView", bounds = NodeRect(24, 1470, 420, 1720)),
                FakeNode(viewId = "tv.danmaku.bili:id/title", text = "男女对立又吵翻了评论区彻底破防"),
                FakeNode(text = "情绪号"),
                FakeNode(text = "32万播放"),
                FakeNode(text = "08:15")
            )
        )
        val recycler = FakeNode(
            className = "androidx.recyclerview.widget.RecyclerView",
            bounds = NodeRect(0, 730, 1080, 2360),
            isScrollable = true,
            children = listOf(expandedIntro, tripleAction, realRelated)
        )
        val root = FakeNode(bounds = NodeRect(0, 0, 1080, 2400), children = listOf(player, tabBar, recycler))

        val res = BilibiliNodeParser.extractDetailRecommendations(
            root = root,
            playingTitle = "论文查重工具深度测评",
            screenWidth = 1080,
            screenHeight = 2400,
            density = 2.75f
        )
        assertEquals(1, res.items.size)
        assertTrue(res.viewportClipTop >= 1330)
        assertTrue(res.items.first().snapshot.title.contains("男女对立"))
        org.junit.Assert.assertNull(BilibiliNodeParser.parseCardTextsPublic(listOf("up主数_百米宽")))
    }

    @Test
    fun neverVeilsBilibiliCommentsWithAvatarsEmotesOrIpTimestamps() {
        val player = FakeNode(viewId = "tv.danmaku.bili:id/player_container", bounds = NodeRect(0, 0, 1080, 650))
        // Real comment items like those seen in production: square 1:1 avatar + comment text + "昨天 03:32 云南" + like count!
        val comment1 = FakeNode(
            bounds = NodeRect(0, 820, 1080, 1060),
            children = listOf(
                FakeNode(className = "android.widget.ImageView", bounds = NodeRect(32, 840, 179, 987)), // 147x147 1:1 avatar!
                FakeNode(text = "Unch4rted"),
                FakeNode(text = "这谁不怕[脱单doge]"),
                FakeNode(text = "昨天 03:32 云南"),
                FakeNode(text = "128")
            )
        )
        val comment2 = FakeNode(
            bounds = NodeRect(0, 1080, 1080, 1340),
            children = listOf(
                FakeNode(className = "android.widget.ImageView", bounds = NodeRect(32, 1100, 179, 1247)),
                FakeNode(text = "破均千万"),
                FakeNode(text = "三体：差不多该锁死你科技了 再搞你也做出水滴了"),
                FakeNode(text = "昨天 04:10 广东"),
                FakeNode(text = "回复"),
                FakeNode(text = "56")
            )
        )
        val recycler = FakeNode(
            className = "androidx.recyclerview.widget.RecyclerView",
            bounds = NodeRect(0, 720, 1080, 2360),
            isScrollable = true,
            children = listOf(comment1, comment2)
        )
        val root = FakeNode(bounds = NodeRect(0, 0, 1080, 2400), children = listOf(player, recycler))

        val res = BilibiliNodeParser.extractDetailRecommendations(
            root = root,
            playingTitle = "主流大模型进展",
            screenWidth = 1080,
            screenHeight = 2400,
            density = 3.5f
        )
        assertTrue("Comment items must NEVER be returned as related video cards (got ${res.items.size})", res.items.isEmpty())
    }

    @Test
    fun detectsUnitedBizDetailsAndExtractsTwoColumnRelatedGridWithLiveHeaderAnchor() {
        val tabRef = "INTRO_TAB_NODE"
        val tabBar = FakeNode(
            viewId = "tv.danmaku.bili:id/tab_title",
            text = "简介",
            bounds = NodeRect(42, 210, 140, 275),
            rawRef = tabRef
        )
        val commentTab = FakeNode(
            viewId = "tv.danmaku.bili:id/tab_title",
            text = "评论",
            bounds = NodeRect(260, 210, 360, 275)
        )
        val relLeft = FakeNode(
            bounds = NodeRect(24, 520, 624, 1100),
            isClickable = true,
            children = listOf(
                FakeNode(className = "android.widget.ImageView", bounds = NodeRect(24, 520, 624, 860)),
                FakeNode(text = "学习单片机等于烧电脑？"),
                FakeNode(text = "00:13"),
                FakeNode(text = "XanaduCaelum")
            )
        )
        val relRight = FakeNode(
            bounds = NodeRect(648, 520, 1248, 1100),
            isClickable = true,
            children = listOf(
                FakeNode(className = "android.widget.ImageView", bounds = NodeRect(648, 520, 1248, 860)),
                FakeNode(text = "车床师傅最怕听见的三个字——断里面"),
                FakeNode(text = "01:01"),
                FakeNode(text = "涡轮传奇")
            )
        )
        val recycler = FakeNode(
            className = "androidx.recyclerview.widget.RecyclerView",
            bounds = NodeRect(0, 310, 1272, 2720),
            isScrollable = true,
            children = listOf(relLeft, relRight)
        )
        val root = FakeNode(
            bounds = NodeRect(0, 0, 1272, 2800),
            children = listOf(tabBar, commentTab, FakeNode(text = "相关视频", bounds = NodeRect(36, 420, 220, 470)), recycler)
        )

        assertEquals(
            BilibiliScene.VIDEO_PLAYER,
            BilibiliNodeParser.detectScene(root, "com.bilibili.ship.theseus.detail.UnitedBizDetailsActivity", 1272, 2800)
        )
        val res = BilibiliNodeParser.extractDetailRecommendations(
            root = root,
            playingTitle = "代码是怎么住进单片机的？",
            screenWidth = 1272,
            screenHeight = 2800,
            density = 3.5f
        )
        assertEquals(2, res.items.size)
        assertEquals(tabRef, res.headerAnchorRef)
        assertTrue("Expanded sheet clipTop must sit cleanly below 简介 tab (~296..320), not fallback 950px!", res.viewportClipTop in 280..340)
        assertTrue(res.items.any { it.snapshot.title.contains("车床师傅") && it.snapshot.boundsLeft == 648 && it.snapshot.boundsRight == 1248 })
    }

    @Test
    fun upgradesInnerCardSubContainerToFullOuterCardRoot() {
        // Inner padded container holds thumbnail + title (missing bottom author row)
        val innerContent = FakeNode(
            bounds = NodeRect(24, 420, 520, 900),
            children = listOf(
                FakeNode(text = "震惊！男女对立又吵翻天彻底破防"),
                FakeNode(text = "12:34")
            )
        )
        // Outer full CardView wraps innerContent + author row down to y=980
        val outerCard = FakeNode(
            bounds = NodeRect(18, 420, 526, 980),
            isClickable = true,
            children = listOf(
                innerContent,
                FakeNode(text = "情绪观察站", bounds = NodeRect(24, 910, 260, 960))
            )
        )
        val root = FakeNode(bounds = NodeRect(0, 0, 1080, 2400), children = listOf(outerCard))
        val extracted = BilibiliNodeParser.extractFeedCards(root, 1080, 2400, density = 2.75f)
        assertEquals(1, extracted.size)
        assertEquals("Must expand bounds to outerCard left", 18, extracted.first().boundsLeft)
        assertEquals("Must expand bounds to outerCard right", 526, extracted.first().boundsRight)
        assertEquals("Must expand bounds to outerCard bottom covering author row", 980, extracted.first().boundsBottom)
        assertEquals("情绪观察站", extracted.first().author)
    }

    @Test
    fun rejectsBilibiliV925CommentsWithMonthDayIpAndDislikeSignals() {
        val commentItem = FakeNode(
            bounds = NodeRect(0, 520, 1272, 920),
            children = listOf(
                FakeNode(contentDescription = "高级领导人的一言一行都会有速记员记录下来"),
                FakeNode(contentDescription = "6月8日 广西"),
                FakeNode(contentDescription = "回复"),
                FakeNode(contentDescription = "点踩")
            )
        )
        val root = FakeNode(
            bounds = NodeRect(0, 0, 1272, 2800),
            children = listOf(
                FakeNode(text = "评论详情", bounds = NodeRect(42, 407, 245, 444)),
                FakeNode(className = "androidx.recyclerview.widget.RecyclerView", bounds = NodeRect(0, 500, 1272, 2620), isScrollable = true, children = listOf(commentItem))
            )
        )
        val res = BilibiliNodeParser.extractDetailRecommendations(root, "历史讲座", 1272, 2800, density = 3.5f)
        assertTrue(res.items.isEmpty())
    }

    @Test
    fun rejectsCommentHeadersAndRelatedRepliesFromMemoryTitles() {
        val junkTitles = listOf(
            "评论（123）",
            "评论(1.2万)",
            "评论 45",
            "相关回复",
            "相关回复共 18 条",
            "全部回复",
            "热门评论",
            "精选评论",
            "评论详情",
            "查看全部 12 条回复",
            "回复 @某同学：这个讲得真好",
            "全部回答（36）"
        )
        for (junk in junkTitles) {
            assertTrue("Expected '$junk' to be rejected as invalid content title", BilibiliNodeParser.isInvalidContentTitle(junk))
        }
        assertFalse("Real video title mentioning comments must still pass", BilibiliNodeParser.isInvalidContentTitle("为什么大家总喜欢在评论区争论这个问题？"))
    }
}
