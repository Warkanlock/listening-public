"""The one title normalization, shared by search and by verification.

Server search and the runner's download verification must agree on when
two titles are the same song, so both use this function. Its semantics
are the verification side's, unchanged: case-folded, accents stripped,
tokens of ASCII letters and digits only.

This module also owns the two reductions both sides apply to catalog
metadata before comparing it with the outside world: the simplified
title (trailing version descriptors removed) and the first credited
artist. Search builds its peer query from them (ADR 0018) and
verification judges a copy's tags against them (ADR 0019); the
reductions live here so the two sides can never drift apart.
"""

import re
import unicodedata


def normalize_title(value):
    plain = "".join(char for char in unicodedata.normalize("NFKD", (value or "").casefold())
                    if not unicodedata.combining(char))
    return " ".join(re.findall(r"[a-z0-9]+", plain))


def credit_key(value):
    value = value.strip()[:180] if isinstance(value, str) else ""
    normalized = unicodedata.normalize("NFKC", value).casefold()
    return " ".join("".join(char if char.isalnum() or unicodedata.category(char).startswith("M")
                            else " " for char in normalized).split())


_FEATURE_CREDIT = re.compile(r"\s+[\[(]?(?:feat(?:uring)?|ft)\.?\s+", re.IGNORECASE)


def song_key(artist, title):
    """Identify a song credit for discovery, where guest credits can differ by edition."""
    primary = _FEATURE_CREDIT.split(artist or "", maxsplit=1)[0].strip()
    return credit_key(primary) or primary.casefold(), credit_key(title) or (title or "").strip().casefold()


def first_artist(artist):
    """The first credited artist; peer file paths rarely name the rest.

    Not song_key's primary: that reduction splits featuring credits only
    and serves discovery, where the full credit string is the key. This
    one splits the whole credit list (commas, semicolons, featuring
    markers) and serves search and verification, which compare against
    what a peer path or a file tag actually names.
    """
    return re.split(r",|;|\s+(?:featuring|feat\.?|ft\.?)\s+", artist, maxsplit=1,
                    flags=re.IGNORECASE)[0].strip()


_DESCRIPTOR_WORDS = {"edit", "version", "mix", "radio", "club", "extended",
                     "single", "vocal", "instrumental", "album", "original",
                     "digital", "mono", "stereo", "in", "khz", "hz"}
_BARE_REMASTER = re.compile(
    r"\s*[-(]\s*(?:(?:digital|original)\s+)?(?:\d{4}\s+)?"
    r"remaster(?:ed)?(?:\s+\d{4})?\)?\s*$", flags=re.IGNORECASE)


def _descriptor_segment(segment):
    """Whether a trailing dash or parenthesis segment is only a descriptor.

    Every word must be descriptor vocabulary, a number or a remaster form,
    and at least one word must name the kind (a remaster, an edit, a
    version, a mix). A segment with any other word is part of the title:
    "My Version of You" and "Mix Tape" stay, "Remastered in 192 KHz" goes.
    """
    words = re.findall(r"[a-z0-9]+", segment.lower())
    if not words:
        return False
    core = any(word.startswith("remaster") or word in ("edit", "version", "mix")
               for word in words)
    return core and all(word in _DESCRIPTOR_WORDS or word.isdigit()
                        or word.startswith("remaster") for word in words)


def _strip_descriptor_tail(title):
    bare = _BARE_REMASTER.sub("", title).strip()
    if bare != title:
        return bare
    dash = re.search(r"\s*[-–—]\s*([^-–—]+)$", title)
    if dash and _descriptor_segment(dash.group(1)):
        return title[:dash.start()].strip()
    paren = re.search(r"\s*\(([^()]*)\)\s*$", title)
    if paren and _descriptor_segment(paren.group(1)):
        return title[:paren.start()].strip()
    return title


def simplify_title(title):
    """The title without trailing version descriptors.

    Peer file paths almost never carry descriptors such as a remaster, an
    edit or a vocal version, and a peer search only matches files whose
    path contains every query word, so a descriptor in the query hides
    copies that are really there. Descriptors the listener asked for stay
    on the request itself, in its version and performance fields.
    """
    simplified = title.strip()
    while True:
        stripped = _strip_descriptor_tail(simplified)
        if stripped == simplified:
            return simplified or title
        simplified = stripped
