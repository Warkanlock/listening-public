package music.listening.room

import android.app.Activity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject

private val customProfileId = Regex("custom-[1-9][0-9]{0,17}")

internal fun JSONObject.musicProfileRef(): String? =
    creditTrackId() ?: optString("id").takeIf(customProfileId::matches)

private fun playableProfileRef(track: JSONObject): Any? {
    if (track.optBoolean("ready") && track.optInt("track_id") > 0) return track.getInt("track_id")
    val request = track.optJSONObject("request") ?: return null
    return if (request.optString("status") == "downloaded" && request.optString("audio").isNotBlank())
        "custom-${request.getInt("id")}" else null
}

internal fun RoomUi.showMusicProfile(
    activity: Activity, room: Room, target: String,
    playback: (String, JSONObject) -> Unit, page: LinearLayout? = null,
    scrollOffset: Int? = null, previous: (() -> Unit)? = null,
): ScrollView? {
    if (page == null && target.startsWith("artist/") && activity is RoomActivity) {
        activity.openArtistProfile(target, playback)
        return null
    }
    val style = SongDetailsStyle(this)
    val content = style.column()
    val profileTitle = heading("Music profile", 23f)
    val scroll = (if (eInk) InkScroll(activity) else ScrollView(activity)).apply {
        if (eInk) overScrollMode = View.OVER_SCROLL_NEVER
        addView(content)
    }
    val dialog = if (page == null) style.dialog(activity, "Music profile", scroll, titleView = profileTitle) else null
    var pending: MetadataRequest? = null
    var pendingCatalog: MetadataRequest? = null
    scroll.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(view: View) = Unit
        override fun onViewDetachedFromWindow(view: View) {
            pending?.cancel()
            pendingCatalog?.cancel()
        }
    })

    fun <T> load(work: (MetadataRequest) -> T, done: (Result<T>) -> Unit) {
        pending?.cancel()
        val request = MetadataRequest()
        pending = request
        request.future = metadataRequests.submit {
            val result = runCatching { work(request) }
            activity.runOnUiThread {
                if (scroll.isAttachedToWindow && !activity.isDestroyed && pending === request) {
                    pending = null
                    done(result)
                }
            }
        }
    }

    fun requestCopy(track: JSONObject, action: View, recording: LinearLayout, exactRecording: Boolean) {
        if (pending != null) return
        action.isEnabled = false
        val indicator = style.progress("Preparing request…")
        recording.addView(indicator)
        load({
            val id = track.optInt("track_id")
            when {
                id > 0 -> room.requestCatalogCopy(id, exactRecording)
                exactRecording -> room.requestCopy(track, exactRecording = true)
                else -> room.pickRequest(track) ?: room.requestCopy(track)
            }
        }) { outcome ->
            action.isEnabled = true
            recording.removeView(indicator)
            outcome.onSuccess { request ->
                when {
                    request.optString("status") == "downloaded" && request.optString("audio").isNotBlank() -> {
                        dialog?.dismiss()
                        val id = track.optInt("track_id")
                        if (id > 0) playback("play", JSONObject().put("track_id", id).put("playlist", "all"))
                        else playback("play_request", JSONObject().put("request_id", request.getInt("id")))
                    }
                    request.optString("status") in CHANGEABLE_FORMAT -> activity.chooseDiscoveryFormat(request, room) { updated ->
                        Toast.makeText(activity, updated.copyStatusLabel(), Toast.LENGTH_SHORT).show()
                    }
                    else -> Toast.makeText(activity, request.optString("message").ifBlank { "Request saved." },
                        Toast.LENGTH_SHORT).show()
                }
            }.onFailure {
                Toast.makeText(activity, "The copy could not be requested.", Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun beginPage() {
        content.removeAllViews()
        scroll.scrollTo(0, 0)
        if (page != null) content.section(profileTitle)
        if (previous != null) content.section(button("Back") { dialog?.dismiss(); previous() })
    }

    fun showRelated(destination: LinearLayout, section: String, rows: JSONArray?, kind: String, field: String) {
        if (rows == null || rows.length() == 0) return
        destination.section(heading(section, 19f), gap = 4)
        for (index in 0 until rows.length()) {
            val entry = rows.getJSONObject(index)
            val id = entry.optString(field)
            if (id.isBlank()) continue
            val title = entry.getString("title")
            val detail = listOf(entry.optString("detail"), entry.optString("year"))
                .filter(String::isNotBlank).joinToString(" · ")
            destination.addView(style.link(title, detail) {
                dialog?.dismiss()
                val back: (() -> Unit)? = if (dialog == null || kind == "artist") null else {
                    { showMusicProfile(activity, room, target, playback, previous = previous) }
                }
                showMusicProfile(activity, room, "$kind/$id", playback, previous = back)
            })
        }
    }

    fun showTracks(destination: LinearLayout, section: String, tracks: JSONArray,
                   albumRefs: List<Any>? = null, fromCatalog: Boolean = false, exactRecording: Boolean = fromCatalog) {
        if (tracks.length() > 0) destination.section(heading(section, 19f), gap = 4)
        for (index in 0 until tracks.length()) {
            val track = tracks.getJSONObject(index)
            val ref = playableProfileRef(track)
            val number = if (track.optBoolean("library_only")) "Library" else track.optString("number")
            val title = listOf(number, track.getString("title")).filter(String::isNotBlank).joinToString(" · ")
            val request = track.optJSONObject("request")
            if (ref != null) {
                destination.addView(style.link(title, "Play") {
                    dialog?.dismiss()
                    when {
                        albumRefs != null -> playback("play_album", JSONObject().put("track_ids", JSONArray(albumRefs)).put("track_id", ref))
                        ref is Int -> playback("play", JSONObject().put("track_id", ref).put("playlist", "all"))
                        request != null -> playback("play_request", JSONObject().put("request_id", request.getInt("id")))
                    }
                })
                continue
            }
            val copyStatus = request?.optString("status") ?: track.optString("copy_status")
            val retry = request?.optJSONObject("mp3_retry") ?: track.optJSONObject("mp3_retry")
            val canRequest = track.optInt("track_id") > 0 || track.optDouble("duration", 0.0) > 0
            val recording = column(4)
            recording.addView(row(8).apply {
                minimumHeight = dp(48)
                setPadding(0, dp(6), 0, dp(6))
                addView(column(2).apply {
                    addView(label(title))
                    val detail = listOf(track.optString("artist").takeIf { fromCatalog }, track.optString("version"))
                        .filterNotNull().filter(String::isNotBlank).joinToString(" · ")
                    if (detail.isNotBlank()) addView(label(detail, 14f, secondary))
                    if (copyStatus == "not_found") addView(label("No copy found", 14f, secondary))
                    else if (copyStatus == "unavailable") addView(label("Unavailable", 14f, secondary))
                    else if (retry == null && !canRequest) addView(label("Duration unavailable", 14f, secondary))
                    else if (fromCatalog && copyStatus.isBlank()) addView(label("Not downloaded", 14f, secondary))
                }, LinearLayout.LayoutParams(0, -2, 1f))
                if (retry != null) addView(button("Try MP3") {}.apply {
                    setOnClickListener {
                        if (pending == null) {
                            isEnabled = false
                            load({ room.confirmFormat(retry, "mp3") }) { result ->
                                text = if (result.isSuccess) "MP3 requested" else "Try MP3"
                                isEnabled = result.isFailure
                                if (result.isFailure) Toast.makeText(activity, "The MP3 search could not be started.", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                })
                else if (canRequest && copyStatus != "unavailable") addView(button("Find a copy") {}.apply {
                    setOnClickListener { requestCopy(track, it, recording, exactRecording) }
                })
            })
            destination.addView(recording)
            destination.addView(line())
        }
    }

    var restoreScroll = scrollOffset
    fun restorePosition() {
        val offset = restoreScroll ?: return
        restoreScroll = null
        scroll.post { scroll.scrollTo(0, offset) }
    }

    fun fetchCatalog(identity: String, destination: LinearLayout) {
        destination.removeAllViews()
        destination.section(style.progress("Loading MusicBrainz catalog…"))
        pendingCatalog?.cancel()
        val request = MetadataRequest()
        pendingCatalog = request
        request.future = metadataRequests.submit {
            val result = runCatching { room.metadata("/api/music-profile/artist-catalog/$identity", request::bind) }
            activity.runOnUiThread {
                if (!destination.isAttachedToWindow || activity.isDestroyed || pendingCatalog !== request) return@runOnUiThread
                pendingCatalog = null
                destination.removeAllViews()
                val catalog = result.getOrNull()
                if (catalog == null || catalog.optBoolean("releases_unavailable") || catalog.optBoolean("recordings_unavailable")) {
                    destination.section(label("Some MusicBrainz catalog information is temporarily unavailable."))
                    destination.section(button("Retry catalog") { fetchCatalog(identity, destination) }, gap = 4)
                }
                if (catalog != null) {
                    val tracks = catalog.optJSONArray("tracks") ?: JSONArray()
                    val missing = JSONArray()
                    for (index in 0 until tracks.length()) {
                        val track = tracks.getJSONObject(index)
                        if (playableProfileRef(track) == null) missing.put(track)
                    }
                    showTracks(destination, "More songs from MusicBrainz", missing, fromCatalog = true)
                    showRelated(destination, "Discography", catalog.optJSONArray("releases"), "release-group", "id")
                }
                restorePosition()
            }
        }
    }

    fun render(profile: JSONObject, retry: () -> Unit) {
        beginPage()
        profileTitle.text = profile.optString("title").ifBlank { "Music profile" }
        val begin = profile.optString("begin_year")
        val end = profile.optString("end_year")
        val dates = if (begin.isNotBlank() && end.isNotBlank()) "$begin–$end" else begin
        val caption = (listOf("artist", "detail", "year", "area", "description").map(profile::optString) + dates)
            .filter(String::isNotBlank).joinToString(" · ")
        if (caption.isNotBlank()) content.section(label(caption, color = secondary))
        val genres = profile.optJSONArray("genres") ?: JSONArray()
        if (genres.length() > 0) content.section(label((0 until genres.length()).map(genres::getString).joinToString(" · "), color = secondary))
        if (profile.optBoolean("unavailable")) {
            content.section(label("MusicBrainz is temporarily unavailable. Showing your library matches."))
            content.section(button("Retry MusicBrainz", action = retry), gap = 4)
        }
        val tracks = profile.optJSONArray("tracks") ?: JSONArray()
        val album = profile.optString("kind") == "album"
        val ready = (0 until tracks.length()).map(tracks::getJSONObject).mapNotNull(::playableProfileRef)
        if (album && activity is RoomActivity && tracks.length() > 0) {
            val members = (0 until tracks.length()).map { index ->
                val track = tracks.getJSONObject(index)
                JSONObject().put("ref", playableProfileRef(track)?.toString() ?: track.optString("track_id"))
                    .put("title", track.optString("title")).put("artist", track.optString("artist"))
            }
            val albumId = profile.optString("id").ifBlank { profile.optString("artist") + "/" + profile.optString("title") }
            content.section(activity.saveControl(room, "album:$albumId", profile.optString("title")) { members })
        }
        if (album && ready.size > 1) content.section(button("Play available tracks", solid = true) {
            dialog?.dismiss()
            playback("play_album", JSONObject().put("track_ids", JSONArray(ready)))
        })

        showTracks(content, if (album) "Track list" else "Songs in your library", tracks,
            ready.takeIf { album }, exactRecording = !album)
        showRelated(content, "Discography", profile.optJSONArray("releases"), "release-group", "id")
        if (album && profile.optString("artist_id").isNotBlank()) {
            content.section(style.link("Open artist", profile.optString("artist")) {
                dialog?.dismiss()
                showMusicProfile(activity, room, "artist/${profile.getString("artist_id")}", playback)
            })
        }
        showRelated(content, "Albums in your library", profile.optJSONArray("library_albums"), "album", "track_id")
        showRelated(content, "Bands and related artists", profile.optJSONArray("connections"), "artist", "id")
        val identity = profile.optString("identity")
        if (!album && identity.isNotBlank() && !profile.has("releases")) {
            val catalog = column()
            content.addView(catalog)
            fetchCatalog(identity, catalog)
        } else {
            if (tracks.length() == 0 && (profile.optJSONArray("releases")?.length() ?: 0) == 0)
                content.section(label("No tracks are listed yet."))
            restorePosition()
        }
    }

    fun fetch() {
        beginPage()
        content.section(style.progress(if (target.startsWith("artist/")) "Loading artist…" else "Loading album…"))
        load({ request ->
            if (target.startsWith("artist/")) {
                val overview = target.replaceFirst("artist/", "artist-page/")
                try {
                    room.metadata("/api/music-profile/$overview", request::bind)
                } catch (error: RoomHttpError) {
                    if (error.code != 404) throw error
                    room.metadata("/api/music-profile/$target", request::bind)
                }
            } else room.metadata("/api/music-profile/$target", request::bind)
        }) { result ->
            result.onSuccess { render(it, ::fetch) }.onFailure {
                beginPage()
                content.section(label("The profile could not load."))
                content.section(button("Try again", action = ::fetch))
            }
        }
    }

    if (page != null) page.addView(scroll, LinearLayout.LayoutParams(-1, -1))
    else dialog?.show()
    fetch()
    return scroll
}
