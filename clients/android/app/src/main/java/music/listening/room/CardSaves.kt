package music.listening.room

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import okhttp3.Call
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest

internal open class CardTrackProblem(message: String, cause: Throwable? = null) : IOException(message, cause)
internal data class CardMember(val id: String, val track: SaveTrack?, val title: String = track?.title.orEmpty(),
                              val artist: String = track?.artist.orEmpty())
internal data class CardTrackList(val members: List<CardMember>) {
    val tracks = members.mapNotNull { it.track }
    val total get() = members.size
    val signature = CardSaves.key(members.joinToString("\n") { it.id + if (it.track == null) "-" else "+" })
}

internal data class SavedPlaylist(val key: String, val name: String, val available: Int)
internal data class SaveTrack(val url: String, val title: String, val artist: String, val album: String,
                              val seconds: Double) {
    val label get() = listOf(artist, title).filter(String::isNotBlank).joinToString(" - ")

    companion object {
        fun from(row: JSONObject) = SaveTrack(row.getString("audio"), row.getString("title"),
            row.optString("artist"), row.optString("album"), row.optDouble("duration", 0.0))
    }
}

internal class CardSaveOperation {
    @Volatile var cancelled = false
        private set
    private var activeCall: Call? = null

    fun check() {
        if (cancelled) throw UserFacingProblem("Save paused. Tap Retry to continue.")
    }

    @Synchronized
    fun register(call: Call) {
        check()
        activeCall = call
    }

    @Synchronized
    fun cancel() {
        cancelled = true
        activeCall?.cancel()
    }
}

internal const val CARD_PLAYLIST_FOLDER = "Saved playlists"

