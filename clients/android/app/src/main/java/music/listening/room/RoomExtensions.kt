package music.listening.room

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.view.View
import android.widget.LinearLayout
import java.text.DateFormat
import java.util.Date
import org.json.JSONObject

private fun JSONObject.retryTime(): String? {
    val millis = optLong("retry_at") * 1000
    if (millis <= System.currentTimeMillis()) return null
    val nextMinute = (millis + 59_999) / 60_000 * 60_000
    return DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(nextMinute))
}

private fun JSONObject.packages(key: String): List<JSONObject> {
    val array = optJSONArray(key) ?: return emptyList()
    return (0 until array.length()).mapNotNull { array.optJSONObject(it) }
        .filter { it.optString("id").isNotBlank() }
}

private fun JSONObject.installedState(): String {
    val retry = retryTime()
    return when {
        !has("enabled") -> "Installed"
        !optBoolean("enabled") -> "Disabled"
        retry != null -> "Retry after $retry"
        !has("ready") || optBoolean("ready") -> "Enabled"
        else -> "Unavailable"
    }
}

internal data class RoomPlugin(val id: String, val name: String, val version: String, val state: String)

internal data class RoomExtensionInventory(val plugins: List<RoomPlugin>, val note: String?, val ownerCatalog: Boolean)

internal fun Room.extensionInventory(request: MetadataRequest): RoomExtensionInventory {
    val data = try {
        metadata("/api/extensions", request::bind)
    } catch (error: RoomHttpError) {
        if (error.code != 403 && error.code != 404) throw error
        metadata("/api/extensions/sources", request::bind)
    }
    val installed = data.packages("installed")
    val installedIds = installed.mapTo(mutableSetOf()) { it.getString("id") }
    val plugins = (installed + data.packages("available")).distinctBy { it.getString("id") }.map { plugin ->
        val id = plugin.getString("id")
        RoomPlugin(id, plugin.optString("name").ifBlank { id }, plugin.optString("version"),
            if (id in installedIds) plugin.installedState() else "Available to install")
    }.sortedBy { it.name.lowercase(java.util.Locale.ROOT) }
    val note = when {
        data.optString("error").isNotBlank() -> data.optString("error")
        data.has("configured") && !data.optBoolean("configured") -> "Extension manager is not configured."
        plugins.isEmpty() && data.has("available") -> "No extensions installed or available."
        plugins.isEmpty() && data.optBoolean("inventory_available") -> "No extensions installed."
        plugins.isEmpty() -> "Installed list unavailable."
        else -> null
    }
    return RoomExtensionInventory(plugins, note, data.has("available"))
}

private fun Activity.openOwnerExtensions(room: Room, ui: RoomUi) {
    val address = room.origin + "/#extensions"
    try {
        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(address)).addCategory(Intent.CATEGORY_BROWSABLE))
    } catch (_: ActivityNotFoundException) {
        AlertDialog.Builder(this).setTitle("Open on another device")
            .setView(SongDetailsStyle(ui).column().apply {
                addView(ui.label(address).apply { setTextIsSelectable(true) })
            }).setPositiveButton("Close", null).show()
    }
}

