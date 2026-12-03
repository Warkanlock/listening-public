package music.listening.room

import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.text.format.Formatter
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.MockResponse
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class CardPlaylistStorageTest {
    @Test fun settingsCountsOnlyPresentPlaylistFilesAndRefreshesAfterRemoval() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val test = UUID.randomUUID().toString()
        val root = File(app.cacheDir, test).apply { mkdir() }
        val folder = File(root, CARD_PLAYLIST_FOLDER).apply { mkdir() }
        val tree = DocumentsContract.buildTreeDocumentUri("music.test", "Music")
        val resolver = readOnlyFolder(root)
        val context = object : ContextWrapper(app) {
            override fun getContentResolver() = resolver
            override fun getSharedPreferences(name: String, mode: Int) = app.getSharedPreferences(test, mode)
        }
        try {
            assertEquals("Choose a Music folder", CardPlaylistStorage.summary(context))
            val prefs = context.getSharedPreferences("card", Context.MODE_PRIVATE)
            prefs.edit().putString("tree", tree.toString()).commit()
            val song = File(folder, "Song [${"d".repeat(64)}].mp3").apply { writeBytes(ByteArray(2048)) }
            val empty = File(folder, "Empty.mp3").apply { createNewFile() }
            File(folder, "Orphan.mp3").writeBytes(ByteArray(4096))
            File(folder, ".listening-part").writeBytes(ByteArray(512))
            val header = "#EXTM3U\n#LISTENING-PLAYLIST\n"
            val marker = "a".repeat(20)
            val first = File(folder, "Evening [$marker].m3u8")
            first.writeText(header + listOf(song.name, song.name, empty.name, "Missing.mp3").joinToString("\n"))
            File(folder, "Evening [$marker] (1).m3u8").writeText(first.readText())
            File(folder, "Morning [${"b".repeat(20)}].m3u8").writeText(header + song.name)
            File(folder, "Other [${"c".repeat(20)}].m3u8").writeText("#EXTM3U\nOrphan.mp3")
            val legacy = CardPlaylistStorage.savedPlaylists(context, tree)
            assertEquals(listOf("2 saved songs", "1 saved song"), legacy.map { it.countLabel(null) })
            val size = Formatter.formatShortFileSize(context, 2048L)
            assertEquals("2 playlists · 1 song · $size", CardPlaylistStorage.summary(context))
            val other = File(root, "Other").apply { mkdir() }
            val emptyTree = DocumentsContract.buildTreeDocumentUri("music.test", "Music/${other.name}").toString()
            prefs.edit().putString("sd_tree", emptyTree).commit()
            assertEquals("No saved playlists", CardPlaylistStorage.summary(context))
            val chosen = DocumentsContract.buildTreeDocumentUri("music.test", "Music/$CARD_PLAYLIST_FOLDER")
            prefs.edit().putString("saved_browse_tree", chosen.toString()).commit()
            assertEquals("2 playlists · 1 song · $size", CardPlaylistStorage.summary(context))
            song.delete()
            assertEquals("No saved playlists", CardPlaylistStorage.summary(context))
            root.deleteRecursively()
            assertEquals("Music folder unavailable", CardPlaylistStorage.summary(context))
        } finally {
            root.deleteRecursively()
            app.deleteSharedPreferences(test)
        }
    }

    @Test fun savedSongsStayInOrderBeforeAndAfterFilesArrive() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val test = UUID.randomUUID().toString()
        val root = File(app.cacheDir, test).apply { mkdir() }
        val folder = File(root, CARD_PLAYLIST_FOLDER).apply { mkdir() }
        val tree = DocumentsContract.buildTreeDocumentUri("music.$test", "Music")
        val resolver = readOnlyFolder(root)
        val context = object : ContextWrapper(app) {
            override fun getContentResolver() = resolver
            override fun getSharedPreferences(name: String, mode: Int) = app.getSharedPreferences(test, mode)
        }
        val target = PlaylistSaveTarget("replica", "train", tree)
        val marker = "d".repeat(20)
        val id = CardPlaylistTransfer.statusKey(target.replica, target.key, tree)
        val track = CardMember("first", SaveTrack("/api/audio/1", "First", "Artist", "", 5.0))
        val waiting = CardMember("missing", null, "Still waiting", "Artist")
        fun read() = CardPlaylistStorage.savedPlaylists(context, tree).single()
        try {
            context.getSharedPreferences("card", 0).edit().putString("sd_tree", tree.toString()).commit()
            CardSavedCatalog.request(context, target, "Train")
            assertEquals("Waiting for playlist songs", read().countLabel(null))
            CardSavedCatalog.record(context, target, "Train", marker, CardTrackList(listOf(track, waiting, track)))
            val live = PlaylistSaveProgress(id, "Train", target = target, trackId = "first")
            assertEquals(listOf("First", "Still waiting", "First"), read().songs.map { it.title })
            assertEquals(listOf("Saving…", "Waiting for room audio", "Saving…"), read().songs.map { it.status(live) })
            assertEquals("1 playlist · 0 of 2 songs ready", CardPlaylistStorage.summary(context))

            val mp3 = File(folder, "First.mp3").apply { writeText("verified audio fixture") }
            // The final or checkpoint M3U may not have been published yet.
            assertEquals(0, read().ready)
            CardSavedCatalog.file(context, id, "first", mp3.name)
            assertEquals("2 of 3 songs ready", read().countLabel(null))
            assertEquals(listOf(mp3.name, null, mp3.name), read().songs.map { it.audio?.name })
            mp3.delete()
            assertEquals(0, read().ready)
            CardSavedCatalog.record(context, target, "Train", marker, CardTrackList(emptyList()))
            CardSavedCatalog.finish(context, id, true)
            assertEquals("Empty playlist", read().countLabel(null))
            CardSavedCatalog.record(context, target, "Train", marker, CardTrackList(listOf(track)))
            CardSavedCatalog.finish(context, id, true)
            assertEquals(emptyList<SavedCardPlaylist>(), CardPlaylistStorage.savedPlaylists(context, tree))
        } finally {
            root.deleteRecursively()
            app.deleteSharedPreferences(test)
        }
    }

    @Test fun offlineRefreshOfLegacyPlaylistKeepsItsValidFilesAndRemembersRejectedOnes() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val test = UUID.randomUUID().toString()
        val root = File(app.cacheDir, test).apply { mkdir() }
        val folder = File(root, CARD_PLAYLIST_FOLDER).apply { mkdir() }
        val tree = DocumentsContract.buildTreeDocumentUri("music.$test", "Music")
        val resolver = readOnlyFolder(root)
        val context = object : ContextWrapper(app) {
            override fun getContentResolver() = resolver
            override fun getSharedPreferences(name: String, mode: Int) = app.getSharedPreferences("$test-$name", mode)
        }
        val target = PlaylistSaveTarget("replica", "train", tree)
        val id = CardPlaylistTransfer.statusKey(target.replica, target.key, tree)
        val first = File(folder, "First.mp3").apply { writeText("changed audio") }
        val legacy = File(folder, "Older.mp3").apply { writeText("legacy audio") }
        val valid = File(folder, "Second.mp3").apply { writeText("saved audio") }
        val origin = "http://example.test"
        val marker = CardSaves.playlistMarker(origin, target.key)
        val source = CardTrackList(listOf(CardMember("first", null, "First", ""), CardMember("second", null, "Second", "")))
        fun read() = CardPlaylistStorage.savedPlaylists(context, tree).single()
        try {
            context.getSharedPreferences("paired_room_wifi", 0).edit().putString("replica", target.replica)
                .putString("origin", "http://new-route.test").putString("device", "test-device")
                .putString("credential", "fixture").putString("card_origin", origin).commit()
            CardSavedCatalog.request(context, target, "Train")
            assertEquals("Waiting for playlist songs", read().countLabel(null))
            File(folder, "Train [$marker].m3u8").writeText(listOf("#EXTM3U", "#LISTENING-PLAYLIST",
                "#LISTENING-TRACK first", first.name, "#LISTENING-TRACK second", valid.name, legacy.name).joinToString("\n"))
            val pending = read()
            assertEquals(target, pending.target)
            assertEquals("3 saved songs", pending.countLabel(null))
            assertEquals(listOf(first.name, valid.name, legacy.name), pending.songs.map { it.audio?.name })

            CardSavedCatalog.record(context, target, "Train", marker, source)
            assertEquals(3, read().ready)
            CardSavedCatalog.file(context, id, "first", null)
            assertEquals(listOf(null, valid.name, legacy.name), read().songs.map { it.audio?.name })
            CardSavedCatalog.record(context, target, "Train", marker, source)
            assertEquals(listOf(null, valid.name, legacy.name), read().songs.map { it.audio?.name })
            val repaired = File(folder, "Repaired.mp3").apply { writeText("verified again") }
            CardSavedCatalog.file(context, id, "first", repaired.name)
            assertEquals(listOf(repaired.name, valid.name, legacy.name), read().songs.map { it.audio?.name })
            repaired.delete()
            assertEquals(listOf(null, valid.name, legacy.name), read().songs.map { it.audio?.name })
        } finally {
            app.openOrCreateDatabase("card-playlists.sqlite3", Context.MODE_PRIVATE, null).use { db ->
                db.delete("songs", "playlist=?", arrayOf(id))
                db.delete("playlists", "id=?", arrayOf(id))
            }
            root.deleteRecursively()
            app.deleteSharedPreferences("$test-paired_room_wifi")
        }
    }

    @Test fun progressCountsVerifiedMembersWhenTheirRoomAudioIsMissing() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(app.cacheDir, UUID.randomUUID().toString()).apply { mkdir() }
        val folder = File(root, CARD_PLAYLIST_FOLDER).apply { mkdir() }
        val tree = DocumentsContract.buildTreeDocumentUri("music.test", "Music")
        try {
            MockWebServer().use { server ->
                server.start()
                repeat(2) { server.enqueue(MockResponse().setResponseCode(404)) }
                val origin = server.url("/").toString().removeSuffix("/")
                val room = Room(origin, "device", "fixture", RoomNetwork(app, origin))
                val playlist = SavedPlaylist("train", "Train", 2)
                val marker = CardSaves.playlistMarker(origin, playlist.key)
                val manifest = File(folder, "Train [$marker].m3u8")
                val entries = listOf("retained", "first", "last").map { id ->
                    val file = File(folder, "$id [${CardSaves.key(id)}].mp3").apply { writeText(id) }
                    "#LISTENING-TRACK $id\n${file.name}"
                }
                manifest.writeText("#EXTM3U\n#LISTENING-PLAYLIST\n" + entries.joinToString("\n"))
                fun recording(id: String, index: Int) = CardMember(id, SaveTrack("/api/audio/$index", id, "", "", 1.0))
                val missing = CardMember("retained", null)
                val source = CardTrackList(listOf(recording("first", 1), missing, missing, recording("last", 2)))
                val events = mutableListOf<String>()
                val saves = CardSaves(readOnlyFolder(root), tree, File(root, "scratch"), CardSaveOperation())
                // The read-only card refuses the final manifest; a complete save must never be announced.
                assertThrows(SecurityException::class.java) {
                    saves.saveMp3Playlist(room, playlist, source, onTrack = { events += it.title }) { events += "$it ready" }
                }
                assertEquals(listOf("2 ready", "first", "3 ready", "last"), events)
                assertEquals(2, server.requestCount)
            }
        } finally {
            root.deleteRecursively()
        }
    }

    private fun readOnlyFolder(root: File) = ContentResolver.wrap(object : ContentProvider() {
        fun file(uri: Uri): File {
            val id = DocumentsContract.getDocumentId(uri)
            return if (id == "Music") root else File(root, id.removePrefix("Music/"))
        }
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                           selectionArgs: Array<out String>?, sortOrder: String?) = MatrixCursor(projection!!).apply {
            val children = file(uri).listFiles() ?: throw java.io.FileNotFoundException()
            for (child in children) newRow().apply {
                add(Document.COLUMN_DOCUMENT_ID, "Music/" + child.relativeTo(root).path)
                add(Document.COLUMN_DISPLAY_NAME, child.name)
                add(Document.COLUMN_MIME_TYPE, if (child.isDirectory) Document.MIME_TYPE_DIR else "application/octet-stream")
                add(Document.COLUMN_SIZE, child.length())
            }
        }
        override fun openFile(uri: Uri, mode: String) = ParcelFileDescriptor.open(file(uri), ParcelFileDescriptor.MODE_READ_ONLY)
        override fun call(method: String, arg: String?, extras: android.os.Bundle?): android.os.Bundle? =
            throw SecurityException("Read-only test folder")
        override fun onCreate() = true
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
    })
}