internal class CardSaves(private val resolver: ContentResolver, private val tree: Uri, private val scratch: File,
                         private val operation: CardSaveOperation) {
    private data class DocumentFile(val uri: Uri, val name: String)
    private val root = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
    private val folder = if (DocumentsContract.getTreeDocumentId(tree).substringAfterLast(':').substringAfterLast('/') == CARD_PLAYLIST_FOLDER) root
        else children(root).firstOrNull { it.name == CARD_PLAYLIST_FOLDER }?.uri
        ?: DocumentsContract.createDocument(resolver, root, Document.MIME_TYPE_DIR, CARD_PLAYLIST_FOLDER)
        ?: throw UserFacingProblem("Could not create the Saved playlists folder on this card.")
    private val files = children(folder).associateBy { it.name }.toMutableMap()

    private fun manifests(marker: String) = files.values.filter {
        it.name.contains("[$marker]") && it.name.endsWith(".m3u8") && isOwnedManifest(it.uri)
    }

    private fun replacePlaylist(name: String, previous: List<DocumentFile>, lines: List<String>): List<DocumentFile> {
        val replacement = publish(name) { output ->
            output.write(("#EXTM3U\n#LISTENING-PLAYLIST\n" + lines.joinToString("\n", postfix = "\n")).toByteArray())
        }
        previous.forEach { DocumentsContract.deleteDocument(resolver, it.uri) }
        return listOf(replacement)
    }

    fun save(room: Room, playlist: SavedPlaylist, tracks: List<SaveTrack>, profile: CardFormat,
             progress: (Int) -> Unit) {
        val saved = mutableMapOf<String, String>()
        val names = tracks.mapIndexed { index, track ->
            saved.getOrPut(track.url) { saveTrack(room, track, profile) }.also { progress(index + 1) }
        }
        val marker = playlistMarker(room.cardOrigin, playlist.key)
        replacePlaylist("${safe(playlist.name)} [$marker].m3u8", manifests(marker), names)
    }

    /** M3U comment lines bind verified files to room members even when the source goes offline. */
    fun saveMp3Playlist(room: Room, playlist: SavedPlaylist, source: CardTrackList,
                        onEncoding: (Int) -> Unit = {}, onTrack: (CardMember) -> Unit = {},
                        previousFiles: Map<String, String> = emptyMap(), onFile: (String, String?) -> Unit = { _, _ -> },
                        onMissing: (Int) -> Unit = {},
                        progress: (Int) -> Unit): Int {
        val marker = playlistMarker(room.cardOrigin, playlist.key)
        val name = "${safe(playlist.name)} [$marker].m3u8"
        var previous = manifests(marker)
        val local = mutableMapOf<String, String>()
        val legacy = mutableListOf<String>()
        for (manifest in previous) {
            val lines = resolver.openInputStream(manifest.uri)?.bufferedReader()?.use { it.readLines() }.orEmpty()
            var member: String? = null
            for (line in lines) {
                if (line.startsWith("#LISTENING-TRACK ")) member = line.substringAfter(' ')
                else if (!line.startsWith('#')) {
                    if (line in files && line.endsWith(".mp3")) {
                        if (member == null) legacy.add(line) else local[member] = line
                    }
                    member = null
                }
            }
        }
        // A verified file can be published before the next ten-song M3U checkpoint.
        for ((id, filename) in previousFiles) if (filename in files && filename.endsWith(".mp3")) {
            local.putIfAbsent(id, filename)
        }
        val verified = mutableMapOf<String, Boolean>()
        fun retainVerified(id: String) {
            val filename = local[id]
            if (filename == null) {
                if (id in previousFiles) onFile(id, null)
                return
            }
            val valid = verified.getOrPut(filename) {
                val checksum = Regex("""\[([a-f0-9]{64})\]\.mp3$""").find(filename)?.groupValues?.get(1)
                val uri = files[filename]?.uri
                checksum != null && uri != null && resolver.openInputStream(uri)?.use(::hash) == checksum
            }
            if (!valid) local.remove(id)
            onFile(id, local[id])
        }
        var retained = 0
        val retainedIds = mutableSetOf<String>()
        for (member in source.members) {
            if (member.track != null) continue
            if (retainedIds.add(member.id)) retainVerified(member.id)
            if (member.id in local) retained++
        }
        onMissing(source.total - source.tracks.size - retained)
        var lastReported = 0
        fun reportReady(count: Int, published: Boolean = false) {
            if (count > lastReported && (count < source.total || published)) {
                progress(count)
                lastReported = count
            }
        }
        reportReady(retained)
        var published = emptyList<String>()
        fun checkpoint(keepLegacy: Boolean) {
            val lines = buildList {
                for (member in source.members) local[member.id]?.let { file ->
                    add("#LISTENING-TRACK ${member.id}")
                    add(file)
                }
                if (keepLegacy) {
                    val known = toHashSet()
                    addAll(legacy.filterNot { it in known })
                }
            }
            if (lines.isEmpty() && previous.isNotEmpty()) {
                previous.forEach { DocumentsContract.deleteDocument(resolver, it.uri) }
                previous = emptyList()
                published = emptyList()
            } else if (lines.isNotEmpty() && lines != published) {
                previous = replacePlaylist(name, previous, lines)
                published = lines
            }
        }
        val checked = mutableSetOf<String>()
        var problem: String? = null
        var copied = 0
        for (member in source.members) {
            operation.check()
            val track = member.track ?: continue
            if (checked.add(member.id)) {
                onTrack(member)
                try {
                    local[member.id] = saveTrack(room, track, CardFormat.Mp3, onEncoding = onEncoding)
                    onFile(member.id, local[member.id])
                } catch (error: CardTrackProblem) {
                    retainVerified(member.id)
                    if (member.id in local) {
                        retained++
                        reportReady(retained + copied)
                    } else problem = problem ?: "${track.title}: ${error.message}"
                    continue
                }
            }
            if (member.id in local) {
                copied++
                if (copied == 1 || copied % 10 == 0) checkpoint(keepLegacy = true)
                reportReady(retained + copied)
            }
        }
        val ready = source.members.count { it.id in local }
        checkpoint(keepLegacy = ready < source.total)
        if (problem != null) throw CardTrackProblem("$ready of ${source.total} ready. $problem")
        reportReady(ready, published = true)
        return ready
    }

    private data class AudioIdentity(val sha: String, val extension: String, val bytes: Long)

    private fun identity(response: okhttp3.Response, bytes: Long): AudioIdentity {
        if (response.code == 401) throw PairingRequired()
        if (response.code == 404 || response.code == 410) throw CardTrackProblem("Audio unavailable in the room.")
        if (response.code !in setOf(200, 206)) {
            throw RoomHttpError(response.code, "The room could not send this track.")
        }
        val sha = response.header("ETag")?.removeSurrounding("\"")?.takeIf { it.matches(hashPattern) }
            ?: throw UserFacingProblem("Update the room to enable verified card downloads.")
        val extension = response.header("X-Audio-Extension")?.takeIf { it in formats }
            ?: throw CardTrackProblem("This track’s format is unavailable on the card player.")
        if (bytes <= 0) throw UserFacingProblem("The room returned an invalid audio size.")
        return AudioIdentity(sha, extension, bytes)
    }

    private fun saveTrack(room: Room, track: SaveTrack, profile: CardFormat,
                          wire: MobileAudio = profile.source, originalSha: String? = null,
                          onEncoding: ((Int) -> Unit)? = null, checkOriginal: () -> Unit = {}): String {
        operation.check()
        scratch.mkdirs()
        val stamp = key(room.cardOrigin + room.id + track.url + wire.wire)
        val part = File(scratch, "$stamp.part")
        val tag = File(scratch, "$stamp.etag")
        val old = if (part.length() > 0 && tag.isFile) tag.readText() else ""
        val audioUrl = room.audioUrl(track.url, wire)
        val url = audioUrl + (if ('?' in audioUrl) "&" else "?") + "save=1"
        val request = Request.Builder().url(url).header("Cookie", room.cookieHeader)
            .header("Accept-Encoding", "identity").build()

        fun probe() = room.network.newCall(request.newBuilder().header("Range", "bytes=0-0").build())
            .execute().use { response ->
                val size = response.header("Content-Range")?.let { probeRange.matchEntire(it) }
                    ?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                identity(response, size)
            }

        val expected = probe()

        // Include the embedded metadata in the identity, so a catalog correction reaches the card.
        fun conversionKey(sha: String) = conversionKey(sha, track.title, track.artist, track.album)

        fun reused(audio: AudioIdentity): String? {
            val mp3 = profile == CardFormat.Mp3
            val extension = if (mp3) ".mp3" else audio.extension
            val direct = files.values.firstOrNull { it.name.endsWith("[${audio.sha}]$extension") }
            val file = if (!mp3 || direct != null && resolver.openFileDescriptor(direct.uri, "r")?.use { Mp3Encoder.isMp3(it.fileDescriptor) } == true)
                direct
            else {
                val match = conversionKey(originalSha ?: audio.sha)
                files.values.firstOrNull { convertedName.find(it.name)?.groupValues?.get(1) == match }
            } ?: return null
            val checksum = if (file == direct) audio.sha else convertedName.find(file.name)!!.groupValues[2]
            if (resolver.openInputStream(file.uri)?.use(::hash) != checksum)
                throw CardTrackProblem("A saved track changed. Move it out of Saved playlists and tap Retry.")
            checkOriginal()
            part.delete()
            tag.delete()
            return file.name
        }

        reused(expected)?.let { return it }
        val audio = if (old == expected.sha && part.length() == expected.bytes && part.inputStream().use(::hash) == old) {
            expected
        } else {
            val offset = part.length().takeIf { old == expected.sha && it < expected.bytes } ?: 0L
            val download = request.newBuilder()
            if (offset > 0) download.header("Range", "bytes=$offset-").header("If-Range", "\"$old\"")
            room.network.newCall(download.build()).execute().use { response ->
                val body = response.body ?: throw UserFacingProblem("The room returned no audio.")
                val remaining = body.contentLength()
                val start = if (response.code == 206) offset else 0L
                val received = identity(response, start + remaining)
                if (remaining <= 0 || (response.code == 206 && (start <= 0 || old != received.sha ||
                        response.header("Content-Range") != "bytes $start-${received.bytes - 1}/${received.bytes}"))) {
                    throw UserFacingProblem("The room returned an invalid audio range.")
                }
                if (start == 0L) part.delete()
                tag.writeText(received.sha)
                java.io.FileOutputStream(part, start > 0).use { output -> body.byteStream().copyTo(output) }
                if (part.length() != received.bytes || part.inputStream().use(::hash) != received.sha) {
                    part.delete()
                    tag.delete()
                    throw CardTrackProblem("The copy failed its checksum. Tap Retry to download it again.")
                }
                received
            }
        }
        if (audio != expected) reused(audio)?.let { return it }
        val convert = profile == CardFormat.Mp3 && !part.inputStream().use { Mp3Encoder.isMp3(it.fd) }
        val encoded = if (convert) File(scratch, "$stamp.encoding") else null
        try {
            if (encoded != null) {
                try {
                    Mp3Encoder.convert(part, encoded, track, operation, onEncoding)
                } catch (error: UnsupportedCardAudio) {
                    operation.check()
                    if (wire != MobileAudio.Original) throw error
                    // Older phones can lack a decoder for a room original (for example ALAC).
                    // The paired room already provides a verified, Android-decodable AAC rendition.
                    return saveTrack(room, track, profile, MobileAudio.Aac, audio.sha, onEncoding) {
                        if (probe() != audio) throw CardTrackProblem("This track changed in the room. Tap Retry to save it.")
                    }.also {
                        part.delete()
                        tag.delete()
                    }
                }
            }
            checkOriginal()
            val source = encoded ?: part
            val checksum = encoded?.inputStream()?.use(::hash) ?: audio.sha
            val extension = if (profile == CardFormat.Mp3) ".mp3" else audio.extension
            val name = if (encoded != null)
                "${safe(track.label)} [mp3-${conversionKey(originalSha ?: audio.sha)}] [$checksum].mp3"
                else "${safe(track.label)} [$checksum]$extension"
            val published = publish(name, checksum) { output ->
                source.inputStream().use { input ->
                    val chunk = ByteArray(128 * 1024)
                    while (true) {
                        operation.check()
                        val count = input.read(chunk)
                        if (count < 0) break
                        output.write(chunk, 0, count)
                    }
                }
            }
            part.delete()
            tag.delete()
            return published.name
        } finally {
            encoded?.delete()
        }
    }

    private fun publish(name: String, checksum: String? = null, write: (java.io.OutputStream) -> Unit): DocumentFile {
        operation.check()
        val stage = DocumentsContract.createDocument(resolver, folder, "application/octet-stream", ".listening-part")
            ?: throw UserFacingProblem("Could not write to the card. Check its free space and permissions.")
        var finished = false
        try {
            (resolver.openOutputStream(stage, "wt") ?: throw UserFacingProblem("Could not open the card file.")).use(write)
            if (checksum != null && resolver.openInputStream(stage)?.use(::hash) != checksum)
                throw UserFacingProblem("The card could not verify the saved copy.")
            operation.check()
            val final = DocumentsContract.renameDocument(resolver, stage, name)
                ?: throw UserFacingProblem("Could not publish the file on this card.")
            finished = true
            val actual = resolver.query(final, arrayOf(Document.COLUMN_DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            } ?: throw UserFacingProblem("Could not read the saved file.")
            return DocumentFile(final, actual).also { files[actual] = it }
        } finally {
            if (!finished) runCatching { DocumentsContract.deleteDocument(resolver, stage) }
        }
    }

    private fun isOwnedManifest(uri: Uri): Boolean =
        resolver.openInputStream(uri)?.bufferedReader()?.use {
            it.readLine() == "#EXTM3U" && it.readLine() == "#LISTENING-PLAYLIST"
        } == true

    private fun children(parent: Uri): List<DocumentFile> {
        val path = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getDocumentId(parent))
        return resolver.query(path, arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                buildList {
                    while (cursor.moveToNext()) add(DocumentFile(
                        DocumentsContract.buildDocumentUriUsingTree(tree, cursor.getString(0)), cursor.getString(1)))
                }
            } ?: throw UserFacingProblem("The card folder is unavailable.")
    }

    companion object {
        private val probeRange = Regex("bytes 0-0/([0-9]+)")
        private val convertedName = Regex(""" \[mp3-([a-f0-9]{64})\] \[([a-f0-9]{64})\]\.mp3$""")
        private val hashPattern = Regex("[a-f0-9]{64}")
        private val formats = setOf(".flac", ".m4a", ".aac", ".opus", ".ogg", ".mp3", ".wav")

        private fun safe(name: String): String =
            name.replace(Regex("""[\p{Cntrl}\\/:*?"<>|\[\]]"""), " ").trim().take(36).trim().ifBlank { "Music" }

        private fun hash(input: InputStream): String {
            val digest = MessageDigest.getInstance("SHA-256")
            val chunk = ByteArray(128 * 1024)
            while (true) {
                val size = input.read(chunk)
                if (size < 0) break
                digest.update(chunk, 0, size)
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        fun playlistMarker(origin: String, playlistKey: String) = key("$origin/$playlistKey").take(20)

        fun conversionKey(sha: String, title: String, artist: String, album: String) =
            key(org.json.JSONArray(listOf(sha, title, artist, album)).toString())

        internal fun key(text: String) = text.byteInputStream().use(::hash)

        fun trackList(room: Room, playlist: SavedPlaylist): CardTrackList {
            val members = mutableListOf<CardMember>()
            var offset = 0
            do {
                val page = room.get("/api/tracks?playlist=${Room.encode(playlist.key)}&limit=100&offset=$offset")
                val rows = page.getJSONArray("tracks")
                val total = page.getInt("total")
                if (rows.length() == 0 && offset < total) throw UserFacingProblem("Playlist changed. Retry the save.")
                for (index in 0 until rows.length()) {
                    val row = rows.getJSONObject(index)
                    val id = key(org.json.JSONArray(listOf(row.getString("id"), row.optString("artist"), row.getString("title"), row.optString("album"))).toString())
                    members += CardMember(id, if (row.isNull("audio")) null else SaveTrack.from(row),
                        row.getString("title"), row.optString("artist"))
                }
                offset += rows.length()
            } while (offset < total)
            return CardTrackList(members)
        }
    }
}
