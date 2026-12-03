package music.listening.room

import android.app.PendingIntent
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.view.KeyEvent
import android.view.View
import android.widget.Button
import android.widget.ProgressBar
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CardSaveBackTest {
    @Test fun continueBrowsingKeepsTheTransferVisibleAndReopensItsCurrentProgress() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val card = Uri.parse("content://com.android.externalstorage.documents/tree/test%3AMusic")
        val target = PlaylistSaveTarget("back-test", "train", card)
        val id = CardPlaylistTransfer.statusKey(target.replica, target.key, card)
        val task = CardSaveOperation()
        val save = PlaylistSaveProgress(id, "Train", ready = 2, total = 5, target = target, missingFromRoom = 1)
        val intent = requireNotNull(save.detailsIntent(context))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        val saveMonitor = instrumentation.addMonitor(CardSaveActivity::class.java.name, null, false)
        val roomMonitor = instrumentation.addMonitor(RoomActivity::class.java.name, null, false)
        var reopenMonitor: android.app.Instrumentation.ActivityMonitor? = null
        val activities = mutableListOf<Activity>()
        fun shownBy(monitor: android.app.Instrumentation.ActivityMonitor): Activity =
            requireNotNull(instrumentation.waitForMonitorWithTimeout(monitor, 5000)).also {
                activities.add(it)
                instrumentation.waitForIdleSync()
            }
        fun View.progressMeter(): ProgressBar {
            val views = arrayListOf<View>()
            findViewsWithText(views, "Playlist save progress for Train", View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION)
            return views.filterIsInstance<ProgressBar>().single()
        }
        try {
            PlaylistSaveTransfers.publish(task, save)
            context.startActivity(intent)
            val details = shownBy(saveMonitor)
            instrumentation.runOnMainSync {
                val views = arrayListOf<View>()
                details.window.decorView.findViewsWithText(views, "Continue browsing", View.FIND_VIEWS_WITH_TEXT)
                views.filterIsInstance<Button>().single().performClick()
            }
            val room = shownBy(roomMonitor)
            PlaylistSaveTransfers.publish(task, save.copy(ready = 3))
            instrumentation.waitForIdleSync()
            val reopenedSave = instrumentation.addMonitor(CardSaveActivity::class.java.name, null, false)
            reopenMonitor = reopenedSave
            instrumentation.runOnMainSync {
                val meter = room.window.decorView.progressMeter()
                assertTrue(meter.isShown)
                assertEquals(7500, meter.progress)
                assertTrue((meter.parent as View).performClick())
            }
            val reopened = shownBy(reopenedSave)
            instrumentation.runOnMainSync {
                assertEquals(7500, reopened.window.decorView.progressMeter().progress)
                assertEquals(listOf(save.copy(ready = 3)), PlaylistSaveTransfers.current())
            }
        } finally {
            PlaylistSaveTransfers.finish(task)
            instrumentation.removeMonitor(saveMonitor)
            instrumentation.removeMonitor(roomMonitor)
            reopenMonitor?.let(instrumentation::removeMonitor)
            instrumentation.runOnMainSync { activities.asReversed().forEach { it.finish() } }
        }
    }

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
