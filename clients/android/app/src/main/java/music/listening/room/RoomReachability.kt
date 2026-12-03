package music.listening.room

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/** Raised through the normal load failure path when the room is known to be unreachable. */
internal class RoomOffline : IOException("You’re offline. Playing from this phone.")

/**
 * The one answer to "can this phone reach the room right now" (ADR 0017).
 *
 * Raw connectivity is the wrong signal: a phone can hold a network while
 * the room is unreachable (Tailscale down, server off, a tunnel that
 * blackholes packets). So the holder is fed by the operating system's
 * default-network callback (losing the network means offline now) and by
 * the outcomes of real room calls, reported from Room's fetch: any HTTP
 * reply means the room answered, any network-level failure means it did
 * not. Views, the loader and playback all read this holder instead of
 * waiting out a dead connection.
 */
internal object RoomReachability {
    @Volatile var offline = false
        private set

    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val attached = AtomicBoolean(false)

    fun attach(context: Context) {
        if (!attached.compareAndSet(false, true)) return
        val manager = context.applicationContext.getSystemService(ConnectivityManager::class.java) ?: return
        try {
            if (manager.activeNetwork == null) noteFailure()
            manager.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onLost(network: Network) { if (manager.activeNetwork == null) noteFailure() }
                override fun onAvailable(network: Network) {
                    // A network is not a room. The next real call decides;
                    // the presence heartbeat retries on its own cadence.
                }
            })
        } catch (_: RuntimeException) {
            // Without the callback the call outcomes still drive the holder.
        }
    }

    fun addListener(listener: () -> Unit) { listeners.addIfAbsent(listener) }
    fun removeListener(listener: () -> Unit) { listeners.remove(listener) }

    @Synchronized fun noteSuccess() {
        if (!offline) return
        offline = false
        listeners.forEach { it() }
    }

    @Synchronized fun noteFailure() {
        if (offline) return
        offline = true
        listeners.forEach { it() }
    }
}
