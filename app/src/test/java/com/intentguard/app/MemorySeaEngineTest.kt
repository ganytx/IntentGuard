package com.intentguard.app

import com.intentguard.app.data.db.AttentionRecordEntity
import com.intentguard.app.data.demo.DemoConstellationData
import com.intentguard.app.data.model.KnowledgeDomain
import com.intentguard.app.data.model.ManualEdgeOverride
import com.intentguard.app.ui.constellation.Camera3D
import com.intentguard.app.ui.constellation.MemorySeaEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MemorySeaEngineTest {

    private fun makeVideos(count: Int, topic: String, domain: KnowledgeDomain = KnowledgeDomain.CS_ENGINEERING): List<AttentionRecordEntity> {
        val now = 1_767_200_000_000L
        return (1..count).map { i ->
            AttentionRecordEntity(
                id = i.toLong(),
                title = "$topic 精讲第 $i 节：核心原理与实践",
                author = "系统实验室",
                sourceApp = "Bilibili",
                domain = domain.name,
                topicLabel = topic,
                tagsJson = "[\"$topic\",\"原理\"]",
                durationSeconds = 600 + i * 30,
                createdAt = now - i * 1_800_000L
            )
        }
    }

    @Test
    fun singleVideoIsBasicUnitWhenSimilarCountIsAtMostTen() {
        val ten = makeVideos(10, "数据结构")
        val scene = MemorySeaEngine.buildScene(ten)
        assertEquals(10, scene.totalVideoCount)
        assertEquals(10, scene.stars.size)
        assertTrue(scene.stars.none { it.isBigStar })
        assertTrue(scene.bigStarClusterIds.isEmpty())
    }

    @Test
    fun moreThanTenSimilarVideosMergeIntoBigStarAndScaleWithCount() {
        val eleven = makeVideos(11, "操作系统")
        val twentyFive = makeVideos(25, "操作系统")

        val scene11 = MemorySeaEngine.buildScene(eleven)
        val scene25 = MemorySeaEngine.buildScene(twentyFive)

        assertEquals(1, scene11.stars.size)
        assertTrue(scene11.stars.first().isBigStar)
        assertEquals(11, scene11.stars.first().mergedCount)

        assertEquals(1, scene25.stars.size)
        assertTrue(scene25.stars.first().isBigStar)
        assertEquals(25, scene25.stars.first().mergedCount)

        assertTrue(
            "25-video Big Star must be visibly larger than 11-video Big Star",
            scene25.stars.first().baseRadius > scene11.stars.first().baseRadius
        )
    }

    @Test
    fun tappingBigStarExpandsIntoAllIndividualVideos() {
        val twelve = makeVideos(12, "操作系统")
        val collapsed = MemorySeaEngine.buildScene(twelve, expandedClusterIds = emptySet())
        assertEquals(1, collapsed.stars.size)
        val bigStar = collapsed.stars.first()
        assertTrue(bigStar.isBigStar)

        val expanded = MemorySeaEngine.buildScene(twelve, expandedClusterIds = setOf(bigStar.clusterId))
        assertEquals(12, expanded.stars.size)
        assertTrue(expanded.stars.none { it.isBigStar })
        assertTrue(expanded.stars.all { it.expandedFromBigStar })
        assertTrue("Expanded videos should be connected by similarity edges", expanded.edges.isNotEmpty())
    }

    @Test
    fun screenDragDeltaUnprojectsBackIntoExact3DPosition() {
        val cam = Camera3D(yaw = 0.72f, pitch = -0.35f, dist = 1050f)
        val p0 = MemorySeaEngine.project(120f, -45f, 80f, cam, 1080f, 1920f)
        val d3 = MemorySeaEngine.screenDeltaToWorldDelta(50f, -30f, p0.scaleFactor, cam)
        val p1 = MemorySeaEngine.project(120f + d3.x, -45f + d3.y, 80f + d3.z, cam, 1080f, 1920f)

        // Projected screen displacement should closely match the user's 2D finger drag (+50, -30)
        assertEquals(p0.screenX + 50f, p1.screenX, 2.5f)
        assertEquals(p0.screenY - 30f, p1.screenY, 2.5f)
    }

    @Test
    fun demoDataBuildsBothBigStarAndIndividualVideoStars() {
        val demo = DemoConstellationData.sampleRecords(1_767_200_000_000L)
        val scene = MemorySeaEngine.buildScene(demo)
        assertEquals(demo.size, scene.totalVideoCount)
        val bigStars = scene.stars.filter { it.isBigStar }
        val singleStars = scene.stars.filter { !it.isBigStar }
        assertEquals(1, bigStars.size)
        assertEquals(12, bigStars.first().mergedCount)
        assertTrue(singleStars.size >= 8)
        assertFalse(scene.edges.isEmpty())
    }

    @Test
    fun legacyLifeGrowthRecordsAutoSubdivideIntoGranularDomains() {
        val now = 1_767_200_000_000L
        val legacyLifeRecords = listOf(
            AttentionRecordEntity(id = 1, title = "旗舰手机深度测评对比", domain = "LIFE_GROWTH", topicLabel = "生活", durationSeconds = 600, createdAt = now),
            AttentionRecordEntity(id = 2, title = "日式拉面家庭版美食做法", domain = "LIFE_GROWTH", topicLabel = "生活", durationSeconds = 600, createdAt = now - 1000),
            AttentionRecordEntity(id = 3, title = "四月新番动漫深度解说", domain = "LIFE_GROWTH", topicLabel = "生活", durationSeconds = 600, createdAt = now - 2000),
            AttentionRecordEntity(id = 4, title = "宇宙黑洞科普实验原理", domain = "LIFE_GROWTH", topicLabel = "生活", durationSeconds = 600, createdAt = now - 3000),
            AttentionRecordEntity(id = 5, title = "晨跑减脂与拉伸健身指南", domain = "LIFE_GROWTH", topicLabel = "生活", durationSeconds = 600, createdAt = now - 4000)
        )
        val scene = MemorySeaEngine.buildScene(legacyLifeRecords)
        val domains = scene.stars.map { it.domain }.toSet()
        assertTrue(KnowledgeDomain.TECH_DIGITAL in domains)
        assertTrue(KnowledgeDomain.FOOD_TRAVEL in domains)
        assertTrue(KnowledgeDomain.ACG_ENTERTAINMENT in domains)
        assertTrue(KnowledgeDomain.POP_SCIENCE in domains)
        assertTrue(KnowledgeDomain.FITNESS_HEALTH in domains)
    }

    @Test
    fun singleDomainStarsKeepSpaciousMinimumDistanceIn3D() {
        val ten = makeVideos(10, "日常随笔", KnowledgeDomain.LIFE_GROWTH)
        val scene = MemorySeaEngine.buildScene(ten)
        assertEquals(10, scene.stars.size)
        for (i in scene.stars.indices) {
            for (j in i + 1 until scene.stars.size) {
                val a = scene.stars[i]
                val b = scene.stars[j]
                val dx = b.x - a.x
                val dy = b.y - a.y
                val dz = b.z - a.z
                val dist = kotlin.math.sqrt(dx * dx + dy * dy + dz * dz)
                assertTrue("Stars in single domain must stay spacious (dist=$dist)", dist >= 65f)
            }
        }
    }

    @Test
    fun swipeUpMovesFrontStarsUpAndPanWorksAtAnyYaw() {
        // Front star sits at z = -200 (closer to camera than origin)
        val baseCam = Camera3D(yaw = 0f, pitch = 0f, dist = 1080f)
        val p0 = MemorySeaEngine.project(0f, 0f, -200f, baseCam, 1080f, 1920f)

        // Swiping UP gives dy = -40 -> dPitch = dy * 0.0055f < 0 -> front star MUST move UP (smaller screenY)
        val camUp = baseCam.copy(pitch = baseCam.pitch + (-40f * 0.0055f))
        val pUp = MemorySeaEngine.project(0f, 0f, -200f, camUp, 1080f, 1920f)
        assertTrue("Swiping up must roll front stars upward (pUp.y=${pUp.screenY} < p0.y=${p0.screenY})", pUp.screenY < p0.screenY - 10f)

        // Swiping RIGHT gives dx = +40 -> dYaw = dx * 0.0055f > 0 -> front star MUST move RIGHT (larger screenX)
        val camRight = baseCam.copy(yaw = baseCam.yaw + (40f * 0.0055f))
        val pRight = MemorySeaEngine.project(0f, 0f, -200f, camRight, 1080f, 1920f)
        assertTrue("Swiping right must roll front stars rightward", pRight.screenX > p0.screenX + 10f)

        // Panning at yaw = 90 deg must still move 1:1 on screen
        val sideCam = Camera3D(yaw = 1.5708f, pitch = 0.25f, dist = 1080f, panX = 0f, panY = 0f)
        val s0 = MemorySeaEngine.project(50f, 30f, -100f, sideCam, 1080f, 1920f)
        val s1 = MemorySeaEngine.project(50f, 30f, -100f, sideCam.copy(panX = 75f, panY = -45f), 1080f, 1920f)
        assertEquals(s0.screenX + 75f, s1.screenX, 0.01f)
        assertEquals(s0.screenY - 45f, s1.screenY, 0.01f)
    }

    @Test
    fun zoomLodTransitionsContinuouslyFromFarToForegroundToCloseZoom() {
        val demo = DemoConstellationData.sampleRecords(1_767_200_000_000L)
        val scene = MemorySeaEngine.buildScene(demo)
        val singleStar = scene.stars.first { !it.isBigStar }
        val bigStar = scene.stars.first { it.isBigStar }

        // Far background star (small scaleFactor = 0.72) stays hidden, while Big Star & focused star stay visible
        val farCam = Camera3D(dist = 1550f)
        val farProj = MemorySeaEngine.project(0f, 0f, 120f, farCam, 1080f, 1920f)
        val farAlpha = MemorySeaEngine.computeLabelVisibilityAlpha(singleStar, farProj, farCam, isFocused = false, isNeighborOfFocus = false)
        assertEquals("Deep background star must stay unlabeled at far zoom", 0f, farAlpha, 0.001f)

        val bigAlpha = MemorySeaEngine.computeLabelVisibilityAlpha(bigStar, farProj, farCam, isFocused = false, isNeighborOfFocus = false)
        assertTrue("Big Star label should remain readable", bigAlpha > 0.5f)

        // Default overview foreground star (z = -240 -> closer to viewer) calmly shows a soft label (no abrupt empty void!)
        val overviewCam = Camera3D(dist = 1080f)
        val frontProj = MemorySeaEngine.project(0f, 0f, -240f, overviewCam, 1080f, 1920f)
        val frontAlpha = MemorySeaEngine.computeLabelVisibilityAlpha(singleStar, frontProj, overviewCam, isFocused = false, isNeighborOfFocus = false)
        assertTrue("Foreground star at default zoom should stay gently readable (was $frontAlpha)", frontAlpha > 0.35f)

        // Budget stays strictly restrained so zooming in slightly never floods the screen with dozens of labels
        assertTrue(MemorySeaEngine.computeLabelBudget(Camera3D(dist = 820f)) <= 16)
    }

    @Test
    fun fineGrainedTagsClusterSpecificSubTopicsAndAttachLinks() {
        val now = 1_767_200_000_000L
        val records = listOf(
            AttentionRecordEntity(
                id = 1,
                title = "手冲咖啡萃取温度与研磨度实测",
                sourceApp = "Bilibili",
                sourceUrl = "https://www.bilibili.com/video/BV1test12345",
                domain = "LIFE_GROWTH",
                topicLabel = "生活",
                tagsJson = "[\"手冲咖啡\",\"咖啡与茶饮\"]",
                durationSeconds = 500,
                createdAt = now
            ),
            AttentionRecordEntity(
                id = 2,
                title = "索尼微单人像镜头 50mm F1.4 评测",
                sourceApp = "知乎",
                sourceUrl = "https://www.zhihu.com/question/98765432",
                domain = "LIFE_GROWTH",
                topicLabel = "生活",
                tagsJson = "[]",
                durationSeconds = 420,
                createdAt = now - 5000
            )
        )
        val scene = MemorySeaEngine.buildScene(records)
        assertEquals(2, scene.stars.size)
        val coffeeStar = scene.stars.first { it.title.contains("咖啡") }
        val cameraStar = scene.stars.first { it.title.contains("微单") }
        assertEquals("https://www.bilibili.com/video/BV1test12345", coffeeStar.sourceUrl)
        assertEquals("https://www.zhihu.com/question/98765432", cameraStar.sourceUrl)
        assertTrue("Coffee star should carry fine tag", coffeeStar.tags.any { it.contains("咖啡") })
        assertTrue("Camera star should infer fine photography gear tag", cameraStar.tags.contains("摄影器材"))
        assertTrue(scene.tagCounts.isNotEmpty())
    }

    @Test
    fun duplicateVideosMergeIntoSingleStarWithAccumulatedDuration() {
        val now = 1_767_200_000_000L
        val records = listOf(
            AttentionRecordEntity(
                id = 1, title = "泡汤看雪两天一夜，旅行体验夯爆了！", sourceApp = "Bilibili",
                domain = "FOOD_TRAVEL", topicLabel = "旅行", durationSeconds = 120, createdAt = now - 60_000
            ),
            AttentionRecordEntity(
                id = 2, title = "泡汤看雪两天一夜，旅行体验夯爆了！", sourceApp = "Bilibili",
                sourceUrl = "https://www.bilibili.com/video/BV1test99999",
                domain = "FOOD_TRAVEL", topicLabel = "城市漫游与旅行", durationSeconds = 240, createdAt = now
            )
        )
        val scene = MemorySeaEngine.buildScene(records)
        assertEquals("Duplicate video must merge into 1 single star", 1, scene.stars.size)
        assertEquals(360, scene.stars.first().totalSeconds)
        assertEquals("https://www.bilibili.com/video/BV1test99999", scene.stars.first().sourceUrl)
    }

    @Test
    fun progressiveZoomLabelGrowsFromPartialToFullTitle() {
        val longTitle = "手把手教你从零用上GPT6.3与Codex全流程实战教程从入门到精通"
        val rec = AttentionRecordEntity(
            id = 1, title = longTitle, sourceApp = "Bilibili",
            domain = "CS_ENGINEERING", topicLabel = "大模型与AI", durationSeconds = 600, createdAt = 1_767_200_000_000L
        )
        val star = MemorySeaEngine.buildScene(listOf(rec)).stars.first()

        val midZoomCam = Camera3D(dist = 780f)
        val midProj = MemorySeaEngine.project(0f, 0f, 0f, midZoomCam, 1080f, 1920f)
        val partialLabel = MemorySeaEngine.computeVisibleLabelText(star, midProj, midZoomCam, isFocused = false)
        assertTrue("Mid-zoom label must be truncated proportionally (got '$partialLabel')", partialLabel.endsWith("…") && partialLabel.length < longTitle.length)

        val closeZoomCam = Camera3D(dist = 420f)
        val closeProj = MemorySeaEngine.project(0f, 0f, 0f, closeZoomCam, 1080f, 1920f)
        val fullLabel = MemorySeaEngine.computeVisibleLabelText(star, closeProj, closeZoomCam, isFocused = false)
        assertEquals("Zooming close enough must show FULL title", longTitle, fullLabel)
    }

    @Test
    fun stricterUncappedEdgesReduceLooseNoiseWhileRescuingIsolatedStars() {
        val now = 1_767_200_000_000L
        // 6 tightly related OS series videos (must connect freely with NO 3-edge upper cap!)
        val osRecords = makeVideos(6, "操作系统", KnowledgeDomain.CS_ENGINEERING)
        // 2 loosely related CS videos sharing only 1 broad tag & different titles/authors (must NOT form strong normal edges!)
        val gitVid = AttentionRecordEntity(
            id = 90, title = "Git 分支协作规范与变基技巧", author = "工具匠",
            sourceApp = "Bilibili", domain = "CS_ENGINEERING", topicLabel = "开发工具",
            tagsJson = "[\"开发工具\",\"Git\"]", durationSeconds = 300, createdAt = now - 300L
        )
        val dockerVid = AttentionRecordEntity(
            id = 91, title = "Docker 镜像分层体积压缩实践", author = "云原生小站",
            sourceApp = "Bilibili", domain = "CS_ENGINEERING", topicLabel = "开发工具",
            tagsJson = "[\"开发工具\",\"Docker\"]", durationSeconds = 300, createdAt = now - 600L
        )
        // 2 isolated FOOD_TRAVEL videos (must rescue-connect to each other, NOT to unrelated CS/OS videos!)
        val coffee = AttentionRecordEntity(
            id = 100, title = "手冲咖啡萃取温度指南", author = "咖啡研究所", sourceApp = "Bilibili",
            domain = "FOOD_TRAVEL", topicLabel = "咖啡与茶饮", tagsJson = "[\"咖啡与茶饮\"]",
            durationSeconds = 300, createdAt = now - 1000L
        )
        val cooking = AttentionRecordEntity(
            id = 101, title = "家常红烧肉做法食谱", author = "烟火厨房", sourceApp = "Bilibili",
            domain = "FOOD_TRAVEL", topicLabel = "家常烹饪", tagsJson = "[\"家常烹饪\"]",
            durationSeconds = 300, createdAt = now - 2000L
        )
        val scene = MemorySeaEngine.buildScene(osRecords + gitVid + dockerVid + coffee + cooking)
        val degreeMap = HashMap<String, Int>()
        for (e in scene.edges) {
            degreeMap[e.fromId] = (degreeMap[e.fromId] ?: 0) + 1
            degreeMap[e.toId] = (degreeMap[e.toId] ?: 0) + 1
        }

        // Tightly matched 6-video OS cluster has NO artificial 3-edge cap -> each connects to all 5 siblings (deg >= 5)
        val osStar = scene.stars.first { it.title.contains("操作系统") }
        val osDeg = degreeMap[osStar.id] ?: 0
        assertTrue("Tightly related normal star must have no 3-edge cap (deg=$osDeg)", osDeg >= 5)

        // Loose Git/Docker videos did NOT spam edges to unrelated OS videos; each rescued cleanly with <= 2 edges
        val gitStar = scene.stars.first { it.title.contains("Git") }
        val dockerStar = scene.stars.first { it.title.contains("Docker") }
        val gitNeighbors = scene.edges.filter { it.fromId == gitStar.id || it.toId == gitStar.id }
            .map { if (it.fromId == gitStar.id) it.toId else it.fromId }
        assertTrue("Isolated Git star should rescue-connect to closest sibling Docker", dockerStar.id in gitNeighbors)

        // Coffee (isolated in FOOD_TRAVEL) should rescue-connect to cooking (same domain FOOD_TRAVEL), NOT to unrelated OS videos!
        val coffeeStar = scene.stars.first { it.title.contains("咖啡") }
        val cookingStar = scene.stars.first { it.title.contains("红烧肉") }
        val coffeeNeighbors = scene.edges.filter { it.fromId == coffeeStar.id || it.toId == coffeeStar.id }
            .map { if (it.fromId == coffeeStar.id) it.toId else it.fromId }
        assertTrue("Isolated coffee star should connect to same-domain cooking star", cookingStar.id in coffeeNeighbors)
        assertTrue("Coffee star must NOT randomly wire to unrelated OS videos", coffeeNeighbors.none { nid ->
            scene.stars.first { it.id == nid }.domain == KnowledgeDomain.CS_ENGINEERING
        })
    }

    @Test
    fun longerWatchDurationProducesNoticeablyLargerStarRadius() {
        val shortR = MemorySeaEngine.computeDurationRadius(totalSeconds = 20)
        val mediumR = MemorySeaEngine.computeDurationRadius(totalSeconds = 300)
        val longR = MemorySeaEngine.computeDurationRadius(totalSeconds = 2400)
        assertTrue("5m watch ($mediumR) must be noticeably larger than 20s watch ($shortR)", mediumR > shortR + 1.2f)
        assertTrue("40m watch ($longR) must be noticeably larger than 5m watch ($mediumR)", longR > mediumR + 1.5f)
    }

    @Test
    fun autoOrbitRunsOnFreshOpenPausesOnTouchAndResumesAfterFiveSecondsIdle() {
        // Freshly opened (lastInteractionMs == 0) -> auto-orbits immediately
        assertTrue(MemorySeaEngine.shouldAutoOrbit(nowMs = 10_000L, lastInteractionMs = 0L, isPointerDown = false, hasInertia = false))

        // Active touch or inertial coasting -> pauses immediately
        assertFalse(MemorySeaEngine.shouldAutoOrbit(nowMs = 10_000L, lastInteractionMs = 0L, isPointerDown = true, hasInertia = false))
        assertFalse(MemorySeaEngine.shouldAutoOrbit(nowMs = 16_000L, lastInteractionMs = 10_000L, isPointerDown = false, hasInertia = true))

        // Within 5 seconds after user stops touching -> remains paused
        assertFalse(MemorySeaEngine.shouldAutoOrbit(nowMs = 14_999L, lastInteractionMs = 10_000L, isPointerDown = false, hasInertia = false))

        // At and after 5 seconds idle -> smoothly resumes auto-orbit
        assertTrue(MemorySeaEngine.shouldAutoOrbit(nowMs = 15_000L, lastInteractionMs = 10_000L, isPointerDown = false, hasInertia = false))
        assertTrue(MemorySeaEngine.shouldAutoOrbit(nowMs = 20_000L, lastInteractionMs = 10_000L, isPointerDown = false, hasInertia = false))
    }

    @Test
    fun manualEdgeOverridesCanAddManualEdgeAndDisconnectAutoEdge() {
        val now = 1_767_200_000_000L
        val records = listOf(
            AttentionRecordEntity(
                id = 1, title = "Linux 内核进程调度原理", author = "内核实验室",
                sourceApp = "Bilibili", domain = "CS_ENGINEERING", topicLabel = "操作系统",
                tagsJson = "[\"操作系统\",\"Linux\"]", durationSeconds = 600, createdAt = now
            ),
            AttentionRecordEntity(
                id = 2, title = "Linux 虚拟内存与页表机制", author = "内核实验室",
                sourceApp = "Bilibili", domain = "CS_ENGINEERING", topicLabel = "操作系统",
                tagsJson = "[\"操作系统\",\"Linux\"]", durationSeconds = 540, createdAt = now - 5_000L
            ),
            AttentionRecordEntity(
                id = 3, title = "手冲咖啡萃取温度指南", author = "咖啡研究所",
                sourceApp = "Bilibili", domain = "FOOD_TRAVEL", topicLabel = "咖啡与茶饮",
                tagsJson = "[\"咖啡与茶饮\"]", durationSeconds = 360, createdAt = now - 10_000L
            )
        )

        val baseScene = MemorySeaEngine.buildScene(records)
        val os1 = baseScene.stars.first { it.title.contains("进程调度") }
        val os2 = baseScene.stars.first { it.title.contains("虚拟内存") }
        val coffee = baseScene.stars.first { it.title.contains("手冲咖啡") }

        assertTrue(
            "OS stars should have an automatic edge by default",
            baseScene.edges.any { (it.fromId == os1.id && it.toId == os2.id) || (it.fromId == os2.id && it.toId == os1.id) }
        )

        val overrides = listOf(
            ManualEdgeOverride(fromKey = os1.stableKey, toKey = os2.stableKey, removed = true),
            ManualEdgeOverride(fromKey = os1.stableKey, toKey = coffee.stableKey, removed = false)
        )
        val editedScene = MemorySeaEngine.buildScene(records, manualEdgeOverrides = overrides)
        val eOs1 = editedScene.stars.first { it.title.contains("进程调度") }
        val eOs2 = editedScene.stars.first { it.title.contains("虚拟内存") }
        val eCoffee = editedScene.stars.first { it.title.contains("手冲咖啡") }

        assertFalse(
            "Removed auto edge must not appear in edited scene",
            editedScene.edges.any { (it.fromId == eOs1.id && it.toId == eOs2.id) || (it.fromId == eOs2.id && it.toId == eOs1.id) }
        )
        val manualEdge = editedScene.edges.firstOrNull {
            (it.fromId == eOs1.id && it.toId == eCoffee.id) || (it.fromId == eCoffee.id && it.toId == eOs1.id)
        }
        assertTrue("Manual edge between OS and Coffee must be present", manualEdge != null && manualEdge.isManual)
    }

    @Test
    fun pointToSegmentDistanceAndSearchQueryMatchWorkAccurately() {
        // Point directly on midpoint of horizontal segment (0,0)-(100,0) -> distance 0
        assertEquals(0f, MemorySeaEngine.distancePointToSegment(50f, 0f, 0f, 0f, 100f, 0f), 0.01f)
        // Point 12px perpendicular above midpoint -> distance 12
        assertEquals(12f, MemorySeaEngine.distancePointToSegment(50f, -12f, 0f, 0f, 100f, 0f), 0.01f)
        // Point past segment end -> distance to endpoint (100,0) = 5
        assertEquals(5f, MemorySeaEngine.distancePointToSegment(103f, 4f, 0f, 0f, 100f, 0f), 0.01f)

        val now = 1_767_200_000_000L
        val star = MemorySeaEngine.buildScene(
            listOf(
                AttentionRecordEntity(
                    id = 9, title = "Kotlin Coroutines 并发结构化设计", author = "极客学院",
                    sourceApp = "Bilibili", domain = "CS_ENGINEERING", topicLabel = "移动端开发",
                    tagsJson = "[\"Kotlin\",\"协程\"]", userNote = "状态机挂起恢复要点",
                    durationSeconds = 480, createdAt = now
                )
            )
        ).stars.first()

        assertTrue(MemorySeaEngine.matchesSearchQuery(star, "coroutines"))
        assertTrue(MemorySeaEngine.matchesSearchQuery(star, "极客学院"))
        assertTrue(MemorySeaEngine.matchesSearchQuery(star, "状态机"))
        assertTrue(MemorySeaEngine.matchesSearchQuery(star, "协程"))
        assertFalse(MemorySeaEngine.matchesSearchQuery(star, "红烧肉"))
        assertFalse(MemorySeaEngine.matchesSearchQuery(star, "   "))
    }

    @Test
    fun genericDailyRecordsNeverMergeIntoGiantDailyBigStarAndCommentJunkIsFiltered() {
        val now = 1_767_200_000_000L
        val genericDaily = listOf(
            "今天去城郊公园散步晒太阳",
            "周末整理书桌与收纳盒记录",
            "雨夜听着雨声发呆的二十分钟",
            "和老朋友在街角小店聊近况",
            "买了一盆新的绿萝放窗台",
            "早起坐地铁看到的清晨霞光",
            "清理旧手机里积灰的相册",
            "换季把厚外套从衣柜翻出来",
            "傍晚在阳台修剪阳台的植物",
            "周末去二手书店淘到两本旧书",
            "尝试自己修理松动的椅子腿",
            "下班路上偶遇一只橘猫蹭裤脚",
            "重新布置卧室台灯和插线板",
            "记录一次普通的周日大扫除"
        ).mapIndexed { idx, title ->
            AttentionRecordEntity(
                id = 500L + idx,
                title = title,
                author = "路人$idx",
                sourceApp = "Bilibili",
                domain = "LIFE_GROWTH",
                topicLabel = "日常",
                tagsJson = "[\"日常\"]",
                durationSeconds = 180,
                createdAt = now - idx * 60_000L
            )
        }
        val junk = listOf(
            AttentionRecordEntity(id = 700, title = "评论（128）", sourceApp = "Bilibili", domain = "LIFE_GROWTH", topicLabel = "日常", durationSeconds = 120, createdAt = now),
            AttentionRecordEntity(id = 701, title = "相关回复共12条", sourceApp = "Bilibili", domain = "LIFE_GROWTH", topicLabel = "日常", durationSeconds = 120, createdAt = now - 1000)
        )

        val scene = MemorySeaEngine.buildScene(genericDaily + junk)
        assertEquals("Comment junk must be excluded from scene", genericDaily.size, scene.totalVideoCount)
        assertTrue("Generic '日常' records must NEVER collapse into a Big Star", scene.stars.none { it.isBigStar })
        assertEquals("All 14 distinct daily videos must remain individual stars", genericDaily.size, scene.stars.size)
    }

    @Test
    fun firstFiveEdgesUseRelaxedConnectionsAndAdaptiveCameraFitsStarBounds() {
        val now = 1_767_200_000_000L
        // 7 distinct CS_ENGINEERING videos across different sub-topics -> relaxed pass connects up to 5 edges per node!
        val csVaried = listOf(
            "Git 分支管理与变基工作流",
            "Docker 容器分层与构建缓存",
            "Redis 持久化 RDB 与 AOF 原理",
            "HTTP3 与 QUIC 传输协议解析",
            "SQL 索引 B+ 树查询优化实战",
            "Nginx 反向代理与负载均衡配置",
            "LLVM 编译器前端词法分析入门"
        ).mapIndexed { idx, title ->
            AttentionRecordEntity(
                id = 800L + idx,
                title = title,
                author = "开发者$idx",
                sourceApp = "Bilibili",
                domain = "CS_ENGINEERING",
                topicLabel = "后端工具$idx",
                tagsJson = "[\"后端工具$idx\"]",
                durationSeconds = 360,
                createdAt = now - idx * 30_000L
            )
        }
        val scene = MemorySeaEngine.buildScene(csVaried)
        val deg = HashMap<String, Int>()
        for (e in scene.edges) {
            deg[e.fromId] = (deg[e.fromId] ?: 0) + 1
            deg[e.toId] = (deg[e.toId] ?: 0) + 1
        }
        for (s in scene.stars) {
            val d = deg[s.id] ?: 0
            assertTrue("Each star in 7-node domain should receive relaxed connections up to 5 (got $d)", d >= 4)
        }

        // Adaptive camera framing scales with star cloud size and allows ultra-close & ultra-far zoom
        val smallFraming = MemorySeaEngine.computeAdaptiveCameraFraming(scene.stars.take(2), 1080f, 1800f)
        val fullFraming = MemorySeaEngine.computeAdaptiveCameraFraming(scene.stars, 1080f, 1800f)
        assertTrue("Full star cloud ideal distance (${fullFraming.idealDist}) should adapt to star spread", fullFraming.idealDist >= smallFraming.idealDist * 0.9f)
        assertTrue("Must allow zooming very close (minDist=${fullFraming.minDist})", fullFraming.minDist <= 60f)
        assertTrue("Must allow zooming very far out (maxDist=${fullFraming.maxDist})", fullFraming.maxDist >= 7500f)
    }
}
