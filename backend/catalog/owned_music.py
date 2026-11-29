"""Import locally downloaded albums and project their verified tracks into Owned music."""

import json
import lzma
from pathlib import Path, PurePosixPath
import shutil
import stat
import struct
import tempfile
import zipfile
import zlib

from catalog.audio_store import MediaStore
from library.library_protocol import track_key
from library import playlist_links
from library.local_sources import mirror_key
from library.music_intake import OWNED_PLAYLIST_KEY, owned_list_path, verified_tags
from system.formats import AUDIO_FORMATS


OWNER = "owned"
BATCH_TYPE = "application/vnd.listening.audio-batch"
MAX_AUDIO = 1 << 30
MAX_TRACK = 512 << 20
MAX_FILES = 500
MAX_MANIFEST = 16 << 10
MAX_BODY = MAX_AUDIO + MAX_MANIFEST


class InsufficientStorage(ValueError):
    pass


def require_space(folder, size):
    if shutil.disk_usage(folder).free < size:
        raise InsufficientStorage("The room needs more free space to import these files.")


def copy_bytes(source, destination, size):
    remaining = size
    while remaining:
        block = source.read(min(1 << 20, remaining))
        if not block:
            raise ValueError("The file transfer was interrupted. Try again.")
        destination.write(block)
        remaining -= len(block)


def folder_entries(source, size):
    header = source.readline(min(size + 1, MAX_MANIFEST + 1))
    if not header.endswith(b"\n") or len(header) > MAX_MANIFEST:
        raise ValueError("Could not read the selected folder.")
    try:
        entries = json.loads(header)
    except (ValueError, RecursionError) as error:
        raise ValueError("Could not read the selected folder.") from error
    if not isinstance(entries, list) or not 1 <= len(entries) <= MAX_FILES:
        raise ValueError("Choose a folder with up to 500 audio files.")
    for entry in entries:
        if (not isinstance(entry, list) or len(entry) != 2 or not isinstance(entry[0], str)
                or entry[0] not in AUDIO_FORMATS or type(entry[1]) is not int or not 0 < entry[1] <= MAX_TRACK):
            raise ValueError("The folder contains an unsupported or oversized audio file.")
    total = sum(length for _, length in entries)
    if total != size - len(header) or total > MAX_AUDIO:
        raise ValueError("The selected audio does not match the transfer size or exceeds 1 GiB.")
    return entries


def check_zip_index(file, size):
    # Bound the central directory before ZipFile reads it into memory. Album
    # batches fit ordinary ZIP size limits and do not need split or ZIP64 indexes.
    end_format = "<4s4H2LH"
    end_size = struct.calcsize(end_format)
    locator_size = 20
    file.seek(max(0, size - 65535 - end_size - locator_size))
    tail = file.read()
    offset = tail.rfind(b"PK\x05\x06")
    if offset < 0 or len(tail) - offset < end_size:
        raise ValueError("Choose a complete Bandcamp ZIP.")
    _, disk, first_disk, disk_count, count, index_size, index_start, comment = struct.unpack_from(
        end_format, tail, offset)
    zip64 = offset >= locator_size and tail[offset - locator_size:offset - locator_size + 4] == b"PK\x06\x07"
    if (zip64 or disk or first_disk or disk_count != count or count > 2048 or index_size > (2 << 20)
            or index_start + index_size > size - len(tail) + offset or len(tail) - offset != end_size + comment):
        raise ValueError("Choose a single album ZIP with a supported archive index.")


