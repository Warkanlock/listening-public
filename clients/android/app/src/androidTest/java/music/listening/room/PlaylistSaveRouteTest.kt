package music.listening.room

import android.content.Context
import android.content.ContextWrapper
import android.net.ConnectivityManager
import androidx.test.core.app.ApplicationProvider
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.security.MessageDigest
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

class PlaylistSaveRouteTest {
    private val replica = UUID.randomUUID().toString()
    private val deviceId = "d8400f6e-5a89-4897-b6cd-3a57c4b4c005"
    private val token = "playlist-credential"

    @Test fun explicitSaveUsesVerifiedPrimaryForTracksAndAudioEvenWithSameWifiPairing() {
        MockWebServer().use { server ->
            val audio = "/api/audio/example"
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.requestUrl?.encodedPath
                    if (path == "/api/room/discover") {
                        val nonce = request.getHeader("X-Listening-Challenge").orEmpty()
                        val secret = MessageDigest.getInstance("SHA-256").digest(token.toByteArray())
                        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(secret, "HmacSHA256")) }
                        val proof = mac.doFinal("listening-room-wifi-v1:$nonce".toByteArray())
                            .joinToString("") { "%02x".format(it) }
                        return MockResponse().setResponseCode(204).setHeader("X-Listening-Proof", proof)
                    }
                    if (request.getHeader("Cookie") != "lr_token=$token") return MockResponse().setResponseCode(401)
                    return when (path) {
                        "/api/room" -> MockResponse().setBody("{}")
                        "/api/tracks" -> MockResponse().setBody("""{"tracks":[{"id":"t","title":"Train","audio":"$audio"}],"total":1}""")
                        audio -> MockResponse().setBody("saved audio bytes")
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val origin = "http://127.0.0.1:${server.port}"
            val context = fixturePairing(origin)
            try {
                val pending = context.getSharedPreferences("offline_pairing", Context.MODE_PRIVATE)
                pending.edit().putString("origin", "http://127.0.0.1:${server.port}").putString("device", deviceId)
                    .putString("replica", replica).putString("credential", token)
                    .putString("card_origin", "http://original-card-marker").commit()
                val library = PhoneLibrary.get(context, replica)
                try {
                    val recovered = Room.finishRecovery(context, library, forPlaylist = true)
                    assertEquals(replica, recovered.replicaId)
                    assertFalse(library.options.contains("collection"))
                    assertEquals("/api/room/discover", server.takeRequest().path)
                    assertEquals("/api/room", server.takeRequest().path)
                } finally {
                    PhoneLibrary.remove(context, replica)
                }
                val room = Room.connectForPlaylistSave(context, replica, allowMetered = true) {}
                assertFalse(room.network.usesHomeWifi)
                assertEquals("http://original-card-marker", room.cardOrigin)
                val playlist = CardSaves.trackList(room, SavedPlaylist("train", "Train", 1))
                val request = Request.Builder().url(origin + playlist.tracks.single().url)
                    .header("Cookie", room.cookieHeader).build()
                room.network.newCall(request).execute().use {
                    assertEquals("saved audio bytes", it.body!!.string())
                }
                val challenge = server.takeRequest()
                assertEquals("/api/room/discover", challenge.path)
                assertNull(challenge.getHeader("Cookie"))
                assertEquals(deviceId, challenge.getHeader("X-Listening-Device"))
                assertThrows(IOException::class.java) {
                    room.network.newCall(request.newBuilder().url("http://127.0.0.1:1/outside").build())
                }
                assertThrows(PairingRequired::class.java) {
                    Room.connectForPlaylistSave(context, "another-replica", allowMetered = true) {}
                }
                assertEquals(4, server.requestCount)
            } finally {
                clearPairing(context)
            }
        }
    }

    @Test fun rejectedProofDoesNotSendCredentialsEvenWhenBothPairingsHaveSameOrigin() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(204).setHeader("X-Listening-Proof", "different-room"))
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val context = fixturePairing("http://127.0.0.1:${server.port}")
            try {
                assertThrows(PairingRequired::class.java) {
                    Room.connectForPlaylistSave(context, replica, allowMetered = true) {}
                }
                assertEquals(1, server.requestCount)
                assertNull(server.takeRequest().getHeader("Cookie"))
            } finally {
                clearPairing(context)
            }
        }
    }

    @Test fun verificationHttpFailuresDoNotReportAnUnreachableRoomOrSendCredentials() {
        MockWebServer().use { server ->
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val context = fixturePairing("http://127.0.0.1:${server.port}")
            try {
                for (code in listOf(404, 503)) {
                    server.enqueue(MockResponse().setResponseCode(code))
                    val error = assertThrows(IOException::class.java) {
                        Room.connectForPlaylistSave(context, replica, allowMetered = true) {}
                    }
                    if (code == 404) assertTrue(error is UserFacingProblem)
                    else assertEquals(code, (error as RoomHttpError).code)
                    assertNull(server.takeRequest().getHeader("Cookie"))
                }
                assertEquals(2, server.requestCount)
            } finally {
                clearPairing(context)
            }
        }
    }

    @Test fun meteredNetworkRequiresConsentBeforeContactingTheRoom() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val connectivity = app.getSystemService(ConnectivityManager::class.java)
        assumeTrue(connectivity.activeNetwork != null && connectivity.isActiveNetworkMetered)
        MockWebServer().use { server ->
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val context = fixturePairing("http://127.0.0.1:${server.port}")
            try {
                assertThrows(MeteredPlaylistSave::class.java) {
                    Room.connectForPlaylistSave(context, replica, allowMetered = false) {}
                }
                assertEquals(0, server.requestCount)
            } finally {
                clearPairing(context)
            }
        }
    }

    private fun fixturePairing(origin: String): Context {
        val prefix = UUID.randomUUID().toString()
        val context = object : ContextWrapper(ApplicationProvider.getApplicationContext<Context>()) {
            override fun getSharedPreferences(name: String, mode: Int) =
                baseContext.getSharedPreferences("$prefix-$name", mode)
        }
        for (name in listOf("paired_room", "paired_room_wifi")) {
            context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().putString("origin", origin)
                .putString("device", deviceId).putString("credential", token).putString("replica", replica)
                .putString("card_origin", "http://original-card-marker").commit()
        }
        return context
    }

    private fun clearPairing(context: Context) {
        for (name in listOf("paired_room", "paired_room_wifi", "offline_pairing")) context.getSharedPreferences(name, Context.MODE_PRIVATE)
            .edit().clear().commit()
    }
}
