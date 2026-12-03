package music.listening.room

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors

internal const val RESTORE_PLAYLIST_ACCESS = "restore_playlist_access"
internal const val OPEN_CAMPING = "open_camping"

class CardSaveActivity : Activity() {
    private data class TripPreview(val roomId: String, val mixes: List<Pair<SavedPlaylist, List<SaveTrack>>>) {
        val songCount = mixes.sumOf { it.second.size }
        val summary get() = "$songCount songs across ${mixes.size} mixes"
    }

    private val ui by lazy { RoomUi(this) }
    private val camping get() = intent.getBooleanExtra(OPEN_CAMPING, false)
    private val requestedPlaylist by lazy {
        intent.getStringExtra(PLAYLIST_KEY)?.let { key ->
            SavedPlaylist(key, requireNotNull(intent.getStringExtra(PLAYLIST_NAME)), intent.getIntExtra(PLAYLIST_READY, 0))
        }
    }
    private val directSave get() = intent.getBooleanExtra(DIRECT_SAVE, false)
    private val transferStatus by lazy { getSharedPreferences("card_saves", MODE_PRIVATE) }
    private var statusKey: String? = null
    private lateinit var progress: PlaylistSaveProgressView
    private lateinit var browse: Button
    private lateinit var browseCard: Button
    private lateinit var offlineCounts: TextView
    private lateinit var playSaved: Button
    private var saveTarget: PlaylistSaveTarget? = null
    private var cardContents: Result<SavedCardPlaylist?>? = null
    private var cardRead: CancellationSignal? = null
    private var readAgain = false
    private var readingEnabled = false
    private var starting = false
    private val cardReader = Executors.newSingleThreadExecutor()
    private var cardReadScheduled = false
    private val refreshCard = Runnable {
        cardReadScheduled = false
        readSavedPlaylist()
    }
    private var transfers = emptyList<PlaylistSaveProgress>()
    private val transferObserver: (List<PlaylistSaveProgress>) -> Unit = {
        val previous = transfers.firstOrNull { it.id == statusKey }
        transfers = it
        val live = transfers.firstOrNull { it.id == statusKey }
        if (live != null) starting = false
        if (previous?.ready != live?.ready || previous?.total != live?.total) scheduleCardRead()
        renderTransferStatus()
    }
    private var choosingFolder = false
    private val statusListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        val id = statusKey
        if (id != null && (key == id || key == "failed/$id" || key == "pair/$id" ||
                key == "saving/$id" || key == "waiting/$id")) {
            scheduleCardRead()
            renderTransferStatus()
        }
    }
    private var operation: CardSaveOperation? = null
    private lateinit var status: TextView
    private lateinit var problem: RoomProblemView
    private lateinit var find: Button
    private lateinit var invitation: Button
    private lateinit var format: Button
    private lateinit var sizes: LinearLayout
    private lateinit var action: Button
    private lateinit var list: LinearLayout
    private var playlist: SavedPlaylist? = null
    private var tripSize: Int? = null
    private var trip: TripPreview? = null
    private var tree: Uri? = null
    private var busy = false

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        ui.theme.applyWindow(this, ui.paper)
        val frame = ui.screen()
        val selected = requestedPlaylist
        playlist = selected
        val heading = when {
            directSave -> "Save to microSD"
            selected != null -> "Download playlist"
            camping -> "Camping mode"
            else -> "Save for offline"
        }
        val back = if (directSave) ui.button("Back", action = ::returnFromSave)
            else ui.iconButton("Back", Mark.BACK, outlined = false) { finish() }
        frame.addView(ui.header(ui.heading(heading, 23f), back))
        if (directSave && android.os.Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, ::returnFromSave)
        }
        val layout = ui.column(6)
        frame.addView(ui.scroll(layout), LinearLayout.LayoutParams(-1, 0, 1f))
        if (directSave && selected != null) {
            layout.addView(ui.heading(selected.name, 20f))
            offlineCounts = ui.label("", 15f).apply { visibility = View.GONE }
            layout.addView(offlineCounts)
            playSaved = ui.button("Play saved songs", true) {
                val target = saveTarget ?: return@button
                startActivity(CardActivity.savedPlaylist(this, target.card, target,
                    marker = cardContents?.getOrNull()?.marker, playSaved = true))
            }.apply { isEnabled = false }
            layout.addView(playSaved)
        }
        val instructions = when {
            directSave && selected != null -> "Save MP3s from ${selected.name} to your microSD card."
            selected != null -> "Save ${selected.available} playable ${if (selected.available == 1) "song" else "songs"} from ${selected.name} to your Music folder over Wi-Fi."
            camping -> "Choose a song count to preview mixes you can save for your trip."
            else -> "Connect on home Wi-Fi to choose a playlist to save."
        }
        status = ui.label(instructions, 15f, ui.secondary).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        layout.addView(status)
        progress = PlaylistSaveProgressView(this, ui, detailed = true)
        layout.addView(progress)
        browse = ui.button("Continue browsing", action = ::returnFromSave).apply { visibility = View.GONE }
        if (directSave) layout.addView(browse)
        else frame.addView(PlaylistSaveProgressView(this, ui))
        problem = RoomProblemView(this, ui)
        layout.addView(problem)
        find = ui.button("Connect over Wi-Fi", true) { findRoom() }.apply {
            visibility = if (camping) View.GONE else View.VISIBLE
        }
        invitation = ui.button("Wi-Fi address or invitation") { openPairing() }
        format = ui.button(formatLabel()) { CardFormat.choose(this) { format.text = formatLabel() } }.apply {
            visibility = if (selected == null) View.GONE else View.VISIBLE
        }
        sizes = ui.row(6).apply {
            for (count in tripSizes) {
                addView(ui.button("$count songs") { makeTrip(count) }, LinearLayout.LayoutParams(0, -2, 1f))
            }
            visibility = if (camping) View.VISIBLE else View.GONE
        }
        action = ui.button(if (selected == null) "Save" else "Save to Music folder", true) {
            if (camping) prepareTrip() else playlist?.let(::prepare)
        }.apply { visibility = if (selected == null) View.GONE else View.VISIBLE }
        list = ui.column()
        layout.addView(sizes)
        if (camping) layout.addView(list)
        layout.addView(format)
        layout.addView(action)
        if (!camping && selected == null) {
            layout.addView(list)
            layout.addView(find)
        }
        if (!directSave) layout.addView(invitation)
        if (!camping && selected == null) {
            layout.addView(ui.line())
            layout.addView(ui.button("Camping mode") {
                startActivity(Intent(this, CardSaveActivity::class.java).putExtra(OPEN_CAMPING, true))
            })
        }
        setContentView(frame)
        val folders = getSharedPreferences("card", MODE_PRIVATE)
        val musicFolder = folders.getString("tree", null)?.let(Uri::parse)
        val viewingSave = directSave && intent.getBooleanExtra(VIEW_PLAYLIST_SAVE, false)
        tree = when {
            state?.getString("music_tree") != null -> Uri.parse(state.getString("music_tree"))
            viewingSave -> intent.data
            directSave -> folders.getString("sd_tree", null)?.let(Uri::parse)
                ?: musicFolder?.takeIf { CardPlaylistTransfer.isRemovableFolder(this, it) }
            else -> musicFolder
        }
        if (directSave && selected != null) {
            format.visibility = View.GONE
            action.text = "Save to microSD"
            action.setOnClickListener { startCardTransfer(selected) }
            layout.addView(ui.button("Browse playlists on microSD") {
                val card = tree ?: return@button
                startActivity(CardActivity.savedPlaylist(this, card,
                    replica = intent.getStringExtra(PLAYLIST_REPLICA)))
            }.also { browseCard = it })
            choosingFolder = state?.getBoolean("choosing_folder") == true
            attachSave(selected)
            val alreadyRequested = statusKey?.let {
                transferStatus.contains(it) || CardPlaylistTransfer.isRunning(it)
            } == true
            if (state == null && !viewingSave && !alreadyRequested) {
                startCardTransfer(selected)
            } else {
                status.text = "Choose a Music folder on your microSD card."
                renderTransferStatus()
            }
        } else if (intent.getBooleanExtra(BROWSE_PAIRED_ROOM, false)) findRoom()
    }

    private fun returnFromSave() {
        if (isTaskRoot) startActivity(Intent(this, RoomActivity::class.java))
        finish()
    }

    @Deprecated("Used by Android 12 and earlier")
    override fun onBackPressed() {
        if (directSave) returnFromSave() else super.onBackPressed()
    }

    override fun onStart() {
        super.onStart()
        if (directSave) {
            readingEnabled = true
            PlaylistSaveTransfers.observe(transferObserver)
            readSavedPlaylist()
        }
        transferStatus.registerOnSharedPreferenceChangeListener(statusListener)
        renderTransferStatus()
    }

    private fun renderTransferStatus() {
        val id = statusKey ?: return
        val live = transfers.firstOrNull { it.id == id }
        val saved = cardContents?.getOrNull()
        val detail = transferStatus.getString(id, null)
        val waiting = transferStatus.getBoolean("waiting/$id", detail == LEGACY_WAITING)
        val counts = saved?.let {
            buildList {
                add("${it.ready} ready to play offline")
                if (it.target != null && !it.awaitingRoster) {
                    add("${it.waitingToSave} " + if (live != null && !live.queued) "still saving" else "waiting to save")
                    add("${it.missingFromRoom} missing from the Room")
                }
            }.joinToString("\n")
        } ?: "0 ready to play offline".takeIf { cardContents?.isSuccess == true }
        if (offlineCounts.text != counts.orEmpty()) offlineCounts.text = counts.orEmpty()
        offlineCounts.visibility = if (counts == null) View.GONE else View.VISIBLE
        playSaved.isEnabled = (saved?.ready ?: 0) > 0
        progress.render(live)
        browse.visibility = if (live == null) View.GONE else View.VISIBLE
        if (live != null) {
            problem.clear()
            status.visibility = View.GONE
            action.visibility = View.GONE
            return
        }
        if (detail == null) return
        if (transferStatus.getBoolean("failed/$id", false)) {
            status.visibility = View.GONE
            action.visibility = View.GONE
            val recovery = if (transferStatus.getBoolean("pair/$id", false)) Entry("Pair again") { openPairing() }
                else Entry("Retry save") { requestedPlaylist?.let(::startCardTransfer) }
            problem.show("Couldn’t finish playlist save", detail, recovery)
        } else {
            problem.clear()
            val saving = transferStatus.getBoolean("saving/$id", false)
            starting = starting && saving
            val message = when {
                waiting -> "Waiting for Wi-Fi to save."
                starting -> detail
                saving -> "Save interrupted. Refresh playlist to continue."
                cardContents?.isFailure == true -> "Can’t read the microSD. Check that it’s inserted."
                cardContents == null -> ""
                saved?.awaitingRoster == true -> "Waiting for the playlist song list."
                saved == null -> "No songs from this playlist on the microSD."
                saved.missingFromRoom > 0 -> "Listening checks for missing Room audio on Wi-Fi."
                else -> ""
            }
            status.text = message
            status.visibility = if (message.isEmpty()) View.GONE else View.VISIBLE
            action.text = "Refresh playlist"
            action.visibility = if (starting) View.GONE else View.VISIBLE
        }
    }

    private fun attachSave(choice: SavedPlaylist) {
        val replica = requireNotNull(intent.getStringExtra(PLAYLIST_REPLICA))
        val target = tree?.let { PlaylistSaveTarget(replica, choice.key, it) }
        browseCard.isEnabled = target != null
        if (target == saveTarget) return
        cardRead?.cancel()
        cardRead = null
        cardContents = null
        saveTarget = target
        statusKey = target?.let { CardPlaylistTransfer.statusKey(it.replica, it.key, it.card) }
        scheduleCardRead()
    }

    private fun scheduleCardRead() {
        if (!readingEnabled || cardReadScheduled) return
        cardReadScheduled = true
        status.postDelayed(refreshCard, 550L)
    }

    private fun readSavedPlaylist() {
        val target = saveTarget ?: return
        if (cardRead != null) {
            readAgain = true
            return
        }
        val signal = CancellationSignal()
        cardRead = signal
        cardReader.execute {
            val result = runCatching { CardPlaylistStorage.savedPlaylist(this, target, signal) }
            runOnUiThread {
                if (cardRead !== signal) return@runOnUiThread
                cardRead = null
                cardContents = result
                renderTransferStatus()
                if (readAgain) {
                    readAgain = false
                    scheduleCardRead()
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("music_tree", tree?.toString())
        outState.putBoolean("choosing_folder", choosingFolder)
        super.onSaveInstanceState(outState)
    }

    private fun startCardTransfer(choice: SavedPlaylist) {
        val card = writableFolder() ?: return
        getSharedPreferences("card", MODE_PRIVATE).edit().putString("sd_tree", card.toString()).remove("saved_browse_tree").apply()
        val replica = requireNotNull(intent.getStringExtra(PLAYLIST_REPLICA))
        attachSave(choice)
        val id = requireNotNull(statusKey)
        if (CardPlaylistTransfer.isRunning(id)) {
            renderTransferStatus()
            return
        }
        fun start(allowMetered: Boolean) = startWithNotificationOffer(id) {
            starting = true
            transferStatus.edit().putBoolean("failed/$id", false).putBoolean("saving/$id", true)
                .remove("waiting/$id").putString(id, "Starting the MP3 save…").apply()
            startForegroundService(Intent(this, CardPlaylistTransfer::class.java).setData(card)
                .putExtra("replica", replica).putExtra("key", choice.key).putExtra("name", choice.name)
                .putExtra("allow_metered", allowMetered))
        }
        fun waitForNetwork() = startWithNotificationOffer(id) {
            transferStatus.edit().putBoolean("failed/$id", false)
                .putBoolean("saving/$id", false).putBoolean("waiting/$id", true).putString(id, "Waiting for Wi-Fi to save.").apply()
            CardPlaylistCatchup.schedule(this, replica, card, choice, immediate = true)
        }
        val connectivity = getSystemService(android.net.ConnectivityManager::class.java)
        when {
            connectivity.activeNetwork == null -> waitForNetwork()
            connectivity.isActiveNetworkMetered -> AlertDialog.Builder(this)
                .setTitle("Use data for this playlist?")
                .setMessage("Saving these MP3s on your current connection may use your data allowance.")
                .setPositiveButton("Use data") { _, _ -> start(allowMetered = true) }
                .setNegativeButton("Wait for Wi-Fi") { _, _ -> waitForNetwork() }
                .show()
            else -> start(allowMetered = false)
        }
    }

    private fun startWithNotificationOffer(id: String, start: () -> Unit) {
        val settings = getSharedPreferences("card", MODE_PRIVATE)
        val permission = android.Manifest.permission.POST_NOTIFICATIONS
        val ask = android.os.Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(permission) != android.content.pm.PackageManager.PERMISSION_GRANTED &&
            !settings.getBoolean("asked_save_notifications", false)
        if (ask) {
            PlaylistSaveReport.awaitPermission(this, id)
            settings.edit().putBoolean("asked_save_notifications", true).apply()
        }
        start()
        if (ask) requestPermissions(arrayOf(permission), SAVE_NOTIFICATION_PERMISSION)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != SAVE_NOTIFICATION_PERMISSION) return
        val choice = requestedPlaylist ?: return
        val replica = intent.getStringExtra(PLAYLIST_REPLICA) ?: return
        val card = tree ?: return
        val progress = PlaylistSaveProgress(CardPlaylistTransfer.statusKey(replica, choice.key, card), choice.name,
            target = PlaylistSaveTarget(replica, choice.key, card))
        PlaylistSaveReport.permissionResult(this, progress,
            grantResults.firstOrNull() == android.content.pm.PackageManager.PERMISSION_GRANTED)
    }

    private fun formatLabel() = "Save format · " + CardFormat.load(this).label

    private fun paired(task: CardSaveOperation) =
        Room.connectForCard(this, intent.getStringExtra(PLAYLIST_REPLICA), task::register)

    private fun openPairing() {
        val pairing = Intent(this, RoomActivity::class.java)
            .putExtra("home_wifi", !directSave).putExtra("pair_only", true)
        if (directSave) pairing.putExtra(RESTORE_PLAYLIST_ACCESS, intent.getStringExtra(PLAYLIST_REPLICA))
        if (requestedPlaylist != null) {
            startActivityForResult(pairing, CONNECT_FOR_PLAYLIST)
            return
        }
        if (camping) {
            startActivityForResult(pairing, CONNECT_FOR_TRIP)
            return
        }
        playlist = null
        action.visibility = View.GONE
        format.visibility = View.GONE
        list.removeAllViews()
        startActivity(pairing)
    }

    private fun findRoom() {
        playlist = null
        action.visibility = View.GONE
        format.visibility = View.GONE
        list.removeAllViews()
        status.text = "Looking for the room on Wi-Fi…"
        work("Couldn’t load playlists", Entry("Retry") { findRoom() }, { task ->
            val room = paired(task)
            room.get("/api/overview").getJSONArray("playlists")
        }) { rows ->
            find.text = "Refresh playlists"
            val choices = (0 until rows.length()).map { RoomPlaylist(rows.getJSONObject(it)) }
            status.text = if (choices.isEmpty()) "No playlists to save yet. Try Camping mode to make a mix."
                else "Choose a playlist to save."
            format.visibility = if (choices.isEmpty()) View.GONE else View.VISIBLE
            val style = SongDetailsStyle(ui)
            for (choice in choices) {
                val detail = listOf("${choice.playable} ready", if (choice.linked) choice.syncLabel else "")
                    .filter(String::isNotBlank).joinToString(" · ")
                list.addView(style.link(choice.name, detail) {
                    if (!busy) {
                        if (choice.playable > 0) prepare(SavedPlaylist(choice.key, choice.name, choice.playable))
                        else status.text = "This playlist has no downloaded songs yet."
                    }
                })
            }
        }
    }

    private fun makeTrip(count: Int) {
        if (busy) return
        tripSize = count
        for ((index, size) in tripSizes.withIndex()) sizes.getChildAt(index).isSelected = size == count
        trip = null
        action.visibility = View.GONE
        format.visibility = View.GONE
        list.removeAllViews()
        status.text = "Finding ready songs…"
        work("Couldn’t prepare trip", Entry("Retry") { makeTrip(count) }, { task ->
            val room = paired(task)
            val plan = room.get("/api/hiking?songs=$count")
            val mixes = plan.getJSONArray("mixes")
            val previews = (0 until mixes.length()).map { index ->
                val mix = mixes.getJSONObject(index)
                val rows = mix.getJSONArray("tracks")
                val tracks = (0 until rows.length()).map { trackIndex ->
                    val row = rows.getJSONObject(trackIndex)
                    SaveTrack.from(row)
                }
                SavedPlaylist("hike-${plan.getString("id")}-$index", "Camping - ${mix.getString("name")}", tracks.size) to tracks
            }
            TripPreview(room.id, previews)
        }) { preview ->
            val canSave = preview.songCount > 0
            trip = preview.takeIf { canSave }
            status.text = if (canSave) preview.summary else "No playable songs to pack. Download or import music in the room first."
            for ((mix, tracks) in preview.mixes) {
                list.addView(ui.row(10).apply {
                    minimumHeight = ui.dp(48)
                    val title = ui.label(mix.name.removePrefix("Camping - "))
                    val count = ui.label("${tracks.size} songs", 14f, ui.secondary)
                    addView(title, LinearLayout.LayoutParams(0, -2, 1f))
                    addView(count)
                })
                list.addView(ui.line())
            }
            action.text = "Save trip"
            format.visibility = if (canSave) View.VISIBLE else View.GONE
            action.visibility = if (canSave) View.VISIBLE else View.GONE
        }
    }

    private fun prepareTrip() {
        if (busy) return
        val selected = trip ?: return
        val card = writableFolder() ?: return
        val profile = CardFormat.load(this)
        val total = selected.songCount
        status.text = "Saving 0 of $total…"
        work("Couldn’t save trip", Entry("Retry save") { prepareTrip() }, { task ->
            val room = paired(task)
            if (room.id != selected.roomId) throw UserFacingProblem("The room changed. Choose a trip size to make a new preview.")
            val saver = CardSaves(contentResolver, card, File(cacheDir, "card-transfers"), task)
            var previous = 0
            selected.mixes.forEach { (mix, tracks) ->
                saver.save(room, mix, tracks, profile) { completed ->
                    val done = previous + completed
                    runOnUiThread { if (!isDestroyed && !isFinishing) status.text = "Saved $done of $total" }
                }
                CardHistory.forRoom(this, room).rememberPlaylist(CardSaves.playlistMarker(room.cardOrigin, mix.key))
                previous += tracks.size
            }
        }) {
            status.text = "Trip ready in Device files → Saved playlists."
            action.visibility = View.GONE
        }
    }

    private fun writableFolder(): Uri? {
        val selected = tree
        if (selected != null && hasWriteAccess(selected) &&
            (!directSave || CardPlaylistTransfer.isRemovableFolder(this, selected))) return selected
        if (choosingFolder) return null
        choosingFolder = true
        problem.clear()
        action.visibility = if (playlist != null || trip != null) View.VISIBLE else action.visibility
        status.visibility = View.VISIBLE
        status.text = if (directSave) "Choose a Music folder on your microSD card."
            else "Choose Music on your microSD card or phone storage and allow write access."
        val picker = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
        if (directSave) {
            getSystemService(android.os.storage.StorageManager::class.java).storageVolumes
                .firstOrNull { it.isRemovable && it.state == android.os.Environment.MEDIA_MOUNTED }?.uuid?.let { volume ->
                    picker.putExtra(android.provider.DocumentsContract.EXTRA_INITIAL_URI,
                        android.provider.DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "$volume:Music"))
                }
        }
        startActivityForResult(picker.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION), PICK_FOLDER)
        return null
    }

    private fun hasWriteAccess(uri: Uri) =
        contentResolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission && it.isWritePermission }

    private fun prepare(choice: SavedPlaylist) {
        if (busy) return
        playlist = choice
        action.visibility = if (requestedPlaylist == null) View.GONE else View.VISIBLE
        val card = writableFolder() ?: return
        val profile = CardFormat.load(this)
        status.text = "Checking ${choice.name}…"
        work("Couldn’t open playlist", Entry("Retry") { prepare(choice) }, { task ->
            CardSaves.trackList(paired(task), choice).tracks
        }) { tracks ->
            if (tracks.isEmpty()) {
                status.text = "This playlist has no downloaded songs yet."
                return@work
            }
            val unique = tracks.distinctBy { it.url }
            val seconds = unique.sumOf { it.seconds.coerceAtLeast(0.0) }
            val unknown = unique.count { it.seconds <= 0 }
            val megabytes = kotlin.math.ceil(seconds * profile.source.kbps / 8 / 1000).toInt()
            val space = when {
                profile == CardFormat.Mp3 -> "Existing MP3s keep their original quality. Other songs are saved as 192 kbps MP3s."
                profile.source.kbps == 0 -> "Original file sizes vary."
                seconds == 0.0 -> "Size unavailable until the room prepares the audio."
                unknown > 0 -> "About $megabytes MB for tracks with known durations, plus $unknown without an estimate."
                else -> "About $megabytes MB before reusing saved tracks."
            }
            val count = if (tracks.size == 1) "1 song" else "${tracks.size} songs"
            status.text = "Ready to save $count."
            AlertDialog.Builder(this).setTitle(choice.name)
                .setMessage("$count · ${profile.label}\n$space")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Save to card") { _, _ -> save(card, choice, tracks, profile) }.show()
        }
    }

    private fun save(card: Uri, choice: SavedPlaylist, tracks: List<SaveTrack>, profile: CardFormat) {
        status.text = "Saving 0 of ${tracks.size}…"
        work("Couldn’t save playlist", Entry("Retry save") { prepare(choice) }, { task ->
            val room = paired(task)
            CardSaves(contentResolver, card, File(cacheDir, "card-transfers"), task)
                .save(room, choice, tracks, profile) { done ->
                    runOnUiThread { if (!isDestroyed && !isFinishing) status.text = "Saved $done of ${tracks.size}" }
                }
            CardHistory.forRoom(this, room).rememberPlaylist(CardSaves.playlistMarker(room.cardOrigin, choice.key))
        }) {
            status.text = "${choice.name} is ready in Device files → Saved playlists."
            action.text = "Check for playlist updates"
            action.visibility = View.VISIBLE
        }
    }

    private fun <T> work(failureTitle: String, retry: Entry, block: (CardSaveOperation) -> T, success: (T) -> Unit) {
        if (busy) return
        busy = true
        problem.clear()
        status.visibility = View.VISIBLE
        status.keepScreenOn = true
        val task = CardSaveOperation()
        operation = task
        find.isEnabled = false
        invitation.isEnabled = false
        format.isEnabled = false
        action.isEnabled = false
        for (index in 0 until sizes.childCount) sizes.getChildAt(index).isEnabled = false
        worker.execute {
            val outcome = runCatching { task.check(); block(task) }
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                busy = false
                status.keepScreenOn = false
                operation = null
                find.isEnabled = true
                invitation.isEnabled = true
                format.isEnabled = true
                action.isEnabled = true
                for (index in 0 until sizes.childCount) sizes.getChildAt(index).isEnabled = true
                outcome.onSuccess(success).onFailure { error ->
                    if (task.cancelled) {
                        status.text = "Transfer paused."
                    } else {
                        status.visibility = View.GONE
                        val recovery = if (error is PairingRequired) Entry("Pair again") { openPairing() } else retry
                        problem.show(failureTitle, cardProblemDetail(error), recovery)
                    }
                }
            }
        }
    }

    private fun folderProblem(detail: String) {
        status.visibility = View.GONE
        problem.show("Can’t use this folder", detail, Entry("Choose folder") {
            tree = null
            writableFolder()
        })
    }

    @Deprecated("Uses the platform folder picker and connection form")
    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        super.onActivityResult(request, result, data)
        if (request == PICK_FOLDER) choosingFolder = false
        if (result != RESULT_OK) return
        if (request == CONNECT_FOR_PLAYLIST || request == CONNECT_FOR_TRIP) {
            problem.clear()
            status.visibility = View.VISIBLE
        }
        if (request == CONNECT_FOR_PLAYLIST) {
            val route = Room.load(this, homeWifi = !directSave) ?: return
            if (route.replicaId == intent.getStringExtra(PLAYLIST_REPLICA)) {
                if (directSave) requestedPlaylist?.let(::startCardTransfer)
                else status.text = "Connected. Choose Save to Music folder to continue."
            } else if (directSave) {
                problem.show("Couldn’t resume playlist save", "Open the playlist again from its paired room.")
                status.visibility = View.GONE
            } else {
                // A fresh invitation can point at another room with the same playlist keys.
                startActivity(Intent(this, CardSaveActivity::class.java).putExtra(BROWSE_PAIRED_ROOM, true))
                finish()
            }
            return
        }
        if (request == CONNECT_FOR_TRIP) {
            val preview = trip
            val room = Room.load(this, homeWifi = true)
            if (preview != null && preview.roomId == room?.id) {
                if (action.visibility == View.VISIBLE) status.text = preview.summary
            } else {
                val count = tripSize
                if (count != null) makeTrip(count)
                else status.text = "Connected. Choose how many songs to take with you."
            }
            return
        }
        if (request != PICK_FOLDER) return
        val selected = data?.data ?: return
        if (selected.authority != "com.android.externalstorage.documents") {
            folderProblem("Choose a Music folder in local storage or on your SD card.")
            return
        }
        if (directSave && !CardPlaylistTransfer.isRemovableFolder(this, selected)) {
            folderProblem("Choose a folder on the removable microSD card to save this playlist.")
            return
        }
        try {
            contentResolver.takePersistableUriPermission(selected,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            tree = selected
            problem.clear()
            status.visibility = View.VISIBLE
            getSharedPreferences("card", MODE_PRIVATE).edit().putString("tree", selected.toString()).apply {
                if (directSave) putString("sd_tree", selected.toString())
            }.apply()
            if (directSave) playlist?.let(::startCardTransfer) else if (camping) prepareTrip() else playlist?.let(::prepare)
        } catch (_: SecurityException) {
            folderProblem("Select the folder again and allow write access.")
        }
    }

    override fun onStop() {
        if (directSave) PlaylistSaveTransfers.remove(transferObserver)
        transferStatus.unregisterOnSharedPreferenceChangeListener(statusListener)
        readingEnabled = false
        status.removeCallbacks(refreshCard)
        cardReadScheduled = false
        cardRead?.cancel()
        cardRead = null
        readAgain = false
        operation?.cancel()
        super.onStop()
    }

    override fun onDestroy() {
        cardReader.shutdownNow()
        super.onDestroy()
    }

    companion object {
        private const val LEGACY_WAITING = "Queued. Saving will start on an unmetered connection."
        private const val SAVE_NOTIFICATION_PERMISSION = 3217
        private const val PICK_FOLDER = 1
        private const val CONNECT_FOR_TRIP = 2
        private const val CONNECT_FOR_PLAYLIST = 3
        private const val BROWSE_PAIRED_ROOM = "browse_paired_room"
        private const val DIRECT_SAVE = "direct_sd_save"
        private const val PLAYLIST_KEY = "playlist_key"
        private const val PLAYLIST_NAME = "playlist_name"
        private const val PLAYLIST_READY = "playlist_ready"
        private const val PLAYLIST_REPLICA = "playlist_replica"
        private val tripSizes = intArrayOf(30, 60, 90)
        internal val worker = Executors.newSingleThreadExecutor()

        internal fun forPlaylist(context: android.content.Context, room: Room, playlist: RoomPlaylist) =
            forPlaylist(context, room, playlist.key, playlist.name, playlist.row.optInt("entries", playlist.playable))

        internal fun forPlaylist(context: android.content.Context, room: Room, key: String, name: String, entries: Int) =
            forPlaylist(context, room.replicaId, key, name, entries)

        internal fun forPlaylist(context: android.content.Context, replica: String, key: String, name: String, entries: Int) =
            Intent(context, CardSaveActivity::class.java)
                .putExtra(DIRECT_SAVE, true)
                .putExtra(PLAYLIST_KEY, key)
                .putExtra(PLAYLIST_NAME, name)
                .putExtra(PLAYLIST_READY, entries)
                .putExtra(PLAYLIST_REPLICA, replica)
    }
}
