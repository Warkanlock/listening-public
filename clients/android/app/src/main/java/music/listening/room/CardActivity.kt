package music.listening.room

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.provider.DocumentsContract
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import org.json.JSONObject
import java.util.concurrent.Executor
import java.util.concurrent.Executors

internal const val OPEN_SAVED_PLAYLISTS = "open_saved_playlists"

/** A recycled local list and an independent transport that can resume before a folder scan finishes. */
class CardActivity : Activity() {
    internal companion object {
        fun savedPlaylist(context: android.content.Context, tree: Uri?, target: PlaylistSaveTarget? = null,
                          marker: String? = null, songIndex: Int? = null, songId: String? = null,
                          replica: String? = target?.replica, playSaved: Boolean = false) =
            Intent(context, CardActivity::class.java).setData(tree).putExtra(OPEN_SAVED_PLAYLISTS, true)
                .putExtra(SavedCardBrowser.REPLICA, replica).putExtra(SavedCardBrowser.KEY, target?.key)
                .putExtra(SavedCardBrowser.MARKER, marker).putExtra(SavedCardBrowser.SONG, songIndex ?: -1)
                .putExtra(SavedCardBrowser.MEMBER, songId).putExtra(SavedCardBrowser.PLAY, playSaved)
    }

    private val ui by lazy { RoomUi(this) }
    private val prefs by lazy { getSharedPreferences("card", MODE_PRIVATE) }
    private val io = Executors.newSingleThreadExecutor()
    private val folders = mutableListOf<CardEntry>()
    private val savedOnly get() = intent.getBooleanExtra(OPEN_SAVED_PLAYLISTS, false)
    private var folderEntries = emptyList<CardEntry>()
    private val cardStatus by lazy { getSharedPreferences("card_saves", MODE_PRIVATE) }
    private val reload = Runnable { if (savedOnly && !isFinishing && !isDestroyed) showFolder() }
    private val cardChange = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        if (savedOnly) { list.removeCallbacks(reload); list.postDelayed(reload, 350) }
    }
    private val directPlay get() = intent.getBooleanExtra(SavedCardBrowser.PLAY, false)
    private var directPlayTree: Uri? = null
    private fun selectedTree() = when {
        directPlay -> directPlayTree
        savedOnly -> CardPlaylistStorage.savedTree(prefs)
        else -> prefs.getString("tree", null)?.let(Uri::parse)
    }
    private var tree: Uri? = null
    private var controller: MediaController? = null
    private var future: ListenableFuture<MediaController>? = null
    private var query: CancellationSignal? = null
    private var pendingPlay: ((MediaController) -> Unit)? = null
    private var bookmark: CardBookmark? = null
    private var resumeQueueId: String? = null
    private var listedFolder: String? = null
    private var songs = emptyList<MediaItem>()
    private var songIndices = emptyMap<String, Int>()
    private var loadingPlaylist = false
    private var savedBrowser: SavedCardBrowser? = null
    private lateinit var folderTools: LinearLayout
    private lateinit var playlistPlay: Button
    private val progressListener: (List<PlaylistSaveProgress>) -> Unit = { savedBrowser?.transferChanged(it) }
    private lateinit var heading: TextView
    private lateinit var status: TextView
    private lateinit var problem: RoomProblemView
    private lateinit var list: ListView
    private lateinit var playingBar: NowPlayingBar
    private lateinit var start: Button
    private lateinit var up: ImageButton
    private lateinit var roomShortcut: ImageButton
    private lateinit var folder: Button

    private val adapter = object : BaseAdapter() {
        var entries = emptyList<CardEntry>()
        override fun getCount() = entries.size
        override fun getItem(position: Int) = entries[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, reused: View?, parent: ViewGroup): View {
            val row = (reused as? TextView) ?: ui.label("", 17f).apply {
                minHeight = ui.dp(if (ui.eInk) 48 else 54)
                gravity = Gravity.CENTER_VERTICAL
                val vertical = ui.dp(if (ui.eInk) 4 else 6)
                setPadding(ui.dp(8), vertical, ui.dp(8), vertical)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }
            val entry = entries[position]
            val mark = when {
                entry.folder -> ui.controlMark(Mark.FOLDER, 20)
                entry.playlist -> ui.controlMark(Mark.ALBUM, 20)
                else -> null
            }
            row.setCompoundDrawablesRelative(mark, null, if (entry.folder) ui.controlMark(Mark.BROWSE, 16) else null, null)
            row.compoundDrawablePadding = ui.dp(10)
            row.text = entry.title
            row.contentDescription = when {
                entry.folder -> "${entry.title}, folder"
                entry.playlist -> "${entry.title}, playlist"
                else -> null
            }
            return row
        }
    }
    private val listener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) = controls()
        override fun onPlayerError(error: PlaybackException) {
            showProblem("Couldn’t play this song", "Check that the card is inserted or choose another song.")
        }
    }

    override fun onCreate(saved: Bundle?) {
        super.onCreate(saved)
        ui.theme.applyWindow(this, ui.paper)
        directPlayTree = saved?.getString("direct_play_tree")?.let(Uri::parse) ?: intent.data
        if (saved == null && savedOnly && !directPlay) intent.data?.let { card ->
            prefs.edit().putString("saved_browse_tree", card.toString()).apply()
        }
        tree = selectedTree()
        val body = ui.screen()
        heading = ui.heading("Device files", 23f).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        up = ui.iconButton("Back", Mark.BACK, outlined = false) {
            if (savedOnly || folders.isNotEmpty()) onBackPressed() else returnToRoom()
        }
        roomShortcut = ui.iconButton("Back to room", Mark.ROOM, outlined = false, action = ::returnToRoom)
        body.addView(ui.header(heading, up, roomShortcut))
        folder = ui.button("Change folder") { chooseFolder() }
        folderTools = ui.row(8).apply {
            addView(folder, LinearLayout.LayoutParams(0, -2, 1f))
            addView(ui.iconButton("Save for offline", Mark.DOWNLOAD) {
                startActivity(Intent(this@CardActivity, CardSaveActivity::class.java))
            })
            addView(ui.iconButton("Playlist listen sync", Mark.REFRESH) { showListenSync() })
        }
        body.addView(folderTools)
        playlistPlay = ui.button("Play playlist", true) { savedBrowser?.playSelected() }.apply { visibility = View.GONE }
        body.addView(playlistPlay)
        status = ui.label("", 14f, ui.secondary).apply {
            visibility = View.GONE
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        body.addView(status)
        problem = RoomProblemView(this, ui)
        body.addView(problem)
        if (savedOnly) {
            savedBrowser = SavedCardBrowser(this, ui, ::playSavedSong, ::updateSavedHeading)
            savedBrowser?.restore(saved, intent)
        }
        list = savedBrowser?.list ?: ui.listView().apply {
            if (ui.eInk) {
                overScrollMode = View.OVER_SCROLL_NEVER
                setFriction(ViewConfiguration.getScrollFriction() * 3)
            }
            divider = android.graphics.drawable.ColorDrawable(ui.rule)
            dividerHeight = ui.dp(1)
            adapter = this@CardActivity.adapter
            setOnItemClickListener { _, _, index, _ ->
                if (loadingPlaylist) return@setOnItemClickListener
                val entry = this@CardActivity.adapter.getItem(index)
                if (entry.folder) {
                    folders.add(entry)
                    showFolder()
                } else if (entry.playlist) {
                    openPlaylist(entry)
                } else {
                    val queue = songs
                    val position = songIndices[entry.id] ?: return@setOnItemClickListener
                    resumeQueueId = null
                    startPlayback { it.setMediaItems(queue, position, 0) }
                }
            }
        }
        body.addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
        body.addView(PlaylistSaveProgressView(this, ui))
        playingBar = NowPlayingBar(this, ui, ::showNowPlaying) {
            if (!loadingPlaylist && pendingPlay == null) playOrResume()
        }
        body.addView(playingBar)
        start = ui.button("Play folder", true, action = ::playOrResume).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            visibility = View.GONE
        }
        body.addView(start)
        setContentView(body)
    }

    override fun onStart() {
        super.onStart()
        val selected = selectedTree()
        if (selected != tree) {
            tree = selected
            folders.clear()
            listedFolder = null
            savedBrowser?.changeFolder()
        }
        bookmark = tree?.let { CardBookmark.load(this, it) }
        if (savedOnly) PlaylistSaveTransfers.observe(progressListener)
        cardStatus.registerOnSharedPreferenceChangeListener(cardChange)
        if (!savedOnly && listedFolder == null && folders.isEmpty()) restoreFolder()
        controls()
        connectController()
        showFolder()
    }

    private fun historyTask(action: () -> Unit) {
        io.execute {
            try { action() } catch (error: Exception) {
                runOnUiThread {
                    if (!isDestroyed && !isFinishing)
                        showProblem("Couldn’t open listen history", "Try opening playlist listen sync again.",
                            Entry("Open listen sync") { showListenSync() })
                }
            }
        }
    }

    private fun showListenSync() {
        val room = Room.load(this, homeWifi = true)
        if (room == null) { showStatus("Pair with your Listening room to sync saved playlist listens."); return }
        val history = CardHistory.forRoom(this, room)
        val current = controller?.currentMediaItem?.requestMetadata?.extras
        val marker = current?.takeIf { it.getString(CardListenRecorder.DEVICE) == room.replicaId }
            ?.getString(CardBookmark.PLAYLIST)
        val title = current?.getString(CardListenRecorder.LIST_NAME) ?: "this playlist"
        historyTask {
            val count = history.pendingCount()
            val link = marker != null && !history.knowsPlaylist(marker)
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                val dialog = android.app.AlertDialog.Builder(this).setTitle("Playlist listen sync")
                val description = "Finished and skipped songs from saved MP3 playlists sync on home Wi-Fi. " +
                    "Allow offline sync for this phone in your room’s Settings → Devices."
                fun toggle(value: Boolean) {
                    historyTask {
                        history.enable(value)
                        CardHistorySync.schedule(history)
                        if (value) CardHistorySync.enqueue(history)
                        runOnUiThread { if (!isDestroyed) showStatus(if (value) "Playlist listen sync is on." else "Playlist listen sync is off.") }
                    }
                }
                if (history.enabled) {
                    dialog.setMessage(listOf(description, "$count listens waiting.", history.status)
                        .filterNotNull().joinToString("\n\n"))
                    dialog.setPositiveButton("Sync now") { _, _ -> CardHistorySync.enqueue(history, explicit = true) }
                        .setNeutralButton("Turn off") { _, _ -> toggle(false) }
                    val actions = ui.column()
                    if (link && marker != null) actions.addView(ui.button("Link current playlist") {
                        android.app.AlertDialog.Builder(this).setTitle("Link $title?")
                            .setMessage("Match this saved playlist to songs in ${room.origin} and sync its listens there.")
                            .setNegativeButton("Cancel", null).setPositiveButton("Link playlist") { _, _ ->
                                historyTask {
                                    history.rememberPlaylist(marker)
                                    CardHistorySync.enqueue(history, explicit = true)
                                }
                            }.show()
                    })
                    actions.addView(ui.button("Restore room access") {
                        startActivity(Intent(this, RoomActivity::class.java).putExtra("home_wifi", true)
                            .putExtra("recover_card_listens", true))
                    })
                    dialog.setView(actions)
                } else dialog.setMessage(description).setPositiveButton("Turn on") { _, _ -> toggle(true) }
                dialog.setNegativeButton("Close", null).show()
            }
        }
    }

    private fun showProblem(title: String, detail: String, recovery: Entry? = null) {
        status.visibility = View.GONE
        problem.show(title, detail, recovery)
    }

    private fun folderProblem(detail: String) {
        showProblem("Music folder unavailable", detail, Entry("Choose folder") { chooseFolder() })
    }

    private fun showStatus(message: String) {
        problem.clear()
        status.text = message
        status.visibility = if (message.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun connectController() {
        future?.let(MediaController::releaseFuture)
        val pending = MediaController.Builder(this, SessionToken(this, ComponentName(this, CardPlayback::class.java))).buildAsync()
        future = pending
        pending.addListener({
            if (future === pending && !pending.isCancelled) {
                val ready = runCatching { pending.get() }.getOrNull()
                controller = ready
                if (ready != null) {
                    ready.addListener(listener)
                    pendingPlay?.invoke(ready)
                } else if (pendingPlay != null) {
                    showProblem("Couldn’t start the player", "Tap a song to try playing from this card again.")
                }
                pendingPlay = null
                controls()
            }
        }, Executor { runOnUiThread(it) })
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        if (directPlay) out.putString("direct_play_tree", directPlayTree?.toString())
        savedBrowser?.remember(out)
    }

    override fun onStop() {
        if (savedOnly) PlaylistSaveTransfers.remove(progressListener)
        cardStatus.unregisterOnSharedPreferenceChangeListener(cardChange)
        list.removeCallbacks(reload)
        query?.cancel()
        query = null
        pendingPlay = null
        controller?.removeListener(listener)
        controller = null
        future?.let(MediaController::releaseFuture)
        future = null
        super.onStop()
    }

    override fun onDestroy() {
        io.shutdownNow()
        super.onDestroy()
    }

    override fun onBackPressed() {
        if (savedBrowser?.nested == true) {
            savedBrowser?.back()
            showFolder()
        } else if (savedOnly && isTaskRoot) returnToRoom()
        else if (folders.isEmpty()) super.onBackPressed()
        else {
            folders.removeAt(folders.lastIndex)
            showFolder()
        }
    }

    private fun returnToRoom() {
        startActivity(Intent(this, RoomActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        finish()
    }

    private fun chooseFolder() = startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION), 1)

    @Deprecated("Uses the platform folder picker")
    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        super.onActivityResult(request, result, data)
        if (request != 1 || result != RESULT_OK) return
        val uri = data?.data ?: return
        if (uri.authority != "com.android.externalstorage.documents") {
            folderProblem("Choose a Music folder in local storage or on the SD card.")
            return
        }
        try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            val old = tree
            tree = uri
            if (directPlay) directPlayTree = uri
            folders.clear()
            if (old != uri) {
                savedBrowser?.changeFolder()
                listedFolder = null
                bookmark = null
                pendingPlay = null
                val player = controller
                if (player != null) player.clearMediaItems()
                else pendingPlay = { it.clearMediaItems() }
                prefs.edit().putString(if (savedOnly) "saved_browse_tree" else "tree", uri.toString()).remove("resume_uri")
                    .remove("resume_title").remove("resume_position").apply()
                if (old != null && contentResolver.persistedUriPermissions.none { it.uri == old && it.isWritePermission } &&
                    listOf("tree", "saved_browse_tree", "sd_tree").none { prefs.getString(it, null) == old.toString() }) runCatching {
                    contentResolver.releasePersistableUriPermission(old, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            }
            controls()
            showFolder()
        } catch (_: SecurityException) {
            folderProblem("Select the folder again to allow read access.")
        }
    }

    private fun restoreFolder() {
        val root = tree ?: return
        val saved = bookmark ?: return
        val rootId = DocumentsContract.getTreeDocumentId(root)
        val prefix = if (rootId.endsWith(':')) rootId else "$rootId/"
        val relative = DocumentsContract.getDocumentId(saved.uri).removePrefix(prefix)
        val ancestors = relative.split('/').dropLast(1)
        var path = prefix.trimEnd('/')
        for (name in ancestors) {
            path += if (path.endsWith(':')) name else "/$name"
            folders.add(CardEntry(path, name, true))
        }
    }

    private fun showFolder() {
        query?.cancel()
        query = null
        val root = tree
        val parent = folders.lastOrNull()
        if (!savedOnly) heading.text = parent?.name ?: "Device files"
        else if (savedBrowser?.detail != true) heading.text = "Saved playlists"
        val back = if (savedOnly) "Back" else if (parent == null) "Back to room" else "Back to parent folder"
        up.contentDescription = back
        up.tooltipText = back
        roomShortcut.visibility = if (parent == null) View.GONE else View.VISIBLE
        folder.text = if (root == null) "Choose Music folder" else "Change folder"
        folder.isSelected = root == null
        if (root == null) {
            showStatus("Select a Music folder on your phone or microSD card.")
            return
        }
        if (savedOnly) {
            loadSaved(root)
            return
        }
        val parentId = parent?.id ?: DocumentsContract.getTreeDocumentId(root)
        if (listedFolder != parentId) {
            updateList(emptyList())
            songs = emptyList()
            songIndices = emptyMap()
            controls()
            showStatus("Reading folder…")
        }
        val signal = CancellationSignal()
        query = signal
        io.execute {
            val result = runCatching {
                val entries = readFolder(root, parentId, signal)
                val audio = entries.filterNot { it.folder || it.playlist }
                val queue = audio.map {
                    val uri = DocumentsContract.buildDocumentUriUsingTree(root, it.id)
                    MediaItem.Builder().setMediaId(uri.toString()).setUri(uri).build()
                }
                Triple(entries, queue, audio.withIndex().associate { it.value.id to it.index })
            }
            runOnUiThread {
                if (query !== signal || isDestroyed) return@runOnUiThread
                result.onSuccess { (entries, queue, indices) ->
                    listedFolder = parentId
                    folderEntries = entries
                    songs = queue
                    songIndices = indices
                    updateList(entries)
                    completeResumeQueue()
                    controls()
                    showStatus(when {
                        entries.isEmpty() -> "No music here yet. Add audio files or choose another folder."
                        else -> ""
                    })
                }.onFailure {
                    listedFolder = null
                    songs = emptyList()
                    songIndices = emptyMap()
                    updateList(emptyList())
                    controls()
                    folderProblem("Insert the card or select its Music folder again.")
                }
            }
        }
    }

    private fun updateSavedHeading(name: String?) {
        heading.text = name ?: "Saved playlists"
        up.contentDescription = if (savedBrowser?.nested == true) "Back to Saved playlists" else "Back"
        up.tooltipText = up.contentDescription
        folderTools.visibility = if (name == null) View.VISIBLE else View.GONE
        playlistPlay.visibility = if (name == null) View.GONE else View.VISIBLE
        playlistPlay.isEnabled = (savedBrowser?.selectedReady ?: 0) > 0
    }

    private fun loadSaved(root: Uri) {
        val signal = CancellationSignal()
        query = signal
        io.execute {
            val result = runCatching {
                CardPlaylistStorage.savedPlaylists(this, root, signal, intent.getStringExtra(SavedCardBrowser.REPLICA),
                    forMicroSdSave = directPlay)
            }
            runOnUiThread {
                if (query !== signal || isDestroyed) return@runOnUiThread
                result.onSuccess { playlists ->
                    savedBrowser?.replace(playlists)
                    showStatus(when {
                        savedBrowser?.detail == true && savedBrowser?.list?.count == 0 -> savedBrowser!!.emptyMessage
                        playlists.isEmpty() -> "No playlists in this folder yet."
                        else -> ""
                    })
                }.onFailure {
                    savedBrowser?.replace(emptyList())
                    folderProblem("Insert the card or select its Music folder again.")
                }
            }
        }
    }

    private fun playSavedSong(playlist: SavedCardPlaylist, index: Int) {
        val root = tree ?: return
        if (playlist.songs.getOrNull(index)?.audio == null) return
        val device = playlist.target?.replica ?: Room.load(this, homeWifi = true)?.replicaId
        val queue = playlist.songs.mapNotNull { song ->
            song.audio?.let { playlistItem(root, it, playlist.name, playlist.marker, device) }
        }
        val position = playlist.songs.take(index).count { it.audio != null }
        resumeQueueId = null
        startPlayback { it.setMediaItems(queue, position, 0) }
    }

    private fun readFolder(root: Uri, parent: String, signal: CancellationSignal): List<CardEntry> {
        val entries = CardPlaylistStorage.entries(contentResolver, root, parent, signal)
        return entries.sortedWith(compareBy<CardEntry> { !it.folder }.thenBy { !it.playlist }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.name })
    }

    private fun playlistItems(root: Uri, entry: CardEntry, entries: List<CardEntry>): List<MediaItem> {
        val marker = entry.marker ?: return emptyList()
        val device = Room.load(this, homeWifi = true)?.replicaId
        val byName = entries.filter { !it.folder && !it.playlist }.associateBy { it.name }
        return CardPlaylistStorage.tracks(contentResolver, root, entry, byName).map { track ->
            playlistItem(root, track, entry.title, marker, device)
        }
    }

    private fun playlistItem(root: Uri, track: CardEntry, title: String, marker: String?, device: String?): MediaItem {
        val audio = DocumentsContract.buildDocumentUriUsingTree(root, track.id)
        return MediaItem.Builder().setMediaId(audio.toString()).setUri(audio)
            .setRequestMetadata(MediaItem.RequestMetadata.Builder().setExtras(Bundle().apply {
                putString(CardBookmark.PLAYLIST, marker)
                putString(CardListenRecorder.DEVICE, device)
                putString(CardListenRecorder.LIST_NAME, title)
                putString(CardListenRecorder.TOKEN, marker?.let { CardRecording.from(it, track.name)?.token })
            }).build()).build()
    }

    private fun openPlaylist(entry: CardEntry) {
        val root = tree ?: return
        val folderId = listedFolder
        val entries = folderEntries
        loadingPlaylist = true
        controls()
        io.execute {
            val result = runCatching { playlistItems(root, entry, entries) }
            runOnUiThread {
                loadingPlaylist = false
                if (isDestroyed || isFinishing) return@runOnUiThread
                if (folderId == listedFolder && root == tree) {
                    result.onSuccess { queue ->
                        if (queue.isEmpty()) showStatus("No saved songs from this playlist are on the card.")
                        else {
                            showStatus("")
                            resumeQueueId = null
                            startPlayback { it.setMediaItems(queue, 0, 0) }
                        }
                    }.onFailure {
                        showProblem("Couldn’t open playlist", "Check that the card is inserted and the playlist file is readable.",
                            Entry("Retry") { openPlaylist(entry) })
                    }
                }
                controls()
            }
        }
    }

    private fun resumePlaylist(saved: CardBookmark, marker: String) {
        val root = tree ?: return
        loadingPlaylist = true
        controls()
        io.execute {
            val queue = runCatching {
                val parent = DocumentsContract.getDocumentId(saved.uri).substringBeforeLast('/')
                val entries = readFolder(root, parent, CancellationSignal())
                val manifest = entries.firstOrNull {
                    it.marker == marker
                }
                manifest?.let { playlistItems(root, it, entries) }.orEmpty()
            }.getOrDefault(emptyList())
            runOnUiThread {
                loadingPlaylist = false
                if (isDestroyed || isFinishing || root != tree) return@runOnUiThread
                val id = saved.uri.toString()
                val index = saved.occurrence.takeIf { queue.getOrNull(it)?.mediaId == id }
                    ?: queue.indexOfFirst { it.mediaId == id }
                startPlayback {
                    if (index >= 0) {
                        val resumed = queue.toMutableList()
                        val item = resumed[index]
                        val extras = Bundle(item.requestMetadata.extras ?: Bundle()).apply {
                            putString(CardListenRecorder.RESUME, saved.listenId)
                        }
                        resumed[index] = item.buildUpon().setRequestMetadata(
                            item.requestMetadata.buildUpon().setExtras(extras).build()).build()
                        it.setMediaItems(resumed, index, saved.position)
                    }
                    else it.setMediaItem(saved.item(), saved.position)
                }
            }
        }
    }

    private fun updateList(entries: List<CardEntry>) {
        if (adapter.entries == entries) return
        adapter.entries = entries
        adapter.notifyDataSetChanged()
    }

    private fun startPlayback(select: (MediaController) -> Unit) {
        val start: (MediaController) -> Unit = {
            select(it)
            it.prepare()
            it.play()
        }
        controller?.let(start) ?: run {
            pendingPlay = start
            if (future?.isDone != false) connectController()
        }
        controls()
    }

    private fun completeResumeQueue() {
        val id = resumeQueueId ?: return
        val player = controller ?: return
        val index = songs.indexOfFirst { it.mediaId == id }
        if (index < 0 || player.mediaItemCount != 1 || player.currentMediaItem?.mediaId != id) return
        resumeQueueId = null
        player.addMediaItems(0, songs.take(index))
        player.addMediaItems(songs.drop(index + 1))
    }

    private fun playOrResume() {
        val player = controller
        if (player?.currentMediaItem != null) {
            if (player.playWhenReady) player.pause()
            else {
                if (player.playbackState == Player.STATE_ENDED) player.seekTo(0)
                if (player.playbackState == Player.STATE_IDLE) player.prepare()
                player.play()
            }
            return
        }
        bookmark?.let { saved ->
            saved.playlist?.let { marker ->
                resumePlaylist(saved, marker)
                return
            }
            startPlayback { ready ->
                val index = songs.indexOfFirst { it.mediaId == saved.uri.toString() }
                if (index >= 0) ready.setMediaItems(songs, index, saved.position)
                else {
                    resumeQueueId = saved.uri.toString()
                    ready.setMediaItem(saved.item(), saved.position)
                }
            }
        } ?: run {
            if (songs.isNotEmpty()) startPlayback { it.setMediaItems(songs) }
        }
    }

    private fun controls() {
        val player = controller
        val item = player?.currentMediaItem
        val metadata = player?.mediaMetadata
        val title = metadata?.title?.toString()
            ?: item?.mediaId?.let(Uri::parse)?.takeIf { it.scheme == "content" }?.let(CardBookmark::documentTitle)
            ?: bookmark?.title.orEmpty()
        val transport = if (player?.playWhenReady == true) PlaybackTransport.Pause else PlaybackTransport.Play
        playingBar.render(if (item == null) "" else title, metadata?.artist?.toString().orEmpty(), transport)
        val starting = loadingPlaylist || pendingPlay != null
        val label = when {
            starting -> "Starting…"
            bookmark != null -> "Resume · ${bookmark?.title.orEmpty()}"
            else -> "Play folder"
        }
        if (!TextUtils.equals(start.text, label)) start.text = label
        start.visibility = if (item == null && (starting || bookmark != null || songs.isNotEmpty())) View.VISIBLE else View.GONE
        start.isEnabled = !starting
    }

    private fun showNowPlaying() {
        val player = controller ?: return
        if (player.currentMediaItem == null) return
        val sleeve = RecordSleeve(this, ui)
        val transport = ui.iconButton("Play", Mark.PLAY, true, action = ::playOrResume)
        val back = ui.iconButton("Previous track", Mark.PREVIOUS) { player.seekToPrevious() }
        val forward = ui.iconButton("Next track", Mark.NEXT) { player.seekToNext() }
        val queue = ui.queueButton {
            val first = player.currentMediaItemIndex + 1
            val tracks = (first until player.mediaItemCount).map { index ->
                val item = player.getMediaItemAt(index)
                val title = item.mediaMetadata.title ?: CardBookmark.documentTitle(Uri.parse(item.mediaId))
                Entry(title.toString(), item.mediaMetadata.artist?.toString().orEmpty()) {
                    player.seekToDefaultPosition(index)
                }
            }
            ui.showQueue(this, tracks)
        }
        fun render() {
            val item = player.currentMediaItem ?: return
            val metadata = player.mediaMetadata
            val title = metadata.title ?: CardBookmark.documentTitle(Uri.parse(item.mediaId))
            val track = JSONObject().put("title", title.toString())
                .put("artist", metadata.artist?.toString().orEmpty())
            sleeve.bind(track, item.mediaId, metadata.artworkData)
            ui.playbackIcon(transport, if (player.playWhenReady) "Pause" else "Play", showPause = player.playWhenReady)
            back.isEnabled = player.isCurrentMediaItemSeekable
            forward.isEnabled = player.hasNextMediaItem()
        }
        val controls = ui.column(8).apply {
            addView(ui.transport(back, transport, forward), LinearLayout.LayoutParams(-1, -2))
            addView(queue, LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
            })
        }
        val layout = ui.playerContent(sleeve, controls).apply {
            setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(8))
        }
        val updates = object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) = render()
        }
        render()
        player.addListener(updates)
        val body = (if (ui.eInk) InkScroll(this) else ScrollView(this)).apply {
            if (ui.eInk) overScrollMode = View.OVER_SCROLL_NEVER
            addView(layout)
        }
        SongDetailsStyle(ui).dialog(this, "Now playing", body,
            closeLabel = "Close player").apply {
            setOnDismissListener { player.removeListener(updates) }
            show()
            if (ui.compactPlayerLandscape) {
                window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
        }
    }

}
