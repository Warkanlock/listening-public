# Offline hardening for the Android client

## The problem, in the owner's words

Going into the subway, the connection breaks and the app breaks with it.
Views that were talking to the room sit in a loading state forever, screens
are unusable without a connection, and nothing switches over to what the
phone already has. Spotify's answer is the model: lose the connection and
the app calmly becomes an offline app over your downloads. The listens you
hear offline are kept on the phone and reported when the connection
returns, then cleared.

## What the code says today (facts, scouted 2026-12-02)

- Every room load runs through one helper (`RoomActivity.load`) on one
  single-thread executor. One hung call blocks every load queued behind
  it, including the 20 second presence heartbeat.
- The only timeouts are OkHttp's per-path read timeouts: 10 s by default,
  75 s for catalog search, 135 s for extension health, 6 minutes for
  transfers. A blackholed connection (tunnel up, packets dropped) waits
  out the full timeout per call. There is no overall call timeout.
- Several views clear their "Loading…" text only on success, and four
  surfaces re-poll forever while the server reports "building" (Deep
  Dive, Weekly Discovery, Activities, the discovery pick watcher).
- The offline library (the replica in `PhoneLibrary`) is a manual mode:
  a Settings toggle flips `local`, and nothing flips it when the room
  becomes unreachable. The only automatic offline behavior is the
  playback buffer cache, which covers the current track plus up to
  three ahead, in memory only.
- The phone records no listens of its own. Room-mode listens exist only
  as side effects of `POST /api/session`; replica-mode plays are
  silently dropped. The backend accepts no batch of past listens, and
  `PlayEventsStore.record` stamps the server's clock, never the
  client's.
- Camping mode already plays fully offline (saved mixes in Device
  files), but preparing a trip needs the room on home Wi-Fi, and opening
  room screens on a dead connection hangs like everything else.
- Nothing in the client watches connectivity. `ConnectivityManager`
  appears only as per-call guards inside `RoomNetwork`.

## The grill

Run 2026-12-02 with grill-with-docs. The owner instructed: proceed on
the assistant's recommendations without waiting for answers. Every
question below carries its recommended answer, and every recommendation
was accepted under that instruction. Facts came from two fresh-context
scouts over the Android client and the backend; decisions are the
assistant's, recorded here and in ADR 0017.

### Round 1: the shape of the failover

❓ **Q1 - What declares the phone offline?** Raw connectivity is the
wrong signal: a phone can hold a network while the room is unreachable
(Tailscale down, server off), and the room is what the views need.
➡️ A single reachability holder, fed by the OS default-network callback
(network lost means offline now) and by the outcomes of real room calls
(a network-level failure means offline, a success means online). Views,
the loader and playback all read this one holder.

❓ **Q2 - What does the failover switch?** The manual toggle stops the
playback service and re-roots navigation; doing that automatically, in
a tunnel, would kill the song that is playing.
➡️ The failover flips only the effective data source at the read points
that already branch on `local` (home screens, library, playback
commands). Playback is never stopped by a flip: the current track
finishes from the buffer, later tracks come from the phone. The manual
toggle keeps its current behavior. Effective local = manual local OR
reachability offline.

❓ **Q3 - What is the background offline playlist?** The replica sync
already copies every available original in the background. A second
download pipeline would duplicate it.
➡️ The Offline mix: a ready-made playlist of 60 songs already on the
phone, chosen by a deterministic weekly rotation (the Deep Dive seeding
idea), pinned so sync completes those originals first, and showcased at
the top of the offline Library home. Without the replica, the offline
home offers the Camping mixes and Device files instead, and says how to
get the offline library.

❓ **Q4 - How are offline listens kept and reported?** Replaying session
actions cannot work: events are a real-time side effect of the shared
session and the store owns the timestamp.
➡️ A durable listen log in the phone's own SQLite: one row per listen
(start time, seconds heard, completed or skipped, a per-listen UUID).
Replica sync uploads it to a new room endpoint, `POST
/api/replica/listens`, behind the existing per-device offline-sync
gate. The room records each listen through the same
`record_play_event` path as live plays, with the phone's timestamp,
and remembers accepted UUIDs so a retried batch never double-counts.
The phone deletes rows only after the room confirms them.

❓ **Q5 - What happens to the buffered-session reconciliation?** Two
offline listen mechanisms would double-record the same songs.
➡️ `resume_buffer` stays for brief dropouts that recover before the
failover engages. When the failover engages, any pending buffered
advances are converted into listen-log rows and the buffered session
closes. From that moment there is exactly one offline listen path.

### Round 2: the loading hardening and the endpoint

❓ **Q6 - How do views stop hanging?** Fixing each spinner leaves the
serialization and the timeout tail in place.
➡️ Four moves together: an overall call timeout (15 s) on interactive
room calls, with transfer timeouts untouched; the presence heartbeat
moves to its own executor so a hung load cannot starve the signal that
declares the room offline; `load()` fails fast with an offline outcome
when the holder says offline instead of queueing behind a dead call;
and the "building" re-polls stop while offline and render the offline
state instead of looping.

❓ **Q7 - Which screens get an offline branch?** The local variants of
the Listen and Library homes already exist.
➡️ Reuse them. Radio, Deep Dive, Weekly Discovery, Activities, Moods
and Browse catalogs are room-built: offline, they show one plain state
("This needs the room. You're offline.") with the Offline mix one tap
away, never a spinner. Search reads the replica when the phone has one.
Camping, tapped while offline, opens the saved mixes rather than the
trip builder.

❓ **Q8 - How strict is the listens endpoint?** A phone can hold weeks
of listens and a skewed clock.
➡️ Batches cap at 500 listens. Timestamps in the future clamp to now;
past timestamps stand. Seconds heard clamp to the song's known length
in the recorder, as live plays already do. Unknown song keys are
skipped and counted in the response, never fatal. The response reports
accepted, duplicated and skipped counts, and the phone clears exactly
the UUIDs the room accepted or already had.

