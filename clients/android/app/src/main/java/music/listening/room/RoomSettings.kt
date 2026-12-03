package music.listening.room

internal enum class RoomSetting(val title: String) {
    OFFLINE("Offline library"),
    PLAYBACK("Playback"),
    CONNECTION("Room connection"),
    EXTENSIONS("Extensions"),
}

internal fun RoomUi.settingsSection(title: String) = heading(title, 17f).apply {
    setPadding(0, dp(10), 0, dp(5))
}
