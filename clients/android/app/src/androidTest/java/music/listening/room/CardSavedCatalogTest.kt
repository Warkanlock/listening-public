package music.listening.room

import android.content.Context
import android.provider.DocumentsContract
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class CardSavedCatalogTest {
    @Test fun pendingVerifiedAndMissingMembersSurviveRereadingTheSelectedCard() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val authority = "com.android.externalstorage.documents"
        val root = "${UUID.randomUUID()}:Music"
        val tree = DocumentsContract.buildTreeDocumentUri(authority, root)
        val savedFolder = DocumentsContract.buildTreeDocumentUri(authority, "$root/$CARD_PLAYLIST_FOLDER")
        val other = DocumentsContract.buildTreeDocumentUri(authority, "$root-other")
        val target = PlaylistSaveTarget("replica", "trip", tree)
        val id = CardPlaylistTransfer.statusKey(target.replica, target.key, tree)
        val missing = CardMember("not-in-room", null, "Missing Song", "Singer")
        val song = CardMember("on-card", SaveTrack("/api/audio/9", "Track", "Singer", "", 120.0))
        val filename = "Singer - Track [${"a".repeat(64)}].mp3"
        val source = CardTrackList(listOf(missing, song, song))
        CardSavedCatalog.request(app, target, "Trip")
        try {
            val queued = CardSavedCatalog.read(app, savedFolder).single()
            assertEquals(id, queued.id)
            assertEquals("Trip", queued.name)
            assertTrue(queued.songs.isEmpty())
            assertFalse(queued.completed)
            assertTrue(CardSavedCatalog.read(app, other).isEmpty())

            assertTrue(CardSavedCatalog.record(app, target, "Trip", "original-marker", source).isEmpty())
            CardSavedCatalog.file(app, id, song.id, filename)
            val playlist = CardSavedCatalog.read(app, savedFolder).single()
            assertEquals(target, playlist.target)
            assertEquals("original-marker", playlist.marker)
            assertEquals(listOf("Missing Song", "Track", "Track"), playlist.songs.map { it.title })
            assertEquals(listOf("Singer", "Singer", "Singer"), playlist.songs.map { it.artist })
            assertEquals(listOf(false, true, true), playlist.songs.map { it.available })
            assertEquals(listOf(null, filename, filename), playlist.songs.map { it.file })
            assertFalse(playlist.completed)

            // A room refresh may reorder or repeat entries. Only the verified identity follows its file.
            val refreshed = CardTrackList(listOf(song, missing))
            assertEquals(mapOf(song.id to filename), CardSavedCatalog.record(app, target, "Trip", "original-marker", refreshed))
            assertEquals(listOf(filename, null), CardSavedCatalog.read(app, tree).single().songs.map { it.file })
            CardSavedCatalog.file(app, id, song.id, null)
            assertEquals(listOf(null, null), CardSavedCatalog.read(app, tree).single().songs.map { it.file })
        } finally {
            app.openOrCreateDatabase("card-playlists.sqlite3", Context.MODE_PRIVATE, null).use { db ->
                db.delete("songs", "playlist=?", arrayOf(id))
                db.delete("playlists", "id=?", arrayOf(id))
            }
        }
    }
}
