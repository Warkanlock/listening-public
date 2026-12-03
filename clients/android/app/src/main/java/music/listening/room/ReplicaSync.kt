package music.listening.room

import android.net.Uri
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import okio.source
import org.json.JSONObject
import java.io.IOException
import java.util.UUID
import java.util.concurrent.Executors

/** Copy metadata first. Each original is independently committed and safe to retry. */
private class SongRejected(message: String) : IOException(message)

internal object ReplicaSync {
    private val running = java.util.concurrent.atomic.AtomicBoolean()
    val busy get() = running.get()
    @Volatile var importing = false
        private set
    private val intake = Executors.newSingleThreadExecutor()
    @Volatile var progress = ""
        private set

    @Synchronized fun importSong(room: Room, library: PhoneLibrary, uri: Uri, done: (String) -> Unit) {
        if (!library.enabled || importing) { done("Finish the current import first."); return }
        importing = true
        intake.execute {
            val result = runCatching { library.importAudio(uri) }
            importing = false
            result.onSuccess { OfflineTransfers.enqueue(room, library) }
            done(result.exceptionOrNull()?.message ?: "Song saved on this phone.")
        }
    }

    fun run(room: Room, library: PhoneLibrary, stopped: () -> Boolean): Boolean {
        if (!library.enabled) return true
        if (!running.compareAndSet(false, true)) return false
        try {
            progress = "Checking the room…"
            sync(room, library) { stopped() || !library.enabled }
            return true
        } catch (error: Exception) {
            progress = error.message ?: "Sync interrupted. Retry when connected."
            return error is PairingRequired || error is IllegalStateException
        } finally {
            if (stopped()) progress = "Sync interrupted. Retry when connected."
            library.options.edit().putString("status", progress).apply()
            running.set(false)
        }
    }

    private fun sync(room: Room, library: PhoneLibrary, stopped: () -> Boolean) {
        val round = UUID.randomUUID().toString()
        var failed = 0
        var reason = ""
        fun attempt(work: () -> Unit) {
            try { work() } catch (error: SongRejected) {
                failed++
                reason = error.message.orEmpty()
            }
        }
        var copied = 0
        fun save(track: JSONObject) {
            val audio = track.getJSONObject("original")
            val hash = audio.getString("hash")
            if (library.has(hash)) library.catalogPage(org.json.JSONArray().put(track), round)
            else {
                val size = audio.getLong("size")
                require(hash.matches(Regex("[a-f0-9]{64}")) && size > 0)
                library.partials.mkdirs()
                val part = java.io.File(library.partials, hash)
                if (part.length() > size) part.delete()
                val offset = part.length()
                if (library.app.filesDir.usableSpace - (16L shl 20) < size + (size - offset))
                    throw IllegalStateException("Phone storage is full. Free space, then retry.")
                val path = track.getString("audio")
                room.audioUrl(path) // Validate the room's streaming route before selecting its replica equivalent.
                val request = Request.Builder().url(room.origin + "/api/replica" + path.removePrefix("/api"))
                    .header("X-Listening-Collection", library.options.getString("collection", "")!!)
                    .header("Cookie", room.cookieHeader)
                if (offset in 1 until size) request.header("Range", "bytes=$offset-")
                if (offset < size) room.network.newCall(request.build()).execute().use { response ->
                    if (response.code in setOf(401, 403, 409))
                        throw IllegalStateException("Room access or collection changed. Check offline sync in Devices.")
                    val append = response.code == 206
                    if (append && response.header("Content-Range") != "bytes $offset-${size - 1}/$size") {
                        part.delete()
                        throw IOException("Invalid download range. Retry sync.")
                    }
                    if (!append && response.code != 200) throw SongRejected("Room returned HTTP ${response.code} for this song.")
                    val stream = response.body?.byteStream() ?: throw IOException("Empty audio response.")
                    java.io.FileOutputStream(part, append).use { out ->
                        val block = ByteArray(128 * 1024)
                        var received = if (append) offset else 0L
                        while (!stopped()) {
                            val n = stream.read(block)
                            if (n < 0) break
                            received += n
                            if (received > size) { part.delete(); throw IOException("Original exceeds its declared size.") }
                            out.write(block, 0, n)
                        }
                    }
                }
                if (stopped()) return
                if (part.length() != size) throw IOException("Download interrupted. Retry to resume.")
                try {
                    part.inputStream().use { library.store(it, hash, size, audio.getString("suffix"), track, round) }
                } catch (error: AudioChecksumMismatch) {
                    part.delete()
                    throw error
                }
                part.delete()
                copied++
            }
        }
        var listensFailed: Boolean? = null
        fun fetch(cursor: String) = room.get("/api/replica?cursor=${Room.encode(cursor)}").also {
            library.bind(it.getString("collection"))
            // Acknowledge pending listens once the room identity is confirmed (ADR 0017).
            if (listensFailed == null) listensFailed = runCatching { uploadListens(room, library) }.isFailure
        }
        var firstPage: JSONObject? = null
        var revision = -1L
        // Keep a few recently fetched pages by ref. Copy songs in playlist order even
        // when their catalog positions are scattered or the next save overlaps this one.
        val candidates = object : LinkedHashMap<String, JSONObject>(320, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, JSONObject>?) = size > 320
        }
        fun prioritizeSelections() {
            while (!stopped() && revision != library.selectionRevision.get()) {
                revision = library.selectionRevision.get()
                for (ref in library.pendingRefs()) {
                    if (stopped() || revision != library.selectionRevision.get()) break
                    if (!candidates.containsKey(ref)) {
                        val number = ref.removePrefix("custom-").toLongOrNull() ?: continue
                        if (number !in 1..999999999999L) continue
                        val section = if (ref.startsWith("custom-")) "requests" else "tracks"
                        val cursor = "$section-${number - 1}"
                        val page = fetch(cursor)
                        if (cursor == "tracks-0") firstPage = page
                        val rows = page.getJSONArray("tracks")
                        for (i in 0 until rows.length()) {
                            val track = rows.getJSONObject(i)
                            val key = AUDIO_REF.matchEntire(track.optString("audio"))?.let(::audioRef)
                                ?: track.optString("id")
                            candidates[key] = track
                        }
                    }
                    val track = candidates[ref] ?: continue
                    if (track.optJSONObject("original") == null || !library.selectOriginal(track, round)) continue
                    progress = "Saving ${track.getString("title")}…"
                    attempt { save(track) }
                }
            }
        }
        var cursor = "tracks-0"
        var count = 0
        do {
            if (stopped()) return
            prioritizeSelections()
            if (stopped()) return
            val page = if (cursor == "tracks-0") firstPage ?: fetch(cursor) else fetch(cursor)
            firstPage = null
            val tracks = page.getJSONArray("tracks")
            library.catalogPage(tracks, round)
            count += tracks.length()
            progress = "Copied $count catalog entries…"
            cursor = page.getString("next")
        } while (cursor.isNotEmpty())

