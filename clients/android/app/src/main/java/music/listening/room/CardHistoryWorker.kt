package music.listening.room

import android.content.Context
import androidx.work.*
import java.io.IOException
import java.util.concurrent.TimeUnit

internal object CardHistorySync {
    private fun refresh(room: Room, history: CardHistory, collection: String, stopped: () -> Boolean) {
        val entries = mutableListOf<Pair<String, String>>()
        val markers = mutableSetOf<String>()
        val playlists = room.get("/api/overview").getJSONArray("playlists")
        for (i in 0 until playlists.length()) {
            markers += CardSaves.playlistMarker(room.cardOrigin, playlists.getJSONObject(i).getString("id"))
        }
        var cursor = "tracks-0"
        do {
            if (stopped()) return
            val page = room.get("/api/replica?cursor=" + Room.encode(cursor))
            check(page.getString("collection") == collection) { "The room collection changed during sync." }
            val tracks = page.getJSONArray("tracks")
            for (i in 0 until tracks.length()) {
                val track = tracks.getJSONObject(i)
                val hash = track.optJSONObject("original")?.optString("hash") ?: continue
                val key = track.getString("key")
                entries += hash to key
                // Historic Camping exports received a track summary without an album.
                for (album in setOf(track.optString("album"), "")) {
                    entries += "mp3-" + CardSaves.conversionKey(hash, track.getString("title"),
                        track.optString("artist"), album) to key
                }
            }
            cursor = page.getString("next")
        } while (cursor.isNotEmpty())
        if (!stopped()) history.replaceIndex(entries, markers)
    }

    fun sync(room: Room, history: CardHistory, stopped: () -> Boolean) {
        if (stopped() || history.pendingCount() == 0 && history.library.options.contains("collection")) return
        val collection = room.get("/api/replica/identity").getString("collection")
        history.library.bind(collection)
        var refreshed = false
        while (!stopped() && history.pendingCount() > 0) {
            val pending = history.pending()
            if (pending.isEmpty()) {
                if (refreshed) throw IOException("Some saved tracks could not be matched to this room.")
                refresh(room, history, collection, stopped)
                refreshed = true
                continue
            }
            if (stopped()) return
            val confirmed = room.sendListens(pending)
            history.clear(confirmed)
            if (confirmed.size < pending.size) throw IOException("Waiting for the room to confirm the listens.")
        }
    }

    fun schedule(history: CardHistory) {
        val manager = WorkManager.getInstance(history.library.app)
        val name = "card-history-refresh-" + history.library.device
        if (!history.enabled) {
            cancel(history.library)
            return
        }
        val request = PeriodicWorkRequestBuilder<CardHistoryWorker>(15, TimeUnit.MINUTES)
            .setInputData(workDataOf("device" to history.library.device))
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()).build()
        manager.enqueueUniquePeriodicWork(name, ExistingPeriodicWorkPolicy.KEEP, request)
    }

    fun cancel(library: PhoneLibrary) {
        val manager = WorkManager.getInstance(library.app)
        manager.cancelUniqueWork("card-history-refresh-" + library.device)
        manager.cancelUniqueWork("card-listens-" + library.device)
    }

    fun enqueue(history: CardHistory, explicit: Boolean = false) {
        if (!history.enabled) return
        val request = OneTimeWorkRequestBuilder<CardHistoryWorker>()
            .setInputData(workDataOf("device" to history.library.device))
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()).build()
        // One reconnect job drains every queued play. The periodic job also recovers interrupted scheduling.
        WorkManager.getInstance(history.library.app).enqueueUniqueWork("card-listens-" + history.library.device,
            if (explicit) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP, request)
    }
}

class CardHistoryWorker(app: Context, params: WorkerParameters) : Worker(app, params) {
    @Volatile private var call: okhttp3.Call? = null
    override fun onStopped() { call?.cancel() }

    override fun doWork(): Result {
        val device = inputData.getString("device") ?: return Result.success()
        val selected = Room.load(applicationContext, homeWifi = true, expectedReplica = device) ?: return Result.success()
        val history = CardHistory.forRoom(applicationContext, selected)
        if (!history.enabled || history.pendingCount() == 0 && history.library.options.contains("collection")) return Result.success()
        return try {
            val room = Room.connectForCard(applicationContext, device) { next ->
                call = next
                if (isStopped) next.cancel()
            }
            CardHistorySync.sync(room, history) { isStopped || !history.enabled }
            if (!isStopped && history.enabled) history.status("Playlist listens synced.")
            Result.success()
        } catch (e: Exception) {
            if (history.enabled) history.status(e.message ?: "Waiting for the room. Your listens are saved.")
            Result.retry()
        }
    }
}
