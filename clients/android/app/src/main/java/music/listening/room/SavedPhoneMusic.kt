package music.listening.room

/** Both storage locations shown by Library, On this phone and Saved playlists. */
internal data class SavedPhoneMusic(
    val cardRows: List<Entry>? = null,
    val cardPlaylists: List<SavedCardPlaylist> = emptyList(),
    val collections: List<SavedCollection>? = null,
    val savedSongs: Int = 0,
) {
    val appPlaylists get() = collections.orEmpty().filter { it.id.startsWith("playlist:") }
    val loaded get() = cardRows != null && collections != null

    fun summary(): String {
        if (!loaded) return "Reading saved playlists…"
        val privatePlaylists = appPlaylists
        val total = privatePlaylists.size + cardPlaylists.size
        if (total == 0) return when {
            !cardRows.isNullOrEmpty() -> "Check music folders"
            savedSongs == 1 -> "1 saved song"
            savedSongs > 1 -> "$savedSongs saved songs"
            else -> "No saved playlists"
        }
        val complete = privatePlaylists.count { it.saved > 0 && it.saved == it.total } +
            cardPlaylists.count { it.completed && it.ready > 0 && it.ready == it.songs.size }
        if (complete == total) return if (total == 1) "1 saved playlist" else "$total saved playlists"
        if (total == 1) {
            val detail = cardPlaylists.singleOrNull()?.countLabel(null)
                ?: privatePlaylists.single().let { "${it.saved} of ${it.total} songs ready" }
            return "1 playlist · $detail"
        }
        val playable = privatePlaylists.count { it.saved > 0 } + cardPlaylists.count { it.ready > 0 }
        if (complete > 0) return "$total playlists · $complete fully saved"
        if (playable == 0) return "$total playlists · No songs ready"
        return "$total playlists · $playable with saved songs"
    }
}
