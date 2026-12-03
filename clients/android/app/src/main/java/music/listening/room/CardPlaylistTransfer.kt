package music.listening.room

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.IBinder
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import androidx.work.*
import java.io.File
import java.util.concurrent.TimeUnit

/** A playlist save belongs to the card, and continues when the user leaves its screen. */
class CardPlaylistTransfer : Service() {
    private val jobs = mutableMapOf<String, CardSaveOperation>()
    private var latestStart = 0
    private val main = android.os.Handler(android.os.Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent, flags: Int, startId: Int): Int {
        latestStart = startId
        val replica = requireNotNull(intent.getStringExtra("replica"))
        val key = requireNotNull(intent.getStringExtra("key"))
        val name = requireNotNull(intent.getStringExtra("name"))
        val card = requireNotNull(intent.data)
        val id = statusKey(replica, key, card)
        val prefs = getSharedPreferences("card_saves", MODE_PRIVATE)
        val notifications = getSystemService(NotificationManager::class.java)
        notifications.createNotificationChannel(NotificationChannel(CHANNEL, "Playlist saves", NotificationManager.IMPORTANCE_LOW))
        fun notice(message: String) = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download).setContentTitle(name)
            .setContentText(message).setOnlyAlertOnce(true).setOngoing(true).build()
        startForeground(3217, notice("Saving to microSD"))
        if (id in jobs) return START_REDELIVER_INTENT
        val task = CardSaveOperation()
        jobs[id] = task
        prefs.edit().putString(id, "Queued for microSD").apply()
        CardSaveActivity.worker.execute {
            fun report(message: String) {
                prefs.edit().putString(id, message).apply()
                notifications.notify(3217, notice(message))
            }
            val playlist = SavedPlaylist(key, name, 0)
            val result = runCatching {
                CardPlaylistCatchup.schedule(this, replica, card, playlist)
                task.check()
                val room = pairedRoom(this, replica, card, task)
                report("Checking the playlist on Wi-Fi…")
                val source = CardSaves.trackList(room, playlist)
                val ready = copy(this, room, card, playlist, source, task, ::report)
                prefs.edit().putString("edition/$id", source.signature).putInt("ready/$id", ready).apply()
                if (ready == source.total) WorkManager.getInstance(this).cancelUniqueWork("finish-playlist/$id")
                completed(ready, source.total)
            }
            prefs.edit().putString(id, result.getOrElse { it.message ?: "Save interrupted. Retry on Wi-Fi." }).apply()
            main.post {
                jobs.remove(id)
                if (jobs.isEmpty()) stopSelfResult(latestStart)
            }
        }
        return START_REDELIVER_INTENT
    }

    override fun onDestroy() {
        jobs.values.forEach { it.cancel() }
        super.onDestroy()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        jobs.values.forEach { it.cancel() }
        stopSelf()
    }

    companion object {
        internal fun pairedRoom(context: Context, replica: String, card: Uri, task: CardSaveOperation): Room {
            check(isRemovableFolder(context, card)) { "Insert your microSD card and retry." }
            return Room.load(context, homeWifi = true, expectedReplica = replica, onCall = task::register)
                ?: throw PairingRequired()
        }

        internal fun copy(context: Context, room: Room, card: Uri, playlist: SavedPlaylist, source: CardTrackList,
                          task: CardSaveOperation, report: (String) -> Unit): Int {
            val total = source.tracks.size
            report("Saving MP3s to microSD · 0 of $total ready")
            CardHistory.forRoom(context, room).rememberPlaylist(CardSaves.playlistMarker(room.cardOrigin, playlist.key))
            return CardSaves(context.contentResolver, card, File(context.cacheDir, "card-transfers"), task)
                .saveMp3Playlist(room, playlist, source) { done ->
                    report("Saved $done of $total MP3s to microSD")
                }
        }

        internal fun completed(ready: Int, total: Int): String {
            val waiting = total - ready
            return "$ready MP3s ready on microSD." + if (waiting > 0) " $waiting waiting for room audio. Will retry on Wi-Fi." else ""
        }

        private const val CHANNEL = "microSD-playlists"
        fun statusKey(replica: String, key: String, tree: Uri) = "$replica/$tree/$key"
        fun isRemovableFolder(context: Context, tree: Uri): Boolean {
            if (tree.authority != "com.android.externalstorage.documents" || !DocumentsContract.isTreeUri(tree)) return false
            val volumeId = DocumentsContract.getTreeDocumentId(tree).substringBefore(':')
            return context.getSystemService(StorageManager::class.java).storageVolumes.any {
                it.isRemovable && it.uuid?.equals(volumeId, ignoreCase = true) == true
            }
        }
    }
}

