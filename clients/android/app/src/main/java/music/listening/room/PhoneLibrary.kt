package music.listening.room

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID
import kotlin.concurrent.read

private const val CHUNK = 128 * 1024
internal const val MAX_IMPORT = 512L * 1024 * 1024

/** One app-private SQLite replica per pairing. A committed original always has all its chunks. */
internal class PhoneLibrary private constructor(val app: Context, val device: String) :
    SQLiteOpenHelper(app, "phone-${UUID.fromString(device)}.sqlite3", null, 4) {
    val options = app.getSharedPreferences("offline-$device", Context.MODE_PRIVATE)
    var enabled: Boolean
        get() = options.getBoolean("enabled", false)
        set(value) { options.edit().putBoolean("enabled", value).apply() }
    val needsCollectionVerification get() = enabled || options.contains("collection") || options.contains("card_history")

    var local: Boolean
        get() = enabled && options.getBoolean("local", true)
        set(value) { options.edit().putBoolean("local", value).apply() }

    var fullLibrary: Boolean
        get() = options.getBoolean("full-library", true)
        set(value) { options.edit().putBoolean("full-library", value).apply() }

    val partials get() = File(app.filesDir, "replica-parts-$device")

    private val changes = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()
    fun observe(listener: () -> Unit) = changes.addIfAbsent(listener)
    fun unobserve(listener: () -> Unit) = changes.remove(listener)
    private fun changed() { changes.forEach { it() } }

    init { setWriteAheadLoggingEnabled(true) }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE originals(hash TEXT PRIMARY KEY, size INTEGER NOT NULL, suffix TEXT NOT NULL, imported INTEGER DEFAULT 0, seen TEXT)")
        db.execSQL("CREATE TABLE chunks(hash TEXT, part INTEGER, bytes BLOB NOT NULL, PRIMARY KEY(hash,part)) WITHOUT ROWID")
        db.execSQL("CREATE TABLE songs(key TEXT PRIMARY KEY, title TEXT, artist TEXT, album TEXT, details TEXT NOT NULL, hash TEXT, wanted TEXT, round TEXT, ref TEXT)")
        db.execSQL("CREATE INDEX song_audio ON songs(hash)")
        db.execSQL("CREATE INDEX song_ref ON songs(ref)")
        db.execSQL(LISTENS_SCHEMA)
        createOfflineTables(db)
        CardHistory.create(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, old: Int, new: Int) {
        if (old < 2) {
            // ADR 0017: the listen log, and the session ref each song came
            // from, so a buffered queue track can find its replica identity.
            db.execSQL("ALTER TABLE songs ADD COLUMN ref TEXT")
            db.execSQL("CREATE INDEX song_ref ON songs(ref)")
            db.execSQL(LISTENS_SCHEMA)
        }
        if (old < 3) createOfflineTables(db)
        if (old < 4) CardHistory.create(db)
    }

    private fun createOfflineTables(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE catalog_refs(ref TEXT PRIMARY KEY, song TEXT NOT NULL)")
        db.execSQL("""INSERT INTO catalog_refs SELECT ref,key FROM songs WHERE ref IS NOT NULL GROUP BY ref HAVING count(*)=1""")
        db.execSQL("CREATE TABLE recent(song TEXT PRIMARY KEY, started REAL NOT NULL)")
        db.execSQL("INSERT INTO recent SELECT song,MAX(started) FROM listens GROUP BY song")
        db.execSQL("CREATE TABLE collections(id TEXT PRIMARY KEY, title TEXT NOT NULL)")
        db.execSQL("""CREATE TABLE members(collection TEXT, position INTEGER, ref TEXT, title TEXT,
            artist TEXT, song TEXT, PRIMARY KEY(collection,position))""")
        db.execSQL("CREATE INDEX member_song ON members(song)")
    }

    private val lifecycle = java.util.concurrent.locks.ReentrantReadWriteLock()
    @Volatile private var retired = false

    internal fun <T> write(block: (SQLiteDatabase) -> T): T = lifecycle.read { writeTransaction(block) }

    private fun retire() {
        val lock = lifecycle.writeLock()
        lock.lock()
        try { retired = true; close() } finally { lock.unlock() }
    }

    private fun <T> writeTransaction(block: (SQLiteDatabase) -> T): T {
        check(!retired) { "Phone library disconnected." }
        val db = writableDatabase
        db.beginTransactionNonExclusive()
        try {
            val result = block(db)
            db.setTransactionSuccessful()
            return result
        } finally { db.endTransaction() }
    }

    fun bind(collection: String) {
        require(collection.matches(Regex("[a-f0-9]{32}"))) { "Invalid collection identity." }
        val previous = options.getString("collection", null)
        require(previous == null || previous == collection) { "This server now serves another collection. Your phone copy is safe." }
        if (previous == null) check(options.edit().putString("collection", collection).commit())
    }

    fun has(hash: String) = readableDatabase.rawQuery("SELECT 1 FROM originals WHERE hash=?", arrayOf(hash)).use { it.moveToFirst() }

    private fun saveSong(db: SQLiteDatabase, track: JSONObject, hash: String?) {
        val values = ContentValues().apply {
            put("key", track.getString("key")); put("title", track.getString("title"))
            put("artist", track.optString("artist")); put("album", track.optString("album"))
            put("details", track.toString())
            // The shared session addresses a song as its catalog index or
            // custom-<id>; the audio path is where a replica row states it.
            val ref = AUDIO_REF.find(track.optString("audio"))?.let(::audioRef)
                ?: track.optString("id").takeIf { it.toIntOrNull() != null }
            put("ref", ref)
        }
        db.insertWithOnConflict("songs", null, values, SQLiteDatabase.CONFLICT_IGNORE)
        if (hash != null) values.put("hash", hash)
        db.update("songs", values, "key=?", arrayOf(track.getString("key")))
    }

    fun catalogPage(tracks: org.json.JSONArray, round: String) = write { db ->
        for (i in 0 until tracks.length()) {
            val track = tracks.getJSONObject(i)
            val hash = track.optJSONObject("original")?.getString("hash")
            if (hash != null) db.execSQL("UPDATE originals SET seen=? WHERE hash=?", arrayOf(round, hash))
            saveSong(db, track, hash?.takeIf(::has))
            db.execSQL("UPDATE songs SET round=?,wanted=? WHERE key=?", arrayOf(round, hash, track.getString("key")))
        }
    }

    val selectionRevision = java.util.concurrent.atomic.AtomicLong()

    fun pendingRefs() = readableDatabase.rawQuery("""SELECT m.ref FROM members m
        JOIN collections c ON c.id=m.collection LEFT JOIN songs s ON s.key=m.song WHERE s.hash IS NULL
        ORDER BY c.rowid DESC, m.position""", null).use { rows ->
        buildSet { while (rows.moveToNext()) add(rows.getString(0)) }
    }

    // New and retried collections use the newest rowid, including after process restart.
    fun prioritizeCollection(id: String) = write { db ->
        db.execSQL("INSERT OR REPLACE INTO collections SELECT id,title FROM collections WHERE id=?", arrayOf(id))
    }.also { selectionRevision.incrementAndGet() }

    /** A room can reuse a numerical ref. Preserve a member's stable key once known. */
    fun selectOriginal(track: JSONObject, round: String): Boolean {
        val ref = AUDIO_REF.matchEntire(track.optString("audio"))?.let(::audioRef) ?: return false
        val key = track.getString("key")
        val match = """ref=? AND (song=? OR (song IS NULL AND title=? COLLATE NOCASE
            AND (artist='' OR artist=? COLLATE NOCASE)))"""
        val args = arrayOf(ref, key, track.getString("title"), track.optString("artist"))
        val selected = write { db ->
            if (!db.rawQuery("SELECT 1 FROM members WHERE $match LIMIT 1", args).use { it.moveToFirst() })
                return@write false
            db.execSQL("UPDATE members SET song=? WHERE $match", arrayOf(key, *args))
            catalogPage(org.json.JSONArray().put(track), round)
            true
        }
        if (selected && has(track.getJSONObject("original").getString("hash"))) changed()
        return selected
    }

    fun saveCollection(id: String, title: String, tracks: List<JSONObject>) = write { db ->
        db.execSQL("INSERT OR REPLACE INTO collections VALUES(?,?)", arrayOf(id, title))
        db.delete("members", "collection=?", arrayOf(id))
        tracks.forEachIndexed { index, track ->
            db.execSQL("INSERT INTO members(collection,position,ref,title,artist) VALUES(?,?,?,?,?)",
                arrayOf(id, index, track.getString("ref"), track.getString("title"), track.optString("artist")))
        }
        resolveMembers(db)
    }.also { selectionRevision.incrementAndGet(); changed() }

    private fun resolveMembers(db: SQLiteDatabase) {
        db.execSQL("""UPDATE members SET song=(SELECT s.key FROM catalog_refs r JOIN songs s ON s.key=r.song WHERE r.ref=members.ref
            AND s.title=members.title COLLATE NOCASE AND (members.artist='' OR s.artist=members.artist COLLATE NOCASE)
            ORDER BY s.rowid DESC LIMIT 1) WHERE song IS NULL""")
    }

    fun finishCatalog(round: String) = write { db ->
        db.execSQL("DELETE FROM catalog_refs")
        db.execSQL("""INSERT INTO catalog_refs SELECT ref,key FROM songs WHERE round=? AND ref IS NOT NULL
            GROUP BY ref HAVING count(*)=1""", arrayOf(round))
        resolveMembers(db)
    }.also { weeklySelection = null }

    fun collections(id: String? = null) = readableDatabase.rawQuery("""SELECT c.id,c.title,count(m.position),count(s.hash)
        FROM collections c LEFT JOIN members m ON m.collection=c.id LEFT JOIN songs s ON s.key=m.song
        ${if (id == null) "" else "WHERE c.id=?"}
        GROUP BY c.id ORDER BY c.title COLLATE NOCASE""", id?.let { arrayOf(it) }).use { rows ->
        buildList { while (rows.moveToNext()) add(SavedCollection(rows.getString(0), rows.getString(1), rows.getInt(2), rows.getInt(3))) }
    }

    fun collectionTracks(id: String) = readableDatabase.rawQuery("""SELECT m.title,m.artist,s.details,s.hash,m.position
        FROM members m LEFT JOIN songs s ON s.key=m.song WHERE collection=? ORDER BY position""", arrayOf(id)).use { rows ->
        buildList {
            while (rows.moveToNext()) {
                val track = rows.getString(2)?.let(::JSONObject) ?: JSONObject()
                    .put("title", rows.getString(0)).put("artist", rows.getString(1))
                add(track.put("local_hash", rows.getString(3)).put("membership_position", rows.getInt(4)))
            }
        }
    }

    fun removeCollection(id: String) = write { db ->
        db.delete("members", "collection=?", arrayOf(id))
        db.delete("collections", "id=?", arrayOf(id))
    }.also { selectionRevision.incrementAndGet(); changed() }

    private val playingHashes = mutableMapOf<String, Int>()

    @Synchronized fun holdOriginal(hash: String): Long {
        val size = length(hash)
        playingHashes[hash] = (playingHashes[hash] ?: 0) + 1
        return size
    }

    @Synchronized fun releaseOriginal(hash: String) {
        val count = playingHashes[hash] ?: return
        if (count == 1) playingHashes.remove(hash) else playingHashes[hash] = count - 1
    }

    @Synchronized fun pruneSelected(keepMix: List<String>) = write { db ->
        if (fullLibrary) return@write
        db.execSQL("CREATE TEMP TABLE IF NOT EXISTS retained(song TEXT PRIMARY KEY)")
        db.execSQL("DELETE FROM retained")
        keepMix.forEach { db.execSQL("INSERT OR IGNORE INTO retained VALUES(?)", arrayOf(it)) }
        playingHashes.keys.forEach { db.execSQL("INSERT OR IGNORE INTO retained SELECT key FROM songs WHERE hash=?", arrayOf(it)) }
        db.execSQL("INSERT OR IGNORE INTO retained SELECT song FROM members WHERE song IS NOT NULL")
        db.execSQL("INSERT OR IGNORE INTO retained SELECT song FROM recent ORDER BY started DESC LIMIT 50")
        db.execSQL("""DELETE FROM originals WHERE imported=0 AND NOT EXISTS (SELECT 1 FROM songs s
            JOIN retained r ON r.song=s.key WHERE s.hash=originals.hash)""")
        db.execSQL("UPDATE songs SET hash=NULL WHERE hash IS NOT NULL AND hash NOT IN (SELECT hash FROM originals)")
        db.execSQL("DELETE FROM chunks WHERE hash NOT IN (SELECT hash FROM originals)")
    }

    fun downloads(round: String, after: Long) = readableDatabase.rawQuery(
        "SELECT rowid,details FROM songs WHERE round=? AND wanted IS NOT NULL AND wanted IS NOT hash AND rowid>? " +
            (if (fullLibrary) "" else "AND key IN (SELECT song FROM members) ") + "ORDER BY rowid LIMIT 40",
        arrayOf(round, after.toString())).use { c ->
        buildList { while (c.moveToNext()) add(c.getLong(0) to JSONObject(c.getString(1))) }
    }

    fun store(input: InputStream, hash: String, size: Long, suffix: String, track: JSONObject, round: String?) = write { db ->
        require(hash.matches(Regex("[a-f0-9]{64}")) && size > 0)
        if (!has(hash)) {
            if (app.filesDir.usableSpace < size + (16L shl 20)) throw IOException("Phone storage is full. Saved songs are still playable.")
            val buffer = ByteArray(CHUNK)
            val digest = MessageDigest.getInstance("SHA-256")
            var total = 0L
            var part = 0
            while (total < size) {
                val needed = minOf(CHUNK.toLong(), size - total).toInt()
                var n = 0
                while (n < needed) {
                    val read = input.read(buffer, n, needed - n)
                    if (read < 1) throw IOException("Audio transfer ended early.")
                    n += read
                }
                digest.update(buffer, 0, n)
                db.execSQL("INSERT INTO chunks VALUES(?,?,?)", arrayOf(hash, part++, if (n == CHUNK) buffer else buffer.copyOf(n)))
                total += n
            }
            if (input.read() != -1 || digest.digest().hex() != hash) throw AudioChecksumMismatch()
            db.execSQL("INSERT INTO originals(hash,size,suffix) VALUES(?,?,?)", arrayOf<Any>(hash, size, suffix))
        }
        if (round == null) db.execSQL("UPDATE originals SET imported=1 WHERE hash=?", arrayOf(hash))
        else db.execSQL("UPDATE originals SET seen=? WHERE hash=?", arrayOf(round, hash))
        saveSong(db, track, hash)
    }.also { changed() }

    fun importAudio(uri: Uri) {
        require(options.contains("collection")) { "Connect once and sync the catalog before adding phone songs." }
        val resolver = app.contentResolver
        val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        } ?: throw IOException("Could not read the song filename.")
        val suffix = "." + name.substringAfterLast('.').lowercase()
        require(suffix in setOf(".mp3", ".flac", ".m4a", ".aac")) { "Choose an MP3, FLAC, M4A or AAC file." }
        val temp = File.createTempFile("song-", suffix, app.cacheDir)
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            val input = resolver.openInputStream(uri) ?: throw IOException("Could not open that song.")
            input.use { stream -> temp.outputStream().use { out ->
                val block = ByteArray(CHUNK)
                var size = 0L
                while (true) {
                    val n = stream.read(block)
                    if (n < 0) break
                    size += n
                    require(size <= MAX_IMPORT) { "Choose a song smaller than 512 MiB." }
                    out.write(block, 0, n); digest.update(block, 0, n)
                }
            } }
            val hash = digest.digest().hex()
            val meta = MediaMetadataRetriever()
            val track = try {
                meta.setDataSource(temp.path)
                require(meta.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes") { "No playable audio in that file." }
                JSONObject().put("key", "phone:$hash")
                    .put("title", meta.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE) ?: name.substringBeforeLast('.'))
                    .put("artist", meta.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST) ?: "Unknown artist")
                    .put("album", meta.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM) ?: "")
                    .put("duration", (meta.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0) / 1000.0)
                    .put("status", "imported")
            } finally { meta.release() }
            temp.inputStream().use { store(it, hash, temp.length(), suffix, track, null) }
        } finally { temp.delete() }
    }

    fun stats() = readableDatabase.rawQuery("SELECT count(*),coalesce(sum(size),0) FROM originals", null).use {
        it.moveToFirst(); it.getInt(0) to it.getLong(1)
    }

    fun storageSummary(): String {
        val (count, bytes) = stats()
        val stored = when (count) {
            0 -> "No songs in app storage"
            1 -> "1 song ready"
            else -> "$count songs ready"
        }
        val size = if (count == 0) "" else " · " + android.text.format.Formatter.formatShortFileSize(app, bytes)
        val selected = collections()
        val selection = when (selected.size) {
            0 -> return stored + size
            1 -> selected.single().let { "${it.title} · ${it.saved} of ${it.total} ready" }
            else -> "${selected.size} collections · ${selected.sumOf { it.saved }} of ${selected.sumOf { it.total }} entries ready"
        }
        return "$stored$size\n$selection"
    }

    private val visible = """NOT (s.key='phone:'||s.hash AND EXISTS
        (SELECT 1 FROM songs t WHERE t.hash=s.hash AND t.key!=s.key))"""

    fun songs(query: String, offset: Int, savedOnly: Boolean = false): Pair<Int, List<JSONObject>> {
        val playable = if (savedOnly) "s.hash IS NOT NULL" else "1"
        val filter = "$visible AND $playable AND instr(lower(s.title||' '||s.artist||' '||s.album), lower(?))>0"
        val db = readableDatabase
        val count = db.rawQuery("SELECT count(*) FROM songs s WHERE $filter", arrayOf(query)).use { it.moveToFirst(); it.getInt(0) }
        return count to db.rawQuery("SELECT details,hash FROM songs s WHERE $filter ORDER BY s.title COLLATE NOCASE,s.key LIMIT 20 OFFSET ?", arrayOf(query, offset.toString())).use {
            buildList { while (it.moveToNext()) add(JSONObject(it.getString(0)).put("local_hash", it.getString(1))) }
        }
    }

    fun playing(key: String, direction: Int = 0): JSONObject? {
        // Rowid provides a stable traversal as catalog pages are appended.
        val pick = when {
            direction > 0 -> "s.rowid>(SELECT rowid FROM songs WHERE key=?) ORDER BY s.rowid"
            direction < 0 -> "s.rowid<(SELECT rowid FROM songs WHERE key=?) ORDER BY s.rowid DESC"
            else -> "s.key=?"
        }
        return readableDatabase.rawQuery("SELECT details,hash FROM songs s WHERE s.hash IS NOT NULL AND $visible AND $pick LIMIT 1", arrayOf(key)).use {
            if (it.moveToFirst()) JSONObject(it.getString(0)).put("local_hash", it.getString(1)) else null
        }
    }

    /** The replica identity for a shared-session ref ("412" or "custom-17"), or null. */
    fun catalogTrack(track: JSONObject): JSONObject? {
        val ref = AUDIO_REF.find(track.optString("audio"))?.let(::audioRef) ?: track.optString("id")
        return readableDatabase.rawQuery("""SELECT s.details,s.hash,s.wanted FROM catalog_refs r JOIN songs s ON s.key=r.song
            WHERE r.ref=? AND s.title=? COLLATE NOCASE AND s.artist=? COLLATE NOCASE""",
            arrayOf(ref, track.optString("title"), track.optString("artist"))).use { rows ->
            if (!rows.moveToFirst()) null else JSONObject(rows.getString(0)).apply {
                if (!rows.isNull(1) && rows.getString(1) == rows.getString(2)) put("local_hash", rows.getString(1))
            }
        }
    }

    // The listen log (ADR 0017): listens heard away from the room, kept
    // until a sync hands them to the room and the room confirms them.

    fun logListen(key: String, started: Double, heard: Double, completed: Boolean, began: Boolean = true): String {
        val id = UUID.randomUUID().toString()
        write { db ->
            recordRecent(db, key, started)
            db.execSQL("INSERT INTO listens(id,song,started,heard,completed,began) VALUES(?,?,?,?,?,?)",
                arrayOf<Any>(id, key, started, heard, if (completed) 1 else 0, if (began) 1 else 0))
        }
        changed()
        return id
    }

    fun pendingListens(limit: Int = 500): List<PendingListen> = readableDatabase.rawQuery(
        "SELECT id,song,started,heard,completed,began FROM listens ORDER BY started LIMIT ?",
        arrayOf(limit.toString())).use { c ->
        buildList { while (c.moveToNext()) add(PendingListen(c.getString(0), c.getString(1),
            c.getDouble(2), c.getDouble(3), c.getInt(4) != 0, c.getInt(5) != 0)) }
    }

    fun clearListens(ids: Collection<String>) {
        if (ids.isEmpty()) return
        write { db -> ids.forEach { db.execSQL("DELETE FROM listens WHERE id=?", arrayOf(it)) } }
    }

    private fun recordRecent(db: SQLiteDatabase, key: String, started: Double) {
        db.execSQL("INSERT OR IGNORE INTO recent VALUES(?,?)", arrayOf<Any>(key, started))
        db.execSQL("UPDATE recent SET started=max(started,?) WHERE song=?", arrayOf<Any>(started, key))
    }

    fun keepBuffered(room: Room, track: JSONObject, input: InputStream) {
        if (!enabled) return
        val song = catalogTrack(track) ?: return
        val audio = song.optJSONObject("original") ?: return
        val hash = audio.getString("hash")
        if (has(hash)) return
        val collection = options.getString("collection", null) ?: return
        if (room.get("/api/replica/identity").optString("collection") != collection || !enabled) return
        // The manifest hash authenticates these original bytes even if a catalog ref has changed.
        if (!retired && enabled) store(input, hash, audio.getLong("size"), audio.getString("suffix"), song, "buffer")
    }

    fun heardInRoom(track: JSONObject): Unit = lifecycle.read {
        if (!enabled || retired) return
        val key = catalogTrack(track)?.getString("key") ?: return
        write { recordRecent(it, key, System.currentTimeMillis() / 1000.0) }
        changed()
    }

    fun recentListens(limit: Int = 50): List<JSONObject> = readableDatabase.rawQuery(
        """SELECT s.details,s.hash FROM recent r JOIN songs s ON s.key=r.song
           WHERE s.hash IS NOT NULL ORDER BY r.started DESC LIMIT ?""", arrayOf(limit.toString())).use { rows ->
        buildList { while (rows.moveToNext()) add(JSONObject(rows.getString(0)).put("local_hash", rows.getString(1))) }
    }

    // The Offline mix: one deterministic weekly pick, so the showcase
    // playlist and the sync's download priority choose the same songs.

    @Volatile private var weeklySelection: Pair<Int, List<String>>? = null

    private fun mixCandidates(onPhone: Boolean): List<String> {
        val filter = if (onPhone) "s.hash IS NOT NULL" else "s.wanted IS NOT NULL"
        return readableDatabase.rawQuery(
            "SELECT s.key FROM songs s WHERE $filter AND $visible ORDER BY s.key", null).use { c ->
            buildList { while (c.moveToNext()) add(c.getString(0)) }
        }
    }

    /**
     * The week's mix: every downloadable song ranked by a hash of the
     * week and its key, the first sixty win. Ranking is per song, so
     * the on-phone mix is exactly the week's mix filtered to what has
     * arrived, and sync's download priority targets the same sixty.
     */
    fun mixKeys(onPhone: Boolean): List<String> {
        val calendar = java.util.Calendar.getInstance()
        val week = calendar.get(java.util.Calendar.YEAR) * 54 + calendar.get(java.util.Calendar.WEEK_OF_YEAR)
        val ranked = weeklySelection?.takeIf { it.first == week }?.second ?: run {
            val digest = MessageDigest.getInstance("SHA-256")
            mixCandidates(onPhone = false).map { key -> digest.digest("$week:$key".toByteArray()).hex() to key }
                .sortedBy { it.first }.take(60).map { it.second }.also { weeklySelection = week to it }
        }
        if (!onPhone) return ranked
        val arrived = mixCandidates(onPhone = true).toSet()
        return ranked.filter { it in arrived }
    }

    fun mixAvailable() = mixKeys(onPhone = true).isNotEmpty()

    fun offlineMix(): List<JSONObject> = mixKeys(onPhone = true).mapNotNull { playing(it) }

    /** This round's downloads for the given keys, so sync saves the mix first. */
    fun mixDownloads(round: String, keys: List<String>): List<Pair<Long, JSONObject>> {
        if (keys.isEmpty()) return emptyList()
        val marks = keys.joinToString(",") { "?" }
        return readableDatabase.rawQuery(
            "SELECT rowid,details FROM songs WHERE round=? AND wanted IS NOT NULL AND wanted IS NOT hash AND key IN ($marks)",
            (listOf(round) + keys).toTypedArray()).use { c ->
            buildList { while (c.moveToNext()) add(c.getLong(0) to JSONObject(c.getString(1))) }
        }
    }

    fun missingImports(round: String) = readableDatabase.rawQuery(
        """SELECT o.hash,o.size,o.suffix,s.details FROM originals o JOIN songs s ON s.key='phone:'||o.hash
           WHERE o.imported=1 AND coalesce(o.seen,'')!=?""", arrayOf(round)
    ).use { c -> buildList { while (c.moveToNext()) add(Original(c.getString(0), c.getLong(1), c.getString(2), JSONObject(c.getString(3)))) } }

    fun length(hash: String) = readableDatabase.rawQuery("SELECT size FROM originals WHERE hash=?", arrayOf(hash)).use {
        if (!it.moveToFirst()) throw IOException("Song has not been copied yet.")
        it.getLong(0)
    }

    fun stream(hash: String, start: Long = 0): InputStream = object : InputStream() {
        private val length = length(hash)
        private var at = start
        private var part = -1L
        private var data = ByteArray(0)
        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) == -1) -1 else one[0].toInt() and 255
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (at >= length) return -1
            if (part != at / CHUNK) {
                part = at / CHUNK
                data = readableDatabase.rawQuery("SELECT bytes FROM chunks WHERE hash=? AND part=?", arrayOf(hash, part.toString())).use {
                    if (!it.moveToFirst()) throw IOException("Missing audio chunk.")
                    it.getBlob(0)
                }
            }
            val skip = (at % CHUNK).toInt()
            val n = minOf(data.size - skip, len)
            data.copyInto(b, off, skip, skip + n)
            at += n
            return n
        }
    }

    companion object {
        private val libraries = mutableMapOf<String, PhoneLibrary>()
        @Synchronized fun get(context: Context, device: String) =
            libraries.getOrPut(device) { PhoneLibrary(context.applicationContext, device) }
        @Synchronized fun remove(context: Context, device: String) {
            libraries.remove(device)?.retire()
            File(context.filesDir, "replica-parts-${UUID.fromString(device)}").deleteRecursively()
            context.deleteDatabase("phone-${UUID.fromString(device)}.sqlite3")
            context.getSharedPreferences("offline-$device", Context.MODE_PRIVATE).edit().clear().commit()
        }
    }
}

internal data class SavedCollection(val id: String, val title: String, val total: Int, val saved: Int)
internal class AudioChecksumMismatch : IOException("Audio checksum mismatch. Retry sync.")
internal data class Original(val hash: String, val size: Long, val suffix: String, val track: JSONObject)
internal data class PendingListen(val id: String, val key: String, val started: Double,
                                  val heard: Double, val completed: Boolean, val began: Boolean)

private const val LISTENS_SCHEMA =
    "CREATE TABLE IF NOT EXISTS listens(id TEXT PRIMARY KEY, song TEXT NOT NULL, started REAL NOT NULL, heard REAL NOT NULL, completed INTEGER NOT NULL, began INTEGER NOT NULL DEFAULT 1)"
internal val AUDIO_REF = Regex("""/api/audio/(custom/)?([0-9]+)""")

/** The session ref an audio path names: the catalog index, or custom-<id>. */
internal fun audioRef(match: MatchResult): String {
    val id = match.groupValues[2]
    return if (match.groupValues[1].isEmpty()) id else "custom-$id"
}
private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
