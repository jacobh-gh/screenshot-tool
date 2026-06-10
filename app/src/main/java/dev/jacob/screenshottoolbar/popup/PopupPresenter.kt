package dev.jacob.screenshottoolbar.popup

import android.content.Context
import android.net.Uri
import android.provider.Settings

object PopupPresenter {
    fun show(context: Context, uri: Uri) {
        if (Settings.canDrawOverlays(context)) {
            OverlayToolbar(context).show(uri)
        } else {
            NotificationPopup.show(context, uri)
        }
    }
}