private class ExtensionRead(private val activity: Activity, private val ui: RoomUi,
                            panel: View, private val output: LinearLayout,
                            private val failureTitle: String, private val needsRoom: Boolean = true) {
    private var pending: MetadataRequest? = null
    val busy get() = pending != null

    init {
        panel.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) {}
            override fun onViewDetachedFromWindow(view: View) {
                pending?.cancel()
                pending = null
            }
        })
    }

    fun clear() {
        pending?.cancel()
        pending = null
        output.removeAllViews()
    }

    fun <T> load(loading: String, get: (MetadataRequest) -> T, render: (T) -> Unit,
             finished: () -> Unit = {}) {
        clear()
        fun problem(detail: String) {
            output.addView(RoomProblemView(activity, ui).apply {
                show(failureTitle, detail, Entry("Retry") { load(loading, get, render, finished) })
            })
        }
        if (needsRoom && RoomReachability.offline) {
            problem("Reconnect to your room to try again.")
            finished()
            return
        }
        val request = MetadataRequest()
        pending = request
        output.addView(SongDetailsStyle(ui).progress(loading))
        request.future = metadataRequests.submit {
            val result = runCatching { get(request) }
            activity.runOnUiThread {
                if (activity.isDestroyed || pending !== request) return@runOnUiThread
                pending = null
                output.removeAllViews()
                result.onSuccess(render).onFailure { error ->
                    problem(if (needsRoom) roomProblemDetail(error) else "Connect to the internet to check the public catalog.")
                }
                finished()
            }
        }
    }
}

internal fun Activity.showRoomExtensions(room: Room, backLabel: String? = null) {
    val ui = RoomUi(this)
    SongDetailsStyle(ui).dialog(this, "Extensions", roomExtensionsPanel(room, ui), backLabel = backLabel).show()
}

internal fun Activity.roomExtensionsPanel(room: Room, ui: RoomUi, embedded: Boolean = false): View {
    val style = SongDetailsStyle(ui)
    val content = if (embedded) ui.column(2) else style.column()
    val panel = ui.scroll(content)
    val status = ui.column().apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
    val read = ExtensionRead(this, ui, panel, status, "Couldn’t load room extensions")
    fun refresh() = read.load("Loading extensions…", room::extensionInventory, { inventory ->
        for (plugin in inventory.plugins) {
            status.addView(ui.column().apply {
                setPadding(0, ui.dp(5), 0, ui.dp(5))
                addView(ui.label(plugin.name))
                addView(ui.label(listOf(plugin.state, plugin.version).filter(String::isNotBlank)
                    .joinToString(" · "), 14f, ui.secondary))
            })
            status.addView(ui.line())
        }
        inventory.note?.let { status.addView(ui.label(it, color = ui.secondary)) }
        if (!inventory.ownerCatalog) status.addView(ui.label("The room owner can view the install catalog.", 14f, ui.secondary))
    })
    with(ui) {
        content.addView(row().apply {
            addView(settingsSection("In this room"), LinearLayout.LayoutParams(0, -2, 1f))
            addView(iconButton("Refresh extensions", Mark.REFRESH, outlined = false, action = ::refresh),
                LinearLayout.LayoutParams(dp(48), dp(48)))
        })
        content.addView(status)
        content.addView(settingsSection("Catalogs"))
        content.addView(style.link("Published plugins", "GitHub") { showPublishedPlugins(ui) })
        content.addView(style.link("Manage room extensions", "Open in browser") { openOwnerExtensions(room, ui) })
    }
    val reachabilityChanged: () -> Unit = {
        runOnUiThread { if (panel.isAttachedToWindow) refresh() }
    }
    panel.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(view: View) {
            RoomReachability.addListener(reachabilityChanged)
            refresh()
        }
        override fun onViewDetachedFromWindow(view: View) = RoomReachability.removeListener(reachabilityChanged)
    })
    return panel
}

private fun Activity.showPublishedPlugins(ui: RoomUi) {
    val style = SongDetailsStyle(ui)
    val body = style.column()
    val panel = ui.scroll(body)
    val status = ui.column().apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
    val read = ExtensionRead(this, ui, panel, status, "Couldn’t load extension catalog", needsRoom = false)
    fun refresh() = read.load("Loading published plugins…", ::fetchPublishedPlugins, { plugins ->
        if (plugins.isEmpty()) status.addView(ui.label("The publisher’s catalog is empty.", color = ui.secondary))
        for (plugin in plugins) {
            status.addView(ui.line())
            status.addView(ui.label(plugin.id))
            status.addView(ui.label((listOf(plugin.version) + plugin.capabilities).joinToString(" · "), 14f, ui.secondary))
        }
    })
    body.addView(ui.row().apply {
        addView(ui.heading("Listening Plugins", 18f), LinearLayout.LayoutParams(0, -2, 1f))
        addView(ui.iconButton("Refresh published plugins", Mark.REFRESH, outlined = false, action = ::refresh),
            LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)))
    })
    body.addView(ui.label("Public catalog on GitHub. The room owner can check compatibility in the room catalog.", 14f, ui.secondary))
    body.addView(status)
    style.dialog(this, "Published plugins", panel, backLabel = "Back to extensions", compact = true).show()
    refresh()
}

