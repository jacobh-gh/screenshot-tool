package dev.jacob.screenshottoolbar.crop

import kotlin.math.abs

/**
 * One captured frame reduced to a per-row luminance signature. Decoupled from
 * Bitmap so the stitching logic is pure and unit-testable; the session code
 * builds a Frame by hashing each row of the captured bitmap.
 */
data class Frame(
    val rows: IntArray,
    val height: Int,
    /** Optional per-cell luminance grid (row-major, [cols] samples per row).
     *  Preserves the horizontal detail that [rows] averages away, so screen-
     *  fixed floating overlays (FABs, input bars) can be told apart from
     *  scrolling content. Null for legacy/row-only frames. */
    val cells: IntArray? = null,
    val cols: Int = 0,
) {
    override fun equals(other: Any?) =
        other is Frame && height == other.height && rows.contentEquals(other.rows) &&
            cols == other.cols && (cells?.contentEquals(other.cells ?: IntArray(0)) ?: (other.cells == null))

    override fun hashCode() = (31 * height + rows.contentHashCode()) * 31 + (cells?.contentHashCode() ?: 0)
}

/** A contiguous row range of one frame to copy into the stitched output. */
data class CopyRange(val frameIndex: Int, val srcTop: Int, val srcBottom: Int)

object Stitcher {

    /** Fraction of frame height ignored at each edge of the content region when
     *  matching, so anti-aliased edge rows / gesture-pill fringe don't perturb
     *  the chosen offset. ~1.5% — small enough not to starve the match. */
    const val EDGE_MARGIN_FRAC = 0.015f

    /**
     * Vertical offset within [prev] where [next]'s top row aligns — i.e. how
     * far the content scrolled between frames. Returns null when there's no
     * credible forward match (content unchanged, or scrolled past all overlap
     * = end of content).
     *
     * @param minOverlap minimum number of matching rows required to trust a match.
     * @param tolerance per-row luminance difference still considered "equal".
     */
    fun findOverlap(prev: Frame, next: Frame, minOverlap: Int, tolerance: Int): Int? {
        // Among all offsets > 0 whose every overlapping row is within tolerance,
        // pick the one with the lowest total error (the true scroll distance).
        // offset > 0 means identical frames (no scroll) report null.
        var best: Int? = null
        var bestAvgError = Double.MAX_VALUE
        for (offset in 1..(prev.height - minOverlap)) {
            val overlapRows = minOf(prev.height - offset, next.height)
            if (overlapRows < minOverlap) continue
            val error = rowError(prev, offset, next, 0, overlapRows, tolerance) ?: continue
            // Average error so a short bottom overlap can't win on raw sum alone.
            val avg = error.toDouble() / overlapRows
            if (avg < bestAvgError) {
                bestAvgError = avg
                best = offset
            }
        }
        return best
    }

