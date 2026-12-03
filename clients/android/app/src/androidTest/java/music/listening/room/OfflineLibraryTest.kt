package music.listening.room

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.security.MessageDigest
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class OfflineLibraryTest {
    private val app: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val device = UUID.randomUUID().toString()
    private val library = PhoneLibrary.get(app, device)
    private val bytes = ByteArray(180000) { (it % 251).toByte() }
    private val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    private val track = JSONObject().put("key", "track:test").put("id", 1).put("title", "One").put("artist", "Artist")
        .put("audio", "/api/audio/1").put("original", JSONObject().put("hash", hash).put("size", bytes.size).put("suffix", ".mp3"))
    private val member = JSONObject().put("ref", "1").put("title", "One").put("artist", "Artist")

    @After fun cleanup() { PhoneLibrary.remove(app, device) }

    @Test fun cardSaveKeepsPlaylistOrderAcrossPagesWithMissingAudioAndRepeats() {
        val server = MockWebServer()
        server.start()
        try {
            fun page(vararg songs: JSONObject) = MockResponse().setBody(JSONObject()
                .put("total", 3).put("tracks", JSONArray(songs.toList())).toString())
            val missing = JSONObject(track.toString()).put("id", 2).put("audio", JSONObject.NULL)
            server.enqueue(page(track, missing))
            server.enqueue(page(track))
            val origin = server.url("/").toString().removeSuffix("/")
            val playlist = CardSaves.trackList(Room(origin, device, "fixture", RoomNetwork(app, origin)),
                SavedPlaylist("train", "Train", 2))
            assertEquals(3, playlist.total)
            assertEquals(2, playlist.tracks.size)
            assertEquals(playlist.members.first(), playlist.members.last())
            assertNull(playlist.members[1].track)
            assertTrue(server.takeRequest().path!!.contains("offset=0"))
            assertTrue(server.takeRequest().path!!.contains("offset=2"))
            assertNotEquals(playlist.signature, CardTrackList(playlist.members.dropLast(1)).signature)
            assertNotEquals(playlist.signature, CardTrackList(playlist.members.sortedBy { it.track == null }).signature)
        } finally { server.shutdown() }
    }

    @Test fun overlappingCollectionsAndAcknowledgedHistory() {
        library.enabled = true
        library.fullLibrary = false
        library.catalogPage(JSONArray().put(track), "round")
        library.finishCatalog("round")
        library.store(bytes.inputStream(), hash, bytes.size.toLong(), ".mp3", track, "round")
        library.saveCollection("a", "A", listOf(member, member))
        library.saveCollection("b", "B", listOf(member))
        assertEquals(listOf(0, 1), library.collectionTracks("a").map { it.getInt("membership_position") })
        library.removeCollection("a")
        library.pruneSelected(emptyList())
        assertTrue(library.has(hash))
        val id = library.logListen("track:test", 100.0, 9.0, false)
        assertEquals(id, library.pendingListens().single().id)
        library.clearListens(listOf(id))
        library.removeCollection("b")
        library.pruneSelected(emptyList())
        assertTrue(library.pendingListens().isEmpty())
        assertEquals("One", library.recentListens().single().getString("title"))
        assertArrayEquals(bytes, library.stream(hash).readBytes())
    }

    @Test fun selectedPlaylistReportsProgressAcrossPermissionDenialAndVerifiedTransfer() {
        library.fullLibrary = false
        library.enabled = true
        library.saveCollection("playlist:evening", "Evening", listOf(member, member))
        val pending = "Synced library · 0 songs ready\nEvening · 0 of 2 ready"
        assertEquals(pending, library.storageSummary())
        val server = MockWebServer()
        server.start()
        try {
            val origin = server.url("/").toString().removeSuffix("/")
            val room = Room(origin, device, "fixture", RoomNetwork(app, origin))
            val denial = "On the server, open Settings → Devices and allow offline sync for this phone."
            server.enqueue(MockResponse().setResponseCode(403).setBody(JSONObject().put("error", denial).toString()))
            ReplicaSync.run(room, library) { false }
            assertEquals(denial, library.options.getString("status", null))
            assertEquals(pending, library.storageSummary())

            val manifest = JSONObject().put("collection", "a".repeat(32)).put("next", "")
            server.enqueue(MockResponse().setBody(manifest.put("tracks", JSONArray().put(JSONObject(track.toString()).put("original", JSONObject.NULL))).toString()))
            assertTrue(ReplicaSync.run(room, library) { false })
            assertTrue(library.options.getString("status", "")!!.contains("no audio"))
            assertEquals(pending, library.storageSummary())

            server.enqueue(MockResponse().setBody(manifest.put("tracks", JSONArray().put(track)).toString()))
            server.enqueue(MockResponse().setBody(Buffer().write(bytes)))
            assertTrue(ReplicaSync.run(room, library) { false })
            val size = android.text.format.Formatter.formatShortFileSize(app, bytes.size.toLong())
            assertEquals("Synced library · 1 song ready · $size\nEvening · 2 of 2 ready", library.storageSummary())
            assertArrayEquals(bytes, library.stream(hash).readBytes())
        } finally { server.shutdown() }
    }

    @Test fun selectedSongIsPlayableBeforeCatalogScanEvenWhenTheConnectionDrops() {
        library.enabled = true
        library.fullLibrary = false
        val last = JSONObject(member.toString()).put("ref", "9000")
        library.saveCollection("train", "Train", listOf(last, last))
        val recording = JSONObject(track.toString()).put("id", 9000).put("audio", "/api/audio/9000")
        val page = JSONObject().put("collection", "a".repeat(32)).put("next", "requests-0")
            .put("tracks", JSONArray().put(recording))
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setBody(page.toString()))
            server.enqueue(MockResponse().setBody(Buffer().write(bytes)))
            val origin = server.url("/").toString().removeSuffix("/")
            val room = Room(origin, device, "fixture", RoomNetwork(app, origin))
            ReplicaSync.run(room, library) { library.has(hash) }
            assertEquals("/api/replica?cursor=tracks-8999", server.takeRequest().path)
            assertEquals("/api/replica/audio/9000", server.takeRequest().path)
            assertEquals(2, server.requestCount)
            assertEquals(listOf(hash, hash), library.collectionTracks("train").map { it.getString("local_hash") })
            assertArrayEquals(bytes, library.stream(hash).use { it.readBytes() })
        } finally { server.shutdown() }
    }

    @Test fun retryingAnotherPlaylistTakesPriorityAfterTheCurrentOriginal() {
        library.enabled = true
        library.fullLibrary = false
        fun memberAt(n: Int) = JSONObject(member.toString()).put("ref", n.toString())
        library.saveCollection("train", "Train", listOf(memberAt(3)))
        library.saveCollection("backlog", "Backlog", listOf(memberAt(1), memberAt(2)))
        val songs = JSONArray()
        val audio = (1..3).associateWith { byteArrayOf(it.toByte()) }
        for ((id, body) in audio) {
            val digest = MessageDigest.getInstance("SHA-256").digest(body).joinToString("") { "%02x".format(it) }
            songs.put(JSONObject(track.toString()).put("key", "track:$id").put("id", id).put("audio", "/api/audio/$id")
                .put("original", JSONObject().put("hash", digest).put("size", body.size).put("suffix", ".mp3")))
        }
        val copies = mutableListOf<Int>()
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                if (path.startsWith("/api/replica?")) return MockResponse().setBody(JSONObject()
                    .put("collection", "a".repeat(32)).put("next", "").put("tracks", songs).toString())
                val id = path.removePrefix("/api/replica/audio/").toIntOrNull() ?: return MockResponse().setResponseCode(404)
                if (id == 1) library.prioritizeCollection("train")
                copies.add(id)
                return MockResponse().setBody(Buffer().write(audio.getValue(id)))
            }
        }
        server.start()
        try {
            val origin = server.url("/").toString().removeSuffix("/")
            assertTrue(ReplicaSync.run(Room(origin, device, "fixture", RoomNetwork(app, origin)), library) { false })
            assertEquals(listOf(1, 3, 2), copies)
            assertEquals(1, library.collections("train").single().saved)
        } finally { server.shutdown() }
    }

    @Test fun upgradesVersionTwoWithoutLosingSavedAudioOrPendingListens() {
        library.store(bytes.inputStream(), hash, bytes.size.toLong(), ".mp3", track, "round")
        library.enabled = true
        val listenId = library.logListen("track:test", 100.0, 10.0, false)
        val db = library.writableDatabase
        for (table in listOf("catalog_refs", "recent", "members", "collections")) db.execSQL("DROP TABLE $table")
        db.version = 2
        library.close()
        assertTrue(library.fullLibrary)
        assertArrayEquals(bytes, library.stream(hash).readBytes())
        assertEquals(listenId, library.pendingListens().single().id)
        assertEquals("One", library.recentListens().single().getString("title"))
    }

    @Test fun lastRemovalReclaimsAudioAfterPlaybackReleasesIt() {
        library.fullLibrary = false
        library.store(bytes.inputStream(), hash, bytes.size.toLong(), ".mp3", track, "round")
        library.holdOriginal(hash)
        library.pruneSelected(emptyList())
        assertTrue(library.has(hash))
        library.releaseOriginal(hash)
        library.pruneSelected(emptyList())
        assertFalse(library.has(hash))
    }

    @Test fun cardRouteFailureLeavesTheRoomCatalogReachable() {
        val server = MockWebServer()
        server.start()
        try {
            val origin = server.url("/").toString().removeSuffix("/")
            val primary = Room(origin, device, "fixture", RoomNetwork(app, origin))
            // A loopback address is unreachable through the private Wi-Fi transfer route.
            val card = Room(origin, device, "fixture", RoomNetwork(app, origin, homeWifi = true))
            for (status in listOf(502, 503, 504)) {
                server.enqueue(MockResponse().setResponseCode(status))
                assertTrue(runCatching { primary.requireCatalog() }.exceptionOrNull() is RoomUnreachable)
            }
            server.enqueue(MockResponse().setBody("{}"))
            primary.heartbeat()
            assertTrue(runCatching { card.requireCatalog() }.exceptionOrNull() is RoomUnreachable)
            assertFalse(RoomReachability.offline)
            server.enqueue(MockResponse().setBody("""{"tracks":[{"title":"One"}]}"""))
            assertEquals("One", primary.get("/api/tracks").getJSONArray("tracks").getJSONObject(0).getString("title"))
        } finally { server.shutdown() }
    }

    @Test fun canceledSearchAndGatewayResponsesProduceOnlyRealTransitions() {
        val server = MockWebServer()
        server.start()
        try {
            val origin = server.url("/").toString().removeSuffix("/")
            val room = Room(origin, device, "fixture", RoomNetwork(app, origin))
            RoomReachability.noteSuccess()
            runCatching { room.searchCatalog(JSONObject().put("q", "one")) { it.cancel() } }
            assertFalse(RoomReachability.offline)
            var transitions = 0
            val listener: () -> Unit = { transitions++ }
            RoomReachability.addListener(listener)
            try {
                repeat(2) {
                    server.enqueue(MockResponse().setResponseCode(503))
                    assertTrue(runCatching { room.get("/api/room") }.exceptionOrNull() is RoomUnreachable)
                }
                assertEquals(1, transitions)
                server.enqueue(MockResponse().setBody("{}"))
                room.heartbeat()
                assertEquals(2, transitions)
                assertFalse(RoomReachability.offline)
            } finally { RoomReachability.removeListener(listener) }
        } finally { server.shutdown() }
    }

    @Test fun resumesPartialAndKeepsReceiptsForOlderRoom() {
        library.enabled = true
        library.fullLibrary = false
        val server = MockWebServer()
        val id = library.logListen("track:test", 100.0, 10.0, false)
        var range = ""
        var badChecksum = true
        var noSpace = true
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path!!.startsWith("/api/replica?") -> MockResponse().setBody(JSONObject()
                    .put("collection", "a".repeat(32)).put("next", "").put("tracks", JSONArray().put(JSONObject(track.toString()).apply {
                        if (noSpace) getJSONObject("original").put("size", app.filesDir.usableSpace + bytes.size)
                    })).toString())
                request.path == "/api/replica/listens" -> MockResponse().setResponseCode(404)
                request.path == "/api/replica/audio/1" -> {
                    range = request.getHeader("Range").orEmpty()
                    val start = range.removePrefix("bytes=").removeSuffix("-").toIntOrNull() ?: 0
                    val body = bytes.copyOfRange(start, bytes.size)
                    if (badChecksum) body[0] = (body[0] + 1).toByte()
                    MockResponse().apply {
                        if (start > 0) setResponseCode(206).setHeader("Content-Range", "bytes $start-${bytes.lastIndex}/${bytes.size}")
                        setBody(Buffer().write(body))
                    }
                }
                else -> MockResponse().setResponseCode(404)
            }
        }
        server.start()
        try {
            val origin = server.url("/").toString().removeSuffix("/")
            val room = Room(origin, device, "fixture", RoomNetwork(app, origin))
            assertTrue(ReplicaSync.run(room, library) { false })
            assertTrue(ReplicaSync.progress.contains("storage is full"))
            assertFalse(library.has(hash))
            noSpace = false
            assertFalse(ReplicaSync.run(room, library) { false })
            assertFalse(library.has(hash))
            badChecksum = false
            library.partials.resolve(hash).writeBytes(bytes.copyOf(8192))
            assertTrue(ReplicaSync.run(room, library) { false })
            assertEquals("bytes=8192-", range)
            assertArrayEquals(bytes, library.stream(hash).readBytes())
            assertEquals(id, library.pendingListens().single().id)
        } finally { server.shutdown() }
    }
}
