package com.intentguard.app

import com.intentguard.app.data.model.BlockCategory
import com.intentguard.app.data.model.CardSnapshot
import com.intentguard.app.data.model.CardVerdict
import com.intentguard.app.data.model.VerdictSource
import com.intentguard.app.overlay.VeilMotionEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class VeilMotionEngineTest {

    private fun card(key: String, left: Int, top: Int, right: Int, bottom: Int) = CardSnapshot(
        cardKey = key,
        title = "测试卡片 $key",
        boundsLeft = left,
        boundsTop = top,
        boundsRight = right,
        boundsBottom = bottom
    )

    private fun blockedVerdict(key: String) = CardVerdict(
        cardKey = key,
        shouldBlock = true,
        category = BlockCategory.OFF_STUDY_INTENT,
        confidence = 0.95f,
        reason = "偏离专注主题",
        source = VerdictSource.CACHE,
        latencyMs = 0
    )

    @Test
    fun reconstructsTopAndBottomClippedCardsUsingCanonicalHeight() {
        val engine = VeilMotionEngine(density = 3.5f)
        val clipTop = 410
        val clipBottom = 2540

        // First observe an unclipped 2-col card (height = 700) to establish canonical feed height
        val unclipped = engine.reconstructUnclippedBounds(
            left = 24f, top = 800f, right = 620f, bottom = 1500f,
            cardKey = "full_card", isTwoCol = true, clipTop = clipTop, clipBottom = clipBottom
        )
        assertFalse(unclipped.clippedTop)
        assertFalse(unclipped.clippedBottom)
        assertEquals(700f, unclipped.height, 0.5f)

        // Card entering from top edge: clipped to [410..630] (only bottom 220px visible)
        val topClipped = engine.reconstructUnclippedBounds(
            left = 24f, top = 410f, right = 620f, bottom = 630f,
            cardKey = "entering_top", isTwoCol = true, clipTop = clipTop, clipBottom = clipBottom
        )
        assertTrue(topClipped.clippedTop)
        assertEquals(630f, topClipped.bottom, 0.5f)
        assertEquals(-70f, topClipped.top, 0.5f)
        assertEquals(700f, topClipped.height, 0.5f)

        // Card exiting at bottom edge: clipped to [2200..2540] (title at bottom clipped)
        val bottomClipped = engine.reconstructUnclippedBounds(
            left = 652f, top = 2200f, right = 1248f, bottom = 2540f,
            cardKey = "exiting_bottom", isTwoCol = true, clipTop = clipTop, clipBottom = clipBottom
        )
        assertTrue(bottomClipped.clippedBottom)
        assertEquals(2200f, bottomClipped.top, 0.5f)
        assertEquals(2900f, bottomClipped.bottom, 0.5f)
        assertEquals(700f, bottomClipped.height, 0.5f)
    }

    @Test
    fun rigidBodyKeepsZeroRelativeDriftBetweenExistingAndNewlyMergedCards() {
        val engine = VeilMotionEngine(density = 3.5f)
        val clipTop = 410
        val clipBottom = 2540

        var t = 1000L
        val cardA = card("a", 24, 900, 620, 1600)
        engine.syncCardsAtomic(listOf(cardA to blockedVerdict("a")), clipTop, clipBottom, nowMs = t)
        engine.stepFrame(t)

        // Scroll down smoothly by +120px across 6 ticks
        repeat(6) {
            t += 10L
            engine.applyRigidStep(20f, clipTop, clipBottom, nowMs = t)
            engine.stepFrame(t)
        }

        // At t_now, cardA is at 900 + 120 = 1020; newly discovered cardB is right above it at 300..1000 (spacing = 720px)
        val cardASynced = card("a", 24, 1020, 620, 1720)
        val cardBNew = card("b", 24, 300, 620, 1000)
        engine.syncCardsAtomic(
            listOf(cardASynced to blockedVerdict("a"), cardBNew to blockedVerdict("b")),
            clipTop, clipBottom, nowMs = t
        )

        // Continue scrolling another +160px and verify EXACT 720px spacing on EVERY frame (0px double-shift!)
        repeat(8) {
            t += 10L
            engine.applyRigidStep(20f, clipTop, clipBottom, nowMs = t)
            val frame = engine.stepFrame(t)
            val ra = frame.cards.first { it.cardKey == "a" }
            val rb = frame.cards.first { it.cardKey == "b" }
            assertEquals("Relative spacing between old and new card must remain locked", 720f, ra.top - rb.top, 0.5f)
        }
    }

    @Test
    fun stopsCleanlyWithoutOvershootOrReverseBounceOnSuddenBrake() {
        val engine = VeilMotionEngine(density = 3.5f)
        val clipTop = 400
        val clipBottom = 2500

        var t = 2000L
        val cardA = card("a", 24, 1200, 620, 1900)
        engine.syncCardsAtomic(listOf(cardA to blockedVerdict("a")), clipTop, clipBottom, nowMs = t)
        engine.stepFrame(t)

        // Steady downward scroll of +30px every 16ms (~1875 px/s) for 10 steps (+300px total -> target top = 1500)
        repeat(10) {
            t += 16L
            engine.applyRigidStep(30f, clipTop, clipBottom, nowMs = t)
            engine.stepFrame(t)
        }

        // Sudden stop: send 0-delta brake ticks and inspect rendered position for 200ms
        var maxRenderedTop = 0f
        repeat(24) {
            t += 8L
            engine.applyRigidStep(0f, clipTop, clipBottom, nowMs = t)
            val frame = engine.stepFrame(t)
            val top = frame.cards.first().top
            if (top > maxRenderedTop) maxRenderedTop = top
        }

        // Must never significantly overshoot target 1500f and must settle right onto 1500f
        val settled = engine.stepFrame(t + 8L).cards.first().top
        assertTrue("Should not overshoot beyond 8px on sudden stop (was $maxRenderedTop)", maxRenderedTop <= 1508f)
        assertEquals(1500f, settled, 0.8f)
    }

    @Test
    fun normalBrowsingFadesLabelsQuietlyWhileKeepingVeilSurfaceSolid() {
        val engine = VeilMotionEngine(density = 3.5f)
        var t = 3000L
        val cardA = card("a", 24, 900, 620, 1600)
        engine.syncCardsAtomic(listOf(cardA to blockedVerdict("a")), 400, 2500, nowMs = t)
        // Advance past enter fade-in (200ms)
        t += 220L
        val idleFrame = engine.stepFrame(t)
        assertEquals(1f, idleFrame.cards.first().surfaceAlpha, 0.02f)
        assertEquals(1f, idleFrame.cards.first().labelAlpha, 0.02f)

        // Normal browsing speed: ~380 dp/s = 1330 px/s => ~13.3px per 10ms
        repeat(18) {
            t += 10L
            engine.applyRigidStep(13.3f, 400, 2500, nowMs = t)
            engine.stepFrame(t)
        }
        val midBrowse = engine.stepFrame(t)
        assertTrue("Veil surface must remain solid during normal browsing", midBrowse.cards.first().surfaceAlpha > 0.95f)
        assertTrue("Label should fade down during browsing to avoid text vernier jitter", midBrowse.cards.first().labelAlpha < 0.25f)
    }

    @Test
    fun fastFlingDissolvesSurfaceAndBloomsBackCleanlyWhenSettled() {
        val engine = VeilMotionEngine(density = 3.5f)
        var t = 4000L
        val cardA = card("a", 24, 800, 620, 1500)
        engine.syncCardsAtomic(listOf(cardA to blockedVerdict("a")), 400, 2500, nowMs = t)
        t += 220L
        engine.stepFrame(t)

        // Very fast fling: ~1500 dp/s = 5250 px/s => 42px per 8ms (keep card inside viewport by syncing)
        repeat(24) {
            t += 8L
            engine.applyRigidStep(42f, 400, 2500, nowMs = t)
            // Keep card inside viewport so we can inspect its surfaceAlpha
            engine.syncCardsAtomic(listOf(card("a", 24, 1100, 620, 1800) to blockedVerdict("a")), 400, 2500, nowMs = t)
            engine.stepFrame(t)
        }
        val flingFrame = engine.stepFrame(t)
        assertTrue("Fast fling should soften/dissolve surface to eliminate high-speed chasing lag", flingFrame.cards.first().surfaceAlpha < 0.30f)

        // Now settle to rest
        repeat(35) {
            t += 10L
            engine.applyRigidStep(0f, 400, 2500, nowMs = t)
            engine.stepFrame(t)
        }
        val settledFrame = engine.stepFrame(t)
        assertTrue("Surface must bloom back crisply once settled", settledFrame.cards.first().surfaceAlpha > 0.92f)
        assertTrue("Label must bloom back cleanly once settled", settledFrame.cards.first().labelAlpha > 0.85f)
    }

    @Test
    fun dynamicViewportClipTracksBothCollapseAndExpandWithoutRatchetLock() {
        val engine = VeilMotionEngine(density = 3.5f)
        var t = 5000L
        engine.syncCardsAtomic(listOf(card("a", 24, 800, 620, 1500) to blockedVerdict("a")), 420, 2540, nowMs = t)
        assertEquals(420f, engine.stepFrame(t).clipTop, 0.5f)

        // Search bar collapses: clipTop moves UP from 420 -> 280
        repeat(10) {
            t += 10L
            engine.applyRigidStep(-14f, 280, 2540, nowMs = t)
            engine.stepFrame(t)
        }
        assertTrue("clipTop must move UP when search bar collapses", abs(engine.stepFrame(t).clipTop - 280f) < 5f)

        // Search bar expands again: clipTop moves DOWN from 280 -> 420
        repeat(10) {
            t += 10L
            engine.applyRigidStep(14f, 420, 2540, nowMs = t)
            engine.stepFrame(t)
        }
        assertTrue("clipTop must move DOWN when search bar expands", abs(engine.stepFrame(t).clipTop - 420f) < 5f)
    }

    @Test
    fun exitingCardDissolvesGracefullyAndRecoversIfReappearingWithinWindow() {
        val engine = VeilMotionEngine(density = 3.5f)
        var t = 6000L
        val c = card("a", 24, 900, 620, 1600)
        engine.syncCardsAtomic(listOf(c to blockedVerdict("a")), 400, 2500, nowMs = t)
        t += 220L
        assertEquals(1f, engine.stepFrame(t).cards.first().surfaceAlpha, 0.02f)

        // Card removed -> should still be visible mid-dissolve at +40ms (no 1-frame blink!)
        engine.syncCardsAtomic(emptyList(), 400, 2500, nowMs = t)
        val midExit = engine.stepFrame(t + 40L)
        assertEquals(1, midExit.cards.size)
        assertTrue(midExit.cards.first().isExiting)
        assertTrue(midExit.cards.first().surfaceAlpha in 0.15f..0.85f)

        // If card reappears within exit window, exit cancels smoothly
        engine.syncCardsAtomic(listOf(c to blockedVerdict("a")), 400, 2500, nowMs = t + 45L)
        val recovered = engine.stepFrame(t + 55L)
        assertEquals(1, recovered.cards.size)
        assertFalse(recovered.cards.first().isExiting)
    }

    @Test
    fun polled7msAgainst60HzFeedMovesStrictlyMonotonicallyWithoutStutter() {
        val engine = VeilMotionEngine(density = 3.5f)
        var t = 7000L
        val c = card("a", 24, 600, 620, 1300)
        engine.syncCardsAtomic(listOf(c to blockedVerdict("a")), 400, 2500, nowMs = t)
        t += 200L
        var prevTop = engine.stepFrame(t).cards.first().top

        // Simulate 7ms polling reading a 60Hz (16.7ms) Bilibili scroll: pattern 0, 0, +24, 0, +24, 0, 0, +24...
        val steps = listOf(24f, 0f, 0f, 24f, 0f, 24f, 0f, 0f, 24f, 0f, 24f, 0f, 0f, 24f)
        for (dy in steps) {
            t += 7L
            engine.applyRigidStep(dy, 400, 2500, nowMs = t)
            val top = engine.stepFrame(t).cards.first().top
            assertTrue("Rendered card must move monotonically without backward jitter (prev=$prevTop, now=$top)", top >= prevTop - 0.1f)
            prevTop = top
        }
    }

    @Test
    fun separateRecyclerClipPreventsFalseHeightStretchBehindTranslucentHeader() {
        val engine = VeilMotionEngine(density = 3.5f)
        // Establish canonical 2-col height = 740px
        engine.reconstructUnclippedBounds(
            left = 24f, top = 900f, right = 620f, bottom = 1640f,
            cardKey = "tall_2line", isTwoCol = true,
            clipTop = 420, clipBottom = 2540,
            recyclerClipTop = 260, recyclerClipBottom = 2540
        )

        // A shorter 1-line card (actual unclipped height = 650px) slides behind visual header clipTop=420
        // at top=400..1050, which is STILL well below recyclerClipTop=260 -> NOT geometrically clipped!
        val unclippedShort = engine.reconstructUnclippedBounds(
            left = 652f, top = 400f, right = 1248f, bottom = 1050f,
            cardKey = "short_1line", isTwoCol = true,
            clipTop = 420, clipBottom = 2540,
            recyclerClipTop = 260, recyclerClipBottom = 2540
        )
        assertFalse("Must NOT treat card as geometrically clipped when well inside RecyclerView bounds", unclippedShort.clippedTop)
        assertEquals("Must preserve true 650px height instead of stretching to 740px", 650f, unclippedShort.height, 0.5f)
        assertEquals(400f, unclippedShort.top, 0.5f)
    }

    @Test
    fun activeScrollingIgnoresSmallPerCardIpcJitterAndPreservesRigidLockstep() {
        val engine = VeilMotionEngine(density = 3.5f)
        var t = 8000L
        val a = card("a", 24, 600, 620, 1280)
        val b = card("b", 652, 600, 1248, 1280)
        engine.syncCardsAtomic(listOf(a to blockedVerdict("a"), b to blockedVerdict("b")), 400, 2500, nowMs = t)
        t += 160L
        engine.stepFrame(t)

        // Scroll by +40px
        t += 10L
        engine.applyRigidStep(40f, 400, 2500, nowMs = t)

        // Mid-scroll sync brings 7px noisy IPC offset on card B ONLY -> must be ignored while scrolling!
        val aSynced = card("a", 24, 640, 620, 1320)
        val bNoisy = card("b", 652, 647, 1248, 1327)
        engine.syncCardsAtomic(
            listOf(aSynced to blockedVerdict("a"), bNoisy to blockedVerdict("b")),
            400, 2500, nowMs = t,
            allowIndividualCorrection = true,
            isActivelyScrolling = true
        )
        val frame = engine.stepFrame(t + 16L)
        val ra = frame.cards.first { it.cardKey == "a" }
        val rb = frame.cards.first { it.cardKey == "b" }
        assertEquals("Side-by-side cards must remain locked at identical Y during active scroll", ra.top, rb.top, 0.1f)
    }

    @Test
    fun resetHeightMemoryPreventsHomeFeedHeightsFromPollutingDetailPage() {
        val engine = VeilMotionEngine(density = 3.5f)
        engine.reconstructUnclippedBounds(
            left = 24f, top = 700f, right = 620f, bottom = 1520f,
            cardKey = "home_card", isTwoCol = true, clipTop = 400, clipBottom = 2500
        )
        assertTrue(engine.hasKnownCanonicalHeight("home_card"))
        assertEquals(820f, engine.canonicalTwoColHeight(596f), 1f)

        engine.resetHeightMemory()
        assertFalse(engine.hasKnownCanonicalHeight("home_card"))
        // Falls back cleanly to aspect estimate rather than stale 820px home-feed card height
        assertTrue(engine.canonicalTwoColHeight(596f) < 720f)
    }
}