def zip_entries(archive):
    entries = []
    for info in archive.infolist():
        path = PurePosixPath(info.filename)
        suffix = path.suffix.lower()
        mode = stat.S_IFMT(info.external_attr >> 16)
        if (info.is_dir() or path.is_absolute() or "\\" in info.filename
                or mode not in {0, stat.S_IFREG} or suffix not in AUDIO_FORMATS
                or any(part.startswith(".") or part == "__MACOSX" for part in path.parts)):
            continue
        if not 0 < info.file_size <= MAX_TRACK or info.flag_bits & 1:
            raise ValueError("The ZIP contains an encrypted, empty, or oversized audio file.")
        entries.append((info, suffix, info.file_size))
    if len(entries) > MAX_FILES or sum(size for _, _, size in entries) > MAX_AUDIO:
        raise ValueError("Import up to 500 tracks and 1 GiB of audio at a time.")
    return entries


def commit_tracks(store, entries):
    known = store.original_keys(OWNER)
    counts = {"added": 0, "duplicates": 0, "skipped": 0}
    for source, suffix, size in entries:
        # SQLite may write both the database and its journal while the
        # decoded track and the store's encoding scratch file are open.
        require_space(store.path.parent, size * 4)
        with tempfile.NamedTemporaryFile(dir=store.path.parent, suffix=suffix) as staged:
            copy_bytes(source, staged, size)
            staged.flush()
            facts, reason = verified_tags(Path(staged.name), require_stream_bitrate=True)
            if reason:
                counts["skipped"] += 1
                continue
            key = track_key(facts)
            if key in known:
                counts["duplicates"] += 1
                continue
            store.put_file(staged.name, facts, owners=((OWNER, key),))
            known.add(key)
            counts["added"] += 1
    return counts


def import_purchase(stream, size, content_type, store: MediaStore):
    if content_type == BATCH_TYPE:
        return commit_tracks(store, ((stream, suffix, length) for suffix, length in folder_entries(stream, size)))
    if content_type != "application/zip" or size > MAX_AUDIO:
        raise ValueError("Choose a ZIP up to 1 GiB or an extracted album folder.")
    require_space(store.path.parent, size)
    with tempfile.TemporaryFile(dir=store.path.parent) as packed:
        copy_bytes(stream, packed, size)
        check_zip_index(packed, size)
        try:
            with zipfile.ZipFile(packed) as archive:
                entries = zip_entries(archive)
                if not entries:
                    raise ValueError("No supported audio found. Download FLAC, MP3 320, AAC, or ALAC from Bandcamp.")

                def tracks():
                    for member, suffix, length in entries:
                        with archive.open(member) as audio:
                            yield audio, suffix, length

                return commit_tracks(store, tracks())
        except (zipfile.BadZipFile, NotImplementedError, RuntimeError, EOFError, lzma.LZMAError, zlib.error) as error:
            raise ValueError("The ZIP could not be read. Download it again or choose its extracted folder.") from error


def playlist_key(playlists, config, lists):
    previous = mirror_key(owned_list_path(config), lists)
    return previous if previous in playlists else OWNED_PLAYLIST_KEY


def add_to_catalog(records, by_key, playlists, list_names, store, *, playlist, database):
    if store is None:
        return
    imports = store.imported_originals(OWNER)
    if not imports:
        return
    if playlist != OWNED_PLAYLIST_KEY and any(
            playlist in sources for sources in playlist_links.grouped_sources(database).values()):
        # Keep purchases in Owned music even if its old folder was linked
        # into another playlist. That group retains its original sources.
        playlists[OWNED_PLAYLIST_KEY] = list(playlists[playlist])
        playlist = OWNED_PLAYLIST_KEY
    entries = playlists.setdefault(playlist, [])
    seen = set(entries)
    list_names.setdefault(playlist, "Owned music")
    for key, facts in imports:
        if key not in by_key:
            index = len(records) + 1
            by_key[key] = index
            records.append({"index": index, "key": key, "uri": "", "active": True,
                            "title": facts["title"], "artist": facts["artist"], "album": facts.get("album", ""),
                            "length": facts["duration"], "isrc": "", "first_playlist": "Owned music"})
        index = by_key[key]
        records[index - 1]["active"] = True
        if index not in seen:
            entries.append(index)
            seen.add(index)
