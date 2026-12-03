package music.listening.room

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView

/** Browses playlist membership independently of the local playback queue. */
internal class SavedCardBrowser(
    private val context: Context,
    private val ui: RoomUi,
    private val play: (SavedCardPlaylist, Int) -> Unit,
    private val heading: (String?) -> Unit,
) {
    companion object {
        const val REPLICA = "saved_replica"
        const val KEY = "saved_key"
        const val MARKER = "saved_marker"
        const val SONG = "saved_song"
        const val MEMBER = "saved_member"
        const val PLAY = "saved_play_now"
    }

    private sealed interface Row {
        val playlist: SavedCardPlaylist
        data class Collection(override val playlist: SavedCardPlaylist) : Row
        data class Song(override val playlist: SavedCardPlaylist, val index: Int) : Row
        data class More(override val playlist: SavedCardPlaylist) : Row
    }

    private var rows: List<Row> = emptyList()
    private var playlists: List<SavedCardPlaylist> = emptyList()
    private var live: List<PlaylistSaveProgress> = emptyList()
    private var replica: String? = null
    private var key: String? = null
    private var marker: String? = null
    private var requestedSong = -1
    private var requestedMember: String? = null
    private var playOnOpen = false
    private var previousPosition = 0
    private var previousOffset = 0
    var nested = false
        private set
    val detail get() = key != null || marker != null

    private inner class Item : LinearLayout(context) {
        val name = ui.label("", 17f)
        val subtitle = ui.label("", 14f, ui.secondary)
        val quickPlay = ui.iconButton("Play playlist", Mark.PLAY) {}
        init {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = ui.dp(48)
            setPadding(ui.dp(8), ui.dp(3), 0, ui.dp(3))
            isFocusable = true
            addView(ui.column().apply {
                for (text in listOf(name, subtitle)) {
                    text.maxLines = 2
                    text.ellipsize = TextUtils.TruncateAt.END
                    addView(text)
                }
            }, LayoutParams(0, -2, 1f))
            addView(quickPlay)
        }
    }

    private val adapter = object : BaseAdapter() {
        override fun getCount() = rows.size
        override fun getItem(position: Int) = rows[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, reused: View?, parent: ViewGroup): View {
            val item = reused as? Item ?: Item()
            val row = getItem(position)
            val playlist = row.playlist
            val transfer = live.firstOrNull { playlist.target != null && it.target == playlist.target }
            item.quickPlay.visibility = View.GONE
            val text: String
            val info: String
            val action: (() -> Unit)?
            when (row) {
                is Row.Collection -> {
                    text = playlist.name
                    info = playlist.countLabel(transfer)
                    action = { select(playlist) }
                    if (playlist.ready > 0) {
                        item.quickPlay.visibility = View.VISIBLE
                        item.quickPlay.contentDescription = "Play ${playlist.name}"
                        item.quickPlay.tooltipText = item.quickPlay.contentDescription
                        item.quickPlay.setOnClickListener { play(playlist, playlist.songs.indexOfFirst { it.audio != null }) }
                    }
                }
                is Row.Song -> {
                    val song = playlist.songs[row.index]
                    text = song.title
                    info = listOf(song.artist, song.status(transfer)).filter(String::isNotBlank).joinToString(" · ")
                    action = if (song.audio == null) null else { { play(playlist, row.index) } }
                }
                is Row.More -> {
                    text = "See all ${playlist.songs.size} songs"
                    info = ""
                    action = { select(playlist) }
                }
            }
            item.name.text = text
            item.name.typeface = if (row is Row.Collection) ui.headline else android.graphics.Typeface.DEFAULT
            item.subtitle.text = info
            item.subtitle.visibility = if (info.isBlank()) View.GONE else View.VISIBLE
            item.setOnClickListener(action?.let { View.OnClickListener { it() } })
            item.isClickable = action != null
            item.isFocusable = action != null
            return item
        }
    }

    val list: ListView = ui.listView().apply {
        itemsCanFocus = true
        divider = android.graphics.drawable.ColorDrawable(ui.rule)
        dividerHeight = ui.dp(1)
        adapter = this@SavedCardBrowser.adapter
    }

    fun restore(saved: Bundle?, intent: Intent) {
        val input = saved ?: intent.extras ?: return
        nested = input.getBoolean("saved_nested", false)
        replica = input.getString(REPLICA)
        key = input.getString(KEY)
        marker = input.getString(MARKER)
        requestedSong = input.getInt(SONG, -1)
        requestedMember = input.getString(MEMBER)
        playOnOpen = input.getBoolean(PLAY)
    }

    fun remember(out: Bundle) {
        out.putBoolean("saved_nested", nested)
        out.putString(REPLICA, replica)
        out.putString(KEY, key)
        out.putString(MARKER, marker)
        out.putInt(SONG, requestedSong)
        out.putString(MEMBER, requestedMember)
        out.putBoolean(PLAY, playOnOpen)
    }

    private fun selected() = playlists.firstOrNull {
        key != null && it.target?.replica == replica && it.target?.key == key
    } ?: playlists.firstOrNull { marker != null && marker == it.marker }

    private fun select(playlist: SavedCardPlaylist) {
        nested = true
        previousPosition = list.firstVisiblePosition
        previousOffset = list.getChildAt(0)?.top ?: 0
        replica = playlist.target?.replica
        key = playlist.target?.key
        marker = playlist.marker
        rebuild()
        list.setSelection(0)
    }

    fun changeFolder() {
        playlists = emptyList()
        reset()
    }

    private fun reset() {
        nested = false
        replica = null
        key = null
        marker = null
        requestedSong = -1
        requestedMember = null
        playOnOpen = false
        rebuild()
    }

    fun back() {
        reset()
        list.setSelectionFromTop(previousPosition, previousOffset)
    }

    fun transferChanged(value: List<PlaylistSaveProgress>) {
        val changed = live.size != value.size || live.zip(value).any { (a, b) ->
            a.target != b.target || a.trackId != b.trackId || a.queued != b.queued
        }
        live = value
        if (changed) adapter.notifyDataSetChanged()
    }

    fun replace(value: List<SavedCardPlaylist>) {
        val position = list.firstVisiblePosition
        val anchor = if (position > 0) rows.getOrNull(position) else null
        val offset = list.getChildAt(0)?.top ?: 0
        playlists = value
        rebuild()
        if (anchor != null) {
            val next = rows.indexOfFirst {
                it.playlist.id == anchor.playlist.id && it::class == anchor::class &&
                    (it !is Row.Song || (anchor is Row.Song && anchor.index == it.index))
            }
            if (next >= 0 && next != position) list.setSelectionFromTop(next, offset)
        }
        val p = selected() ?: return
        if (playOnOpen) {
            playOnOpen = false
            playSelected()
        }
        if (requestedSong >= 0 && p.songs.isNotEmpty()) {
            val index = requestedSong
            val id = requestedMember
            val song = p.songs.getOrNull(index)
            requestedSong = -1
            requestedMember = null
            if (song != null && (id == null || id == (song.memberId ?: song.audio?.id))) {
                list.setSelection(index)
                if (song.audio != null) play(p, index)
            }
        }
    }

    fun playSelected() {
        val p = selected() ?: return
        val index = p.songs.indexOfFirst { it.audio != null }
        if (index >= 0) play(p, index)
    }

    val selectedReady get() = selected()?.ready ?: 0
    val emptyMessage get() = selected()?.let { p ->
        p.countLabel(live.firstOrNull { p.target != null && it.target == p.target })
    } ?: "Song list not available yet."

    private fun rebuild() {
        val p = selected()
        heading(if (detail) p?.name ?: "Playlist songs" else null)
        rows = buildList {
            if (detail) {
                p?.songs?.indices?.forEach { add(Row.Song(p, it)) }
            } else {
                val first = playlists.firstOrNull { playlist -> playlist.target != null && live.any { it.target == playlist.target } }
                    ?: playlists.firstOrNull()
                val ordered = listOfNotNull(first) + playlists.filter { it !== first }
                for (playlist in ordered) {
                    add(Row.Collection(playlist))
                    if (playlist == first) {
                        val preview = if (playlists.size == 1) playlist.songs.size else minOf(3, playlist.songs.size)
                        for (index in 0 until preview) add(Row.Song(playlist, index))
                        if (preview < playlist.songs.size) add(Row.More(playlist))
                    }
                }
            }
        }
        adapter.notifyDataSetChanged()
    }
}
