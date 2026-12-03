package music.listening.room

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.io.File

internal const val VIEW_PLAYLIST_SAVE = "view_playlist_save"

internal data class PlaylistSaveTarget(val replica: String, val key: String, val card: Uri)

internal data class PlaylistSaveProgress(
    val id: String,
    val name: String,
    val ready: Int = 0,
    val total: Int? = null,
    val track: String? = null,
    val encodingPercent: Int? = null,
    val queued: Boolean = false,
    val target: PlaylistSaveTarget? = null,
    val trackId: String? = null,
    val missingFromRoom: Int = 0,
) {
    companion object {
        const val METER_MAX = 10_000
    }

    val saveable get() = total?.let { (it - missingFromRoom).coerceAtLeast(0) }

    val meterValue: Int get() {
        val count = saveable ?: return 0
        if (count <= 0) return 0
        val completed = ready.coerceIn(0, count)
        if (completed == count) return METER_MAX
        val encoded = encodingPercent?.coerceIn(0, 99) ?: 0
        return ((completed * 100L + encoded) * METER_MAX / (count * 100L)).toInt()
    }

    fun detailsIntent(context: Context): Intent? = target?.let {
        CardSaveActivity.forPlaylist(context, it.replica, it.key, name, total ?: 0)
            .setData(it.card).setAction(id).putExtra(VIEW_PLAYLIST_SAVE, true)
    }

    fun savedPlaylistIntent(context: Context) =
        CardActivity.savedPlaylist(context, target?.card, target).setAction("saved-playlist/$id")

    val status: String get() = when {
        queued -> "Queued for microSD"
        total == null -> "Checking the playlist…"
        else -> "$ready MP3s verified" + if (missingFromRoom > 0) " · $missingFromRoom missing from the Room" else ""
    }
}

/** Active operations own their entries. A killed process cannot leave a phantom progress bar. */
internal object PlaylistSaveTransfers {
    private val main = Handler(Looper.getMainLooper())
    private val operations = linkedMapOf<CardSaveOperation, PlaylistSaveProgress>()
    private val listeners = mutableSetOf<(List<PlaylistSaveProgress>) -> Unit>()
    private var pending = false

    @Synchronized fun current(): List<PlaylistSaveProgress> =
        operations.values.sortedBy { it.queued }.distinctBy { it.id }

    @Synchronized fun publish(task: CardSaveOperation, progress: PlaylistSaveProgress) {
        if (task.cancelled) return
        operations[task] = progress
        changed()
    }

    @Synchronized fun finish(task: CardSaveOperation) {
        if (operations.remove(task) != null) changed()
    }

    // UI observers subscribe on the main thread and immediately see any active transfer.
    fun observe(listener: (List<PlaylistSaveProgress>) -> Unit) {
        listeners.add(listener)
        listener(current())
    }

    fun remove(listener: (List<PlaylistSaveProgress>) -> Unit) {
        listeners.remove(listener)
    }

    private fun changed() {
        if (pending) return
        pending = true
        main.post {
            val snapshot = synchronized(this) {
                pending = false
                current()
            }
            listeners.toList().forEach { it(snapshot) }
        }
    }
}

