package music.listening.room

import android.content.Context
import android.content.SharedPreferences
import android.database.sqlite.SQLiteException
import android.net.Uri
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.os.OperationCanceledException
import android.provider.DocumentsContract
import java.util.concurrent.Executor

internal data class ReadableMusicFolder(val tree: Uri, val writable: Boolean)

internal data class PhoneCardIndex(val entries: List<Entry>, val playlists: List<SavedCardPlaylist>)

/** Local song previews for Downloads and On this phone. The folder browser owns full lists and playback. */
internal class PhoneSavedPlaylists(
    private val context: Context,
    private val replica: String,
    private val executor: Executor,
    private val render: (List<Entry>, List<SavedCardPlaylist>) -> Unit,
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
        executor.execute {
            val index = try {
                readIndex(transfers, signal)
            } catch (_: OperationCanceledException) {
                return@execute
            } catch (_: SQLiteException) {
                val retry = Entry("Couldn’t read saved playlists", "Tap to retry", destination = true, open = ::invalidate)
                PhoneCardIndex(listOf(retry), emptyList())
            }
            main.post {
                if (reading === signal) {
                    reading = null
                    render(index.entries, index.playlists)
                    if (dirty) invalidate()
                }
            }
        }
    }

    private fun readableFolders() = context.contentResolver.persistedUriPermissions.mapNotNull { grant ->
        val tree = grant.uri
        if (grant.isReadPermission && tree.authority == "com.android.externalstorage.documents" && DocumentsContract.isTreeUri(tree))
            ReadableMusicFolder(tree, grant.isWritePermission) else null
    }

    internal fun readIndex(transfers: List<PlaylistSaveProgress>, signal: CancellationSignal,
                           grants: List<ReadableMusicFolder> = readableFolders()): PhoneCardIndex {
        val roots = buildList {
            addAll(transfers.mapNotNull { it.target }.filter { it.replica == replica }.map { it.card })
            for (key in listOf("saved_browse_tree", "sd_tree", "tree")) {
                folders.getString(key, null)?.let { add(Uri.parse(it)) }
            }
            addAll(CardSavedCatalog.savedTrees(context, replica))
        }.distinct()
        // Music and Music/Saved playlists may have separate Android grants for the same folder.
        fun folderId(tree: Uri) = try { CardSavedCatalog.folder(tree) } catch (_: IllegalArgumentException) { tree.toString() }
        val known = roots.mapTo(mutableSetOf(), ::folderId)
        val oldSaveKeys = saves.all.keys
        // The export picker takes a write grant. The general file browser takes only a read grant.
        val recovered = grants.filter { grant ->
            grant.writable || folderId(grant.tree) in known ||
                oldSaveKeys.any { it.startsWith(CardPlaylistTransfer.statusKey(replica, "", grant.tree)) }
        }.map { it.tree }
        val foldersById = (roots + recovered).distinct().groupBy(::folderId)
        val selected = mutableListOf<SavedCardPlaylist>()
        val rows = buildList {
            for ((folder, aliases) in foldersById) {
                var readable = false
                for (tree in aliases) {
                    signal.throwIfCanceled()
                    val playlists = try {
                        CardPlaylistStorage.savedPlaylists(context, tree, signal, replica)
                    } catch (cancelled: OperationCanceledException) { throw cancelled }
                    catch (_: Exception) { continue }
                    readable = true
                    if (playlists.isEmpty()) continue
                    selected.addAll(playlists)
                    for (playlist in playlists) {
                        val live = transfers.firstOrNull { it.target != null && it.target == playlist.target }
                        addAll(playlistPreview(playlist, live) { index ->
                            val song = index?.let(playlist.songs::get)
                            context.startActivity(CardActivity.savedPlaylist(context, tree, playlist.target,
                                playlist.marker, index, song?.memberId ?: song?.audio?.id, replica))
                        })
                    }
                    break
                }
                if (!readable && folder in known) add(folderUnavailable(aliases.first()))
            }
        }
        return PhoneCardIndex(rows, selected)
    }

    private fun folderUnavailable(tree: Uri) = Entry("Music folder unavailable", "Open Saved playlists to choose a folder",
        destination = true) {
        context.startActivity(CardActivity.savedPlaylist(context, tree, replica = replica))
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
