package dev.jacob.screenshottoolbar.crop

import kotlin.math.abs

/**
 * One captured frame reduced to a per-row luminance signature. Decoupled from
 * Bitmap so the stitching logic is pure and unit-testable; the session code
 * builds a Frame by hashing each row of the captured bitmap.
 */
data class Frame(val rows: IntArray, val height: Int) {
    override fun equals(other: Any?) =
        other is Frame && height == other.height && rows.contentEquals(other.rows)

    override fun hashCode() = 31 * height + rows.contentHashCode()
}

/** A contiguous row range of one frame to copy into the stitched output. */
data class CopyRange(val frameIndex: Int, val srcTop: Int, val srcBottom: Int)

object Stitcher {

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
    ): Int? {
        val bandTop = topMargin
        val bandBottom = prev.height - bottomMargin
        if (bandBottom - bandTop < minMatch) return null
        var best: Int? = null
        var bestMatches = minMatch - 1
        // offset > 0 (must scroll); cap so the band still fits within next.
        for (offset in 1..(prev.height - 1)) {
            var matches = 0
            for (r in bandTop until bandBottom) {
                val nr = r - offset
                if (nr < topMargin || nr >= next.height - bottomMargin) continue
                if (abs(prev.rows[r] - next.rows[nr]) <= tolerance) matches++
            }
            if (matches > bestMatches) {
                bestMatches = matches
                best = offset
            }
        }
        return best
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
     * Rows at the top and bottom that are identical across every frame —
     * sticky headers / bottom bars that should appear once, not repeated in
     * every stitched segment. Returns (topCount, bottomCount).
     */
    fun staticChrome(frames: List<Frame>): Pair<Int, Int> {
        if (frames.size < 2) return 0 to 0
        val h = frames.first().height
        var top = 0
        while (top < h && frames.all { it.rows[top] == frames.first().rows[top] }) top++
        var bottom = 0
        while (bottom < h - top &&
            frames.all { it.rows[h - 1 - bottom] == frames.first().rows[h - 1 - bottom] }
        ) bottom++
        return top to bottom
    }

    /**
     * Plan of which row ranges of which frames compose the tall stitched
     * image. Stops at the first frame that doesn't advance (end of content).
     * The first frame is kept whole (including any static chrome); interior
     * frames contribute only their newly-revealed rows below the overlap, and
     * skip the static top chrome so it isn't repeated.
     */
    fun stitchPlan(frames: List<Frame>, minOverlap: Int, tolerance: Int): List<CopyRange> {
        if (frames.isEmpty()) return emptyList()
        val (topChrome, bottomChrome) = staticChrome(frames)
        // Match overlap on the scrolling content region only — a sticky header
        // or bottom bar never matches the scrolled content and would otherwise
        // hide the real overlap.
        fun content(f: Frame): Frame {
            val from = topChrome
            val to = f.height - bottomChrome
            return Frame(f.rows.copyOfRange(from, to), to - from)
        }

        val plan = mutableListOf(CopyRange(0, 0, frames[0].height))
        var prevContent = content(frames[0])
        for (i in 1 until frames.size) {
            val nextContent = content(frames[i])
            val offset = findOverlap(prevContent, nextContent, minOverlap, tolerance) ?: break
            // Rows of `next` (full coords) newly revealed below the overlap.
            val overlapRows = prevContent.height - offset
            val newTop = topChrome + overlapRows
            if (newTop < frames[i].height - bottomChrome) {
                plan += CopyRange(i, newTop, frames[i].height - bottomChrome)
            }
            prevContent = nextContent
        }
        return plan
    }
}