        library.finishCatalog(round)
        val mix = library.mixKeys(onPhone = false)
        for (original in library.missingImports(round)) {
            if (stopped()) return
            prioritizeSelections()
            progress = "Sending ${original.track.optString("title")}…"
            attempt { upload(room, library, original) }
        }
        for ((_, track) in library.mixDownloads(round, mix)) {
            if (stopped()) return
            prioritizeSelections()
            progress = "Saving ${track.getString("title")}…"
            attempt { save(track) }
        }
        var row = 0L
        while (!stopped()) {
            val batch = library.downloads(round, row)
            if (batch.isEmpty()) break
            for ((id, track) in batch) {
                if (stopped()) return
                prioritizeSelections()
                row = id
                progress = "Saving ${track.getString("title")}…"
                attempt { save(track) }
            }
        }
        if (stopped()) return
        library.pruneSelected(mix)
        val waiting = library.collections().sumOf { it.total - it.saved }
        progress = when {
            failed > 0 -> "$failed transfer(s) still need sync. $reason"
            waiting > 0 -> "Some selections have no audio yet. Check the songs in the room, then sync again."
            else -> "Sync complete · $count catalog entries · $copied new copies."
        } + if (listensFailed == true) " Listens will retry next sync." else ""
    }

    private fun uploadListens(room: Room, library: PhoneLibrary) {
        val pending = library.pendingListens()
        library.clearListens(room.sendListens(pending))
    }

    private fun upload(room: Room, library: PhoneLibrary, original: Original) {
        val body = object : RequestBody() {
            override fun contentType() = "application/octet-stream".toMediaType()
            override fun contentLength() = original.size
            override fun writeTo(sink: BufferedSink) {
                library.stream(original.hash).source().use { sink.writeAll(it) }
            }
        }
        val collection = library.options.getString("collection", "")!!
        val request = Request.Builder().url(room.origin + "/api/replica/original")
            .header("Cookie", room.cookieHeader).header("Origin", room.origin)
            .header("X-Audio-Sha256", original.hash).header("X-Audio-Suffix", original.suffix)
            .header("X-Audio-Title", Uri.encode(original.track.getString("title")))
            .header("X-Audio-Duration", original.track.optDouble("duration", 0.0).toString())
            .header("X-Listening-Collection", collection).post(body).build()
        room.network.newCall(request).execute().use { response ->
            val result = response.body?.string()?.let { runCatching { JSONObject(it) }.getOrNull() }
            if (response.code == 401 || response.code == 403)
                throw IllegalStateException(result?.optString("error") ?: "Room access expired.")
            if (!response.isSuccessful || result?.optString("hash") != original.hash || result.optString("collection") != collection) {
                throw SongRejected(result?.optString("error") ?: "Upload was not confirmed by the room.")
            }
        }
    }
}