❓ **Q9 - What if the owner never enabled the offline library?**
Downloading a library needs consent, and the room's per-device
offline-sync allowance is that consent's server half.
➡️ The failover still engages: no hangs, Camping mixes and Device
files playable, listens still logged (they upload at the first sync
after the library is enabled, or are offered when it is). No background
downloading starts without the existing enable flow.

### Round 3: edges

❓ **Q10 - Flapping.** A train at a station platform can regain the
room for seconds at a time.
➡️ Returning online requires one successful heartbeat probe; flips
re-render once and never restart playback. The 20 second heartbeat
cadence bounds how often the mode can change.

❓ **Q11 - Listen log growth.** Rows are small and sync runs on app
open and every five minutes while online, so the log stays short in
practice. No cap in this change; a phone that never syncs accumulates
a few hundred small rows per month of heavy listening. Accepted.

❓ **Q12 - The web client.** Out of scope. The web player's offline
story is the client buffer (ADR 0013). This change is the APK, plus
the one backend endpoint it needs.

## Settlements

1. One reachability holder drives the failover; effective local is
   manual-local OR offline. Playback never stops on a flip.
2. Interactive room calls get a 15 s overall timeout; the heartbeat
   leaves the shared executor; the loader fails fast while offline;
   "building" re-polls yield to the offline state.
3. The Offline mix (60 on-phone songs, weekly deterministic rotation,
   sync-priority) is the showcased offline playlist.
4. Offline listens live in a durable phone-side log and upload to
   `POST /api/replica/listens`; the room records them through the
   existing play-event path with client timestamps, deduplicated by
   per-listen UUID; the phone clears confirmed rows only.
5. `resume_buffer` keeps brief dropouts; failover converts pending
   advances into log rows. One offline listen path.
6. Camping keeps its offline playback; offline, its entry opens the
   saved mixes. Building a trip from the replica is a follow-up, not
   this change.
7. Glossary gains: Offline library, Replica, Listen, Listen log,
   Offline mix, Camping mode. ADR 0017 records the decision.

## Implementation map

Backend (Python, stdlib only):
- `backend/playback/play_events.py`: `record()` accepts an optional
  timestamp; a `reported_listens` receipt table and a batch method
  that records through the injected recorder's row shape.
- `backend/server.py`: `POST /api/replica/listens` behind
  `replica_allowed()`; key-to-record resolution reuses the replica
  manifest's key derivation; response counts.
- `backend/catalog/offline_replica.py`: expose the key map the
  manifest already builds.
- `tests/`: endpoint gate, batch recording with client timestamps,
  dedup on retry, unknown keys skipped, future timestamps clamped.

Android (Kotlin, `clients/android`):
- `RoomReachability.kt` (new): the holder from Q1; network callback
  plus call-outcome signals; listeners for mode flips.
- `RoomNetwork.kt`: overall call timeout on interactive calls.
- `Room.kt`: call outcomes reported to the holder from the wrappers
  every screen uses.
- `RoomActivity.kt`: heartbeat on its own executor; loader fails fast
  while offline; effective-local read points; offline states for the
  room-built surfaces; re-poll loops check the holder; offline home
  showcases the Offline mix; Camping entry branches while offline; a
  status line that says the phone is offline and playing locally.
- `PhoneLibrary.kt`: the `listens` table and its API; the Offline mix
  selection (deterministic weekly seed over on-phone songs); recent
  listens read from the log for the offline home.
- `RoomPlayback.kt`: local plays append to the listen log (start,
  seconds heard, completed or skipped); failover converts pending
  buffered advances into log rows.
- `ReplicaSync.kt`: upload pending listens early in sync; clear
  confirmed rows.
- `clients/android/README.md` and `docs/music-storage-and-playback.md`:
  the offline behavior, in the owner's words.

## Execution notes (2026-12-02, as built)

- The mix pick is per-song, not a shuffle of the whole list: each song
  is ranked by a hash of the week and its key, and the first sixty
  win. The on-phone mix is then exactly the week's mix filtered to
  what has arrived, and sync's priority pass targets the same sixty.
- Buffered-session conversion marks its first row `began = false`:
  that track started live and the room already holds its start, so
  the endpoint records only its terminal. Later tracks report full
  started/terminal pairs. Start times after the first are chained
  from the boundaries' heard seconds; they are honest approximations
  for songs the room never saw start.
- The loader's fail-fast exempts two flows by name (`offlineOk`): the
  presence heartbeat, which is how the room comes back, and pairing,
  which is how a new room is joined.
- A phone play that starts while a buffered session is still pending
  converts that session's advances into log rows first, so the two
  offline roads never both carry the same listen.
- The plain offline state covers every room-built screen, not only
  the ones Q7 named: a screen that cannot be built from the phone
  shows the same state rather than its own spinner.
- The endpoint answers with the settled listen ids in three lists
  (accepted, duplicates, unknown) rather than Q8's counts: the phone
  clears exactly the ids the room settled, and the counts are the
  lists' lengths. A listen converts the moment the holder flips to
  offline (a reachability listener in the playback service), with
  the command-time and destroy-time conversions as backstops.

## Verification

- Backend: full unittest suite and `py_compile` green; a real server
  boot answers `/` and the new endpoint's gate.
- Android: no SDK in the build sandbox, so the APK build is the
  owner's local step (his instruction). The change is written against
  the client's existing patterns and goes through the two-axis code
  review before the PR; the PR says plainly that the Android compile
  is owner-verified.
- The rendered UI gate covers the web client, which this change does
  not touch.
