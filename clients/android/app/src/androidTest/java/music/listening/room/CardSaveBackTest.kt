package music.listening.room

import android.app.PendingIntent
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.view.KeyEvent
import android.view.View
import android.widget.Button
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CardSaveBackTest {
    @Test fun finishedNotificationsKeepSeparatePlaylistsOnTheSameCard() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val card = Uri.parse("content://com.android.externalstorage.documents/tree/test%3AMusic")
        fun saved(key: String): PendingIntent {
            val target = PlaylistSaveTarget("room", key, card)
            val id = CardPlaylistTransfer.statusKey(target.replica, target.key, card)
            val intent = PlaylistSaveProgress(id, key, target = target).savedPlaylistIntent(context)
            return PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        }
        val first = saved("morning")
        val second = saved("evening")
        try {
            assertNotEquals(first, second)
        } finally {
            first.cancel()
            second.cancel()
        }
    }

    @Test fun backFromNotificationDetailsKeepsTheUserInListening() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val intent = CardSaveActivity.forPlaylist(context, "back-test", "train", "Train", 2)
            .setData(Uri.parse("content://com.android.externalstorage.documents/tree/test%3AMusic"))
            .putExtra(VIEW_PLAYLIST_SAVE, true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        for (hardwareBack in listOf(false, true)) {
            val saveMonitor = instrumentation.addMonitor(CardSaveActivity::class.java.name, null, false)
            val roomMonitor = instrumentation.addMonitor(RoomActivity::class.java.name, null, false)
            var room: Activity? = null
            try {
                context.startActivity(intent)
                val save = requireNotNull(instrumentation.waitForMonitorWithTimeout(saveMonitor, 5000))
                instrumentation.waitForIdleSync()
                instrumentation.runOnMainSync {
                    assertTrue(save.isTaskRoot)
                    if (!hardwareBack) {
                        val views = arrayListOf<View>()
                        save.window.decorView.findViewsWithText(views, "Back", View.FIND_VIEWS_WITH_TEXT)
                        views.filterIsInstance<Button>().single { it.text == "Back" }.performClick()
                    }
                }
                if (hardwareBack) instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                room = instrumentation.waitForMonitorWithTimeout(roomMonitor, 5000)
                assertNotNull("Back from a cold notification must reopen the app", room)
            } finally {
                instrumentation.removeMonitor(roomMonitor)
                instrumentation.removeMonitor(saveMonitor)
                instrumentation.runOnMainSync { room?.finish() }
            }
        }
    }
}
