package music.listening.room

import android.content.Context
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException

@RunWith(AndroidJUnit4::class)
class RoomProblemViewTest {
    @Test fun recognizedFailuresGiveSpecificHelpWithoutLeakingResponseOrTransportDetails() {
        val sensitive = "https://example.invalid/pair?token=fixture-private-token"
        for (error in listOf(IOException(sensitive), RoomHttpError(403, sensitive),
            RoomUnreachable(true, IOException(sensitive)))) {
            assertFalse(roomProblemDetail(error).contains(sensitive))
            assertFalse(cardProblemDetail(error).contains(sensitive))
        }
        assertTrue(roomProblemDetail(RoomHttpError(403, sensitive)).contains("permission"))
        assertTrue(cardProblemDetail(RoomUnreachable(true, IOException(sensitive))).contains("Tailscale"))
        val gatewayError = RoomUnreachable(true, RoomHttpError(503, sensitive))
        assertFalse(roomProblemDetail(gatewayError).contains("Tailscale"))
        assertTrue(cardProblemDetail(SecurityException(sensitive)).contains("Music folder"))
        assertEquals("2 of 4 ready.", cardProblemDetail(CardTrackProblem("2 of 4 ready.")))
    }

    @Test fun replacementFailureUsesOnlyItsOwnRecoveryAndClearingRemovesIt() {
        val checkView = java.util.concurrent.FutureTask<Unit> {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val view = RoomProblemView(context, RoomUi(context))
            var paired = false
            assertEquals(View.GONE, view.visibility)
            view.show("Save interrupted", "Try again.", Entry("Retry") { fail("Obsolete action") })
            view.show("Save interrupted", "Pairing expired.", Entry("Pair again") { paired = true })
            assertEquals(View.VISIBLE, view.visibility)
            assertEquals(View.ACCESSIBILITY_LIVE_REGION_POLITE, view.accessibilityLiveRegion)
            assertEquals(1, view.childCount)
            val panel = view.getChildAt(0) as LinearLayout
            assertEquals("Pairing expired.", (panel.getChildAt(1) as TextView).text)
            (panel.getChildAt(2) as Button).performClick()
            assertTrue(paired)
            view.clear()
            assertEquals(View.GONE, view.visibility)
            assertEquals(0, view.childCount)
        }
        InstrumentationRegistry.getInstrumentation().runOnMainSync(checkView)
        checkView.get()
    }
}
