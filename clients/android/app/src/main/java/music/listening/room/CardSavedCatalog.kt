package music.listening.room

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.net.Uri
import android.provider.DocumentsContract
import org.json.JSONArray

/** Ordered room membership. A file is a verified display name; the card reader resolves its present document. */
internal data class CardSavedSong(val id: String, val title: String, val artist: String, val file: String?, val available: Boolean,
                                  val rejected: Boolean)
internal data class CardSavedPlaylist(val id: String, val marker: String?, val name: String, val target: PlaylistSaveTarget,
                                      val songs: List<CardSavedSong>, val completed: Boolean, val hasRoster: Boolean)

internal object CardSavedCatalog {
    private class Database(context: Context) : SQLiteOpenHelper(context, "card-playlists.sqlite3", null, 2) {
        init { setWriteAheadLoggingEnabled(true) }
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL("""CREATE TABLE playlists(
                id TEXT PRIMARY KEY, folder TEXT NOT NULL, replica TEXT NOT NULL, playlist_key TEXT NOT NULL,
                tree TEXT NOT NULL, name TEXT NOT NULL, marker TEXT NOT NULL, completed INTEGER NOT NULL DEFAULT 0)""")
            db.execSQL("CREATE UNIQUE INDEX playlist_folder ON playlists(folder,replica,playlist_key)")
            db.execSQL("""CREATE TABLE songs(
                playlist TEXT NOT NULL, position INTEGER NOT NULL, member TEXT NOT NULL, title TEXT NOT NULL,
                artist TEXT NOT NULL, available INTEGER NOT NULL, filename TEXT, rejected INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY(playlist,position))""")
            db.execSQL("CREATE INDEX song_member ON songs(playlist,member)")
        }
        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            if (oldVersion < 2) db.execSQL("ALTER TABLE songs ADD COLUMN rejected INTEGER NOT NULL DEFAULT 0")
        }
    }

    private var database: Database? = null
    @Synchronized private fun db(context: Context) =
        database ?: Database(context.applicationContext).also { database = it }

    fun folder(tree: Uri): String {
        val directory = DocumentsContract.getTreeDocumentId(tree).trimEnd('/')
        val suffix = if (directory.substringAfterLast(':').substringAfterLast('/') == CARD_PLAYLIST_FOLDER) ""
            else if (directory.endsWith(":")) CARD_PLAYLIST_FOLDER else "/$CARD_PLAYLIST_FOLDER"
        return "${tree.authority}/$directory$suffix"
    }

    // Waiting for Wi-Fi can be requested on the UI thread, before the room has returned any titles.
    private fun pending(context: Context, tree: Uri) =
        context.applicationContext.getSharedPreferences("card-requests-" + CardSaves.key(folder(tree)), Context.MODE_PRIVATE)

    fun request(context: Context, target: PlaylistSaveTarget, name: String) {
        val room = Room.load(context, homeWifi = true, expectedReplica = target.replica)
        val marker = room?.let { CardSaves.playlistMarker(it.cardOrigin, target.key) }
        val header = JSONArray(listOf(target.replica, target.key, target.card.toString(), name, marker)).toString()
        pending(context, target.card).edit().putString(requestKey(target), header).apply()
    }

    private fun requestKey(target: PlaylistSaveTarget) = JSONArray(listOf(target.replica, target.key)).toString()

    fun hasRoster(context: Context, id: String): Boolean =
        db(context).readableDatabase.rawQuery("SELECT 1 FROM playlists WHERE id=?", arrayOf(id)).use { it.moveToFirst() }

    fun savedTrees(context: Context, replica: String): List<Uri> =
        db(context).readableDatabase.rawQuery("SELECT DISTINCT tree FROM playlists WHERE replica=? ORDER BY tree",
            arrayOf(replica)).use { cursor ->
            buildList { while (cursor.moveToNext()) add(Uri.parse(cursor.getString(0))) }
        }

    /** Replace one playlist's roster atomically. Previously verified names also survive an interrupted refresh. */
    fun record(context: Context, target: PlaylistSaveTarget, name: String, marker: String, source: CardTrackList): Map<String, String> {
        val id = CardPlaylistTransfer.statusKey(target.replica, target.key, target.card)
        val sql = db(context).writableDatabase
        val previous = mutableMapOf<String, String>()
        val rejected = mutableSetOf<String>()
        sql.beginTransactionNonExclusive()
        try {
            val destination = folder(target.card)
            val oldId = sql.rawQuery("SELECT id FROM playlists WHERE folder=? AND replica=? AND playlist_key=?",
                arrayOf(destination, target.replica, target.key)).use { if (it.moveToFirst()) it.getString(0) else id }
            sql.rawQuery("""SELECT DISTINCT member,filename,rejected FROM songs
                WHERE playlist=? AND (filename IS NOT NULL OR rejected=1)""", arrayOf(oldId)).use {
                while (it.moveToNext()) {
                    if (it.getInt(2) != 0) rejected.add(it.getString(0)) else previous[it.getString(0)] = it.getString(1)
                }
            }
            sql.execSQL("""INSERT OR REPLACE INTO playlists (id,folder,replica,playlist_key,tree,name,marker)
                VALUES(?,?,?,?,?,?,?)""", arrayOf(id, destination, target.replica, target.key, target.card.toString(), name, marker))
            sql.delete("songs", "playlist=?", arrayOf(oldId))
            sql.compileStatement("INSERT INTO songs (playlist,position,member,title,artist,available,filename,rejected) VALUES(?,?,?,?,?,?,?,?)").use { insert ->
                insert.bindString(1, id)
                source.members.forEachIndexed { position, member ->
                    insert.bindLong(2, position.toLong())
                    insert.bindString(3, member.id)
                    insert.bindString(4, member.title)
                    insert.bindString(5, member.artist)
                    insert.bindLong(6, if (member.track == null) 0L else 1L)
                    val old = previous[member.id]
                    if (old == null) insert.bindNull(7) else insert.bindString(7, old)
                    insert.bindLong(8, if (member.id in rejected) 1L else 0L)
                    insert.executeInsert()
                }
            }
            sql.setTransactionSuccessful()
        } finally { sql.endTransaction() }
        pending(context, target.card).edit().remove(requestKey(target)).apply()
        return previous
    }

    fun file(context: Context, id: String, member: String, filename: String?) {
        val rejected = if (filename == null) 1 else 0
        db(context).writableDatabase.execSQL("""UPDATE songs SET filename=?,rejected=? WHERE playlist=? AND member=?
            AND (filename IS NOT ? OR rejected<>?)""", arrayOf<Any?>(filename, rejected, id, member, filename, rejected))
    }

    fun finish(context: Context, id: String, complete: Boolean) {
        db(context).writableDatabase.execSQL("UPDATE playlists SET completed=? WHERE id=?", arrayOf(if (complete) 1 else 0, id))
    }

    /** Call off the UI thread. Expose only records belonging to the selected Music / Saved playlists folder. */
    fun read(context: Context, tree: Uri): List<CardSavedPlaylist> {
        val plans = mutableMapOf<String, CardSavedPlaylist>()
        for ((key, value) in pending(context, tree).all) {
            val row = JSONArray(value as String)
            val target = PlaylistSaveTarget(row.getString(0), row.getString(1), Uri.parse(row.getString(2)))
            val id = CardPlaylistTransfer.statusKey(target.replica, target.key, target.card)
            val marker = if (row.isNull(4)) null else row.getString(4)
            plans[key] = CardSavedPlaylist(id, marker, row.getString(3), target, emptyList(), false, false)
        }
        val sql = db(context).readableDatabase
        sql.rawQuery("""SELECT p.id,p.marker,p.name,p.replica,p.playlist_key,p.tree,p.completed,
            s.member,s.title,s.artist,s.filename,s.available,s.rejected
            FROM playlists p LEFT JOIN songs s ON p.id=s.playlist WHERE p.folder=?
            ORDER BY p.id,s.position""", arrayOf(folder(tree))).use { cursor ->
            var last: String? = null
            var songs = mutableListOf<CardSavedSong>()
            while (cursor.moveToNext()) {
                val id = cursor.getString(0)
                if (id != last) {
                    songs = mutableListOf()
                    val target = PlaylistSaveTarget(cursor.getString(3), cursor.getString(4), Uri.parse(cursor.getString(5)))
                    val key = requestKey(target)
                    val requested = plans[key]
                    plans[key] = CardSavedPlaylist(requested?.id ?: id, cursor.getString(1), requested?.name ?: cursor.getString(2),
                        requested?.target ?: target, songs, requested == null && cursor.getInt(6) != 0, true)
                    last = id
                }
                if (!cursor.isNull(7)) songs.add(CardSavedSong(cursor.getString(7), cursor.getString(8), cursor.getString(9),
                    cursor.getString(10), cursor.getInt(11) != 0, cursor.getInt(12) != 0))
            }
        }
        return plans.values.toList()
    }
}
