"""Song radio: pick catalog songs similar to one seed song.

The selection is deliberately simple and local: the seed's canonical
genre first, then the seed's own artist, then the rest of the catalog.
Playable songs float to the front of each tier so a fresh radio plays
well immediately, while the unplayable ones ride along for the
playlist's Find copies action. No external similarity service is
consulted; the room's own genre map is the whole signal.
"""

import random

from system.normalize import first_artist

RADIO_SIZE = 50
ARTIST_CAP = 3


def _artist_key(record):
    return first_artist(record.get("artist", "") or "").strip().casefold()


def select_radio_tracks(records, seed, genre_of, playable, rng=None):
    """Return [seed, ...picks] with at most RADIO_SIZE tracks.

    genre_of(record) returns the record's canonical genre ("" when
    unknown) and playable(record) whether it has a verified copy.
    rng is injectable so tests can pin the shuffle.
    """
    rng = rng if rng is not None else random.Random()
    seed_genre = genre_of(seed) or ""
    seed_artist = _artist_key(seed)
    others = [record for record in records
              if record.get("active", True) and record["index"] != seed["index"]]
    tiers = (
        [record for record in others if seed_genre and (genre_of(record) or "") == seed_genre],
        [record for record in others if seed_artist and _artist_key(record) == seed_artist],
        list(others),
    )
    picked, seen = [], {seed["index"]}
    counts = {seed_artist: 1} if seed_artist else {}
    for tier in tiers:
        tier = [record for record in tier if record["index"] not in seen]
        rng.shuffle(tier)
        # Stable sort: playable first, the shuffle's order kept within
        # each half, so every start still sounds different.
        tier.sort(key=lambda record: not playable(record))
        for record in tier:
            if len(picked) + 1 >= RADIO_SIZE:
                break
            key = _artist_key(record)
            if key and counts.get(key, 0) >= ARTIST_CAP:
                continue
            picked.append(record)
            seen.add(record["index"])
            if key:
                counts[key] = counts.get(key, 0) + 1
        if len(picked) + 1 >= RADIO_SIZE:
            break
    return [seed, *picked]
