package music.listening.room

import android.content.Context
import android.os.SystemClock
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import java.util.UUID
import java.util.concurrent.Executors

/** Only the service observes the player. Opening another screen never starts a second listen. */
internal class CardListenRecorder(private val app: Context) {
    private class Play(val history: CardHistory, @Volatile var id: String)
    private var play: Play? = null
    private var audibleSince: Long? = null
    val bookmarkId get() = play?.id

    private fun start(item: MediaItem, position: Long): Play? {
        val extras = item.requestMetadata.extras ?: return null
        val marker = extras.getString(CardBookmark.PLAYLIST) ?: return null
        val room = Room.load(app, homeWifi = true) ?: return null
        if (extras.getString(DEVICE) != room.replicaId) return null
        val history = CardHistory.forRoom(app, room)
        if (!history.enabled) return null
        val recording = CardRecording(marker, extras.getString(TOKEN) ?: return null)
        val resume = extras.getString(RESUME)?.takeIf { position > 0 && usedResume != it }
        usedResume = resume ?: usedResume
        val id = UUID.randomUUID().toString()
        val current = Play(history, resume ?: id)
        val timestamp = System.currentTimeMillis() / 1000.0
        write(history) {
            current.id = history.start(recording, id, resume, timestamp)
            if (history.pendingCount() > 0) CardHistorySync.enqueue(history)
        }
        return current
    }

    private var usedResume: String? = null

    fun update(player: Player) {
        val now = SystemClock.elapsedRealtime()
        if (play == null && player.isPlaying) {
            play = player.currentMediaItem?.let { start(it, player.currentPosition) }
        }
        checkpoint(now)
        audibleSince = if (play != null && player.isPlaying) now else null
    }

    private fun checkpoint(now: Long, finished: Boolean = false, completed: Boolean = false) {
        val current = play ?: return
        val elapsed = audibleSince?.let { (now - it).coerceAtLeast(0) } ?: 0
        audibleSince = null
        if (elapsed == 0L && !finished) return
        write(current.history) {
            current.history.checkpoint(current.id, elapsed, finished, completed)
            if (finished) CardHistorySync.enqueue(current.history)
        }
    }

    fun finish(completed: Boolean) {
        checkpoint(SystemClock.elapsedRealtime(), finished = true, completed = completed)
        play = null
    }

    fun close() {
        // Keep a paused play resumable from its bookmark, including across process death.
        checkpoint(SystemClock.elapsedRealtime())
    }

    companion object {
        private val writer = Executors.newSingleThreadExecutor()
        private fun write(history: CardHistory, action: () -> Unit) {
            writer.execute {
                try {
                    if (history.enabled) action()
                } catch (error: Exception) {
                    if (history.enabled) history.status("Could not save playback history. Check free storage.")
                    android.util.Log.w("CardPlayback", "Could not persist the listen", error)
                }
            }
        }
        const val LIST_NAME = "listening.card.playlistTitle"
        const val TOKEN = "listening.card.exportToken"
        const val DEVICE = "listening.card.device"
        const val RESUME = "listening.card.resumeListen"
    }
}
