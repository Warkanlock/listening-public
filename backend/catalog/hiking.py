"""Assemble a trip from ready recordings already in the room."""
import hashlib
import re
import time
import random
import secrets
from collections import defaultdict


COUNTS = (30, 60, 90)


def recording_binding(collection, record):
    return hashlib.sha256((collection + "\0" + record["key"]).encode()).hexdigest()


def saved_track(index, record, collection):
    return {"id": index, "title": record["title"], "artist": record["artist"], "album": record.get("album", ""),
            "duration": record["length"] or 0,
            "audio": f"/api/audio/{index}?recording={recording_binding(collection, record)}"}


def plan(catalog, count, collection):
    """Sample distinct recordings, with up to two genre mixes and a shuffle."""
    by_recording = {}
    for index in range(1, len(catalog.records) + 1):
        record = catalog.active_record_at(index)
        if record and catalog.status_of(index) == "verified":
            linked = record.get("linked_recording")
            identity = ("linked", linked) if linked is not None else ("key", record["key"])
            by_recording.setdefault(identity, (index, record))

    pool = list(by_recording.values())
    total = min(count, len(pool))
    genres = defaultdict(list)
    for entry in pool:
        genre = catalog.genre_canonical(entry[1])
        if genre:
            genres[genre].append(entry)

    eligible = [genre for genre, tracks in genres.items() if len(tracks) >= max(2, total // 3)]
    selected = random.sample(eligible, min(2, len(eligible)))
    mixes = []
    used = set()

    def add_mix(name, tracks):
        mixes.append({"name": name, "tracks": [
            saved_track(index, record, collection)
            for index, record in tracks
        ]})
        used.update(index for index, _ in tracks)

    mix_size = total // (len(selected) + 1 if selected else 2)
    for genre in selected:
        add_mix(genre, random.sample(genres[genre], min(mix_size, len(genres[genre]))))
    remaining = [entry for entry in pool if entry[0] not in used]
    shuffle = random.sample(remaining, total - len(used))
    if shuffle:
        if selected or len(shuffle) == 1:
            add_mix("Library shuffle", shuffle)
        else:
            split = len(shuffle) // 2
            add_mix("Library shuffle", shuffle[:split])
            add_mix("Second shuffle", shuffle[split:])
    return {"id": secrets.token_hex(16), "requested": count, "total": total, "mixes": mixes}

def reported_events(entries, catalog, collection, visible):
    """Resolve browser receipts against the recording originally downloaded."""
    if not isinstance(entries, list) or not 1 <= len(entries) <= 32:
        raise ValueError("Send between 1 and 32 playback receipts.")
    events, unknown = [], []
    bindings = None
    now = time.time()
    for entry in entries:
        if not isinstance(entry, dict):
            raise ValueError("Invalid playback receipt.")
        receipt, phase = entry.get("id"), entry.get("phase")
        binding, index = entry.get("recording"), entry.get("track")
        started, heard = entry.get("started"), entry.get("listened")
        if (not isinstance(receipt, str) or not re.fullmatch(r"[a-f0-9]{32}", receipt)
                or phase not in ("started", "skipped", "completed")
                or not isinstance(binding, str) or not re.fullmatch(r"[a-f0-9]{64}", binding)
                or type(index) is not int or not 0 < index <= 2**31
                or type(started) not in (float, int) or not 0 < started <= 10**11
                or type(heard) not in (float, int) or not 0 <= heard <= 7 * 86400):
            raise ValueError("Invalid playback receipt.")
        receipt = receipt + (":start" if phase == "started" else ":end")
        record = catalog.active_record_at(index)
        if not record or recording_binding(collection, record) != binding:
            if bindings is None:
                bindings = {recording_binding(collection, row): i for i, row in enumerate(catalog.records, 1)
                            if row.get("active", True)}
            index = bindings.get(binding)
        record = visible(index) if index else None
        if not record:
            unknown.append(receipt)
            continue
        duration = record.get("length") or heard
        events.append({"listen_id": receipt, "ts": min(started, now), "listened": min(heard, duration),
                       "began": phase == "started", "start_only": phase == "started",
                       "completed": phase == "completed", "ref": str(index), "track_index": index,
                       "record_key": record["key"], "request_id": None})
    return events, unknown