/** Finish an explicit save when the room obtains previously missing recordings. */
class CardPlaylistCatchup(context: Context, parameters: WorkerParameters) : Worker(context, parameters) {
    private val task = CardSaveOperation()
    override fun onStopped() = task.cancel()

    override fun doWork(): Result {
        val context = applicationContext
        val card = Uri.parse(inputData.getString("card") ?: return Result.failure())
        val replica = inputData.getString("replica") ?: return Result.failure()
        val key = inputData.getString("key") ?: return Result.failure()
        val name = inputData.getString("name") ?: return Result.failure()
        val id = CardPlaylistTransfer.statusKey(replica, key, card)
        val prefs = context.getSharedPreferences("card_saves", Context.MODE_PRIVATE)
        return CardSaveActivity.worker.submit<Result> {
            try {
                task.check()
                val room = CardPlaylistTransfer.pairedRoom(context, replica, card, task)
                val playlist = SavedPlaylist(key, name, 0)
                val source = CardSaves.trackList(room, playlist)
                var ready = prefs.getInt("ready/$id", 0)
                if (source.signature != prefs.getString("edition/$id", null)) {
                    val channel = "playlist-catchup"
                    context.getSystemService(NotificationManager::class.java).createNotificationChannel(
                        NotificationChannel(channel, "Finishing playlist saves", NotificationManager.IMPORTANCE_LOW))
                    val notice = Notification.Builder(context, channel).setSmallIcon(android.R.drawable.stat_sys_download)
                        .setContentTitle(name).setContentText("Finishing the microSD save").build()
                    val type = if (android.os.Build.VERSION.SDK_INT >= 29)
                        android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0
                    setForegroundAsync(ForegroundInfo(3218, notice, type)).get()
                    ready = CardPlaylistTransfer.copy(context, room, card, playlist, source, task) {
                        prefs.edit().putString(id, it).apply()
                    }
                    prefs.edit().putString("edition/$id", source.signature).putInt("ready/$id", ready).apply()
                }
                prefs.edit().putString(id, CardPlaylistTransfer.completed(ready, source.total)).apply()
                if (ready < source.total) Result.retry() else Result.success()
            } catch (error: Exception) {
                prefs.edit().putString(id, error.message ?: "Waiting to finish the playlist on Wi-Fi.").apply()
                if (error is PairingRequired || error is SecurityException) Result.failure() else Result.retry()
            }
        }.get()
    }

    companion object {
        internal fun schedule(context: Context, replica: String, card: Uri, playlist: SavedPlaylist) {
            val id = CardPlaylistTransfer.statusKey(replica, playlist.key, card)
            val manager = WorkManager.getInstance(context)
            val job = "finish-playlist/$id"
            val prefs = context.getSharedPreferences("card_saves", Context.MODE_PRIVATE)
            prefs.edit().remove("edition/$id").apply()
            val request = OneTimeWorkRequestBuilder<CardPlaylistCatchup>()
                .setInitialDelay(15, TimeUnit.MINUTES)
                .setBackoffCriteria(BackoffPolicy.LINEAR, 15, TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED).build())
                .setInputData(workDataOf("replica" to replica, "card" to card.toString(),
                    "key" to playlist.key, "name" to playlist.name)).build()
            manager.enqueueUniqueWork(job, ExistingWorkPolicy.REPLACE, request)
        }
    }
}
