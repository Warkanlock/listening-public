package music.listening.room

import android.content.Context
import android.database.sqlite.SQLiteDatabase

/** The export name identifies audio bytes, not a mutable catalog position or a display title. */
internal data class CardRecording(val playlist: String, val token: String) {
    companion object {
        private val exported = Regex(""" (?:\[mp3-([a-f0-9]{64})\] )?\[([a-f0-9]{64})\]\.mp3$""")
        fun from(marker: String, filename: String): CardRecording? {
            val match = exported.find(filename) ?: return null
            val conversion = match.groupValues[1]
            return CardRecording(marker, if (conversion.isEmpty()) match.groupValues[2] else "mp3-$conversion")
        }
    }
}

internal class CardHistory(val library: PhoneLibrary) {
    val enabled get() = library.options.getBoolean("card_history", false)
    val status get() = library.options.getString("card_history_status", null)
    fun status(text: String) { library.options.edit().putString("card_history_status", text).apply() }

    companion object {
        fun create(db: SQLiteDatabase) {
            db.execSQL("""CREATE TABLE IF NOT EXISTS card_plays(id TEXT PRIMARY KEY, marker TEXT NOT NULL,
                token TEXT NOT NULL, song TEXT, started REAL NOT NULL, heard INTEGER NOT NULL DEFAULT 0,
                ready INTEGER NOT NULL DEFAULT 0, completed INTEGER NOT NULL DEFAULT 0)""")
            db.execSQL("CREATE TABLE IF NOT EXISTS card_index(token TEXT, song TEXT, PRIMARY KEY(token,song))")
            db.execSQL("CREATE TABLE IF NOT EXISTS card_playlists(marker TEXT PRIMARY KEY)")
        }
        fun forRoom(app: Context, room: Room) = CardHistory(PhoneLibrary.get(app, room.replicaId))
    }

    fun enable(value: Boolean) {
        library.options.edit().putBoolean("card_history", value).remove("card_history_status").commit()
        if (!value) library.write { db ->
            db.delete("card_plays", "ready=0 AND heard=0", null)
            db.execSQL("UPDATE card_plays SET ready=1 WHERE ready=0")
        }
    }

    fun knowsPlaylist(marker: String) = library.readableDatabase.rawQuery(
        "SELECT 1 FROM card_playlists WHERE marker=?", arrayOf(marker)).use { it.moveToFirst() }

    fun rememberPlaylist(marker: String) = library.write {
        it.execSQL("INSERT OR IGNORE INTO card_playlists VALUES(?)", arrayOf(marker))
    }

    fun start(recording: CardRecording, id: String, resume: String?, started: Double): String = library.write { db ->
        if (resume != null && db.rawQuery("SELECT 1 FROM card_plays WHERE id=? AND marker=? AND token=? AND ready=0",
                arrayOf(resume, recording.playlist, recording.token)).use { it.moveToFirst() }) return@write resume
        // A fresh play settles the last checkpoint left by a killed player.
        db.delete("card_plays", "ready=0 AND heard=0", null)
        db.execSQL("UPDATE card_plays SET ready=1 WHERE ready=0")
        db.execSQL("INSERT INTO card_plays(id,marker,token,started) VALUES(?,?,?,?)",
            arrayOf(id, recording.playlist, recording.token, started))
        id
    }

    fun checkpoint(id: String, elapsed: Long, finished: Boolean = false, completed: Boolean = false) = library.write { db ->
        db.execSQL("UPDATE card_plays SET heard=heard+?,ready=?,completed=? WHERE id=? AND ready=0",
            arrayOf(elapsed, if (finished) 1 else 0, if (completed) 1 else 0, id))
        if (finished) db.delete("card_plays", "id=? AND heard=0", arrayOf(id))
    }

    fun pendingCount() = library.readableDatabase.rawQuery(
        "SELECT count(*) FROM card_plays WHERE ready=1", null).use { it.moveToFirst(); it.getInt(0) }

    fun pending(): List<PendingListen> = library.write { db ->
        // Freeze the resolved catalog key before the first POST, including across a lost acknowledgement.
        db.execSQL("""UPDATE card_plays SET song=(SELECT min(i.song) FROM card_index i
            WHERE i.token=card_plays.token GROUP BY i.token HAVING count(*)=1)
            WHERE song IS NULL AND ready=1 AND marker IN (SELECT marker FROM card_playlists)""")
        db.rawQuery("""SELECT id,song,started,heard,completed FROM card_plays WHERE ready=1 AND song IS NOT NULL
            ORDER BY started LIMIT 500""", null).use { rows ->
            buildList { while (rows.moveToNext()) add(PendingListen(rows.getString(0), rows.getString(1),
                rows.getDouble(2), rows.getLong(3) / 1000.0, rows.getInt(4) != 0, true)) }
        }
    }

    fun clear(ids: Set<String>) = library.write { db ->
        for (id in ids) db.delete("card_plays", "id=? AND ready=1", arrayOf(id))
    }

    /** Install a complete metadata index atomically. No audio is copied. */
    fun replaceIndex(entries: List<Pair<String, String>>, markers: Set<String>) = library.write { db ->
        db.delete("card_index", null, null)
        db.compileStatement("INSERT OR IGNORE INTO card_index VALUES(?,?)").use { insert ->
            for ((token, key) in entries) {
                insert.bindString(1, token); insert.bindString(2, key); insert.executeInsert()
            }
        }
        for (marker in markers) db.execSQL("INSERT OR IGNORE INTO card_playlists VALUES(?)", arrayOf(marker))
    }
}
