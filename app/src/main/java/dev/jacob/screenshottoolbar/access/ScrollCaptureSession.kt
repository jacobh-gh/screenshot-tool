package dev.jacob.screenshottoolbar.access

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.graphics.applyCanvas
import dev.jacob.screenshottoolbar.crop.CopyRange
import dev.jacob.screenshottoolbar.crop.Frame
import dev.jacob.screenshottoolbar.crop.Stitcher
import java.util.concurrent.Executors

/**
 * Incremental "capture more": each [captureMore] call scrolls the foreground
 * app a partial step and captures one more frame, accumulating them. The user
 * controls length by tapping "Capture more" again (or not). [finalizeAndSave]
 * stitches everything captured so far into one tall PNG in Pictures/Screenshots
 * (re-triggering the normal popup for crop/share).
 *
 * Frames are captured with our UI hidden, so nothing of ours pollutes the
 * stitch. Overlap detection ignores sticky headers/bars via a content-band
 * match (see Stitcher.findScrollOffset).
 */
class ScrollCaptureSession(private val service: AccessibilityService) {

    companion object {
        private const val TAG = "ScrollCapture"
        private const val SCROLL_FRACTION = 0.55f   // partial scroll → ~45% overlap
        private const val SETTLE_MS = 550L          // wait for scroll to render
        private const val OVERLAY_CLEAR_MS = 250L   // let our just-dismissed overlay disappear
        private const val ROW_TOLERANCE = 6
        private const val TOP_MARGIN_FRAC = 0.10f    // ignore likely status/sticky-header band
        private const val BOTTOM_MARGIN_FRAC = 0.08f // ignore likely nav/bottom-bar band
        private const val MIN_MATCH_ROWS = 80
    }

    private val handler = Handler(Looper.getMainLooper())
    private val captureExec = Executors.newSingleThreadExecutor()
    private val bitmaps = mutableListOf<Bitmap>()
    private val frames = mutableListOf<Frame>()
    private var lastSavedUri: Uri? = null

    /**
     * Capture the current screen as the first frame (no scroll). Delayed so the
     * caller's just-dismissed overlay (removeView is async) is gone first and
     * doesn't get baked into the frame.
     */
    fun captureFirst(onResult: (frameCount: Int) -> Unit) {
        handler.postDelayed({ capture { onResult(bitmaps.size) } }, OVERLAY_CLEAR_MS)
    }

    /** Scroll one partial step, then capture another frame. */
    fun captureMore(onResult: (frameCount: Int, advanced: Boolean) -> Unit) {
        if (!scrollForward()) {
            onResult(bitmaps.size, false)
            return
        }
        handler.postDelayed({
            capture {
                val advanced = if (frames.size >= 2) {
                    offsetBetween(frames[frames.size - 2], frames.last()) != null
                } else true
                onResult(bitmaps.size, advanced)
            }
        }, SETTLE_MS)
    }

