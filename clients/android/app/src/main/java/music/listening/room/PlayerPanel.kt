package music.listening.room

import android.app.Activity
import android.app.AlertDialog
import android.content.res.ColorStateList
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

internal fun clockTime(seconds: Int): String =
    String.format(Locale.getDefault(), "%d:%02d", seconds.coerceAtLeast(0) / 60, seconds.coerceAtLeast(0) % 60)

internal fun RoomUi.showPlaybackDevices(activity: Activity, deviceId: String, outputs: JSONArray,
                                        select: (List<String>) -> Unit) {
    val entries = (0 until outputs.length()).mapNotNull(outputs::optJSONObject)
    if (entries.isEmpty()) return
    val labels = entries.map {
        it.getString("name") + if (it.getString("id") == deviceId) " (This device)" else ""
    }.toTypedArray()
    val checked = BooleanArray(entries.size) { entries[it].optBoolean("selected") }
    val dialog = AlertDialog.Builder(activity).setTitle("Playback devices")
        .setMultiChoiceItems(labels, checked) { choice, index, selected ->
            checked[index] = selected
            (choice as AlertDialog).getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = checked.any { it }
        }
        .setPositiveButton("Use selected devices") { _, _ ->
            select(entries.filterIndexed { index, _ -> checked[index] }.map { it.getString("id") })
        }
        .setNeutralButton("Listen here only") { _, _ -> select(listOf(deviceId)) }
        .setNegativeButton("Cancel", null).create()
    if (eInk) dialog.window?.setWindowAnimations(0)
    dialog.show()
    dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = checked.any { it }
}

