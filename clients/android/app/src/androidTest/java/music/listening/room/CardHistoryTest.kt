package music.listening.room

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class CardHistoryTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    private val device = UUID.randomUUID().toString()
    private val library = PhoneLibrary.get(app, device)
    private val history = CardHistory(library)
    private val sha = "a".repeat(64)
    private val marker = CardSaves.playlistMarker("https://example.test", "evening")
    private val recording = CardRecording(marker, sha)

    @After fun cleanup() { PhoneLibrary.remove(app, device) }

    @Test fun pauseResumeAndRepeatedTerminalCallbacksKeepOneReceiptButReplayIsDistinct() {
        history.enable(true)
        val first = UUID.randomUUID().toString()
        history.start(recording, first, null, 100.0)
        history.checkpoint(first, 1500)
        history.start(recording, first, first, 200.0)
        history.checkpoint(first, 2500, true, true)
        history.checkpoint(first, 3000, true, false)
        val second = UUID.randomUUID().toString()
        history.start(recording, second, null, 300.0)
        history.checkpoint(second, 1200, true)
        history.replaceIndex(listOf(sha to "track:one"), setOf(marker))
        val batch = history.pending()
        assertEquals(listOf(first, second), batch.map { it.id })
        assertEquals(listOf(4.0, 1.2), batch.map { it.heard })
        assertEquals(listOf(true, false), batch.map { it.completed })
        assertEquals(100.0, batch.first().started, 0.0)
        history.enable(false)
        assertEquals(2, history.pendingCount())
    }

    @Test fun aSettledBookmarkGetsANewReceiptAndAnInterruptedOpenBookmarkKeepsItsReceipt() {
        val old = UUID.randomUUID().toString()
        val next = UUID.randomUUID().toString()
        history.start(recording, old, null, 10.0)
        history.checkpoint(old, 2000)
        assertEquals(old, history.start(recording, next, old, 100.0))
        history.checkpoint(old, 500, true)
        assertEquals(next, history.start(recording, next, old, 120.0))
        history.checkpoint(next, 1000, true)
        history.replaceIndex(listOf(sha to "track:one"), setOf(marker))
        assertEquals(listOf(2.5, 1.0), history.pending().map { it.heard })
    }

    @Test fun onlyOwnedPlaylistsAndUnambiguousExportsResolveAndRetriedPayloadIsStable() {
        assertNull(CardRecording.from(marker, "Artist - private.mp3"))
        val conversion = CardSaves.conversionKey(sha, "Song", "Artist", "Album")
        val file = "Song [mp3-$conversion] [${"c".repeat(64)}].mp3"
        val card = requireNotNull(CardRecording.from(marker, file))
        assertEquals("mp3-$conversion", card.token)
        val id = UUID.randomUUID().toString()
        history.start(card, id, null, 100.0)
        history.checkpoint(id, 1040, true)
        history.replaceIndex(listOf(card.token to "track:one"), setOf("other-room"))
        assertTrue(history.pending().isEmpty())
        history.replaceIndex(listOf(card.token to "track:one", card.token to "track:two"), setOf(marker))
        assertTrue(history.pending().isEmpty())
        history.replaceIndex(listOf(card.token to "track:one"), setOf(marker))
        val first = history.pending().single()
        history.replaceIndex(listOf(card.token to "track:replacement"), setOf(marker))
        assertEquals(first, history.pending().single())
    }

    @Test fun noAcknowledgementRetainsTheListenAndDuplicateAcknowledgementClearsIt() {
        val server = MockWebServer()
        server.start()
        try {
            val origin = server.url("/").toString().removeSuffix("/")
            val room = Room(origin, device, "fixture", RoomNetwork(app, origin))
            val id = UUID.randomUUID().toString()
            history.start(recording, id, null, 100.0)
            history.checkpoint(id, 5000, true)
            history.replaceIndex(listOf(sha to "track:one"), setOf(marker))
            val identity = JSONObject().put("collection", "a".repeat(32))
            for (reply in listOf(JSONObject().put("accepted", JSONArray()), JSONObject().put("duplicates", JSONArray().put(id)))) {
                server.enqueue(MockResponse().setBody(identity.toString()))
                server.enqueue(MockResponse().setBody(reply.toString()))
            }
            assertTrue(runCatching { CardHistorySync.sync(room, history) { false } }.isFailure)
            assertEquals(id, history.pending().single().id)
            CardHistorySync.sync(room, history) { false }
            assertEquals(0, history.pendingCount())
            server.takeRequest()
            val first = server.takeRequest().body.readUtf8()
            server.takeRequest()
            assertEquals(first, server.takeRequest().body.readUtf8())
        } finally { server.shutdown() }
    }
}