    private fun capture(done: () -> Unit) {
        service.takeScreenshot(
            Display.DEFAULT_DISPLAY,
            captureExec,
            object : AccessibilityService.TakeScreenshotCallback {
                override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                    val wrapped = Bitmap.wrapHardwareBuffer(result.hardwareBuffer, result.colorSpace)
                    val bmp = wrapped?.copy(Bitmap.Config.ARGB_8888, false)
                    wrapped?.recycle()
                    result.hardwareBuffer.close()
                    if (bmp != null) handler.post {
                        bitmaps += bmp
                        frames += bmp.toFrame()
                        done()
                    } else handler.post(done)
                }

                override fun onFailure(errorCode: Int) {
                    Log.w(TAG, "takeScreenshot failed code=$errorCode")
                    handler.post(done)
                }
            },
        )
    }

    private fun offsetBetween(prev: Frame, next: Frame): Int? = Stitcher.findScrollOffset(
        prev, next,
        topMargin = (prev.height * TOP_MARGIN_FRAC).toInt(),
        bottomMargin = (prev.height * BOTTOM_MARGIN_FRAC).toInt(),
        minMatch = MIN_MATCH_ROWS,
        tolerance = ROW_TOLERANCE,
    )

    private fun scrollForward(): Boolean {
        val node = service.windows
            .asSequence()
            .mapNotNull { it.root }
            .filter { it.packageName != service.packageName && it.packageName != "com.android.systemui" }
            .mapNotNull { findScrollable(it) }
            .firstOrNull()
        val bounds = node?.let { Rect().also { r -> it.getBoundsInScreen(r) } }
        if (bounds == null || bounds.isEmpty) return false
        val x = bounds.exactCenterX()
        val from = bounds.bottom - bounds.height() * 0.15f
        val to = (from - bounds.height() * SCROLL_FRACTION).coerceAtLeast(bounds.top + 1f)
        val path = Path().apply { moveTo(x, from); lineTo(x, to) }
        return service.dispatchGesture(
            GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, 300))
                .build(),
            null, null,
        )
    }

    private fun findScrollable(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isScrollable) return node
        for (i in 0 until node.childCount) {
            node.getChild(i)?.let { findScrollable(it)?.let { f -> return f } }
        }
        return null
    }

    /** Free captured frames when the session ends (a new screenshot starts a
     *  fresh one). Does NOT delete the saved stitched file — that's a finished
     *  result the user keeps. */
    fun recycle() {
        bitmaps.forEach { it.recycle() }
        bitmaps.clear()
        frames.clear()
    }

    /**
     * Stitch all captured frames and save to Pictures/Screenshots, deleting
     * the file saved by the previous call so the session leaves exactly one
     * growing image. Returns the new Uri (or null).
     */
    fun saveStitchedReplacing(): Uri? {
        if (bitmaps.isEmpty()) return null
        val plan = stitchPlanForCaptured()
        val uri = runCatching { saveStitched(plan) }.getOrElse {
            Log.e(TAG, "stitch/save failed", it); null
        }
        // Remove the previous stitched file (the new one supersedes it).
        lastSavedUri?.let { old -> runCatching { service.contentResolver.delete(old, null, null) } }
        lastSavedUri = uri
        return uri
    }

    private fun stitchPlanForCaptured(): List<CopyRange> {
        // Single frame: passthrough.
        if (bitmaps.size == 1) return listOf(CopyRange(0, 0, bitmaps[0].height))
        // Strip sticky chrome so it appears once: the static top band only on
        // the first frame, the static bottom band only on the last.
        val (topChrome, bottomChrome) = Stitcher.staticChrome(frames)
        val h = frames[0].height
        val plan = mutableListOf(CopyRange(0, 0, h - bottomChrome))
        for (i in 1 until frames.size) {
            val offset = offsetBetween(frames[i - 1], frames[i]) ?: continue
            // New rows revealed below the overlap; never re-emit the static top.
            val newTop = (frames[i].height - offset).coerceAtLeast(topChrome)
            // Keep the bottom chrome only on the final frame.
            val bottom = if (i == frames.size - 1) frames[i].height else frames[i].height - bottomChrome
            if (newTop < bottom) plan += CopyRange(i, newTop, bottom)
        }
        return plan
    }

    private fun saveStitched(plan: List<CopyRange>): Uri? {
        val width = bitmaps.first().width
        val totalHeight = plan.sumOf { it.srcBottom - it.srcTop }
        val out = Bitmap.createBitmap(width, totalHeight, Bitmap.Config.ARGB_8888)
        out.applyCanvas {
            var y = 0
            plan.forEach { range ->
                val h = range.srcBottom - range.srcTop
                drawBitmap(
                    bitmaps[range.frameIndex],
                    Rect(0, range.srcTop, width, range.srcBottom),
                    Rect(0, y, width, y + h),
                    null,
                )
                y += h
            }
        }
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "Screenshot_long_${System.currentTimeMillis()}.png")
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Screenshots")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val resolver = service.contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        resolver.openOutputStream(uri)?.use { out.compress(Bitmap.CompressFormat.PNG, 100, it) }
        out.recycle()
        values.clear()
        values.put(MediaStore.Images.Media.IS_PENDING, 0)
        resolver.update(uri, values, null, null)
        return uri
    }
}

/** Reduce a bitmap to one luminance value per row (sampled across the width). */
private fun Bitmap.toFrame(): Frame {
    val step = (width / 16).coerceAtLeast(1)
    val rows = IntArray(height)
    for (y in 0 until height) {
        var sum = 0L
        var n = 0
        var x = 0
        while (x < width) {
            val p = getPixel(x, y)
            sum += (((p shr 16) and 0xFF) * 30 + ((p shr 8) and 0xFF) * 59 + (p and 0xFF) * 11) / 100
            n++
            x += step
        }
        rows[y] = (sum / n).toInt()
    }
    return Frame(rows, height)
}
