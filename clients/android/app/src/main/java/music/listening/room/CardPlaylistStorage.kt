package music.listening.room

import android.content.ContentResolver
import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.os.CancellationSignal
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.text.format.Formatter
import java.io.FileNotFoundException
import java.io.IOException

private val playlistName = Regex(""".+ \[([a-f0-9]{20})\]( \(\d+\))?\.m3u8""")
private val audioTypes = setOf("flac", "mp3", "m4a", "aac", "ogg", "opus", "wav")

internal data class CardEntry(val id: String, val name: String, val folder: Boolean, val size: Long? = null) {
    val marker = if (!folder && name.endsWith(".m3u8")) playlistName.matchEntire(name)?.groupValues?.get(1) else null
    val playlist get() = marker != null
    val title get() = if (folder) name else name.substringBeforeLast('.', name)
        .replace(Regex("""(?: \[mp3-[a-f0-9]{64}\])? \[([a-f0-9]{20}|[a-f0-9]{64})\]( \(\d+\))?$"""), "")
}

internal data class SavedCardSong(
    val title: String, val artist: String, val memberId: String?, val audio: CardEntry?, val available: Boolean,
) {
    fun status(transfer: PlaylistSaveProgress?): String = when {
        audio != null -> "Ready offline"
        memberId != null && memberId == transfer?.trackId -> "Saving…"
        !available -> "Waiting for room audio"
        transfer != null -> "Queued"
        else -> "Not yet saved"
    }
}

internal data class SavedCardPlaylist(
    val name: String, val marker: String?, val target: PlaylistSaveTarget?, val songs: List<SavedCardSong>,
    val awaitingRoster: Boolean = false, val completed: Boolean = false,
) {
    val ready = songs.count { it.audio != null }
    val waitingToSave = songs.count { it.audio == null && it.available }
    val missingFromRoom = songs.count { it.audio == null && !it.available }
    val id = target?.let { CardPlaylistTransfer.statusKey(it.replica, it.key, it.card) } ?: requireNotNull(marker)

    fun countLabel(live: PlaylistSaveProgress?): String = when {
        target == null || (awaitingRoster && songs.isNotEmpty()) -> if (ready == 1) "1 saved song" else "$ready saved songs"
        awaitingRoster && songs.isEmpty() -> if (live?.queued == true) "Queued for microSD" else "Waiting for playlist songs"
        songs.isEmpty() -> "Empty playlist"
        completed && ready == songs.size -> if (ready == 1) "Saved · 1 song" else "Saved · $ready songs"
        else -> "$ready of ${songs.size} songs ready"
    }
}

internal object CardPlaylistStorage {
    fun savedTree(prefs: SharedPreferences): Uri? =
        (prefs.getString("saved_browse_tree", null) ?: prefs.getString("sd_tree", null)
            ?: prefs.getString("tree", null))?.let(Uri::parse)

    fun playlistEntries(resolver: ContentResolver, tree: Uri, parent: String, signal: CancellationSignal? = null): List<CardEntry> {
        val children = entries(resolver, tree, parent, signal)
        if (parent.substringAfterLast(':').substringAfterLast('/') == CARD_PLAYLIST_FOLDER) return children
        val folder = children.firstOrNull { it.folder && it.name == CARD_PLAYLIST_FOLDER } ?: return emptyList()
        return entries(resolver, tree, folder.id, signal)
    }

