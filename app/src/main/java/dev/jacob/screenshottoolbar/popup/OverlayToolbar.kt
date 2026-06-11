package dev.jacob.screenshottoolbar.popup

import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.Size
import android.view.Gravity
import android.view.WindowManager
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import dev.jacob.screenshottoolbar.access.ToolbarAccessibilityService
import dev.jacob.screenshottoolbar.crop.CropActivity

/**
 * Floating One-UI-style toolbar shown over whatever app is open.
 * Requires SYSTEM_ALERT_WINDOW; caller checks that. Falls back to the
 * notification popup if the window can't be added.
 */
class OverlayToolbar(private val context: Context) {

    /**
     * @param uri the screenshot to act on, or null when triggered by the
     *   accessibility service for a Private Space screenshot whose file isn't
     *   readable here — then only Capture more is offered (it captures fresh
     *   frames and saves the stitched result to this profile).
     */
    fun show(uri: Uri?, captureCount: Int = 1) {
        val wm = context.getSystemService(WindowManager::class.java)
        val density = context.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = GradientDrawable().apply {
                cornerRadius = dp(24).toFloat()
                setColor(0xEE202124.toInt())
            }
        }

        val handler = Handler(Looper.getMainLooper())
        var removed = false
        val dismiss = {
            if (!removed) {
                removed = true
                runCatching { wm.removeView(root) }
            }
        }

        if (uri != null) {
            root.addView(ImageView(context).apply {
                layoutParams = LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginEnd = dp(12) }
                scaleType = ImageView.ScaleType.CENTER_CROP
                runCatching {
                    setImageBitmap(context.contentResolver.loadThumbnail(uri, Size(256, 256), null))
                }
            })
        }

        if (captureCount > 1) {
            root.addView(TextView(context).apply {
                text = "×$captureCount"
                setTextColor(0xFFFFFFFF.toInt())
                setPadding(0, 0, dp(8), 0)
            })
        }

        fun addButton(iconRes: Int, desc: String, onClick: () -> Unit) {
            root.addView(ImageButton(context).apply {
                layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
                setImageResource(iconRes)
                background = null
                contentDescription = desc
                setColorFilter(0xFFFFFFFF.toInt())
                setOnClickListener {
                    onClick()
                    dismiss()
                }
            })
        }

        // Crop / Share / Delete act on the original screenshot — only when we
        // have a readable URI (i.e. a main-profile screenshot).
        if (uri != null) {
            addButton(android.R.drawable.ic_menu_crop, "Crop") {
                context.startActivity(Intent(context, CropActivity::class.java).apply {
                    data = uri
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                })
            }
        }
        // Capture more: scrolls + captures one more frame (with our toolbar
        // dismissed so it isn't in the shot), stitches, saves to this profile,
        // and re-shows the toolbar on the taller image. Works for the
        // foreground app in ANY profile via the bound main-profile service.
        if (ToolbarAccessibilityService.isUsable(context)) {
            addButton(android.R.drawable.ic_menu_add, "Capture more") {
                handler.removeCallbacksAndMessages(null) // cancel auto-dismiss
                val started = ToolbarAccessibilityService.captureMore(uri) { count, stitchedUri ->
                    handler.post {
                        OverlayToolbar(context).show(stitchedUri ?: uri, count)
                    }
                }
                if (!started) {
                    android.widget.Toast.makeText(
                        context,
                        "Capture more needs the accessibility service active",
                        android.widget.Toast.LENGTH_SHORT,
                    ).show()
                }
            }
        }
        if (uri != null) {
            addButton(android.R.drawable.ic_menu_share, "Share") {
                context.startActivity(
                    Intent.createChooser(
                        Intent(Intent.ACTION_SEND).apply {
                            type = "image/png"
                            putExtra(Intent.EXTRA_STREAM, uri)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        },
                        null,
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
            addButton(android.R.drawable.ic_menu_delete, "Delete") {
                context.startActivity(Intent(context, DeleteActivity::class.java).apply {
                    data = uri
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                })
            }
        }
        addButton(android.R.drawable.ic_menu_close_clear_cancel, "Dismiss") { }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = dp(96)
        }

        runCatching { wm.addView(root, params) }.onFailure {
            Log.w("OverlayToolbar", "addView failed, falling back to notification", it)
            if (uri != null) NotificationPopup.show(context, uri)
            return
        }
        handler.postDelayed({ dismiss() }, 6_000)
    }
}