/** Keep the scrubber and controls in place between shared-session updates. */
internal class PlayerPanel(private val activity: Activity, private val ui: RoomUi, private val room: Room,
                           private val action: (String, JSONObject) -> Unit, private val addToPlaylist: ((JSONObject) -> Unit)?,
                           private val saveFavorite: ((FavoriteSong, Boolean, (Boolean?) -> Unit) -> Unit)?,
                           private val positionOpened: () -> Unit = {},
                           library: () -> Unit) : FrameLayout(activity) {
    private val idleScroll = (if (ui.eInk) InkScroll(activity) else ScrollView(activity)).apply {
        overScrollMode = View.OVER_SCROLL_NEVER
        isVerticalScrollBarEnabled = !ui.eInk
        isSmoothScrollingEnabled = !ui.eInk
    }
    private var current: JSONObject? = null
    private var lyricSheet: PlayerLyrics? = null
    private var positionDialog: AlertDialog? = null
    val needsLivePosition: Boolean get() = positionDialog != null || lyricSheet != null

    private fun showLyrics() {
        val track = current ?: return
        if (track.lyricRef() == null) return
        val sheet = PlayerLyrics(activity, ui, room, { id, time ->
            if (!snapshot.optBoolean("radio_pending") && current?.lyricRef() == id)
                action("seek", JSONObject().put("position", time).put("expected_ref", snapshot.get("current_ref"))
                    .put("lyric_radio", snapshot.optBoolean("radio")))
        }) { lyricSheet = null }
        lyricSheet = sheet
        sheet.show(track, seconds, !snapshot.optBoolean("radio_pending"))
        positionOpened()
    }
    override fun onDetachedFromWindow() {
        lyricSheet?.close()
        positionDialog?.dismiss()
        super.onDetachedFromWindow()
    }

    private var snapshot = JSONObject()
    private var playback = PlaybackTransport.Play
    private var dragging = false
    private var seconds = 0
    private var duration = 0
    private val timeline = SongDetailsStyle(ui).column()
    private val position = ui.iconButton("Show position", Mark.POSITION, outlined = false, action = ::showPosition).apply {
        isEnabled = false
    }

    private fun showPosition() {
        if (positionDialog != null || duration <= 0) return
        val dialog = SongDetailsStyle(ui).dialog(activity, "Playback position", timeline,
            closeLabel = "Close position")
        positionDialog = dialog
        dialog.setOnDismissListener {
            dragging = false
            positionDialog = null
            (timeline.parent as? ViewGroup)?.removeView(timeline)
        }
        updatePosition()
        dialog.show()
        positionOpened()
    }

    private val emptyHint = ui.label("Choose a song to start playback.")
    private val playQueue = ui.button("Play queue", true) { action("next", JSONObject()) }
    private val idleDevices = ui.button("Playback devices", action = ::showDevices).apply { visibility = View.GONE }
    private val idleQueue = ui.queueButton(::showQueue).apply { visibility = View.GONE }
    private val empty = ui.playerContent(
        ui.column(8).apply {
            addView(emptyHint)
            addView(ui.button("Browse songs", true, library))
        },
        ui.column(8).apply {
            addView(playQueue)
            addView(idleQueue, LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)))
            addView(idleDevices)
        },
    )
    private val details: LinearLayout
    private val more = ui.iconButton("More playback options", Mark.MORE, outlined = false, action = ::showOptions)
    private var savingFavorite = false
    private val sleeve = RecordSleeve(context, ui)
    private val queue = ui.queueButton(::showQueue)
    private val elapsed = ui.label("", 14f, ui.secondary)
    private val length = ui.label("", 14f, ui.secondary)

    private fun setFavorite(song: FavoriteSong, favorite: Boolean) {
        val save = saveFavorite ?: return
        if (savingFavorite) return
        savingFavorite = true
        save(song, favorite) { saved ->
            current?.takeIf { it.optString("id") == song.ref }?.let {
                if (saved != null) it.put("favorite", saved)
            }
            savingFavorite = false
        }
    }

    private fun showSongDetails() {
        val track = current ?: return
        ui.showSongInfo(activity, room, track, copyAvailable = true,
            addToPlaylist = addToPlaylist?.let { add -> { add(track) } },
            profilePlayback = if (track.has("local_hash")) null else action)
    }

    private fun profileAction(track: JSONObject, kind: String): (() -> Unit)? {
        if (track.has("local_hash") || snapshot.optBoolean("radio_external")) return null
        val ref = track.musicProfileRef() ?: return null
        return { ui.showMusicProfile(activity, room, "$kind/$ref", action) }
    }

    private fun showOptions() {
        val options = buildList {
            add(Entry("Song information", open = ::showSongDetails))
            current?.let { track ->
                val favorite = FavoriteSong.from(track)
                if (saveFavorite != null && !savingFavorite && !snapshot.optBoolean("radio") && favorite != null) {
                    val liked = track.optBoolean("favorite")
                    add(Entry(if (liked) "Remove from favorites" else "Add to favorites",
                        mark = if (liked) Mark.HEART_FILLED else Mark.HEART) { setFavorite(favorite, !liked) })
                }
                if (track.optString("album").isNotBlank()) {
                    profileAction(track, "album")?.let { add(Entry("Album track list", open = it)) }
                }
                profileAction(track, "artist")?.let { add(Entry("Artist", open = it)) }
            }
            if (current?.lyricRef() != null) add(Entry("Lyrics", open = ::showLyrics))
            if (snapshot.has("shuffle")) {
                val label = if (snapshot.optBoolean("shuffle")) "Turn shuffle off" else "Turn shuffle on"
                add(Entry(label) { action("shuffle", JSONObject()) })
            }
            if (hasDevices()) add(Entry("Playback devices", open = ::showDevices))
            if (snapshot.optBoolean("radio")) {
                val label = if (snapshot.optBoolean("radio_external")) "Forget station" else "Stop radio"
                add(Entry(label) { action("radio_stop", JSONObject()) })
            }
        }
        ui.choices(activity, "Playback options", options)
    }
    private val transport = ui.iconButton("Play", Mark.PLAY, true) {
        action(playback.operation, JSONObject())
    }
    private val previous = ui.iconButton("Previous track", Mark.PREVIOUS, outlined = false) {
        action("previous", JSONObject())
    }
    private val next = ui.iconButton("Next track", Mark.NEXT, outlined = false) { action("next", JSONObject()) }
    private val bar = SeekBar(context).apply {
        contentDescription = "Playback position"
        progressTintList = ColorStateList.valueOf(ui.ink)
        thumbTintList = ColorStateList.valueOf(ui.ink)
        minimumHeight = ui.dp(48)
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onStartTrackingTouch(bar: SeekBar) { dragging = true }
            override fun onProgressChanged(bar: SeekBar, value: Int, fromUser: Boolean) {
                if (fromUser) {
                    elapsed.text = clockTime(value)
                    if (!dragging) action("seek", JSONObject().put("position", value))
                }
            }
            override fun onStopTrackingTouch(bar: SeekBar) {
                dragging = false
                action("seek", JSONObject().put("position", bar.progress))
            }
        })
    }

    init {
        empty.setPadding(0, ui.dp(12), 0, ui.dp(8))
        idleScroll.addView(empty)
        addView(idleScroll, LayoutParams(-1, -1))

        val artwork = object : ScrollView(activity) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                if (MeasureSpec.getMode(heightMeasureSpec) != MeasureSpec.UNSPECIFIED) {
                    sleeve.limitArtworkHeight(MeasureSpec.getSize(heightMeasureSpec) - ui.dp(104))
                }
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }
        }.apply {
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = !ui.eInk
            isSmoothScrollingEnabled = !ui.eInk
            addView(FrameLayout(context).apply {
                addView(sleeve, LayoutParams(-1, -2, Gravity.CENTER))
            }, LayoutParams(-1, -2))
        }
        val controls = ui.scroll(ui.column(8).apply {
            addView(ui.transport(previous, transport, next), LinearLayout.LayoutParams(-1, -2))
            addView(ui.row(20).apply {
                gravity = Gravity.CENTER
                for (button in listOf(queue, position, more)) {
                    addView(button, LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)))
                }
            })
        }).apply { isVerticalScrollBarEnabled = !ui.eInk }
        details = if (ui.compactPlayerLandscape) ui.row(12).apply {
            addView(artwork, LinearLayout.LayoutParams(0, -1, 1f))
            addView(controls, LinearLayout.LayoutParams(0, -2, 1f))
        } else ui.column(8).apply {
            addView(artwork, LinearLayout.LayoutParams(-1, 0, 1f))
            addView(controls, LinearLayout.LayoutParams(-1, -2))
        }
        details.setPadding(0, ui.dp(8), 0, ui.dp(12))
        details.visibility = View.GONE
        idleScroll.visibility = View.GONE
        addView(details, LayoutParams(-1, -1))
        timeline.addView(bar, LinearLayout.LayoutParams(-1, ui.dp(48)))
        val times = ui.row()
        times.addView(elapsed, LinearLayout.LayoutParams(0, -2, 1f))
        times.addView(length)
        timeline.addView(times)
    }

    private fun hasDevices() = (snapshot.optJSONArray("outputs")?.length() ?: 0) > 0

    private fun showDevices() {
        val outputs = snapshot.optJSONArray("outputs") ?: return
        ui.showPlaybackDevices(activity, room.id, outputs) { ids ->
            action("outputs", JSONObject().put("devices", JSONArray(ids)))
        }
    }

    private fun showQueue() {
        val upcoming = snapshot.optJSONArray("upcoming") ?: JSONArray()
        val version = snapshot.optLong("version")
        val radio = snapshot.optBoolean("radio")
        val entries = (0 until upcoming.length()).mapNotNull { index ->
            val item = upcoming.optJSONObject(index) ?: return@mapNotNull null
            Entry(item.optString("title"), item.optString("artist")) {
                val fields = if (radio) JSONObject().put("radio_ref", item.getString("id"))
                    else JSONObject().put("index", index).put("expected_version", version)
                action("jump", fields)
            }
        }
        ui.showQueue(activity, entries)
    }

    private fun TextView.updateLabel(value: String) {
        if (!TextUtils.equals(text, value)) text = value
    }

    private fun updatePosition() {
        if (positionDialog == null || dragging) return
        bar.max = duration.coerceAtLeast(1)
        bar.progress = seconds
        elapsed.updateLabel(clockTime(seconds))
        length.updateLabel(clockTime(duration))
    }

    fun render(snapshot: JSONObject) {
        this.snapshot = snapshot
        val track = snapshot.optJSONObject("current")
        current = track
        idleDevices.visibility = if (track == null && hasDevices()) View.VISIBLE else View.GONE
        val hasLyricsSource = track?.lyricRef() != null
        if (track != null && hasLyricsSource) lyricSheet?.update(track, snapshot.optInt("position"), !snapshot.optBoolean("radio_pending"))
        else lyricSheet?.close()
        idleScroll.visibility = if (track == null) View.VISIBLE else View.GONE
        details.visibility = if (track == null) View.GONE else View.VISIBLE
        val upcoming = snapshot.optJSONArray("upcoming")
        val hasQueue = (upcoming?.length() ?: 0) > 0
        playQueue.visibility = if (hasQueue) View.VISIBLE else View.GONE
        idleQueue.visibility = playQueue.visibility
        emptyHint.updateLabel(if (hasQueue) "Queue ready to play." else "Choose a song to start playback.")
        if (track == null) {
            positionDialog?.dismiss()
            sleeve.clear()
            return
        }
        val ref = snapshot.optString("current_ref")
        sleeve.bind(track, ref, RoomPlayback.artwork(room.id, ref))
        duration = track.optDouble("duration", 0.0).toInt()
        seconds = snapshot.optDouble("position", 0.0).toInt()
        position.isEnabled = duration > 0
        if (duration <= 0) positionDialog?.dismiss()
        updatePosition()
        val nextPlayback = PlaybackTransport.forSnapshot(snapshot)
        if (nextPlayback != playback) {
            if (nextPlayback.mark != playback.mark) transport.setImageDrawable(ui.controlMark(nextPlayback.mark, 25, ui.onAccent))
            playback = nextPlayback
            transport.contentDescription = playback.label
            transport.tooltipText = playback.label
        }
        previous.isEnabled = !snapshot.optBoolean("radio_pending") && !snapshot.optBoolean("radio_live")
        next.isEnabled = previous.isEnabled
    }
}