/** Publishes finer-grained in-app updates independently of Android's notification rate limit. */
internal class PlaylistSaveReport(
    private val context: Context,
    val task: CardSaveOperation,
    val initial: PlaylistSaveProgress,
    private val notificationId: Int,
) {
    private val notifications = context.getSystemService(NotificationManager::class.java)
    private val prefs = context.getSharedPreferences("card_saves", Context.MODE_PRIVATE)
    private val id = initial.id
    private val main = Handler(Looper.getMainLooper())
    private var lastNotification = 0L
    private var latestNotice: PlaylistSaveProgress? = null
    private var progress = initial
    private val sendNotice = Runnable {
        synchronized(this) {
            val value = latestNotice
            latestNotice = null
            if (value != null && !task.cancelled) {
                notifications.notify(notificationId, ongoing(value))
                lastNotification = SystemClock.uptimeMillis()
            }
        }
    }

    init {
        notifications.createNotificationChannel(NotificationChannel(CHANNEL, "Playlist saves", NotificationManager.IMPORTANCE_LOW))
    }

    fun ongoing(value: PlaylistSaveProgress): Notification {
        val detail = when {
            value.encodingPercent != null -> "${value.track} · Encoding ${value.encodingPercent}%"
            value.track != null -> value.track
            else -> value.status
        }
        return Notification.Builder(context, CHANNEL).setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(value.name).setContentText(detail)
            .setSubText(if (value.track != null) value.status else null)
            .setOnlyAlertOnce(true).setOngoing(true).setShowWhen(false)
            .apply {
                if (Build.VERSION.SDK_INT >= 31) setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            }
            .setProgress(PlaylistSaveProgress.METER_MAX, value.meterValue, value.total == null)
            .setContentIntent(open(context, requireNotNull(value.detailsIntent(context)))).build()
    }

    fun update(value: PlaylistSaveProgress, notify: Boolean = true) {
        task.check()
        val previous = progress
        progress = value
        PlaylistSaveTransfers.publish(task, value)
        if (previous.queued != value.queued || previous.total != value.total ||
            previous.ready != value.ready || previous.missingFromRoom != value.missingFromRoom) {
            prefs.edit().putBoolean("saving/$id", true).putBoolean("failed/$id", false).putString(id, value.status).apply()
        }
        if (notify) synchronized(this) {
            if (latestNotice == null) main.postAtTime(sendNotice, lastNotification + 1000L)
            latestNotice = value
        }
    }

    fun copy(room: Room, card: Uri, playlist: SavedPlaylist, source: CardTrackList): Int {
        val marker = CardSaves.playlistMarker(room.cardOrigin, playlist.key)
        val previous = CardSavedCatalog.record(context, requireNotNull(initial.target), playlist.name, marker, source)
        CardHistory.forRoom(context, room).rememberPlaylist(marker)
        val saves = CardSaves(context.contentResolver, card, File(context.cacheDir, "card-transfers"), task)
        val ready = saves.saveMp3Playlist(room, playlist, source,
            onEncoding = { update(progress.copy(encodingPercent = it)) },
            onTrack = { update(progress.copy(track = it.title, trackId = it.id, encodingPercent = null)) },
            previousFiles = previous, onFile = { member, filename -> CardSavedCatalog.file(context, id, member, filename) },
            onMissing = { update(progress.copy(total = source.total, missingFromRoom = it)) },
        ) { done -> update(progress.copy(ready = done, track = null, trackId = null, encodingPercent = null)) }
        CardSavedCatalog.finish(context, id, ready == source.total)
        return ready
    }

    fun complete(detail: String, failed: Boolean) {
        if (!task.cancelled) postOrDefer(context, initial, detail, failed)
    }

    fun finish() {
        synchronized(this) {
            main.removeCallbacks(sendNotice)
            latestNotice = null
        }
        PlaylistSaveTransfers.finish(task)
    }

    fun clearPreviousNotice() = notifications.cancel(id, FINISHED)

    companion object {
        private const val CHANNEL = "microSD-playlists"
        private const val FINISHED = 3219
        private fun open(context: Context, intent: Intent) = PendingIntent.getActivity(context, 0, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

        // Only the first save can open the Android permission dialog. Keep its result across recreation.
        private fun pending(context: Context) = context.getSharedPreferences("pending_playlist_notification", Context.MODE_PRIVATE)

        @Synchronized fun awaitPermission(context: Context, id: String) {
            pending(context).edit().clear().putString("save", id).apply()
        }

        @Synchronized private fun postOrDefer(context: Context, save: PlaylistSaveProgress, detail: String, failed: Boolean) {
            val slot = pending(context)
            val awaiting = slot.getString("save", null) == save.id
            if (context.getSystemService(NotificationManager::class.java).areNotificationsEnabled()) {
                showResult(context, save, detail, failed)
                if (awaiting) slot.edit().clear().apply()
            } else if (awaiting) {
                slot.edit().putString("detail", detail).putBoolean("failed", failed).apply()
            }
        }

        @Synchronized fun permissionResult(context: Context, save: PlaylistSaveProgress, granted: Boolean) {
            val slot = pending(context)
            if (slot.getString("save", null) != save.id) return
            val detail = slot.getString("detail", null)
            if (granted && detail != null) showResult(context, save, detail, slot.getBoolean("failed", false))
            slot.edit().clear().apply()
        }

        private fun showResult(context: Context, save: PlaylistSaveProgress, detail: String, failed: Boolean) {
            val intent = if (failed) requireNotNull(save.detailsIntent(context))
                else save.savedPlaylistIntent(context)
            val icon = if (failed) android.R.drawable.stat_notify_error else android.R.drawable.stat_sys_download_done
            val notice = Notification.Builder(context, CHANNEL).setSmallIcon(icon)
                .setContentTitle(save.name).setContentText(detail).setStyle(Notification.BigTextStyle().bigText(detail))
                .setOnlyAlertOnce(true).setAutoCancel(true).setContentIntent(open(context, intent)).build()
            context.getSystemService(NotificationManager::class.java).notify(save.id, FINISHED, notice)
        }
    }
}
