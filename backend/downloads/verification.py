"""The one definition of a verified copy.

Every place that decides whether a file counts as the song it claims to
be calls judge() here: the library scan, the download and request
pipelines, the ISRC sharing pass, and the coverage report. The
thresholds live here and nowhere else: at least 192 kbps, duration
within 5.5 seconds of the expected length when the length is known, and
a title tag that matches. Generic placeholder tags ("Track 01" and its
translations) and empty tags are accepted, because real libraries carry
them, but judge() records that acceptance as the coverage reason
"title tag generic" so it stays visible (A2 C-06).

New downloads also verify that the encoding matches the advertised file type.
probe() captures descriptive fields that never feed the base judge():
the audio stream's codec, sample rate, and bit depth, and the file's
ReplayGain and R128 gain/peak tags (plan 042 stage 6). The player's
quality readout and volume normalization consume them; the verdict
vocabulary above is unchanged.
"""

import json
import re
import subprocess
import unicodedata
from dataclasses import dataclass
from difflib import SequenceMatcher

from system.formats import REQUEST_AUDIO_FORMATS, REQUEST_FORMAT_NAMES
from system.normalize import first_artist, normalize_title, simplify_title, song_key

MIN_BITRATE = 192_000
DURATION_TOLERANCE = 5.5
TITLE_SIMILARITY = 0.55
# ffprobe runs on files that come from untrusted peers; a hung probe
# must not stall the pipeline (A2 C-04).
PROBE_TIMEOUT = 30
FULL_DECODE_TIMEOUT = 45

# The probe cache's media shape version, owned here because probe()
# defines the shape: runner.cached_probe re-probes entries written
# under an older version once, so new fields are never missed.
# Version 7 includes recording identifiers and version tags.
# Version 6 records the container and reads case-insensitive title
# tags on both the container and the audio stream.
# Version 5 added the descriptive quality and gain fields (plan 042
# stage 6); version 4 was plan 030's artist and album tags, version 3
# plan 029's genre tag.
PROBE_CACHE_VERSION = 7

_GAIN_TAGS = ("replaygain_track_gain", "replaygain_album_gain",
              "replaygain_track_peak", "replaygain_album_peak",
              "r128_track_gain")
_NUMBER = re.compile(r"[+-]?\d+(?:\.\d+)?")


def _tag_value(tags, name):
    """The raw value of a tag, looked up case-insensitively.

    ffprobe preserves the case a file's tags were written with
    (Vorbis comments conventionally shout the ReplayGain names),
    so descriptive lookups fold case on both sides.
    """
    for key, value in tags.items():
        if key.lower() == name:
            return value
    return None


def _tag_number(tags, name):
    """A float from a tag value like "-7.89 dB" or "0.987654", or None."""
    raw = _tag_value(tags, name)
    if raw is None:
        return None
    match = _NUMBER.match(str(raw).strip())
    if not match:
        return None
    try:
        return float(match.group(0))
    except ValueError:
        return None


def _r128_gain(tags):
    """The R128 track gain in dB, or None.

    The R128 tags are written as Q7.8 fixed-point integers (the
    gain in dB times 256) by the tools that write them, so an
    integer value reads as fixed point; a value written with a
    decimal point is already in dB.
    """
    raw = _tag_value(tags, "r128_track_gain")
    if raw is None:
        return None
    text = str(raw).strip()
    try:
        if re.fullmatch(r"[+-]?\d+", text):
            return int(text) / 256
        return float(text)
    except ValueError:
        return None

REASON_UNREADABLE = "unreadable audio"
REASON_TITLE_GENERIC = "title tag generic"

_GENERIC_TAG = re.compile(r"(?:track|traccia|pista|audio)\s*\d+")


@dataclass
class Verdict:
    ok: bool
    reason: str = ""


def decode_audio(path, *, probed_duration, expected_duration, timeout=FULL_DECODE_TIMEOUT):
    """Read every frame of a verified local candidate without writing an output file."""
    # Build the output timeline from decoded samples. A truncated stream can
    # reach EOF without a decoder error and still advertise its original duration.
    result = subprocess.run(["ffmpeg", "-nostdin", "-v", "error", "-xerror", "-progress", "pipe:1",
                             "-protocol_whitelist", "file", "-format_whitelist", "flac,mov,mp3", "-threads", "1",
                             "-i", str(path), "-map", "0:a:0", "-af", "asetpts=N/SR/TB", "-f", "null", "-"],
                            stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True,
                            timeout=timeout, check=True)
    progress = dict(line.split("=", 1) for line in result.stdout.splitlines() if "=" in line)
    duration = int(progress.get("out_time_us", "0")) / 1_000_000
    if progress.get("progress") != "end" or duration <= 0 or any(
            value and abs(duration - float(value)) > DURATION_TOLERANCE
            for value in (probed_duration, expected_duration)):
        raise ValueError("Decoded audio did not reach the expected duration.")


