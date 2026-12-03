package music.listening.room

import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.IBinder
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import androidx.work.*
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
        val allowMetered = intent.getBooleanExtra("allow_metered", false)
        val id = statusKey(replica, key, card)
        val prefs = getSharedPreferences("card_saves", MODE_PRIVATE)
        if (id in jobs) return START_REDELIVER_INTENT
        CardSavedCatalog.request(this, PlaylistSaveTarget(replica, key, card), name)
        val task = CardSaveOperation()
        val initial = PlaylistSaveProgress(id, name, target = PlaylistSaveTarget(replica, key, card))
        val report = PlaylistSaveReport(this, task, initial, FOREGROUND_ID)
        val queued = initial.copy(queued = true)
        if (jobs.isEmpty()) startForeground(FOREGROUND_ID, report.ongoing(queued))
        jobs[id] = task
        report.clearPreviousNotice()
        report.update(queued, notify = false)
        CardSaveActivity.worker.execute {
            val playlist = SavedPlaylist(key, name, 0)
            try {
                val result = runCatching {
                    task.check()
                    CardPlaylistCatchup.schedule(this, replica, card, playlist)
                    report.update(initial)
                    val room = pairedRoom(this, replica, card, task, allowMetered)
                    val source = CardSaves.trackList(room, playlist)
                    val ready = report.copy(room, card, playlist, source)
                    prefs.edit().putString("edition/$id", source.signature).putInt("ready/$id", ready).apply()
                    if (ready == source.total) WorkManager.getInstance(this).cancelUniqueWork("finish-playlist/$id")
                    completed(ready, source.total)
                }
                val detail = result.getOrElse(::cardProblemDetail)
                prefs.edit().putBoolean("saving/$id", false).putBoolean("failed/$id", result.isFailure)
                    .remove("waiting/$id").putBoolean("pair/$id", result.exceptionOrNull() is PairingRequired).putString(id, detail).apply()
                report.complete(detail, result.isFailure)
            } finally {
                report.finish()
                main.post {
                    jobs.remove(id, task)
                    if (jobs.isEmpty()) stopSelfResult(latestStart)
                }
            }
        }
        return START_REDELIVER_INTENT
    }

    override fun onDestroy() {
        jobs.values.forEach { it.cancel(); PlaylistSaveTransfers.finish(it) }
        jobs.clear()
        super.onDestroy()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        stopSelf()
    }

    companion object {
        internal fun pairedRoom(context: Context, replica: String, card: Uri, task: CardSaveOperation, allowMetered: Boolean = false): Room {
            if (!isRemovableFolder(context, card)) throw UserFacingProblem("Insert your microSD card and retry.")
            return Room.connectForPlaylistSave(context, replica, allowMetered, task::register)
        }

        internal fun completed(ready: Int, total: Int): String {
            val waiting = total - ready
            return "$ready MP3s ready on microSD." + if (waiting > 0) " $waiting waiting for room audio. Will retry on an unmetered connection." else ""
        }

        fun isRunning(id: String) = PlaylistSaveTransfers.current().any { it.id == id }

        private const val FOREGROUND_ID = 3217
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
    override fun onStopped() {
        task.cancel()
        PlaylistSaveTransfers.finish(task)
    }

    override fun doWork(): Result {
        val context = applicationContext
        val card = Uri.parse(inputData.getString("card") ?: return Result.failure())
        val replica = inputData.getString("replica") ?: return Result.failure()
        val key = inputData.getString("key") ?: return Result.failure()
        val name = inputData.getString("name") ?: return Result.failure()
        val id = CardPlaylistTransfer.statusKey(replica, key, card)
        val prefs = context.getSharedPreferences("card_saves", Context.MODE_PRIVATE)
        val initial = PlaylistSaveProgress(id, name, target = PlaylistSaveTarget(replica, key, card))
        // WorkManager may still be removing the preceding worker’s notification.
        val notificationId = this.id.hashCode() or Int.MIN_VALUE
        val report = PlaylistSaveReport(context, task, initial, notificationId)
        fun foreground() {
            val type = if (android.os.Build.VERSION.SDK_INT >= 29)
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0
            setForegroundAsync(ForegroundInfo(notificationId, report.ongoing(initial), type)).get()
        }
        val immediate = runAttemptCount == 0 && inputData.getBoolean("immediate", false)
        return CardSaveActivity.worker.submit<Result> {
            val previouslyFailed = prefs.getBoolean("failed/$id", false)
            try {
                task.check()
                if (immediate) {
                    foreground()
                    report.update(initial, notify = false)
                }
                val room = CardPlaylistTransfer.pairedRoom(context, replica, card, task)
                val playlist = SavedPlaylist(key, name, 0)
                val source = CardSaves.trackList(room, playlist)
                val changed = source.signature != prefs.getString("edition/$id", null) || !CardSavedCatalog.hasRoster(context, id)
                var ready = prefs.getInt("ready/$id", 0)
                if (changed) {
                    if (!immediate) foreground()
                    ready = report.copy(room, card, playlist, source)
                    prefs.edit().putString("edition/$id", source.signature).putInt("ready/$id", ready).apply()
                }
                val detail = CardPlaylistTransfer.completed(ready, source.total)
                prefs.edit().putBoolean("saving/$id", false).putBoolean("failed/$id", false)
                    .remove("waiting/$id").putString(id, detail).apply()
                if (changed) report.complete(detail, failed = false)
                else if (previouslyFailed) report.clearPreviousNotice()
                if (ready < source.total) Result.retry() else Result.success()
            } catch (error: Exception) {
                if (task.cancelled) {
                    prefs.edit().putBoolean("saving/$id", false).apply()
                    Result.retry()
                } else {
                    val detail = cardProblemDetail(error)
                    prefs.edit().putBoolean("saving/$id", false).putBoolean("failed/$id", true)
                        .remove("waiting/$id").putBoolean("pair/$id", error is PairingRequired).putString(id, detail).apply()
                    if (!previouslyFailed) report.complete(detail, failed = true)
                    if (error is PairingRequired || error is SecurityException) Result.failure() else Result.retry()
                }
            } finally {
                report.finish()
            }
        }.get()
    }

    companion object {
        internal fun schedule(context: Context, replica: String, card: Uri, playlist: SavedPlaylist, immediate: Boolean = false) {
            val id = CardPlaylistTransfer.statusKey(replica, playlist.key, card)
            if (immediate) CardSavedCatalog.request(context, PlaylistSaveTarget(replica, playlist.key, card), playlist.name)
            val manager = WorkManager.getInstance(context)
            val job = "finish-playlist/$id"
            val prefs = context.getSharedPreferences("card_saves", Context.MODE_PRIVATE)
            prefs.edit().remove("edition/$id").apply()
            val request = OneTimeWorkRequestBuilder<CardPlaylistCatchup>()
                .setInitialDelay(if (immediate) 0 else 15, TimeUnit.MINUTES)
                .setBackoffCriteria(BackoffPolicy.LINEAR, 15, TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED).build())
                .setInputData(workDataOf("replica" to replica, "card" to card.toString(),
                    "key" to playlist.key, "name" to playlist.name, "immediate" to immediate)).build()
            manager.enqueueUniqueWork(job, ExistingWorkPolicy.REPLACE, request)
        }
    }
}
