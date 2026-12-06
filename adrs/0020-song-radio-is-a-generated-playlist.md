# 0020. Song radio is a generated playlist

Accepted.

The owner asked for Spotify's song radio: start from one song and hear a run of similar songs. Listening already has a feature named Radio (plan 059), but it is a different thing: per-device background listening that deliberately leaves the catalog and the shared queue untouched. A song radio is the opposite shape. It is about the catalog itself, it is shared like everything else in the room, and its gaps are filled by the download pipeline.

A song radio is therefore a generated playlist, not a new playback mode. Starting a radio from a song selects up to 50 catalog songs and writes them, seed first, as a portable XSPF list named "<Seed title> · Radio" through the same import machinery playlist merge uses (plan 046). The list is a normal playlist in every respect: it appears in the library, plays through the shared session, exports like any list, and its songs without copies are covered by the playlist view's existing Find copies action, which queues batch requests for exactly the unverified entries. Starting a radio from the same song again replaces the list with a fresh selection.

The selection is local and simple, in `catalog.song_radio`: the seed's canonical genre first, then the seed's own artist, then the rest of the catalog, with a per-artist cap so one voice cannot fill the list (the cap counts the seed itself, so the seed's artist can contribute at most two further songs), and playable songs floated to the front of each tier so a fresh radio plays well immediately while the rest ride along for Find copies. No external similarity service is consulted; the room's genre map is the whole signal, which keeps the feature working offline and for the long tail of the catalog that no outside service knows. When the seed has no known genre, the artist tier and the catalog tier still produce a full list.

The glossary keeps the two senses apart: Radio stays the per-device background feature, and this is Song radio.
