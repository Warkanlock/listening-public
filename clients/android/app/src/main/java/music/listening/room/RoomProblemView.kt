package music.listening.room

import android.content.Context
import android.view.View
import android.widget.FrameLayout
import java.io.IOException

/** An inline failure with a named task, an explanation, and an optional recovery action. */
internal class RoomProblemView(context: Context, private val ui: RoomUi) : FrameLayout(context) {
    init {
        visibility = View.GONE
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }

    fun show(title: String, detail: String, action: Entry? = null) {
        removeAllViews()
        addView(ui.notice(title, detail, action))
        visibility = View.VISIBLE
    }

    fun clear() {
        visibility = View.GONE
        removeAllViews()
    }
}

/** Only use for locally authored explanations intended for the person using the phone. */
internal class UserFacingProblem(message: String) : IOException(message)

internal fun roomProblemDetail(error: Throwable): String = when (error) {
    is UserFacingProblem, is PairingRequired, is CatalogLoading -> requireNotNull(error.message)
    is RoomUnreachable -> (error.cause as? RoomHttpError)?.let(::roomProblemDetail) ?: requireNotNull(error.message)
    is RoomOffline -> "Reconnect to the room to continue. Saved music is available on this phone."
    is RoomHttpError -> when (error.code) {
        403 -> "The room hasn’t given this device permission for this action. Check the device in the room’s settings."
        404, 410 -> "This item is no longer available in the room."
        429 -> "The room is busy. Try again in a moment."
        in 500..599 -> "The room couldn’t finish this request. Try again in a moment."
        else -> "The room declined this request (HTTP ${error.code})."
    }
    else -> "The request couldn’t be completed. Try again."
}

internal fun cardProblemDetail(error: Throwable): String = when (error) {
    is MeteredPlaylistSave, is CardTrackProblem -> requireNotNull(error.message)
    is java.net.SocketTimeoutException -> "The transfer timed out. Reconnect to the room and retry the save."
    is java.net.UnknownHostException, is java.net.ConnectException ->
        "The phone couldn’t reach the room for this transfer. Reconnect and retry the save."
    is SecurityException, is java.io.FileNotFoundException ->
        "Check that the card is inserted and allow access to its Music folder."
    is UserFacingProblem, is PairingRequired, is RoomUnreachable, is RoomOffline,
    is RoomHttpError, is CatalogLoading -> roomProblemDetail(error)
    else -> "Check that the card has free space and the room can send this playlist, then retry the save."
}
