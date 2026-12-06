# 0021. Batch requests search any supported format

Accepted.

The owner set a standing default: every search accepts any supported format (FLAC, ALAC, MP3 or AAC). Individual requests honor it through the format picker's broad choice, but batch requests (a playlist's Find copies, the visible-songs retry) were created pinned to lossless only, so the widest net the owner asked for never applied to the searches most likely to need it: the long tail of songs that already failed once.

A batch-created request now stores the broad choice from birth: requested_format stays any_lossless for older rooms to read, with broad_revision bound to the row's format_revision, the exact representation `confirm_format` writes when the picker chooses any supported format. The requests store's retry path already carries that marker forward across revision bumps, so a batch request keeps its broad format through every retry. Nothing about verification changes: a copy still has to pass the one judge, format included.