def probe(path, *, local_audio_only=False, timeout=None):
    tag_entries = ",".join(("title", "artist", "album", "genre", "musicbrainz_trackid", "MusicBrainz Track Id", "version", "subtitle") + _GAIN_TAGS)
    try:
        restrictions = ["-protocol_whitelist", "file", "-format_whitelist", "mp3,flac,mov,aac"] if local_audio_only else []
        result = subprocess.run(["ffprobe", "-v", "error", *restrictions, "-show_entries",
                                 f"format=format_name,duration,bit_rate:format_tags={tag_entries}:"
                                 "stream=codec_type,codec_name,sample_rate,"
                                 "bits_per_raw_sample,bits_per_sample,bit_rate:"
                                 f"stream_tags={tag_entries}",
                                 "-of", "json", str(path)], capture_output=True, text=True,
                                timeout=PROBE_TIMEOUT if timeout is None else timeout)
    except (OSError, subprocess.TimeoutExpired):
        return None
    if result.returncode:
        return None
    try:
        info = json.loads(result.stdout)
        audio = next((s for s in info.get("streams", [])
                      if s.get("codec_type") == "audio"), None)
        if audio is None:
            return None
        duration = float(info.get("format", {}).get("duration", 0))
        bitrate = int(info.get("format", {}).get("bit_rate", 0) or 0)
        try:
            stream_bitrate = int(audio.get("bit_rate") or 0)
        except (ValueError, TypeError):
            stream_bitrate = 0
        if not bitrate and duration:
            bitrate = round(path.stat().st_size * 8 / duration)
        tags = info.get("format", {}).get("tags", {})
        if not tags:
            tags = next((stream.get("tags", {}) for stream in info.get("streams", [])
                         if stream.get("tags")), {})
        # Vorbis comment names are case-insensitive. Look for the actual
        # recording title even when the container carries only other tags.
        title = (_tag_value(info.get("format", {}).get("tags", {}), "title")
                 or _tag_value(audio.get("tags", {}), "title") or "")
        # The descriptive fields also read supplemental stream metadata.
        descriptive = [info.get("format", {}).get("tags", {}),
                       audio.get("tags", {})]
        descriptive += [s.get("tags", {}) for s in info.get("streams", [])]

        def gain(name):
            for source in descriptive:
                value = _tag_number(source, name)
                if value is not None:
                    return value
            return None

        r128 = None
        for source in descriptive:
            r128 = _r128_gain(source)
            if r128 is not None:
                break
        bit_depth = int(audio.get("bits_per_raw_sample") or
                        audio.get("bits_per_sample") or 0) or None
        identity_tags = {}
        for source in reversed(descriptive):
            for name in ("musicbrainz_trackid", "musicbrainz track id", "version", "subtitle"):
                if value := _tag_value(source, name):
                    identity_tags["musicbrainz_trackid" if name == "musicbrainz track id" else name] = value
        return {**identity_tags, "duration": duration, "bitrate": bitrate, "stream_bitrate": stream_bitrate, "title": title,
                "artist": _tag_value(tags, "artist") or _tag_value(audio.get("tags", {}), "artist") or "",
                "album": _tag_value(tags, "album") or _tag_value(audio.get("tags", {}), "album") or "",
                "genre": tags.get("genre", tags.get("Genre", "")),
                "codec": audio.get("codec_name", ""),
                "container": info.get("format", {}).get("format_name", ""),
                "sample_rate": int(audio.get("sample_rate") or 0),
                "bit_depth": bit_depth,
                "track_gain": gain("replaygain_track_gain"),
                "album_gain": gain("replaygain_album_gain"),
                "track_peak": gain("replaygain_track_peak"),
                "album_peak": gain("replaygain_album_peak"),
                "r128_track_gain": r128}
    except (ValueError, KeyError, TypeError):
        return None


def title_is_generic(actual):
    downloaded = recording_words(actual or "")
    return not downloaded or re.fullmatch(_GENERIC_TAG, downloaded) is not None


