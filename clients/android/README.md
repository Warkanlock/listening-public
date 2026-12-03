# Listening for Android

Download the signed Android APK from [GitHub Releases](https://github.com/Warkanlock/listening-public/releases). It includes room streaming, offline sync, and local file playback. After installing, enter your **Server URL** and tap **Connect**, then paste a pairing link from that room’s **Settings → Devices**. You can also paste the full pairing link in the first step, or choose **Device files** for local playback.

### Find library features

Open **Listen** for **Weekly Discovery**, **Deep Dive**, **Radio**, **Activities**, and **Moods**. **Search** finds songs, artists, and albums in the room and links to **Browse catalogs** for other sources. **Library** holds collections, listening history, and offline music.

Open **Library → On this phone → Saved playlists** to see your playlists from music folders and app storage. Listening checks previously used microSD save folders too. A completed playlist shows **Saved** when all its MP3s are available. **Downloads → Saved playlists** and, offline, **Library → Playlists** open the same list. Use **Downloads** to browse device files and open songs kept on the phone, even in airplane mode. For transfers and recent copies on the server, choose **Room download requests**. To build an offline trip, open **Library → Camping mode**, pick a song count, and save the mixes to your selected music folder over Wi-Fi.

### Update the app

Open **Settings → App updates**. You can also check from the **Connect to a room** screen. When a newer release is available, tap **Update and install**. Listening downloads and verifies the APK, then opens Android's installation screen. Android may ask you to allow installs from Listening the first time.

If your phone requires a desktop installer, open the GitHub release on your computer and install the APK using that tool. On Mudita Kompakt, use Mudita Center.

### Add a song to a playlist

On the server, the owner can allow playlist additions for a paired phone under **Settings → Devices**. On the connected phone, open **Library → Playlists**, choose the playlist, and tap **Add song**. Enter the artist and title. The room saves the playlist entry even when the audio is still missing. You can also start from **Song information**, a **Deep Dive** pick, or a recording in **Search → Browse catalogs**.

A magnet identifies a playlist that follows a source. The label identifies Spotify, a linked source, or a watched folder. **Spotify · Two-way sync** means additions go to the linked Spotify playlist and Spotify changes come back to the room. A grouped playlist asks which linked destination should receive the addition. If several recordings match, paste the Spotify track link for the exact version. Editing uses the connected room. Saved playlists in **Device files** can be refreshed the next time you connect.

### Play or save device files

Open **Device files** and select a music folder on internal or removable storage. Choose a file or saved playlist to listen without a connection. To save room songs into a music folder, open **Device files → Save for offline** and connect to the room over Wi-Fi. The app can use a private VPN carried over Wi-Fi. If the saved Wi-Fi address fails, Listening tries the main pairing for the same room, including a Tailscale pairing over Wi-Fi. If both addresses fail, choose **Wi-Fi address or invitation** and enter the room’s local URL including its port. A paired phone verifies the room before reusing its device credential. Reopen the same playlist to resume a transfer or pick up newer tracks.

Open a room playlist and tap **Save playlist to microSD**. The first time, choose a Music folder on the removable card in Android’s folder picker. Listening remembers that folder, keeps existing MP3s at their original quality, and converts other playable files to 192 kbps MP3. The save uses the same paired room connection as the playlist, including a private VPN. On a metered connection, choose **Use data** for this save or **Wait for Wi-Fi**.

**Save to microSD** shows how many songs you can play offline, how many are still saving, and how many are missing from the Room. **Play saved songs** starts the playlist with the MP3s already on the card. **Continue browsing** leaves the transfer running. Tap the progress strip in Listening to return to it. Android can also show progress in a notification. Listening checks again on Wi-Fi for missing audio. To check sooner, reopen the save screen and tap **Refresh playlist**.

**Library → On this phone → Saved playlists** is the offline library. It lists playlists from your music folders, microSD, and app storage, even in airplane mode. Open a playlist to choose a song or play the saved songs in order. Playlists in app storage also offer **Save playlist to microSD** in their offline save options.

To send saved MP3 playlist listens to your room, allow offline sync for this phone in the server’s **Settings → Devices**. On the phone open **Device files → Playlist listen sync → Turn on**. This works for existing 1.0.10 playlist exports and does not download a second music library. Finished and skipped plays wait on the phone until home Wi-Fi can reach the room. Pausing keeps the current play open. Open **Playlist listen sync** to check pending plays or tap **Sync now**. For an older Camping mix or a playlist removed from the room, play it, then choose **Playlist listen sync → Link current playlist** to match it to your room. Files played directly from a folder stay local.

Existing Listening installations update in place. The old Listening Offline app has its own app ID. If you used it, open the same music folder in **Device files** and pair the unified app with a fresh room invitation. You can keep the old app installed while you check access to your files.

### Stream from your room

**Search** finds songs in the full room catalog. Tap a verified song to play it, or use its information button for release details. Tap a song without a copy to see its information and availability. **Radio** searches playable genres and live stations. **Library → Not downloaded** lists songs the room hasn’t downloaded. Use **Settings → Playback → Mobile audio** to select Original, Compact Opus, or Compact AAC for room streams.

Tap the song in the playback strip to open **Now playing**. It has the cover, track details, and playback controls. Use **Queue** to see what’s next or **More playback options** for lyrics, shuffle, and output. Back returns to the same view. Playback continues with the screen off.

### Use an E Ink display

Listening uses **E Ink** appearance automatically on Mudita Kompakt. On another Android device, select **Settings → Appearance → E Ink**.

E Ink appearance uses text tabs, high-contrast controls, and compact grayscale artwork. Tap **Show position** when you want to seek. Browse plain lists for moods and artist credits. To blend moods, open **Listen → Moods → Mood Map**. Swipe a long list to turn one screenful, or use Page Up and Page Down on a keyboard. Tap a timed lyric to seek. The app checks visible room screens less often between interactions.

Open **Settings → Extensions** to see the plugins installed in the room. Tap **Published plugins** to read the public Listening Plugins catalog from GitHub. The room owner can check compatibility in the room catalog. Open **Download engines** to see which plugins find and download copies or to run a health check. The format picker also links to **Extensions**. The room owner can open the catalog in a browser to install plugins and choose engines.

### Take a room offline

1. On the server, allow the paired phone under **Settings → Devices → Allow offline sync**.
2. In **Settings → Offline library**, choose **Selected music** to keep the weekly Offline mix plus albums and playlists you select. Choose **Full library** to copy all available originals. Existing offline libraries keep their full-library setting.
3. Open an album and tap **Save on this phone** to keep a private copy. Playlists saved by older APKs remain under **On this phone**. Transfers run on unmetered networks and can resume after interruption. **Library → On this phone** shows how many songs in each collection are ready. Open a partial collection to play any saved song in its original order. Tap the selected bookmark to see how many songs are ready. **Stop keeping offline** releases originals unique to that selection. Other saved collections, recent songs, the current mix and phone imports retain their copies.
4. When the room becomes unreachable, the player uses available buffered and saved tracks in queue order. If a song is missing, press **Next** to reach the next available track. Reconnecting restores the room screens while the private queue keeps its position. Open **Settings → Offline library → Listen with the room** to rejoin.
5. **Recently played** keeps playable songs after listen receipts reach the room. The player reuses complete buffered originals when the replica manifest and room permission confirm them. The weekly **Offline mix** rotates up to sixty songs.
6. Use **Settings → Offline library → Add song from phone** for MP3, FLAC, M4A or AAC files up to 512 MiB each. The picker preserves the source file. The next sync sends the original bytes. The server verifies the audio before adding the song to its catalog. A rejected upload stays on the phone, and Settings reports the reason.
7. **Sync now** retries interrupted transfers. Copies already saved are reused. Android schedules automatic refresh on unmetered networks, including while the app is closed. Phone imports missing from an older version of the same collection are offered again. If the server loses its device credentials, choose **Settings → Room connection → Restore room access**, paste a fresh invitation, allow the new pairing on the server, and finish pairing on the phone. The app checks the collection identity before attaching the saved library. A different collection requires a separate phone copy.

**Turn off offline sync** stops synchronization and returns to streaming. Re-enable it to reuse the phone copy. **Disconnect** asks before removing the replica, including any pending phone imports. The room and the original files selected through Android’s picker keep their copies. Revoking a phone on the server stops future access. Its existing offline copy remains on the device.

## Building a personal release

On the build machine install a JDK 17 or 21, Android SDK platform 35 and build-tools 35.0.0. Set `ANDROID_HOME` to the SDK path. The checkout includes Gradle Wrapper 8.11.1 and verifies its distribution checksum. The first build downloads the Android Gradle plugin, Kotlin, Media3 and their dependencies.

Use your existing Android release signer for updates. If creating a new signer, the following example makes a private PKCS12 keystore and prompts for its password. Save that same password on the first line of the private file named `password` alongside it.

```sh
umask 077
mkdir -p ~/.config/listening-release/android
keytool -genkeypair -storetype PKCS12 -alias listening -keyalg RSA -keysize 3072 \
  -validity 10000 -keystore ~/.config/listening-release/android/release.p12
```

The default key alias is `listening`. Keep a secure backup of the signing key and its password so future builds can update an installed APK. To use an existing signer elsewhere, set `LISTENING_ANDROID_KEYSTORE`, `LISTENING_ANDROID_KEY_ALIAS`, and `LISTENING_ANDROID_STORE_PASSWORD_FILE`. If the key has a separate password, provide `LISTENING_ANDROID_KEY_PASSWORD_FILE`.

```sh
listening build apk
```

The command verifies the APK signature, writes the APK and a SHA-256 checksum to `dist/clients/`, and prints both paths. Use `--source DIR` to select a checkout and `--output DIR` to select another destination. The build works with the room server stopped.

## Move from a preview build

Download the signed APK from the latest public release and install it over your 2.x preview once. Keep the preview installed during this step so Android preserves its data. Use **Settings → App updates** for later 1.x releases.
