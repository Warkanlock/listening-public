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

    fun tracks(resolver: ContentResolver, tree: Uri, playlist: CardEntry, audio: Map<String, CardEntry>): List<CardEntry> {
        val uri = DocumentsContract.buildDocumentUriUsingTree(tree, playlist.id)
        return resolver.openInputStream(uri)?.bufferedReader()?.use { input ->
            if (input.readLine() != "#EXTM3U" || input.readLine() != "#LISTENING-PLAYLIST") emptyList()
            else input.lineSequence().mapNotNull(audio::get).filter { it.size != 0L }.toList()
        } ?: throw IOException("Playlist file unavailable")
    }

    fun summary(context: Context): String {
        val prefs = context.getSharedPreferences("card", Context.MODE_PRIVATE)
        val tree = savedTree(prefs) ?: return "Choose a Music folder"
        return try {
            val resolver = context.contentResolver
            val files = playlistEntries(resolver, tree, DocumentsContract.getTreeDocumentId(tree))
            val audio = files.filter { !it.folder && !it.playlist }.associateBy { it.name }
            val playlists = mutableSetOf<String>()
            val songs = mutableMapOf<String, CardEntry>()
            for (file in files.filter { it.playlist }) {
                val present = try { tracks(resolver, tree, file, audio) } catch (_: FileNotFoundException) { continue }
                if (present.isNotEmpty()) {
                    playlists += requireNotNull(file.marker)
                    present.forEach { songs[it.id] = it }
                }
            }
            if (songs.isEmpty()) "No saved playlists" else {
                val size = if (songs.values.all { it.size != null })
                    " · " + Formatter.formatShortFileSize(context, songs.values.sumOf { it.size!! }) else ""
                val lists = if (playlists.size == 1) "1 playlist" else "${playlists.size} playlists"
                val tracks = if (songs.size == 1) "1 song" else "${songs.size} songs"
                "$lists · $tracks$size"
            }
        } catch (_: Exception) { "Music folder unavailable" }
    }
}
