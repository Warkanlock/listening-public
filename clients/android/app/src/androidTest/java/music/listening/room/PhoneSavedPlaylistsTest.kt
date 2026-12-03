package music.listening.room

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PhoneSavedPlaylistsTest {
    @Test fun previewShowsVerifiedMusicAndCurrentTransferAndOpensTheOriginalMember() {
        val songs = (1..5).map { index ->
            SavedCardSong("Song $index", "Band", "s$index",
                if (index == 1) CardEntry("file", "First.mp3", folder = false) else null,
                available = index != 2)
        }
        val playlist = SavedCardPlaylist("Train", "abc", null, songs)
        val transfer = PlaylistSaveProgress("save", "Train", trackId = "s5")
        val selected = mutableListOf<Int?>()
        val rows = playlistPreview(playlist, transfer) { selected.add(it) }

        assertEquals(listOf("Train", "Song 1", "Song 2", "Song 5"), rows.map(Entry::title))
        assertEquals(listOf("Ready offline · Band", "Waiting for room audio · Band", "Saving… · Band"),
            rows.drop(1).map(Entry::subtitle))
        rows.forEach { it.open!!.invoke() }
        assertEquals(listOf(null, 0, 1, 4), selected)
    }
}