    /**
     * Scroll offset between two real frames, robust to sticky headers/bars:
     * matches a content band of [prev] (excluding [topMargin]/[bottomMargin])
     * against [next] at each candidate offset, scoring by how many band rows
     * align within tolerance. Returns the offset with the most matches (>=
     * [minMatch]), or null if nothing aligns better than the no-scroll case.
     */
    fun findScrollOffset(
        prev: Frame,
        next: Frame,
        topMargin: Int,
        bottomMargin: Int,
        minMatch: Int,
        tolerance: Int,
        skipRows: BooleanArray? = null,
        offsetRange: IntRange? = null,
    ): Int? {
        val bandTop = topMargin
        val bandBottom = prev.height - bottomMargin
        if (bandBottom - bandTop < minMatch) return null
        var best: Int? = null
        var bestScore = -1.0
        var bestAvgError = Double.MAX_VALUE
        // Per-offset row scores kept for the cell-verification pass below.
        val scores = DoubleArray(prev.height) { -1.0 }
        val avgErrors = DoubleArray(prev.height) { Double.MAX_VALUE }
        // offset > 0 (must scroll); cap so the band still fits within next.
        // A caller-supplied range (from the controlled scroll gesture's known
        // travel) narrows the search so structurally-similar content far from
        // the true offset can't compete at all.
        val lo = (offsetRange?.first ?: 1).coerceAtLeast(1)
        val hi = (offsetRange?.last ?: (prev.height - 1)).coerceAtMost(prev.height - 1)
        for (offset in lo..hi) {
            var matches = 0
            var compared = 0
            var errorSum = 0L
            for (r in bandTop until bandBottom) {
                val nr = r - offset
                if (nr < topMargin || nr >= next.height - bottomMargin) continue
                // Rows flagged as overlay-static match THEMSELVES at every
                // offset (they don't scroll), so counting them rewards wrong
                // offsets; comparing them against content rows penalises the
                // right one. Either way they carry no scroll signal — skip.
                if (skipRows != null && (skipRows[r] || skipRows[nr])) continue
                compared++
                val d = abs(prev.rows[r] - next.rows[nr])
                if (d <= tolerance) {
                    matches++
                    errorSum += d
                }
            }
            if (matches < minMatch || compared == 0) continue
            // Score by the FRACTION of compared rows that match, not the raw
            // count: a small offset compares more rows and would otherwise win
            // on count alone, biasing toward too-short scrolls (duplicated
            // strips at the seam). Break near-ties by lowest average per-row
            // error so the alignment lands on the true offset, not one a few
            // rows off that happens to clear tolerance.
            val score = matches.toDouble() / compared
            val avgError = errorSum.toDouble() / matches
            scores[offset] = score
            avgErrors[offset] = avgError
            val betterScore = score > bestScore + 0.01
            val tieBetterError = score > bestScore - 0.01 && avgError < bestAvgError
            if (betterScore || tieBetterError) {
                bestScore = score
                bestAvgError = avgError
                best = offset
            }
        }
        val rowChoice = best ?: return null
        if (prev.cells == null || next.cells == null || prev.cols != next.cols || prev.cols <= 0) {
            return rowChoice
        }
        // Cell verification: row averages alias — two different text lines
        // often share the same average within tolerance, letting an offset
        // one line-pitch off tie or beat the true one (the classic "band of
        // rows missing at the seam" bug). Re-rank every near-tie candidate by
        // per-cell agreement, which such impostors essentially never win.
        val candidates = (1 until prev.height)
            .filter { scores[it] >= bestScore - CELL_CANDIDATE_WINDOW }
            .sortedByDescending { scores[it] }
            .take(MAX_CELL_CANDIDATES)
        var cellBest = rowChoice
        var cellBestScore = -1.0
        var cellBestErr = Double.MAX_VALUE
        for (offset in candidates) {
            val f = cellMatchFraction(prev, next, offset, topMargin, bottomMargin, tolerance, skipRows)
            if (f < 0) continue
            if (f > cellBestScore + 1e-9 ||
                (f > cellBestScore - 1e-9 && avgErrors[offset] < cellBestErr)
            ) {
                cellBestScore = f
                cellBestErr = avgErrors[offset]
                cellBest = offset
            }
        }
        return cellBest
    }

    /** Fraction of compared cells agreeing within [tolerance] at [offset],
     *  or -1 when nothing can be compared. */
    private fun cellMatchFraction(
        prev: Frame,
        next: Frame,
        offset: Int,
        topMargin: Int,
        bottomMargin: Int,
        tolerance: Int,
        skipRows: BooleanArray?,
    ): Double {
        val cols = prev.cols
        val pc = prev.cells!!
        val nc = next.cells!!
        var matched = 0L
        var compared = 0L
        for (r in topMargin until prev.height - bottomMargin) {
            val nr = r - offset
            if (nr < topMargin || nr >= next.height - bottomMargin) continue
            if (skipRows != null && (skipRows[r] || skipRows[nr])) continue
            val pb = r * cols
            val nb = nr * cols
            for (c in 0 until cols) {
                compared++
                if (abs(pc[pb + c] - nc[nb + c]) <= tolerance) matched++
            }
        }
        return if (compared == 0L) -1.0 else matched.toDouble() / compared
    }