def _title_matches(expected, actual):
    """The raw title comparison: no generic-tag pass, no simplification."""
    target = normalize_title(expected)
    downloaded = normalize_title(actual)
    if not target or not downloaded:
        target = recording_words(expected or "")
        downloaded = recording_words(actual or "")
    if not target:
        return False
    return target in downloaded or SequenceMatcher(None, target, downloaded).ratio() >= TITLE_SIMILARITY


def title_matches(expected, actual):
    if title_is_generic(actual):
        return True
    if _title_matches(expected, actual):
        return True
    # A file's tag almost never carries the catalog title's trailing
    # version descriptors (ADR 0019): "Starter" is the right tag for
    # "Starter - Remastered in 192 KHz". The simplified title is held to
    # this same match test; the bitrate, duration and format legs of
    # the judge are untouched.
    if not expected:
        return False
    simplified = simplify_title(expected)
    return simplified != expected and _title_matches(simplified, actual)


def judge(expected_title, expected_length, media):
    """Judge one probed file against the recording it claims to be.

    The reason strings are the coverage vocabulary the report writes:
    "unreadable audio", "low bitrate <bps>", "duration differs by <s>s",
    "title tag differs: <tag>", and, for an accepted copy whose tag is
    generic or empty, "title tag generic".
    """
    if media is None:
        return Verdict(False, REASON_UNREADABLE)
    if media["bitrate"] < MIN_BITRATE:
        return Verdict(False, f"low bitrate {media['bitrate']}")
    if expected_length and abs(media["duration"] - float(expected_length)) > DURATION_TOLERANCE:
        return Verdict(False, f"duration differs by {media['duration'] - float(expected_length):.1f}s")
    if not title_matches(expected_title, media["title"]):
        return Verdict(False, f"title tag differs: {media['title']}")
    if title_is_generic(media["title"]):
        return Verdict(True, REASON_TITLE_GENERIC)
    return Verdict(True, "")


def request_identity(row):
    if row.get("musicbrainz_id"):
        return {"recording_id": row["musicbrainz_id"], "version": row.get("version", ""),
                "expected_artist": row["artist"], "performance": row.get("performance", ""),
                "require_identity": bool(row.get("replace_copy"))}
    return {"expected_artist": row.get("artist", ""), "require_identity": bool(row.get("replace_copy"))}


def judge_claim(title, length, facts, suffix, request=None):
    if request and request.get("musicbrainz_id"):
        return judge_download(title, length, facts, suffix, request["requested_format"] or "any_lossless",
                              **request_identity(request))
    return judge(title, length, facts)


def recording_words(value):
    text = unicodedata.normalize("NFC", value).casefold()
    return " ".join("".join(char if char.isalnum() or unicodedata.category(char).startswith("M")
                            else " " for char in text).split())


_FEATURE_CREDIT = re.compile(r"\b(?:feat(?:uring)?|ft)\.?\s+", re.IGNORECASE)
_FEATURE_SUFFIX = re.compile(r"\s*[\[(]((?:feat(?:uring)?|ft)\.?\s+[^\])]+)[\])]\s*$", re.IGNORECASE)


def _recording_title_words(value):
    leading = re.sub(r"^\s*(?:\+\s*|pi[uù]\s+)", "più ", value, flags=re.IGNORECASE)
    return recording_words(leading)


def _title_without_feature(value, guest):
    featured = _FEATURE_SUFFIX.search(value)
    if featured and recording_words(_FEATURE_CREDIT.sub("", featured[1], count=1)) == recording_words(guest):
        return value[:featured.start()]
    return value


def recording_mismatch(media, title, artist, length, recording_id, version, performance):
    tagged = (media.get("musicbrainz_trackid") or "").lower()
    if tagged and recording_id != tagged:
        return "Audio identifies another recording"
    title_tag = media["title"]
    artist_tag = media.get("artist") or ""
    primary, *guests = _FEATURE_CREDIT.split(artist, maxsplit=1)
    if guests:
        without_feature = _title_without_feature(title_tag, guests[0])
        if without_feature != title_tag and recording_words(artist_tag) == recording_words(primary):
            artist_tag += " feat " + guests[0]
        title_tag = without_feature
        title = _title_without_feature(title, guests[0])
    actual_title = _recording_title_words(title_tag)
    expected = _recording_title_words(title)
    if not actual_title or re.fullmatch(_GENERIC_TAG, actual_title) or not length:
        return "Missing recording title or expected duration"
    actual_artist = recording_words(_FEATURE_CREDIT.sub("feat ", artist_tag))
    if (actual_artist or not tagged) and actual_artist != recording_words(_FEATURE_CREDIT.sub("feat ", artist)):
        return "The artist tag does not identify this performer"
    qualifier = recording_words(version)
    if actual_title not in {expected, (expected + " " + qualifier).strip()}:
        return "The title tag does not identify this recording"
    if not tagged:
        explicit = [recording_words(media.get(key) or "") for key in ("version", "subtitle")]
        for field in filter(None, explicit):
            if not qualifier or (f" {field} " not in f" {qualifier} " and f" {qualifier} " not in f" {field} "):
                return "The audio tags identify a different version"
        suffix = actual_title.removeprefix(expected).strip()
        album = recording_words(media.get("album") or "")
        evidence = [*explicit, suffix, album if album != expected else ""]
        if performance and not all(any(f" {recording_words(detail)} " in f" {field} " for field in evidence)
                                   for detail in performance.split(" · ")):
            return "The audio tags do not identify this performance"
        if qualifier and not any(f" {qualifier} " in f" {field} " for field in evidence):
            return "The audio tags do not identify this version"
    return ""