    fun entries(resolver: ContentResolver, tree: Uri, parent: String, signal: CancellationSignal? = null): List<CardEntry> {
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parent)
        val fields = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE)
        return resolver.query(uri, fields, null, null, null, signal)?.use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    signal?.throwIfCanceled()
                    val name = cursor.getString(1) ?: continue
                    if (name.startsWith(".")) continue
                    val type = cursor.getString(2).orEmpty()
                    val entry = CardEntry(cursor.getString(0), name, type == Document.MIME_TYPE_DIR,
                        if (cursor.isNull(3)) null else cursor.getLong(3))
                    if (entry.folder || entry.playlist || type.startsWith("audio/") || name.substringAfterLast('.').lowercase() in audioTypes)
                        add(entry)
                }
            }
        } ?: throw IOException("Music folder unavailable")
    }

    private fun manifestSongs(resolver: ContentResolver, tree: Uri, playlist: CardEntry,
                              audio: Map<String, CardEntry>): List<SavedCardSong>? {
        val uri = DocumentsContract.buildDocumentUriUsingTree(tree, playlist.id)
        val stream = resolver.openInputStream(uri) ?: throw IOException("Playlist file unavailable")
        return stream.bufferedReader().use { input ->
            if (input.readLine() != "#EXTM3U" || input.readLine() != "#LISTENING-PLAYLIST") return@use null
            buildList {
                var member: String? = null
                for (line in input.lineSequence()) {
                    if (line.startsWith("#LISTENING-TRACK ")) member = line.substringAfter(' ')
                    else if (!line.startsWith('#')) {
                        audio[line]?.takeIf { it.size != 0L }?.let {
                            val title = it.title
                            add(SavedCardSong(title.substringAfter(" - "), title.substringBefore(" - ", ""), member, it, true))
                        }
                        member = null
                    }
                }
            }
        }
    }

    fun tracks(resolver: ContentResolver, tree: Uri, playlist: CardEntry, audio: Map<String, CardEntry>): List<CardEntry> =
        manifestSongs(resolver, tree, playlist, audio).orEmpty().mapNotNull { it.audio }

    fun savedPlaylist(context: Context, target: PlaylistSaveTarget, signal: CancellationSignal): SavedCardPlaylist? {
        val playlists = savedPlaylists(context, target.card, signal, target.replica, forMicroSdSave = true)
        val marker = marker(context, target.replica, target.key)
        return playlists.firstOrNull { it.target?.key == target.key }
            ?: playlists.firstOrNull { marker != null && it.marker == marker }
    }

    fun marker(context: Context, replica: String, key: String): String? =
        Room.load(context, homeWifi = true, expectedReplica = replica)?.let { CardSaves.playlistMarker(it.cardOrigin, key) }

    fun savedPlaylists(context: Context, tree: Uri, signal: CancellationSignal? = null, replica: String? = null,
                       forMicroSdSave: Boolean = false): List<SavedCardPlaylist> {
        val resolver = context.contentResolver
        val files = playlistEntries(resolver, tree, DocumentsContract.getTreeDocumentId(tree), signal)
        val audio = files.filter {
            !it.folder && !it.playlist && it.size != 0L && (!forMicroSdSave || it.name.endsWith(".mp3", ignoreCase = true))
        }.associateBy { it.name }
        val manifests = mutableMapOf<String, SavedCardPlaylist>()
        for (file in files.filter { it.playlist }) {
            signal?.throwIfCanceled()
            val marker = requireNotNull(file.marker)
            val songs = try { manifestSongs(resolver, tree, file, audio) ?: continue } catch (_: FileNotFoundException) { continue }
            if (songs.isNotEmpty() || marker !in manifests) manifests[marker] = SavedCardPlaylist(file.title, marker, null, songs)
        }
        val playlists = mutableListOf<SavedCardPlaylist>()
        for (saved in CardSavedCatalog.read(context, tree)) {
            signal?.throwIfCanceled()
            if (replica != null && saved.target.replica != replica) continue
            val published = manifests.remove(saved.marker)
            if (saved.completed && saved.songs.isNotEmpty() && published == null) continue
            val old = published?.songs.orEmpty()
            val byMember = old.filter { it.memberId != null }.associateBy { it.memberId }
            val songs = saved.songs.map {
                val track = when {
                    it.rejected -> null
                    it.file != null -> audio[it.file]
                    else -> byMember[it.id]?.audio
                }
                SavedCardSong(it.title, it.artist, it.id, track, it.available)
            }
            val known = songs.mapNotNullTo(mutableSetOf()) { it.audio?.id }
            for (member in saved.songs) {
                if (member.rejected) byMember[member.id]?.audio?.id?.let(known::add)
            }
            val retained = when {
                !saved.hasRoster -> old
                // Save progress and playback use the current roster once the Room supplies it.
                songs.isEmpty() || forMicroSdSave -> emptyList()
                else -> old.filter { it.memberId == null && it.audio?.id !in known }
            }
            playlists += SavedCardPlaylist(saved.name, saved.marker, saved.target, songs + retained, !saved.hasRoster, saved.completed)
        }
        return (playlists + manifests.values).sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name })
    }

    fun summary(context: Context): String {
        val prefs = context.getSharedPreferences("card", Context.MODE_PRIVATE)
        val tree = savedTree(prefs) ?: return "Choose a Music folder"
        return try {
            val playlists = savedPlaylists(context, tree).filter { it.target != null || it.ready > 0 }
            if (playlists.isEmpty()) return "No saved playlists"
            val count = if (playlists.size == 1) "1 playlist" else "${playlists.size} playlists"
            val files = playlists.flatMap { it.songs }.mapNotNull { it.audio }.distinctBy { it.id }
            val missing = playlists.flatMap { p ->
                p.songs.filter { it.audio == null }.map { p.target?.replica to it.memberId }
            }.distinct().size
            val tracks = when {
                missing > 0 -> "${files.size} of ${files.size + missing} songs ready"
                files.isEmpty() -> if (playlists.any { it.awaitingRoster }) "Waiting for playlist songs" else "0 songs"
                files.size == 1 -> "1 song"
                else -> "${files.size} songs"
            }
            val size = if (files.isNotEmpty() && files.all { it.size != null })
                " · " + Formatter.formatShortFileSize(context, files.sumOf { it.size!! }) else ""
            "$count · $tracks$size"
        } catch (_: Exception) { "Music folder unavailable" }
    }
}
