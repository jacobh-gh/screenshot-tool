package dev.jacob.screenshottoolbar.popup

import android.content.Context
import android.net.Uri
import android.provider.Settings

object PopupPresenter {
    /**
     * @param captureCount frames captured so far in a capture-more session
     *   (1 = a normal single screenshot). Shown on the "Capture more" button.
     */
    fun show(context: Context, uri: Uri, captureCount: Int = 1) {
        if (Settings.canDrawOverlays(context)) {
            OverlayToolbar(context).show(uri, captureCount)
        } else {
            NotificationPopup.show(context, uri)
        }
    }
}
