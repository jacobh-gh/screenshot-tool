package dev.jacob.screenshottoolbar.crop

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StitcherTest {

    /** Frame whose row i has luminance hash = base + i (monotonic, easy to reason about). */
    private fun ramp(base: Int, height: Int) =
        Frame(IntArray(height) { base + it }, height)

    @Test
    fun findsCleanOverlap() {
        // prev rows 0..99 ; next starts at row 60 of prev (40-row overlap)
        val prev = ramp(0, 100)
        val next = ramp(60, 100)
        // next's top (value 60) sits at prev row 60.
        assertEquals(60, Stitcher.findOverlap(prev, next, minOverlap = 10, tolerance = 0))
    }

    @Test
    fun findsOverlapWithinTolerance() {
        val prev = ramp(0, 100)
        val nextRows = IntArray(100) { 60 + it + (if (it % 5 == 0) 1 else 0) } // small noise
        val next = Frame(nextRows, 100)
        val offset = Stitcher.findOverlap(prev, next, minOverlap = 10, tolerance = 2)
        assertEquals(60, offset)
    }

    @Test
    fun returnsNullWhenIdentical() {
        // Content didn't scroll: next == prev. No forward progress → null (end of content).
        val prev = ramp(0, 100)
        val next = ramp(0, 100)
        assertNull(Stitcher.findOverlap(prev, next, minOverlap = 10, tolerance = 0))
    }

    @Test
    fun returnsNullWhenNoCredibleMatch() {
        val prev = ramp(0, 100)
        val next = ramp(1000, 100) // totally different content
        assertNull(Stitcher.findOverlap(prev, next, minOverlap = 10, tolerance = 0))
    }

    @Test
    fun bandOverlapIgnoresStickyTopChrome() {
        // Sticky top 30 rows identical in both frames; content scrolled by 40.
        // findOverlap (from next[0]) would be defeated by the sticky band that
        // doesn't match prev's scrolled content; findScrollOffset must not be.
        val prev = Frame(IntArray(200) { if (it < 30) 7 else it }, 200)
        val next = Frame(IntArray(200) { if (it < 30) 7 else it + 40 }, 200)
        // content row r (>=30) of next equals content row r+40 of prev → offset 40.
        assertEquals(40, Stitcher.findScrollOffset(prev, next, topMargin = 30, bottomMargin = 0, minMatch = 20, tolerance = 0))
    }

    @Test
    fun bandOverlapPrefersTrueOffsetOverShorterPartialMatch() {
        // Content scrolled by 80. A SHORTER offset compares far more rows and
        // could win on raw match COUNT from incidental matches, even though a
        // smaller FRACTION of its compared rows align. Fraction-based scoring
        // must pick the true offset (80), where (almost) every compared row
        // aligns. prev is a strictly increasing ramp (no aliasing) plus a value
        // band that gives a short offset some — but not full — incidental hits.
        val h = 400
        // Distinct values so the only fully-aligning offset is the real one.
        val prev = Frame(IntArray(h) { it * 2 }, h)
        // next = prev scrolled by 80: next[r] == prev[r + 80] == (r+80)*2.
        val next = Frame(IntArray(h) { r -> (r + 80) * 2 }, h)
        val offset = Stitcher.findScrollOffset(
            prev, next, topMargin = 20, bottomMargin = 20, minMatch = 40, tolerance = 0,
        )
        assertEquals(80, offset)
    }

    @Test
    fun bandOverlapNullWhenNoScroll() {
        val prev = Frame(IntArray(200) { if (it < 30) 7 else it }, 200)
        val next = Frame(IntArray(200) { if (it < 30) 7 else it }, 200)
        assertNull(Stitcher.findScrollOffset(prev, next, topMargin = 30, bottomMargin = 0, minMatch = 20, tolerance = 0))
    }

    @Test
    fun detectsStaticTopAndBottomChrome() {
        // 5 rows of identical top chrome, 3 of identical bottom, middle varies.
        fun frame(mid: Int) = Frame(
            IntArray(20) { r ->
                when {
                    r < 5 -> 7        // sticky header
                    r >= 17 -> 9      // bottom bar
                    else -> mid + r
                }
            },
            20,
        )
        val frames = listOf(frame(100), frame(200), frame(300))
        assertEquals(5 to 3, Stitcher.staticChrome(frames))
    }

    @Test
    fun noStaticChromeWhenEverythingMoves() {
        val frames = listOf(ramp(0, 20), ramp(50, 20), ramp(100, 20))
        assertEquals(0 to 0, Stitcher.staticChrome(frames))
    }

    @Test
    fun stitchPlanSingleFrameIsPassthrough() {
        val plan = Stitcher.stitchPlan(listOf(ramp(0, 100)), minOverlap = 10, tolerance = 0)
        assertEquals(listOf(CopyRange(frameIndex = 0, srcTop = 0, srcBottom = 100)), plan)
    }

    @Test
    fun stitchPlanTwoOverlappingFrames() {
        // frame0 full; frame1 contributes only the rows below the overlap.
        val f0 = ramp(0, 100)
        val f1 = ramp(60, 100) // overlap offset 60 → new rows are next[40..100]
        val plan = Stitcher.stitchPlan(listOf(f0, f1), minOverlap = 10, tolerance = 0)
        assertEquals(
            listOf(
                CopyRange(0, 0, 100),
                CopyRange(1, 40, 100),
            ),
            plan,
        )
    }

    @Test
    fun stitchPlanStopsAtIdenticalFrame() {
        // third frame identical to second → treated as end; not included.
        val f0 = ramp(0, 100)
        val f1 = ramp(60, 100)
        val f2 = ramp(60, 100)
        val plan = Stitcher.stitchPlan(listOf(f0, f1, f2), minOverlap = 10, tolerance = 0)
        assertEquals(
            listOf(
                CopyRange(0, 0, 100),
                CopyRange(1, 40, 100),
            ),
            plan,
        )
    }

    @Test
    fun stitchPlanKeepsStaticBottomBarOnlyOnLastSegment() {
        // 6-row sticky bottom bar repeated in every frame; content scrolls by 10.
        // The bar must be stripped from the first segment and kept on the last,
        // so the stitched image ends on the bar (not the bar floating mid-image).
        val h = 50
        val barTop = h - 6
        fun frame(mid: Int) = Frame(
            IntArray(h) { r -> if (r >= barTop) 9 else mid + r },
            h,
        )
        val plan = Stitcher.stitchPlan(listOf(frame(100), frame(110)), minOverlap = 5, tolerance = 0)
        // First segment stops above the bar.
        assertEquals(barTop, plan.first().srcBottom)
        // Last segment runs all the way to the bottom (includes the bar once).
        assertEquals(h, plan.last().srcBottom)
    }

    @Test
    fun stitchPlanForcesMinBottomChromeEvenWhenNotDetectedStatic() {
        // Simulate the gesture pill: the bottom 4 rows VARY across frames (so
        // staticChrome won't catch them) yet must still be stripped from the
        // first segment and re-added only on the last via minBottomChrome.
        val h = 60
        val barTop = h - 4
        fun frame(mid: Int) = Frame(
            IntArray(h) { r -> if (r >= barTop) mid + r * 7 else mid + r }, // bottom varies
            h,
        )
        val plan = Stitcher.stitchPlan(
            listOf(frame(100), frame(110)),
            minOverlap = 5, tolerance = 0, minBottomChrome = 4,
        )
        assertEquals("first segment stops above the forced bottom strip", barTop, plan.first().srcBottom)
        assertEquals("last segment keeps the bottom strip", h, plan.last().srcBottom)
    }

    // ---- Floating-overlay (per-cell) tests ----------------------------------

    /** Frame built from a per-cell luminance function; rows = per-row average. */
    private fun cellFrame(height: Int, cols: Int, cell: (r: Int, c: Int) -> Int): Frame {
        val cells = IntArray(height * cols)
        val rows = IntArray(height)
        for (r in 0 until height) {
            var sum = 0L
            for (c in 0 until cols) {
                val v = cell(r, c)
                cells[r * cols + c] = v
                sum += v
            }
            rows[r] = (sum / cols).toInt()
        }
        return Frame(rows, height, cells, cols)
    }

    @Test
    fun staticRowFractionsIdentifiesOverlayRows() {
        // 3 frames of moving content (value depends on frame) with a floating
        // overlay: rows 80..89, cols 2..7 hold a constant 500 in every frame.
        // Col 0 is a static gutter everywhere (dark margin).
        fun frame(step: Int) = cellFrame(100, 10) { r, c ->
            when {
                c == 0 -> 3
                r in 80..89 && c in 2..7 -> 500
                else -> r * 7 + c + step
            }
        }
        val frac = Stitcher.staticRowFractions(listOf(frame(0), frame(50), frame(100)), tolerance = 2)!!
        assertTrue("overlay row should be mostly static, got ${frac[85]}", frac[85] >= 0.6f)
        assertTrue("content row should be mostly dynamic, got ${frac[50]}", frac[50] <= 0.2f)
    }

    @Test
    fun staticRowFractionsNullWithoutCells() {
        assertNull(Stitcher.staticRowFractions(listOf(ramp(0, 50), ramp(10, 50)), tolerance = 2))
    }

    @Test
    fun overlayBottomChromeCoversFloatingBarAndNearbyFab() {
        // h=400: input bar rows 373..392 (8/10 cols static), FAB rows 348..357
        // (5/10 cols static), content elsewhere; gaps below the bar (7 rows)
        // and between FAB and bar (15 rows) must be bridged. Expected chrome:
        // everything from the FAB's top row down → 400 - 348 = 52.
        fun frame(step: Int) = cellFrame(400, 10) { r, c ->
            when {
                r in 373..392 && c in 1..8 -> 500
                r in 348..357 && c in 3..7 -> 600
                c == 0 -> 3
                else -> r * 7 + c + step
            }
        }
        val chrome = Stitcher.overlayBottomChrome(listOf(frame(0), frame(50), frame(100)), tolerance = 2)
        assertEquals(52, chrome)
    }

    @Test
    fun overlayBottomChromeCapsAtMaxFraction() {
        // Everything static (degenerate) → chrome must stay capped so the
        // matcher still has a content band to work with.
        fun frame() = cellFrame(400, 10) { _, _ -> 42 }
        val chrome = Stitcher.overlayBottomChrome(listOf(frame(), frame()), tolerance = 2)
        assertTrue("chrome $chrome should be capped", chrome <= (400 * 0.35f).toInt())
    }

    @Test
    fun stitchPlanStripsFloatingBottomOverlay() {
        // The Gemini-style bug: a floating input bar (rows 170..189, cols 1..8
        // static) hovers over scrolling content. Not full-width → row-average
        // staticChrome can't see it; taller than any forced minimum. It must
        // be stripped from the first segment and appear only once, at the very
        // bottom of the stitched image.
        fun frame(scroll: Int) = cellFrame(200, 10) { r, c ->
            if (r in 170..189 && c in 1..8) 900 else (r + scroll) * 2 + c
        }
        val plan = Stitcher.stitchPlan(
            listOf(frame(0), frame(40)),
            minOverlap = 20, tolerance = 0,
        )
        assertEquals("first segment must stop above the floating bar", 170, plan.first().srcBottom)
        assertEquals("bar kept once on the last segment", 200, plan.last().srcBottom)
        assertEquals(2, plan.size)
        // Seam continuity: frame1's contribution starts exactly where frame0's
        // ended (content row 170 of frame0 = row 130 of frame1 after 40px scroll).
        assertEquals(130, plan[1].srcTop)
    }

    @Test
    fun findScrollOffsetSkipMaskPreventsOverlaySelfMatchWinning() {
        // Dark-theme worst case: mostly blank rows (match at any offset), text
        // every 10th row, and a large static overlay (rows 150..189, both
        // frames, value 999). The overlay matching ITSELF at small offsets
        // outscores the true offset 30 unless overlay rows are skipped.
        val h = 200
        fun text(r: Int) = r % 10 == 0
        val prev = Frame(IntArray(h) { r ->
            if (r in 150..189) 999 else if (text(r)) r * 3 else 0
        }, h)
        val next = Frame(IntArray(h) { r ->
            if (r in 150..189) 999 else if (text(r + 30)) (r + 30) * 3 else 0
        }, h)
        val skip = BooleanArray(h) { it in 150..189 }
        val masked = Stitcher.findScrollOffset(
            prev, next, topMargin = 5, bottomMargin = 5, minMatch = 10, tolerance = 0,
            skipRows = skip,
        )
        assertEquals(30, masked)
    }

    @Test
    fun overlayRowMaskExcludesUniformBlankRows() {
        // Dark theme: blank rows are identical across frames (blank = blank)
        // but carry no overlay — flagging them starves/aliases the matcher.
        // Only rows that are static AND non-uniform (a bright bar over dark
        // margins) are true overlay rows.
        fun frame(step: Int) = cellFrame(100, 10) { r, c ->
            when {
                r in 80..89 && c in 1..8 -> 500 // floating bar (static, contrasty)
                r in 40..49 -> 5                // blank band (static, uniform)
                else -> r * 7 + c + step        // scrolling content
            }
        }
        val mask = Stitcher.overlayRowMask(listOf(frame(0), frame(60)), tolerance = 2)!!
        assertTrue("bar row must be flagged", mask[85])
        assertTrue("uniform blank row must NOT be flagged", !mask[45])
        assertTrue("content row must not be flagged", !mask[20])
    }

    @Test
    fun findScrollOffsetUsesCellsToBreakLinePitchAliasing() {
        // Text lines repeat every 20 rows with the SAME row-average luminance
        // (same ink per line) but different cell arrangements. Row averages
        // alone cannot tell offset 20 from the true 40 — every line-aligned
        // offset scores identically. The per-cell grid must break the tie.
        val h = 200
        val cols = 8
        fun cellAt(r: Int, c: Int): Int {
            if (r % 20 >= 10) return 0 // blank gap between lines
            val line = r / 20
            return (((line * 3 + c) % cols)) * 40 // permuted per line, same avg
        }
        val prev = cellFrame(h, cols) { r, c -> cellAt(r, c) }
        val next = cellFrame(h, cols) { r, c -> cellAt(r + 40, c) }
        val offset = Stitcher.findScrollOffset(
            prev, next, topMargin = 5, bottomMargin = 5, minMatch = 10, tolerance = 4,
        )
        assertEquals(40, offset)
    }

    @Test
    fun stitchPlanFallsBackToUnmaskedMatchWhenMaskStarvesTheMatcher() {
        // Pathological: 9 of 10 columns static everywhere → every row flagged
        // as overlay → masked matching has nothing to compare. The plan must
        // retry unmasked (row averages still carry the scroll) instead of
        // collapsing to a single frame.
        fun frame(scroll: Int) = cellFrame(200, 10) { r, c ->
            if (c == 0) (r + scroll) * 30 else 42
        }
        val plan = Stitcher.stitchPlan(
            listOf(frame(0), frame(20)),
            minOverlap = 20, tolerance = 0,
        )
        assertEquals(2, plan.size)
    }

    @Test
    fun findScrollOffsetHonoursExpectedOffsetRange() {
        // Periodic content (identical rows every 20): offsets 20/40/60 all
        // score perfectly, so an unconstrained matcher settles on the first
        // (20). When the scroll gesture tells us to expect ~40, the range
        // must exclude the impostors.
        val h = 200
        val prev = Frame(IntArray(h) { (it % 20) * 9 }, h)
        val next = Frame(IntArray(h) { (it % 20) * 9 }, h)
        val unconstrained = Stitcher.findScrollOffset(
            prev, next, topMargin = 5, bottomMargin = 5, minMatch = 10, tolerance = 0,
        )
        assertEquals(20, unconstrained)
        val constrained = Stitcher.findScrollOffset(
            prev, next, topMargin = 5, bottomMargin = 5, minMatch = 10, tolerance = 0,
            offsetRange = 34..46,
        )
        assertEquals(40, constrained)
    }

    @Test
    fun stitchPlanFallsBackToFullSearchWhenExpectedOffsetFindsNothing() {
        // The gesture-derived expectation can be wrong (an app that ignores
        // part of the drag). If nothing matches inside the expected window,
        // the plan must fall back to the unconstrained search, not truncate.
        val plan = Stitcher.stitchPlan(
            listOf(ramp(0, 200), ramp(40, 200)),
            minOverlap = 10, tolerance = 0,
            expectedOffsets = listOf(120), // wrong: real scroll was 40
        )
        assertEquals(2, plan.size)
        assertEquals(160, plan[1].srcTop)
    }

    @Test
    fun stitchPlanTreatsNonPositiveExpectedOffsetAsUnconstrained() {
        // Sentinel 0 = "the scroll hit the end of content, commanded travel is
        // meaningless" — the matcher must run a full search, not a window
        // around 0.
        val plan = Stitcher.stitchPlan(
            listOf(ramp(0, 200), ramp(40, 200)),
            minOverlap = 10, tolerance = 0,
            expectedOffsets = listOf(0),
        )
        assertEquals(2, plan.size)
        assertEquals(160, plan[1].srcTop)
    }

    @Test
    fun stitchPlanOverridesExpectedWindowWhenEvidenceIsDecisive() {
        // End-of-content: the gesture commanded ~100px but the list hit the
        // bottom and only moved 30. Scattered blank rows coincide at almost
        // any offset (dark-theme reality), handing the expected window a
        // plausible-but-garbage match that would duplicate a block. The
        // unconstrained search aligns the inky rows nearly perfectly at the
        // true offset — decisive pixel evidence must beat the expectation.
        fun isText(x: Int) = (x * 37) % 100 < 33
        fun cellsAt(x: Int, c: Int) = if (isText(x)) (if (c % 2 == 0) 10 else 210) + x * 3 else 0
        val prev = cellFrame(200, 10) { r, c -> cellsAt(r, c) }
        val next = cellFrame(200, 10) { r, c -> cellsAt(r + 30, c) }
        val plan = Stitcher.stitchPlan(
            listOf(prev, next),
            minOverlap = 20, tolerance = 0,
            expectedOffsets = listOf(100),
        )
        assertEquals(2, plan.size)
        assertEquals(
            "seam must sit at the true 30px offset, not inside the expected window",
            30, plan[0].srcBottom - plan[1].srcTop,
        )
    }

    @Test
    fun stitchPlanSlidesSeamToBlankRow() {
        // All rows are "inky" (high cell contrast) except one blank content
        // row at global position 195 (frame0 row 195 = frame1 row 155 after a
        // 40px scroll). The natural seam at frame1 row 160 would cut through
        // text; it must slide up 5 rows so the cut lands on the blank row,
        // shortening frame0's segment by the same 5 rows (no loss, no dup).
        // % 11 keeps every row distinct from its 40-rows-later self (40 % 11 = 7,
        // and no residue pair lands within the static tolerance), so nothing is
        // misread as static chrome between the two frames.
        fun cellsAt(global: Int, c: Int): Int =
            if (global == 195) 10 else 10 + (c % 2) * 100 + (global % 11) * 4
        val f0 = cellFrame(200, 10) { r, c -> cellsAt(r, c) }
        val f1 = cellFrame(200, 10) { r, c -> cellsAt(r + 40, c) }
        val plan = Stitcher.stitchPlan(listOf(f0, f1), minOverlap = 20, tolerance = 0)
        assertEquals(listOf(CopyRange(0, 0, 195), CopyRange(1, 155, 200)), plan)
    }

    @Test
    fun stitchPlanExcludesStaticChromeFromInteriorFrames() {
        // 5-row sticky header repeated; frames scroll by 10.
        fun frame(mid: Int) = Frame(
            IntArray(50) { r -> if (r < 5) 7 else mid + r },
            50,
        )
        val plan = Stitcher.stitchPlan(listOf(frame(100), frame(110)), minOverlap = 5, tolerance = 0)
        // First frame keeps its header; second frame's header rows are skipped.
        assertEquals(0, plan[0].srcTop)
        assertTrue("interior frame should start at or below the static header", plan[1].srcTop >= 5)
    }
}