    /** A row is overlay-suspect when at least this fraction of its cells is
     *  static across all frames. Low enough to catch a FAB row (small static
     *  disc + static gutters over changing text), high enough that ordinary
     *  text rows (only the gutters static) stay below it. */
    const val OVERLAY_ROW_STATIC_FRAC = 0.4f

    /** Non-overlay rows tolerated between overlay bands when growing the
     *  bottom-chrome region upward (the content gap between an input bar and
     *  the FAB hovering above it). Fraction of frame height. */
    const val OVERLAY_MAX_GAP_FRAC = 0.05f

    /** Hard cap on overlay-derived bottom chrome, so blank-heavy dark themes
     *  (whose empty rows look static) can never starve the matcher of a
     *  content band. Stripping content rows is safe — the next frame's
     *  overlap re-reveals them — but only while a band remains to match on. */
    const val OVERLAY_MAX_CHROME_FRAC = 0.35f

    /** Minimum luminance span (max−min cell) for a static row to count as an
     *  overlay. A floating bar/FAB has contrast against its surroundings; a
     *  blank row is static too (blank = blank in every frame) but uniform,
     *  and must stay available to the matcher — excluding blank rows leaves
     *  scoring to sparse text rows, whose averages alias at line pitch. */
    const val UNIFORM_ROW_SPAN = 24

    /** Row-average scores within this margin of the best are re-ranked by
     *  per-cell agreement. Wide on purpose: row averages alias (different
     *  text lines share the same average), cells almost never do. */
    const val CELL_CANDIDATE_WINDOW = 0.10
    private const val MAX_CELL_CANDIDATES = 96

    /** Slack around a gesture-derived expected offset: touch slop and app
     *  scroll quirks shave some pixels off the commanded travel. */
    const val EXPECTED_OFFSET_SLACK_FRAC = 0.15f
    private const val EXPECTED_OFFSET_SLACK_MIN = 24

    /** How far (fraction of frame height) a seam may slide upward to land on
     *  a low-ink row, hiding any residual ±1px alignment error inside blank
     *  space instead of cutting through glyphs. */
    const val SEAM_SHIFT_FRAC = 0.04f

    /** The unconstrained search overrides the expected-window match only when
     *  its informative-row quality beats it by this much — decisive evidence
     *  (a short end-of-content scroll: window quality ≈ garbage, full ≈ 1.0)
     *  but inert for periodic-content impostors, which tie the truth rather
     *  than beat it. */
    const val EVIDENCE_OVERRIDE_MARGIN = 0.25

    /** Per-row fraction of cells that stay static (within [tolerance]) across
     *  ALL frames — high for rows crossed by floating overlays. Null when any
     *  frame lacks cell data or the grids don't line up. */
    fun staticRowFractions(frames: List<Frame>, tolerance: Int): FloatArray? {
        if (frames.size < 2) return null
        val first = frames.first()
        val cells = first.cells ?: return null
        val cols = first.cols
        if (cols <= 0) return null
        if (frames.any { it.cells == null || it.cols != cols || it.height != first.height }) return null
        val out = FloatArray(first.height)
        for (r in 0 until first.height) {
            var static = 0
            for (c in 0 until cols) {
                val i = r * cols + c
                val v = cells[i]
                if (frames.all { abs(it.cells!![i] - v) <= tolerance }) static++
            }
            out[r] = static.toFloat() / cols
        }
        return out
    }

    /** Per-row overlay verdict: static across all frames (≥ the fraction
     *  threshold) AND non-uniform. Uniform static rows are blank background,
     *  not overlays, and must not be flagged (see [UNIFORM_ROW_SPAN]). */
    fun overlayRowMask(frames: List<Frame>, tolerance: Int): BooleanArray? {
        val frac = staticRowFractions(frames, tolerance) ?: return null
        val first = frames.first()
        val cells = first.cells ?: return null
        val cols = first.cols
        return BooleanArray(first.height) { r ->
            if (frac[r] < OVERLAY_ROW_STATIC_FRAC) return@BooleanArray false
            var mn = Int.MAX_VALUE
            var mx = Int.MIN_VALUE
            for (c in 0 until cols) {
                val v = cells[r * cols + c]
                if (v < mn) mn = v
                if (v > mx) mx = v
            }
            mx - mn >= UNIFORM_ROW_SPAN
        }
    }

