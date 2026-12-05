# 0018. Search for a song by its simplified title and first artist

Accepted.

A peer search only returns files whose path contains every word of the query. Catalog metadata works against that rule: streaming titles carry trailing version descriptors ("Starter - Remastered in 192 KHz", "2000 Blacks Got to Be Free - Edit", "A Felicidade (Vocal Version)") and credit strings name every collaborator ("Liniker e os Caramelows, Liniker, Caramelows, Mahmundi"), while a peer's folders and file names almost never contain those words. Sent verbatim, such a query matches nothing, and the request ends as not found even though a hand-typed search in a desktop client finds the song at once.

The query sent to a download engine is therefore built from the simplified title and the first credited artist. Simplifying a title removes trailing version descriptors, in dash or parenthesis form, and nothing else: a descriptor word that belongs to the title itself, a subtitle in parentheses, a part number and a live marker all stay. The first artist is the credit before any comma, semicolon or featuring marker, the same credit the candidate matching already keys on.

What a listener actually asked for is not lost. A requested version or performance stays on the request in its own fields, is passed to the engine with the recording, and keeps guiding which copy is chosen; the verification of a downloaded copy (real audio, bitrate floor, duration, title tag) is unchanged. The simplification only decides which words the peer network is asked about, so existing requests and playlist imports benefit without their stored titles being rewritten.
