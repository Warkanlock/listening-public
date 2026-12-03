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
        val resolver = ContentResolver.wrap(object : ContentProvider() {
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
            override fun onCreate() = true
            override fun getType(uri: Uri): String? = null
            override fun insert(uri: Uri, values: ContentValues?): Uri? = null
            override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
            override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
        })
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
}