    /** Rows to strip from the bottom of every frame but the last because a
     *  floating overlay (input bar / FAB cluster) hovers there. */
    fun overlayBottomChrome(frames: List<Frame>, tolerance: Int): Int =
        overlayBottomChrome(overlayRowMask(frames, tolerance), frames.firstOrNull()?.height ?: 0)

    private fun overlayBottomChrome(mask: BooleanArray?, height: Int): Int {
        if (mask == null || height <= 0) return 0
        val floor = height - (height * OVERLAY_MAX_CHROME_FRAC).toInt()
        val maxGap = (height * OVERLAY_MAX_GAP_FRAC).toInt()
        var chrome = 0
        var gap = 0
        // Grow upward from the bottom edge: overlay rows extend the chrome
        // (including any bridged gap beneath them); a long run of ordinary
        // content rows ends the region.
        for (r in height - 1 downTo floor) {
            if (mask[r]) {
                chrome = height - r
                gap = 0
            } else if (++gap > maxGap) {
                break
            }
        }
        return chrome
    }

    /** Fraction of agreeing cells at [offset], counted only over row pairs
     *  where BOTH rows are inky (span ≥ [UNIFORM_ROW_SPAN]). Blank rows match
     *  at any offset and inflate garbage matches; glyph rows only align at
     *  the true offset. Returns -1 when nothing informative overlaps. */
    private fun informativeQuality(
        prev: Frame,
        next: Frame,
        offset: Int,
        margin: Int,
        tolerance: Int,
        skipRows: BooleanArray?,
    ): Double {
        val cols = prev.cols
        val pc = prev.cells ?: return -1.0
        val nc = next.cells ?: return -1.0
        if (cols <= 0 || next.cols != cols) return -1.0
        var matched = 0L
        var compared = 0L
        for (r in margin until prev.height - margin) {
            val nr = r - offset
            if (nr < margin || nr >= next.height - margin) continue
            if (skipRows != null && (skipRows[r] || skipRows[nr])) continue
            if (rowSpan(prev, r) < UNIFORM_ROW_SPAN || rowSpan(next, nr) < UNIFORM_ROW_SPAN) continue
            val pb = r * cols
            val nb = nr * cols
            for (c in 0 until cols) {
                compared++
                if (abs(pc[pb + c] - nc[nb + c]) <= tolerance) matched++
            }
        }
        return if (compared == 0L) -1.0 else matched.toDouble() / compared
    }

    /** Luminance span (max−min) of a row's cells: ~0 for blank rows, large
     *  where glyphs or UI edges cross the row. */
    private fun rowSpan(frame: Frame, r: Int): Int {
        val cells = frame.cells ?: return Int.MAX_VALUE
        val cols = frame.cols
        var mn = Int.MAX_VALUE
        var mx = Int.MIN_VALUE
        for (c in 0 until cols) {
            val v = cells[r * cols + c]
            if (v < mn) mn = v
            if (v > mx) mx = v
        }
        return mx - mn
    }

    /** Sum of per-row abs differences, or null if any row exceeds tolerance. */
    private fun rowError(
        a: Frame, aStart: Int,
        b: Frame, bStart: Int,
        count: Int,
        tolerance: Int,
    ): Long? {
        var sum = 0L
        for (i in 0 until count) {
            val d = abs(a.rows[aStart + i] - b.rows[bStart + i])
            if (d > tolerance) return null
            sum += d
        }
        return sum
    }

