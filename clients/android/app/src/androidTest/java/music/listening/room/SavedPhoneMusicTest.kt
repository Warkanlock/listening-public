package music.listening.room

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SavedPhoneMusicTest {
    @Test fun libraryShortcutReflectsBothStoresAndIncompleteOrUnreadableCard() {
        val app = SavedCollection("playlist:train", "Train", 2, 2)
        val first = SavedCardSong("First", "Band", "a", CardEntry("one", "a.mp3", false), true)
        val next = SavedCardSong("Next", "Band", "b", null, true)
        val target = PlaylistSaveTarget("room", "travel", android.net.Uri.parse("content://example/tree/sd"))
        val partial = SavedCardPlaylist("Travel", "marker", target, listOf(first, next))
        val finished = partial.copy(songs = listOf(first, next.copy(audio = CardEntry("two", "b.mp3", false))), completed = true)
        val empty = SavedPhoneMusic(cardRows = emptyList(), collections = emptyList())
        assertEquals("Reading saved playlists…", empty.copy(cardRows = null).summary())
        assertEquals("No saved playlists", empty.summary())
        assertEquals("1 saved playlist", empty.copy(collections = listOf(app)).summary())
        assertEquals("1 playlist · 1 of 2 songs ready", empty.copy(cardPlaylists = listOf(partial)).summary())
        assertEquals("2 saved playlists", empty.copy(cardPlaylists = listOf(finished), collections = listOf(app)).summary())
        assertEquals("Check music folders", empty.copy(cardRows = listOf(Entry("Unavailable"))).summary())
    }
}
