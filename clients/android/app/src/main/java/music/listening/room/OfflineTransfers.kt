package music.listening.room

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import androidx.work.*
import okhttp3.Call
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal object OfflineTransfers {
    private fun constraints() = Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED).build()
    private fun data(room: Room) = workDataOf("device" to room.replicaId, "homeWifi" to room.network.usesHomeWifi)

    fun schedule(room: Room, library: PhoneLibrary) {
        val request = PeriodicWorkRequestBuilder<ReplicaWorker>(15, TimeUnit.MINUTES)
            .setConstraints(constraints()).setInputData(data(room)).build()
        WorkManager.getInstance(library.app).enqueueUniquePeriodicWork("refresh-" + room.replicaId,
            ExistingPeriodicWorkPolicy.UPDATE, request)
    }

    fun enqueue(room: Room, library: PhoneLibrary, explicit: Boolean = false) {
        val app = library.app
        val network = app.getSystemService(android.net.ConnectivityManager::class.java)
        val status = if (network.activeNetwork == null || network.isActiveNetworkMetered) "Waiting for Wi-Fi" else "Queued"
        val previous = library.options.getString("status", null)
        if (explicit || previous == null || previous == "Waiting for Wi-Fi" || status == "Waiting for Wi-Fi")
            library.options.edit().putString("status", status).apply()
        if (explicit && Build.VERSION.SDK_INT >= 34) {
            val scheduler = app.getSystemService(JobScheduler::class.java)
            val extras = PersistableBundle().apply {
                putString("device", room.replicaId)
                putBoolean("homeWifi", room.network.usesHomeWifi)
            }
            val job = JobInfo.Builder(55260, ComponentName(app, ReplicaJob::class.java))
                .setUserInitiated(true).setExtras(extras)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED).build()
            if (runCatching { scheduler.schedule(job) }.getOrNull() == JobScheduler.RESULT_SUCCESS) return
        }
        val request = OneTimeWorkRequestBuilder<ReplicaWorker>().setConstraints(constraints()).setInputData(data(room)).build()
        // A user retry should start now even when an earlier attempt is in backoff.
        // Leave an active copy running so it can finish its current song.
        val policy = when {
            !explicit -> ExistingWorkPolicy.KEEP
            ReplicaSync.busy -> ExistingWorkPolicy.APPEND_OR_REPLACE
            else -> ExistingWorkPolicy.REPLACE
        }
        WorkManager.getInstance(app).enqueueUniqueWork("sync-" + room.replicaId, policy, request)
    }

    fun cancel(library: PhoneLibrary) {
        val work = WorkManager.getInstance(library.app)
        work.cancelUniqueWork("sync-" + library.device)
        work.cancelUniqueWork("refresh-" + library.device)
        if (Build.VERSION.SDK_INT >= 34) library.app.getSystemService(JobScheduler::class.java).cancel(55260)
    }
}

private class TransferRun {
    @Volatile private var stopped = false
    @Volatile private var call: Call? = null
    fun stop() { stopped = true; call?.cancel() }
    fun run(app: Context, device: String?, homeWifi: Boolean): Boolean {
        val room = Room.load(app, homeWifi = homeWifi) { next ->
            call = next
            if (stopped) next.cancel()
        } ?: return true
        if (room.replicaId != device) return true
        return ReplicaSync.run(room, PhoneLibrary.get(app, room.replicaId)) { stopped }
    }
}

class ReplicaWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    private val run = TransferRun()
    override fun doWork(): Result = if (run.run(applicationContext, inputData.getString("device"),
            inputData.getBoolean("homeWifi", false))) Result.success() else Result.retry()
    override fun onStopped() = run.stop()
}

@android.annotation.TargetApi(34)
class ReplicaJob : JobService() {
    private val executor = Executors.newSingleThreadExecutor()
    private var active: TransferRun? = null
    override fun onStartJob(params: JobParameters): Boolean {
        val channel = "offline-music"
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(channel, "Offline music", NotificationManager.IMPORTANCE_LOW))
        val notification = Notification.Builder(this, channel).setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Saving music on this phone").setOnlyAlertOnce(true).build()
        setNotification(params, 55260, notification, JOB_END_NOTIFICATION_POLICY_REMOVE)
        val run = TransferRun()
        active = run
        executor.execute {
            val success = run.run(applicationContext, params.extras.getString("device"), params.extras.getBoolean("homeWifi"))
            mainExecutor.execute {
                if (active === run) { active = null; jobFinished(params, !success) }
            }
        }
        return true
    }
    override fun onStopJob(params: JobParameters): Boolean {
        active?.stop()
        active = null
        return params.stopReason != JobParameters.STOP_REASON_USER
    }
    override fun onDestroy() { active?.stop(); executor.shutdown(); super.onDestroy() }
}
