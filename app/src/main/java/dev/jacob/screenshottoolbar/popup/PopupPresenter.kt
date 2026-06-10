package dev.jacob.screenshottoolbar.popup

import android.content.Context
import android.net.Uri

object PopupPresenter {
    fun show(context: Context, uri: Uri) {
        NotificationPopup.show(context, uri)
    }
}
