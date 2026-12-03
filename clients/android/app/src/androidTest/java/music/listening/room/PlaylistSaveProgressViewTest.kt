package music.listening.room

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.ProgressBar
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PlaylistSaveProgressViewTest {
    @Test fun browsingStripTracksCheckingEncodingAndCompletionAcrossReattachment() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val oldTheme = RoomTheme.load(context)
        val task = CardSaveOperation()
        val saving = PlaylistSaveProgress("test-progress", "Train")
        RoomTheme.E_INK.save(context)
        try {
            ActivityScenario.launch(RoomActivity::class.java).use { scenario ->
                lateinit var strip: PlaylistSaveProgressView
                scenario.onActivity { activity ->
                    strip = PlaylistSaveProgressView(activity, RoomUi(activity))
                    activity.findViewById<ViewGroup>(android.R.id.content).addView(strip)
                    assertEquals(View.GONE, strip.visibility)
                }
                PlaylistSaveTransfers.publish(task, saving)
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                scenario.onActivity {
                    val meter = strip.meter("Playlist save progress for Train")
                    assertEquals(View.VISIBLE, strip.visibility)
                    assertTrue(meter.isIndeterminate)
                    assertFalse((meter.indeterminateDrawable as android.graphics.drawable.AnimationDrawable).isRunning)
                    (strip.parent as ViewGroup).removeView(strip)
                }
                PlaylistSaveTransfers.publish(task, saving.copy(ready = 1, total = 5, track = "Atlas", encodingPercent = 35))
                scenario.onActivity { activity ->
                    activity.findViewById<ViewGroup>(android.R.id.content).addView(strip)
                    val meter = strip.meter("Playlist save progress for Train")
                    assertFalse(meter.isIndeterminate)
                    assertEquals(0.27, meter.progress.toDouble() / meter.max, .001)
                    val encoding = strip.meter("MP3 conversion progress for Atlas")
                    assertEquals(100, encoding.max)
                    assertEquals(35, encoding.progress)
                }
                PlaylistSaveTransfers.finish(task)
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                scenario.onActivity { assertEquals(View.GONE, strip.visibility) }
            }
        } finally {
            PlaylistSaveTransfers.finish(task)
            oldTheme.save(context)
        }
    }

    private fun View.meter(description: String): ProgressBar {
        val matches = ArrayList<View>()
        findViewsWithText(matches, description, View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION)
        return matches.single() as ProgressBar
    }
}
