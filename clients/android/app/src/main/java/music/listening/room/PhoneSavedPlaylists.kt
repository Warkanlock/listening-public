package music.listening.room

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.os.OperationCanceledException
import java.util.concurrent.Executor

/** Local song previews for Downloads and On this phone. The folder browser owns full lists and playback. */
internal class PhoneSavedPlaylists(
    private val context: Context,
    private val executor: Executor,
    private val render: (List<Entry>) -> Unit,
) {
    private val folders = context.getSharedPreferences("card", Context.MODE_PRIVATE)
    private val saves = context.getSharedPreferences("card_saves", Context.MODE_PRIVATE)
    private val main = Handler(Looper.getMainLooper())
    private var started = false
    private var reading: CancellationSignal? = null
    private var dirty = false
    private var scheduled = false
    private val read = Runnable { scheduled = false; reload() }
    private val prefsChanged = SharedPreferences.OnSharedPreferenceChangeListener { prefs, key ->
        if (prefs === saves || key == null || key == "sd_tree" || key == "saved_browse_tree" || key == "tree")
            invalidate()
    }
    private var active = emptyList<PlaylistSaveProgress>()
    private val transfersChanged: (List<PlaylistSaveProgress>) -> Unit = { updates ->
        // Song readiness and stage affect rows. Encoder ticks only affect the progress strip.
        val rows = updates.map { it.copy(encodingPercent = null) }
        if (active != rows) {
            active = rows
            invalidate()
        }
    }

    fun start() {
        if (started) return
        started = true
        folders.registerOnSharedPreferenceChangeListener(prefsChanged)
        saves.registerOnSharedPreferenceChangeListener(prefsChanged)
        PlaylistSaveTransfers.observe(transfersChanged)
        invalidate()
    }

    fun stop() {
        started = false
        folders.unregisterOnSharedPreferenceChangeListener(prefsChanged)
        saves.unregisterOnSharedPreferenceChangeListener(prefsChanged)
        PlaylistSaveTransfers.remove(transfersChanged)
        main.removeCallbacks(read)
        scheduled = false
        reading?.cancel()
        reading = null
    }

    private fun invalidate() {
        dirty = true
        if (started && reading == null && !scheduled) {
            scheduled = true
            main.postDelayed(read, 100)
        }
    }

    private fun reload() {
        if (!started || reading != null) return
        dirty = false
        val signal = CancellationSignal()
        reading = signal
        val transfers = active
        val trees = (transfers.mapNotNull { it.target?.card } +
            listOfNotNull(CardPlaylistStorage.savedTree(folders), folders.getString("sd_tree", null)?.let(Uri::parse)))
        executor.execute {
            val entries = buildList {
                val visited = mutableSetOf<String>()
                for (tree in trees) {
                    try {
                        if (!visited.add(CardSavedCatalog.folder(tree))) continue
                        for (playlist in CardPlaylistStorage.savedPlaylists(context, tree, signal)) {
                            val live = transfers.firstOrNull { it.target != null && it.target == playlist.target }
                            addAll(playlistPreview(playlist, live) { index ->
                                val song = index?.let(playlist.songs::get)
                                context.startActivity(CardActivity.savedPlaylist(context, tree, playlist.target,
                                    playlist.marker, index, song?.memberId ?: song?.audio?.id))
                            })
                        }
                    } catch (_: OperationCanceledException) { return@execute }
                    catch (_: Exception) { add(folderUnavailable(tree)) }
                }
            }
            main.post {
                if (reading === signal) {
                    reading = null
                    render(entries)
                    if (dirty) invalidate()
                }
            }
        }
    }

    private fun folderUnavailable(tree: Uri) = Entry("Music folder unavailable", "Open Saved playlists to choose a folder",
        destination = true) {
        context.startActivity(CardActivity.savedPlaylist(context, tree, null, null))
    }
}

internal fun playlistPreview(
    playlist: SavedCardPlaylist, live: PlaylistSaveProgress?, open: (Int?) -> Unit,
): List<Entry> = buildList {
    add(Entry(playlist.name, playlist.countLabel(live), destination = true, leadingMark = Mark.ALBUM) { open(null) })
    val preview = playlist.songs.indices.take(3).toMutableList()
    val current = live?.trackId?.let { id -> playlist.songs.indexOfFirst { it.memberId == id && it.audio == null } }
    if (current != null && current >= 0 && current !in preview) preview[preview.lastIndex] = current
    for (i in preview) {
        val song = playlist.songs[i]
        add(Entry(song.title, listOf(song.status(live), song.artist).filter(String::isNotBlank).joinToString(" · "),
            leadingMark = if (song.audio != null) Mark.PLAY else Mark.DOWNLOAD) { open(i) })
    }
}