def judge_download(expected_title, expected_length, media, suffix, requested_format="any_lossless",
                   *, recording_id="", version="", expected_artist="", performance="", require_identity=False):
    """Verify the requested audio stream and container before landing a peer transfer."""
    suffix = suffix.lower()
    codec = media.get("codec") if media is not None else None
    formats = REQUEST_AUDIO_FORMATS[requested_format]
    expected = next((container for ext, name, container in formats if ext == suffix and name == codec), None)
    if media is not None and expected and codec in {"mp3", "aac"}:
        # Cover art and tags count toward the whole-file bitrate but not the audio floor.
        media = {**media, "bitrate": media.get("stream_bitrate", 0)}
    verdict = judge(expected_title, expected_length, media)
    if verdict.ok:
        if require_identity:
            if not expected_length or expected_length <= 0:
                return Verdict(False, "A replacement needs the original song’s duration")
            if title_is_generic(media["title"]) or (expected_artist and not media.get("artist")):
                return Verdict(False, "A replacement needs matching title and artist tags")
            if not recording_id:
                title = recording_words(expected_title)
                if recording_words(media["title"]) != title:
                    return Verdict(False, "The replacement title tag does not match this song")
                artist = recording_words(_FEATURE_CREDIT.sub("feat ", expected_artist))
                tagged_artist = recording_words(_FEATURE_CREDIT.sub("feat ", media.get("artist") or ""))
                if artist and artist != tagged_artist:
                    return Verdict(False, "The replacement artist tag does not match this song")
                raw_title = expected_title.strip()
                edition_suffix = re.search(r"\(([^()]*)\)$|\[([^\[\]]*)\]$", raw_title)
                if edition_suffix:
                    edition = edition_suffix[1] or edition_suffix[2] or ""
                else:
                    parts = re.split(r"\s+[-–—]\s+", raw_title)
                    edition = parts[-1] if len(parts) > 1 else ""
                expected_edition = recording_words(edition)
                editions = (recording_words(media.get(field) or "") for field in ("version", "subtitle"))
                if any(edition != expected_edition for edition in editions if edition):
                    return Verdict(False, "The replacement tags identify a different version")
        if recording_id:
            reason = recording_mismatch(media, expected_title, expected_artist, expected_length, recording_id, version, performance)
            if reason:
                return Verdict(False, reason)
        elif not require_identity and expected_artist and media.get("artist"):
            # Catalog credit strings name every collaborator while a file
            # tag usually names only the first (ADR 0019), so both sides
            # are compared by their first credited artist.
            if song_key(first_artist(expected_artist), "")[0] != song_key(first_artist(media["artist"]), "")[0]:
                return Verdict(False, "The artist tag does not identify this performer")
        containers = media.get("container", "").split(",")
        if not any(ext == suffix for ext, _, _ in formats):
            return Verdict(False, f"download requires {REQUEST_FORMAT_NAMES[requested_format]}")
        if expected not in containers:
            return Verdict(False, f"download requires {REQUEST_FORMAT_NAMES[requested_format]} audio")
        if (codec == "aac" or requested_format == "any_format") and verdict.reason == REASON_TITLE_GENERIC:
            return Verdict(False, "Missing recording title")
    return verdict


def judge_bulk_download(expected_title, expected_length, media, suffix):
    """Check staged bulk downloads, including transfers left by an earlier policy."""
    return judge_download(expected_title, expected_length, media, suffix,
                          "mp3" if suffix.lower() == ".mp3" else "any_lossless")