    /**
     * Rows at the top and bottom that stay (within [tolerance]) the same across
     * every frame — sticky headers / bottom bars (and chat apps' emoji+input
     * strips) that should appear once, not repeated in every stitched segment.
     * Returns (topCount, bottomCount).
     *
     * Tolerance matters on real captures: a truly-static bar still jitters by a
     * luminance point or two between hardware-buffer copies, and exact equality
     * (tolerance 0) would cut the static run short at the first jittery row,
     * under-detecting the bar and letting it repeat in the stitch.
     */
    fun staticChrome(frames: List<Frame>, tolerance: Int = 0): Pair<Int, Int> {
        if (frames.size < 2) return 0 to 0
        val h = frames.first().height
        fun rowStatic(r: Int) = frames.all { abs(it.rows[r] - frames.first().rows[r]) <= tolerance }
        var top = 0
        while (top < h && rowStatic(top)) top++
        var bottom = 0
        while (bottom < h - top && rowStatic(h - 1 - bottom)) bottom++
        return top to bottom
    }

    /**
     * Plan of which row ranges of which frames compose the tall stitched
     * image. Stops at the first frame that doesn't advance (end of content).
     * Static chrome (sticky header / bottom bar) is emitted ONCE: the top
     * header is kept only on the first segment, and the bottom bar only on the
     * LAST segment (so the stitched image ends cleanly on the bar, instead of
     * the bar floating in the middle after the first frame). Interior frames
     * contribute only their newly-revealed rows below the overlap.
     */
    fun stitchPlan(
        frames: List<Frame>,
        minOverlap: Int,
        tolerance: Int,
        minTopChrome: Int = 0,
        minBottomChrome: Int = 0,
        expectedOffsets: List<Int>? = null,
    ): List<CopyRange> {
        if (frames.isEmpty()) return emptyList()
        // Static chrome must be NEARLY identical across frames (only capture
        // jitter), so use a much tighter tolerance than the overlap matcher —
        // otherwise a near-uniform dark background could be mistaken for static
        // and strip real content. A quarter of the overlap tolerance (min 2).
        val staticTol = (tolerance / 4).coerceAtLeast(2)
        val (detectedTop, detectedBottom) = staticChrome(frames, staticTol)
        // Per-cell view of the same frames (when available): rows crossed by
        // floating overlays — input bars, FABs — that row-average staticChrome
        // is blind to, because content changes beside/through them.
        val overlayMask = overlayRowMask(frames, staticTol)
        val overlayBottom = overlayBottomChrome(overlayMask, frames.first().height)
        // Force at least the caller's minimums. The bottom minimum covers the OS
        // gesture pill, whose few rows aren't detected as static because content
        // scrolling behind/around it changes those pixels frame-to-frame, so it
        // otherwise repeats down the stitch. These minimums must stay well below
        // the per-step scroll distance, or trimming them would drop content that
        // the next frame's overlap doesn't re-reveal.
        val topChrome = maxOf(detectedTop, minTopChrome)
        val bottomChrome = maxOf(detectedBottom, minBottomChrome, overlayBottom)
        // Match overlap on the scrolling content region only — a sticky header
        // or bottom bar never matches the scrolled content and would otherwise
        // hide the real overlap.
        fun content(f: Frame): Frame {
            val from = topChrome
            val to = f.height - bottomChrome
            val cells = f.cells?.copyOfRange(from * f.cols, to * f.cols)
            return Frame(f.rows.copyOfRange(from, to), to - from, cells, if (cells != null) f.cols else 0)
        }

        // First segment: keep the top header, but strip the bottom bar (it is
        // re-added once on the final segment below).
        // Small margins inside the content region for the matcher to ignore:
        // anti-aliased edge rows and residual pixels around the gesture pill
        // that vary frame-to-frame and would otherwise perturb the offset.
        val edgeMargin = (frames[0].height * EDGE_MARGIN_FRAC).toInt()

        // Overlay-suspect rows in CONTENT coordinates, for the matcher to skip
        // (mid-screen floating elements). Blank rows are deliberately NOT in
        // this mask — they must keep penalising wrong offsets. The mask is
        // non-null only when all frames share dimensions, so one serves every
        // pair.
        val skipRows = overlayMask?.let { m ->
            val contentHeight = frames[0].height - topChrome - bottomChrome
            BooleanArray(contentHeight) { m[it + topChrome] }
        }

        val plan = mutableListOf(CopyRange(0, 0, frames[0].height - bottomChrome))
        var prevContent = content(frames[0])
        for (i in 1 until frames.size) {
            val nextContent = content(frames[i])
            // Robust band match (tolerates outlier rows) on the content region,
            // ignoring the edge margins. findScrollOffset returns the offset in
            // CONTENT coordinates, same basis as findOverlap's result.
            fun match(skip: BooleanArray?, range: IntRange?) = findScrollOffset(
                prevContent, nextContent,
                topMargin = edgeMargin,
                bottomMargin = edgeMargin,
                minMatch = minOverlap,
                tolerance = tolerance,
                skipRows = skip,
                offsetRange = range,
            )
            // The offset survives chrome-stripping unchanged (both frames lose
            // the same rows), so the gesture-known travel maps 1:1 to content
            // coords. Cascade: expected window → full masked → full unmasked
            // (mask starvation on blank-heavy screens) → end of content.
            val range = expectedOffsets?.getOrNull(i - 1)?.takeIf { it > 0 }?.let { exp ->
                val slack = (exp * EXPECTED_OFFSET_SLACK_FRAC).toInt()
                    .coerceAtLeast(EXPECTED_OFFSET_SLACK_MIN)
                (exp - slack)..(exp + slack)
            }
            val windowed = if (range != null) match(skipRows, range) else null
            var offset = windowed
                ?: match(skipRows, null)
                ?: (if (skipRows != null) match(null, null) else null)
                ?: break
            if (windowed != null) {
                // The expectation can be wrong: the final step often hits the
                // end of content and travels far less than commanded (and
                // apps' SCROLL_FORWARD reporting is too unreliable to detect
                // that). A forced window match then aligns essentially no
                // glyphs, while the true short offset aligns nearly all —
                // measured on informative rows only, since blank rows match
                // anywhere and would mask the difference in dark themes.
                val full = match(skipRows, null)
                if (full != null && full != windowed) {
                    val qw = informativeQuality(
                        prevContent, nextContent, windowed, edgeMargin, tolerance, skipRows,
                    ).coerceAtLeast(0.0) // no informative overlap at all = damning
                    val qf = informativeQuality(
                        prevContent, nextContent, full, edgeMargin, tolerance, skipRows,
                    )
                    if (qf >= 0 && qf > qw + EVIDENCE_OVERRIDE_MARGIN) offset = full
                }
            }
            // Rows of `next` (full coords) newly revealed below the overlap.
            val overlapRows = prevContent.height - offset
            var cut = topChrome + overlapRows
            if (cut < frames[i].height - bottomChrome) {
                // Slide the seam up (within the overlap, both segments moved
                // in lockstep) to the lowest-ink row nearby, so any residual
                // sub-pixel misalignment falls on blank space, not glyphs.
                val prevLast = plan.last()
                if (frames[i].cells != null && frames[i].cols > 0) {
                    val maxShift = minOf(
                        (frames[i].height * SEAM_SHIFT_FRAC).toInt(),
                        cut - topChrome,
                        prevLast.srcBottom - prevLast.srcTop - 1,
                    )
                    var bestD = 0
                    var bestInk = Int.MAX_VALUE
                    for (d in 0..maxShift) {
                        val ink = rowSpan(frames[i], cut - d)
                        if (ink < bestInk) {
                            bestInk = ink
                            bestD = d
                        }
                    }
                    if (bestD > 0) {
                        plan[plan.size - 1] = prevLast.copy(srcBottom = prevLast.srcBottom - bestD)
                        cut -= bestD
                    }
                }
                plan += CopyRange(i, cut, frames[i].height - bottomChrome)
            }
            prevContent = nextContent
        }
        // Re-add the static bottom bar once, on the last segment, so the image
        // ends on it. The last segment is whichever frame contributed last
        // (the loop may have stopped early at end-of-content).
        if (bottomChrome > 0) {
            val last = plan.last()
            plan[plan.size - 1] = last.copy(srcBottom = frames[last.frameIndex].height)
        }
        return plan
    }
}
