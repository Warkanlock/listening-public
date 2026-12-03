package music.listening.room

import androidx.test.core.app.ApplicationProvider
import android.content.Context
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RoomExtensionInventoryTest {
    @Test fun pairedAndOwnerInventoriesIncludeSharingAndDistinguishUnavailableFromEmpty() {
        MockWebServer().use { server ->
            server.start()
            val context = ApplicationProvider.getApplicationContext<Context>()
            val origin = server.url("/").toString().removeSuffix("/")
            val room = Room(origin, "device", "fixture", RoomNetwork(context, origin), observeReachability = false)
            val sharing = """{"id":"sharing","name":"Folder sharing","version":"1","enabled":true,"ready":true,"capabilities":["share"]}"""
            server.enqueue(MockResponse().setResponseCode(403))
            server.enqueue(MockResponse().setBody("""{"installed":[$sharing],"inventory_available":true}"""))
            val member = room.extensionInventory(MetadataRequest())
            assertEquals("/api/extensions", server.takeRequest().path)
            assertEquals("/api/extensions/sources", server.takeRequest().path)
            assertEquals(listOf(RoomPlugin("sharing", "Folder sharing", "1", "Enabled")), member.plugins)
            assertFalse(member.ownerCatalog)
            assertNull(member.note)

            server.enqueue(MockResponse().setBody("""{"installed":[$sharing],"available":[{"id":"sharing","version":"2"},{"id":"search-only","version":"1"}]}"""))
            val owner = room.extensionInventory(MetadataRequest())
            assertTrue(owner.ownerCatalog)
            assertEquals(member.plugins + RoomPlugin("search-only", "search-only", "1", "Available to install"), owner.plugins)
            assertNull(owner.note)

            for ((known, note) in listOf(true to "No extensions installed.", false to "Installed list unavailable.")) {
                server.enqueue(MockResponse().setResponseCode(403))
                server.enqueue(MockResponse().setBody("""{"installed":[],"inventory_available":$known}"""))
                assertEquals(note, room.extensionInventory(MetadataRequest()).note)
            }
        }
    }
}
