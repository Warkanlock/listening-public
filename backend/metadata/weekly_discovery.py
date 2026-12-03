"""A room's weekly queue of recordings reached through its listening history."""

from collections import defaultdict
from datetime import date, timedelta
import hashlib
from itertools import zip_longest
import json
import sqlite3
import threading
import time

from downloads.requests_store import ACTIVE_STATUSES, weekly_request_origin, weekly_request_songs
from metadata.artist_connections import ConnectionsBusy, artist_ids, clean, credit_key, items, valid_id
from metadata.discovery_trail import LibraryRecordings, recording
from system.normalize import song_key


PATH = "/api/discover/weekly"
DEFAULT_MIX = "favorites"
MIXES = {
    DEFAULT_MIX: ("On repeat", "Discover songs through artists you play often."),
    "recent": ("Recent listens", "Follow connections from artists you’ve played lately."),
    "wildcard": ("Library wildcard", "Explore a different corner of your music library each week."),
}
MAX_DEPTH = 3
ARTISTS_PER_LEVEL = 4
MAX_TRACKS = 24
SONGS_PER_ARTIST = 3
LOOKUP_ERRORS = (ConnectionsBusy, OSError, ValueError, sqlite3.Error)


def download_progress(tracks):
    attempts = {}
    for track in tracks:
        request = track.get("request")
        if request and (not track.get("in_library") or request.get("audio") or request["status"] == "missing"):
            attempts[request["id"]] = request
    total = len(attempts)
    downloaded, pending, attention = 0, 0, []
    for identity, request in attempts.items():
        if request["status"] == "downloaded" and request.get("audio"):
            downloaded += 1
        elif request["status"] in ("queued", "searching", "waiting_space"):
            pending += 1
        elif request["status"] != "unavailable":
            attention.append(identity)
    return {"total": total, "downloaded": downloaded, "pending": pending,
            "needs_attention": len(attention), "attention_ids": attention,
            "percent": downloaded * 100 // total if total else 0}


def with_requests(tracks, store, known, audio_available):
    return [{**track, "remove_key": removal_key(track, ids)}
            for track, ids in track_groups(tracks, store, known, audio_available)]


def track_groups(tracks, store, known, audio_available):
    """Resolve cached picks against today's request and library state, once per song."""
    picks = [(track["artist"], track["title"], track["id"]) for track in tracks]
    songs_by_recording = {identity: song_key(artist, title) for artist, title, identity in picks}
    exact = store.for_picks([*picks, *(key[:2] for key in picks)], include_audio_path=True)
    aliases = defaultdict(list)
    for row in store.weekly_requests():
        for song in weekly_request_songs(row, songs_by_recording):
            aliases[song].append(row)
    checked = {}
    songs = {}

    def group(groups, key, rank, track, ids):
        previous = groups.get(key)
        if previous:
            ids = previous[2] | ids
            if previous[0] >= rank:
                rank, track = previous[:2]
        groups[key] = rank, track, ids

    def playable(row):
        if row["status"] != "downloaded" or not row["audio_path"]:
            return False
        if row["id"] not in checked:
            checked[row["id"]] = audio_available(row["audio_path"])
        return checked[row["id"]]

    for track, key in zip(tracks, picks):
        direct = exact.get(key) or exact.get(key[:2])
        song = songs_by_recording[track["id"]]
        matches = [row for row in aliases[song] if row["status"] != "downloaded" or playable(row)]
        candidates = [row for row in (direct, *matches) if row]
        chosen = next((row for row in candidates if weekly_request_origin(row, songs_by_recording) == song), None)
        if chosen:
            row = chosen
        else:
            row = next((row for row in candidates if playable(row)), None)
            row = row or next((row for row in candidates if row["status"] in ACTIVE_STATUSES
                               or row["request_state"] in ("choose_copy", "copy_unavailable")), None)
            row = row or next(iter(candidates), None)
        ready = bool(row and playable(row))
        missing = bool(row and row["status"] == "downloaded" and not ready)
        request = None
        if row:
            request = {field: row[field] for field in (
                "id", "status", "request_state", "format_revision", "requested_format",
                "title", "artist", "musicbrainz_id", "version")}
            request.update({field: row[field] for field in ("phase", "retry_at") if row[field]})
            if row.get("download_percent") is not None:
                request["download_percent"] = row["download_percent"]
            if row.get("copy_review"):
                request["copy_review"] = True
            if ready:
                request["audio"] = f"/api/audio/custom/{row['id']}"
            elif missing:
                request.update(status="missing", request_state="copy_missing")
        in_library = ready or (not chosen and known.contains_song(track))
        rank = not missing, bool(chosen), ready, in_library, bool(direct and row is direct), bool(request)
        group(songs, song, rank, {**track, "request": request, "in_library": in_library}, {track["id"]})
    result = {}
    for rank, track, ids in songs.values():
        request = track["request"]
        key = ("request", request["id"]) if request else ("pick", track["id"])
        group(result, key, rank, track, ids)
    return [(track, ids) for _, track, ids in result.values()]


def removal_key(track, ids):
    visible = track["request"] or track
    recording = visible["musicbrainz_id"] or song_key(visible["artist"], visible["title"])
    return hashlib.sha256(json.dumps([sorted(ids), recording]).encode()).hexdigest()


def listening_ranks(catalog, events, downloaded):
    history = events.history()
    signals = defaultdict(list)
    seen = set()
    for record in catalog.records:
        artist = clean(record.get("artist"))
        identity = record.get("linked_recording") or record["key"]
        if not artist or identity in seen or not record.get("active", True):
            continue
        seen.add(identity)
        signals[artist].extend(history[key] for key in catalog.recording_keys(record) if key in history)
    requests = {f"custom-{row['id']}": row for row in downloaded if row["track_index"] is None}
    for event in events.recent_started(250):
        row = requests.get(event["ref"])
        if row and (artist := clean(row.get("artist"))):
            signals[artist].append((event["ts"], 0))

    ranked = {}
    for artist, plays in signals.items():
        if not plays:
            continue
        key = credit_key(artist)
        stamp = max((at or 0 for at, _ in plays), default=0)
        completed = sum(count for _, count in plays)
        if key not in ranked or (stamp, completed) > ranked[key][:2]:
            ranked[key] = (stamp, completed, artist)
    return ranked.values()


def favorite_roots(ranked, week, limit=ARTISTS_PER_LEVEL):
    ordered = sorted(ranked, key=lambda row: (-row[1], -row[0], credit_key(row[2])))
    favorites, rotation = ordered[:2], ordered[2:]
    if rotation:
        offset = (date.fromisoformat(week).toordinal() // 7) % len(rotation)
        rotation = rotation[offset:] + rotation[:offset]
    return [row[2] for row in (*favorites, *rotation)][:limit]


def listened_artists(catalog, events, downloaded, *, week):
    return favorite_roots(listening_ranks(catalog, events, downloaded), week)


class WeeklyDiscovery:
    def __init__(self, metadata, connections, *, today=date.today, now=time.time):
        self.metadata = metadata
        self.connections = connections
        self._today = today
        self._now = now
        self._lock = threading.Lock()
        self._building = set()
        self._retry = {}

    def week(self):
        today = self._today()
        return (today - timedelta(days=today.weekday())).isoformat()

    @staticmethod
    def _key(room, week, mix=DEFAULT_MIX):
        scope = hashlib.sha256(room.encode()).hexdigest()
        base = f"weekly-discovery:v1:{scope}:{week}"
        return base if mix == DEFAULT_MIX else f"{base}:{mix}"

    def saved(self, cache, room, week, mix=DEFAULT_MIX):
        row = cache.cache_get(self._key(room, week, mix))
        return json.loads(row["body"]) if row else None

    def removed(self, cache, room, week, mix=DEFAULT_MIX):
        row = cache.cache_get(self._key(room, week, mix) + ":removed")
        return set(json.loads(row["body"])) if row else set()

    def save_removals(self, cache, room, week, ids, mix=DEFAULT_MIX):
        cache.cache_put(self._key(room, week, mix) + ":removed", json.dumps(sorted(ids)), self._now())

    def status(self, cache, requests, room, catalog, events, mix=DEFAULT_MIX, *, warm=False):
        week = self.week()
        scope = (room, week)
        with self._lock:
            editions = {name: self.saved(cache, room, week, name) for name in MIXES}
            now = self._now()
            self._retry = {key: stored for key, stored in self._retry.items() if stored[0] > now}
            pending = [name for name, tracks in editions.items()
                       if tracks is None and (warm or name == mix) and (*scope, name) not in self._retry]
            if pending and scope not in self._building:
                self._building.add(scope)
                threading.Thread(target=self._build, args=(cache, requests, scope, catalog, events, editions, pending),
                                 name="weekly-discovery", daemon=True).start()
            tracks = editions[mix]
            state = "ready" if tracks is not None else self._retry.get((*scope, mix), (0, "building"))[1]
        return {"week": week, "state": state, "tracks": tracks or [], "mix": mix,
                "discoveries": [{"id": name, "title": title, "description": description}
                                for name, (title, description) in MIXES.items()]}

    def _build(self, cache, requests, scope, catalog, events, editions, pending):
        room, week = scope
        used = [track for tracks in editions.values() for track in tracks or ()]
        try:
            downloaded = requests.downloaded_audio(custom_only=True)
            records = [*catalog.records, *downloaded]
            ranked = listening_ranks(catalog, events, downloaded)
            recent = [row[2] for row in sorted(ranked, key=lambda row: (-row[0], credit_key(row[2])))]
            favorites = favorite_roots(ranked, week, 2 * ARTISTS_PER_LEVEL)
            artists = {credit_key(name): name for row in records
                       if row.get("active", True) and (name := clean(row.get("artist")))}
            heard = {credit_key(name) for name in recent}
            wildcard = sorted(artists, key=lambda key: (key in heard, hashlib.sha256((week + key).encode()).digest()))
            pools = {DEFAULT_MIX: favorites, "recent": recent, "wildcard": [artists[key] for key in wildcard]}
            for mix in pending:
                # Prefer a new starting artist, retaining sparse rooms' available roots.
                visited = {credit_key(name) for track in used for name in track.get("trail", ())}
                seeds = sorted(pools[mix], key=lambda name: credit_key(name) in visited)[:2 * ARTISTS_PER_LEVEL]
                state = "waiting"
                if seeds:
                    try:
                        salt = week if mix == DEFAULT_MIX else f"{week}:{mix}"
                        known = LibraryRecordings([*records, *used])
                        tracks = self.generate(seeds[:ARTISTS_PER_LEVEL], known, salt)
                        if not tracks and seeds[ARTISTS_PER_LEVEL:]:
                            tracks = self.generate(seeds[ARTISTS_PER_LEVEL:], known, salt)
                        cache.cache_put(self._key(room, week, mix), json.dumps(tracks, ensure_ascii=False), self._now())
                        used.extend(tracks)
                        continue
                    except LOOKUP_ERRORS:
                        state = "unavailable"
                self._defer(scope, mix, state)
        except LOOKUP_ERRORS:
            for mix in pending:
                self._defer(scope, mix, "unavailable")
        finally:
            with self._lock:
                self._building.discard(scope)

    def _defer(self, scope, mix, state):
        with self._lock:
            self._retry[(*scope, mix)] = (self._now() + (10 if state == "waiting" else 60), state)

    def _related(self, identity, *, similar_first):
        graph, radio, failed = {}, {}, False
        try:
            graph = self.connections.lookup("artist", identity)
        except LOOKUP_ERRORS:
            failed = True
        try:
            radio = self.metadata.cached("trail:radio:" + identity, 7 * 86400,
                                         lambda: self.metadata.listenbrainz_radio(identity))
        except LOOKUP_ERRORS:
            failed = True
        links = [(edge["node"]["id"], edge["node"]["title"])
                 for edge in graph.get("edges", ()) if edge["node"]["kind"] == "artist"]
        if isinstance(radio, dict):
            similar = [(row.get("similar_artist_mbid"), clean(row.get("similar_artist_name")))
                       for group in radio.values() for row in items(group)]
            sources = (similar, links) if similar_first else (links, similar)
            links = [link for pair in zip_longest(*sources) for link in pair if link]
        return list(dict.fromkeys((other, name) for other, name in links
                                  if valid_id(other) and other != identity and name)), failed

    def _recordings(self, identity):
        page = self.metadata.cached("weekly-discovery:recordings:" + identity, 7 * 86400,
                                    lambda: self.metadata.musicbrainz("recording", {
                                        "artist": identity, "inc": "artist-credits",
                                        "limit": 35, "fmt": "json",
                                    }))
        if not isinstance(page, dict):
            raise ValueError("Unexpected artist recording results")
        return [track for item in items(page.get("recordings")) if identity in artist_ids(item)
                and (track := recording(item)) and 0 < track["duration"] <= 86400]

    def generate(self, seeds, known, week):
        """Breadth-first traversal with a separate budget at each graph depth."""
        frontier, seen_ids, songs, failed = [], set(), [], False
        for seed in seeds:
            try:
                root = self.connections.artist_match(seed)
            except LOOKUP_ERRORS:
                failed = True
                continue
            if root and root["id"] not in seen_ids:
                seen_ids.add(root["id"])
                frontier.append((root["id"], [root["title"]]))
        seen_tracks, seen_titles = set(), set()
        for depth in range(MAX_DEPTH + 1):
            expansions = []
            for index, (identity, trail) in enumerate(frontier):
                try:
                    tracks = self._recordings(identity)
                except LOOKUP_ERRORS:
                    tracks, failed = [], True
                tracks.sort(key=lambda item: hashlib.sha256((week + item["musicbrainz_id"]).encode()).digest())
                count = 0
                for track in tracks:
                    track_id = track["musicbrainz_id"]
                    title = song_key(track["artist"], track["title"])
                    if track_id in seen_tracks or title in seen_titles or known.contains_song(track):
                        continue
                    seen_tracks.add(track_id)
                    seen_titles.add(title)
                    songs.append({**track, "id": track_id, "artist_id": identity, "depth": depth,
                                  "trail": trail, "seconds": track["duration"]})
                    count += 1
                    if count == SONGS_PER_ARTIST:
                        break
                if depth < MAX_DEPTH:
                    links, error = self._related(identity, similar_first=(depth + index) % 2 == 1)
                    failed = failed or error
                    expansions.append([(other, [*trail, name]) for other, name in links if other not in seen_ids])
            following = []
            # Draw a neighbor from each root before giving any root a second slot.
            for batch in zip_longest(*expansions):
                for link in batch:
                    if link and link[0] not in seen_ids:
                        seen_ids.add(link[0])
                        following.append(link)
                    if len(following) == ARTISTS_PER_LEVEL:
                        break
                if len(following) == ARTISTS_PER_LEVEL:
                    break
            frontier = following
            if not frontier:
                break
        if not songs and failed:
            raise OSError("The music catalog is temporarily unavailable")
        # Interleave depths so the weekly cap cannot silently discard distant picks.
        by_depth = []
        for depth in range(MAX_DEPTH + 1):
            artists = defaultdict(list)
            for song in songs:
                if song["depth"] == depth:
                    artists[song["artist_id"]].append(song)
            by_depth.append([track for batch in zip_longest(*artists.values()) for track in batch if track])
        return [group[index] for index in range(max(map(len, by_depth)))
                for group in by_depth if index < len(group)][:MAX_TRACKS]