internal fun Activity.showDownloadEngines(room: Room, ui: RoomUi) {
    val style = SongDetailsStyle(ui)
    val body = style.column()
    val panel = ui.scroll(body)
    val selection = ui.column().apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
    val checks = ui.column().apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
    val read = ExtensionRead(this, ui, panel, selection, "Couldn’t load download engines")
    val health = ExtensionRead(this, ui, panel, checks, "Couldn’t check download engines")
    fun refresh() = read.load("Checking download engines…", { room.metadata("/api/extensions/sources", it::bind) }, { data ->
        val selected = data.optJSONObject("selection")
        if (selected == null) selection.addView(ui.label("Selection unavailable.", color = ui.secondary))
        else for ((role, title) in listOf("search" to "Search with", "fetch" to "Download with")) {
            val id = selected.optString(role).ifBlank { "None selected" }
            selection.addView(ui.label("$title · $id"))
        }
        val note = when (data.optString("state")) {
            "ready" -> null
            "legacy" -> "This room uses its existing downloader."
            "unconfigured" -> "The room owner chooses the engines."
            "cooldown" -> data.retryTime()?.let { "Sign-in paused until $it." } ?: "Refresh to check sign-in."
            "unavailable" -> "Selected engines are unavailable."
            else -> "Engine status unavailable."
        }
        note?.let { selection.addView(ui.label(it, 14f, ui.secondary)) }
    })
    val check = ui.button("Run health check") {}
    check.isEnabled = !RoomReachability.offline
    check.setOnClickListener {
        check.isEnabled = false
        health.load("Checking download engines…", { room.extensionHealth(it::bind) }, { result ->
            val entries = result.optJSONArray("checks")
            for (index in 0 until (entries?.length() ?: 0)) {
                val entry = entries?.optJSONObject(index) ?: continue
                val state = when (entry.optString("state")) {
                    "ready" -> "Passed"
                    "failed" -> "Needs attention"
                    else -> "Unverified"
                }
                checks.addView(ui.label("${entry.optString("label")} · $state"))
                checks.addView(ui.label(entry.optString("message"), 14f, ui.secondary))
            }
            refresh()
        }, { check.isEnabled = !RoomReachability.offline })
    }
    body.addView(ui.settingsSection("Selected engines"))
    body.addView(selection)
    body.addView(style.link("Choose engines", "Open room settings in browser") { openOwnerExtensions(room, ui) })
    body.addView(ui.settingsSection("Diagnostics"))
    body.addView(ui.row(4).apply {
        addView(check, LinearLayout.LayoutParams(0, -2, 1f))
        addView(ui.iconButton("Refresh download engines", Mark.REFRESH, outlined = false, action = ::refresh), LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)))
    })
    body.addView(checks)
    val reachabilityChanged: () -> Unit = {
        runOnUiThread {
            if (panel.isAttachedToWindow) {
                if (RoomReachability.offline) health.clear()
                check.isEnabled = !RoomReachability.offline && !health.busy
                refresh()
            }
        }
    }
    val dialog = style.dialog(this, "Download engines", panel, backLabel = "Back to settings", compact = true)
    dialog.setOnDismissListener { RoomReachability.removeListener(reachabilityChanged) }
    dialog.show()
    RoomReachability.addListener(reachabilityChanged)
    refresh()
}
