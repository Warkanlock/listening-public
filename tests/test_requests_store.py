import sys
from pathlib import Path
sys.path.insert(0, str(Path(__file__).resolve().parent.parent / "backend"))
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing
import sqlite3
import tempfile
import time
import unittest
from unittest.mock import patch
import zlib

from downloads.requests_store import COPY_REVIEW_MESSAGE, RequestsStore, mp3_retry


# The runner's former private DDL: a requests table and nothing else.
# A database created by that copy must open unchanged through the store.
LEGACY_RUNNER_DDL = """CREATE TABLE IF NOT EXISTS requests (
        id INTEGER PRIMARY KEY,
        track_index INTEGER,
        artist TEXT NOT NULL,
        title TEXT NOT NULL,
        album TEXT NOT NULL DEFAULT '',
        length REAL,
        search_title TEXT NOT NULL DEFAULT '',
        status TEXT NOT NULL DEFAULT 'queued',
        message TEXT NOT NULL DEFAULT '',
        audio_path TEXT NOT NULL DEFAULT '',
        created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
        updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP
    )"""


class StoreTestCase(unittest.TestCase):
    """A store over a fresh database in a temp state folder."""

    def setUp(self):
        self.folder = tempfile.TemporaryDirectory()
        self.addCleanup(self.folder.cleanup)
        self.path = Path(self.folder.name) / "state" / "requests.sqlite3"
        self.store = RequestsStore(self.path)

    def enqueue_track(self, index=3, title="Song Three"):
        return self.store.enqueue(index, f"Artist {index}", title, "Album", 200.0, title)

    def enqueue_custom(self, artist="Custom Artist", title="Custom Title"):
        return self.store.enqueue(None, artist, title, "", None, title)


class SchemaTests(StoreTestCase):
    def test_schema_is_created_from_empty(self):
        self.store.initialize()
        self.assertTrue(self.path.is_file())
        conn = sqlite3.connect(self.path)
        tables = {row[0] for row in conn.execute(
            "SELECT name FROM sqlite_master WHERE type='table'")}
        conn.close()
        self.assertEqual(tables, {"requests", "external_cache", "request_copies", "request_copy_failures"})

    def test_reopening_an_existing_database_keeps_its_rows(self):
        request_id = self.enqueue_track()
        reopened = RequestsStore(self.path)
        row = reopened.get(request_id)
        self.assertEqual(row["title"], "Song Three")
        self.assertEqual(row["status"], "queued")

    def test_a_database_created_by_the_old_runner_copy_opens_unchanged(self):
        self.path.parent.mkdir(parents=True)
        conn = sqlite3.connect(self.path)
        conn.execute(LEGACY_RUNNER_DDL)
        conn.execute("INSERT INTO requests (track_index,artist,title) VALUES (1,'A','T')")
        conn.commit()
        conn.close()
        # The store reads the old rows and gains the cache table.
        self.assertEqual(self.store.get(1)["title"], "T")
        self.assertEqual(self.store.queued(1)[0]["requested_format"], "any_lossless")
        self.store.cache_put("k", "body", 1.0)
        self.assertEqual(self.store.cache_get("k")["body"], "body")


class LifecycleTests(StoreTestCase):
    """The runner's claim/complete pattern, and the server's retry."""

    def test_progress_is_scoped_to_the_current_transfer(self):
        request_id = self.enqueue_custom()
        self.assertTrue(self.store.claim(request_id))
        self.store.set_phase(request_id, "testing", 43)
        self.assertEqual(self.store.get(request_id)["download_percent"], 43)
        self.store.set_phase(request_id, "testing")
        self.assertNotIn("download_percent", self.store.get(request_id))
        self.store.set_phase(request_id, "testing", 91)
        self.store.set_phase(request_id, "verifying")
        self.assertNotIn("download_percent", self.store.get(request_id))
        self.store.finish(request_id, "rejected", COPY_REVIEW_MESSAGE, "")
        row = self.store.get(request_id)
        self.assertTrue(row["copy_review"])
        self.assertNotIn("download_percent", row)
        self.assertEqual(row["audio_path"], "")

    def test_enqueue_claim_finish_downloaded(self):
        request_id = self.enqueue_track()
        self.assertEqual([row["id"] for row in self.store.queued(10)], [request_id])
        self.store.claim(request_id)
        self.assertEqual(self.store.get(request_id)["status"], "searching")
        self.assertEqual(self.store.queued(10), [])
        self.store.finish(request_id, "downloaded", "Ready to play", "/audio/3 - Song.mp3")
        row = self.store.get(request_id)
        self.assertEqual(row["status"], "downloaded")
        self.assertEqual(row["message"], "Ready to play")
        self.assertEqual(row["audio_path"], "/audio/3 - Song.mp3")

    def test_enqueue_claim_finish_error_then_retry(self):
        request_id = self.enqueue_custom()
        self.store.claim(request_id)
        self.store.finish(request_id, "error", "The download extension stopped", "")
        self.assertEqual(self.store.get(request_id)["status"], "error")
        self.store.retry(request_id, "a broader search")
        row = self.store.get(request_id)
        self.assertEqual(row["status"], "queued")
        self.assertEqual(row["search_title"], "a broader search")
        self.assertEqual(row["message"], "")

    def test_worker_keeps_uncertain_matches_for_explicit_review(self):
        request_id = self.enqueue_custom()
        self.assertTrue(self.store.claim(request_id))
        recording, sources = {"title": "Custom Title"}, {"search": "one", "fetch": "one"}
        candidate = {"source": "music", "id": "private", "label": "peer folder/Song.mp3", "recommended": False}
        matches = self.store.save_copy_matches(request_id, "mp3", 0, recording, sources, [candidate], for_review=True)
        self.store.finish(request_id, "rejected", COPY_REVIEW_MESSAGE, "")
        self.assertTrue(self.store.get(request_id)["copy_review"])
        self.assertEqual(matches[0]["label"], "Song.mp3")
        self.assertNotIn("id", matches[0])
        self.assertEqual(self.store.review_matches(request_id, "mp3", 0, recording, sources), matches)
        self.assertIsNone(self.store.review_matches(request_id, "flac", 0, recording, sources))
        row, released = self.store.confirm_format(request_id, "mp3", 0, matches[0]["key"])
        self.assertTrue(released)
        self.assertNotIn("copy_review", row)
        self.assertEqual(self.store.selected_copy(request_id, 1)["candidate"], {"source": "music", "id": "private"})

    def test_queued_is_oldest_first_and_limited(self):
        ids = [self.enqueue_custom(title=f"T{i}") for i in range(3)]
        self.store.claim(ids[0])
        self.assertEqual([row["id"] for row in self.store.queued(10)], ids[1:])
        self.assertEqual([row["id"] for row in self.store.queued(1)], ids[1:2])

    def test_reset_searching_requeues_only_searching(self):
        searching = self.enqueue_track(1)
        waiting = self.enqueue_track(2)
        done = self.enqueue_track(3)
        self.store.claim(searching)
        self.store.finish(waiting, "waiting_space", "Waiting for more free space", "")
        self.store.finish(done, "downloaded", "Ready to play", "/x.mp3")
        self.store.reset_searching()
        self.assertEqual(self.store.get(searching)["status"], "queued")
        self.assertEqual(self.store.get(waiting)["status"], "waiting_space")
        self.assertEqual(self.store.get(done)["status"], "downloaded")

    def test_reset_interrupted_requeues_searching_and_waiting_space(self):
        searching = self.enqueue_track(1)
        waiting = self.enqueue_track(2)
        self.store.claim(searching)
        self.store.finish(waiting, "waiting_space", "Waiting for more free space", "")
        self.store.reset_interrupted()
        self.assertEqual(self.store.get(searching)["status"], "queued")
        self.assertEqual(self.store.get(waiting)["status"], "queued")


class FormatSelectionTests(StoreTestCase):
    def create(self, *, individual=True):
        return self.store.create_or_find(1, "Artist", "Song", "Album", 200, "Song", individual=individual)

    def test_stopping_copy_review_prevents_requeue_and_invalidates_inflight_results(self):
        row, _ = self.create()
        request_id = row["id"]
        queued, _ = self.store.confirm_format(request_id, "any_lossy", row["format_revision"])
        revision = queued["format_revision"]
        self.assertTrue(self.store.claim(request_id))
        candidate = {"source": "fixture", "id": "first"}
        matches = self.store.save_copy_matches(request_id, "any_lossy", revision, {}, {}, [candidate], for_review=True)
        self.store.finish(request_id, "rejected", COPY_REVIEW_MESSAGE, "")

        stopped = self.store.stop_search(request_id, revision)
        self.assertEqual((stopped["request_state"], stopped["format_revision"], stopped["requested_format"]),
                         ("unavailable", revision + 1, "any_lossy"))
        self.assertEqual(self.store.stop_search(request_id, revision), stopped)
        self.assertIsNone(self.store.review_matches(request_id, "any_lossy", revision, {}, {}))
        with self.assertRaisesRegex(ValueError, "changed"):
            self.store.save_copy_matches(request_id, "any_lossy", revision, {}, {}, [candidate], fresh=True)
        with self.assertRaises(ValueError):
            self.store.confirm_format(request_id, "any_lossy", revision, matches[0]["key"])

        self.assertEqual(self.create(individual=False), (stopped, False))
        self.store.reset_interrupted()
        self.assertFalse(self.store.has_queued())
        self.assertFalse(self.store.claim(request_id))
        self.assertIsNone(self.store.active_for_track(1))
        self.assertEqual(self.store.reserved_tracks(1, 1), {1})

        self.assertTrue(self.store.retry(request_id, revision=stopped["format_revision"]))
        restarted, = self.store.queued(5)
        self.assertEqual((restarted["id"], restarted["request_state"], restarted["requested_format"]),
                         (request_id, "queued_search", "any_lossy"))
        with self.assertRaisesRegex(ValueError, "changed"):
            self.store.stop_search(request_id, revision)
        self.assertEqual(self.store.get(request_id), restarted)

    def test_failed_searches_can_be_marked_unavailable_and_explicitly_retried(self):
        for index, status in enumerate(("not_found", "error", "rejected"), 1):
            with self.subTest(status=status):
                request_id = self.enqueue_track(index)
                revision = self.store.get(request_id)["format_revision"]
                self.assertTrue(self.store.claim(request_id))
                self.store.finish(request_id, status, "No playable copy was found", "")

                stopped = self.store.stop_search(request_id, revision)
                reopened = RequestsStore(self.path)
                self.assertEqual(stopped["request_state"], "unavailable")
                self.assertEqual(stopped["format_revision"], revision + 1)
                self.assertEqual(reopened.get(request_id), stopped)
                self.assertEqual(reopened.stop_search(request_id, revision), stopped)
                self.assertNotIn(request_id, {row["id"] for row in reopened.download_activity()[0]})
                self.assertIn(index, reopened.reserved_tracks(index, index))
                self.assertFalse(reopened.claim(request_id))

                self.assertTrue(reopened.retry(request_id, revision=revision + 1))
                with self.assertRaisesRegex(ValueError, "changed"):
                    reopened.stop_search(request_id, revision)
                self.assertEqual(reopened.get(request_id)["request_state"], "queued_search")

    def test_work_in_progress_and_verified_copies_cannot_be_marked_unavailable(self):
        row, _ = self.create()
        request_id, revision = row["id"], row["format_revision"]
        with self.assertRaisesRegex(ValueError, "changed"):
            self.store.stop_search(request_id, revision)

        queued, _ = self.store.confirm_format(request_id, "mp3", revision)
        revision = queued["format_revision"]
        self.assertTrue(self.store.claim(request_id))
        with self.assertRaisesRegex(ValueError, "changed"):
            self.store.stop_search(request_id, revision)

        self.store.finish(request_id, "downloaded", "Verified", "song.mp3")
        with self.assertRaisesRegex(ValueError, "changed"):
            self.store.stop_search(request_id, revision)
        ready = self.store.get(request_id)
        self.assertEqual((ready["request_state"], ready["audio_path"]), ("ready", "song.mp3"))

    def test_stopped_replacement_marks_the_original_catalog_track_unavailable(self):
        row, _ = self.create()
        request_id = row["id"]
        replacement, _ = self.store.replace_recording(
            request_id, row["format_revision"], "Artist", "Song", "Live", 200, "Song live",
            musicbrainz_id="00000000-0000-4000-8000-000000000014", version="Live", performance="",
        )
        queued, _ = self.store.confirm_format(request_id, "mp3", replacement["format_revision"])
        self.assertTrue(self.store.claim(request_id))
        self.store.finish(request_id, "rejected", COPY_REVIEW_MESSAGE, "")
        stopped = self.store.stop_search(request_id, queued["format_revision"])

        self.assertEqual(self.store.by_track(), {1: stopped})
        self.assertEqual(self.store.by_track([1, 2]), {1: stopped})
        self.assertEqual(self.store.by_track([2]), {})
        self.assertEqual(self.create(individual=False), (stopped, False))
        self.assertEqual(self.store.queued(1), [])
        self.enqueue_custom(title="Newer request")
        self.assertIn(stopped, self.store.recent(1))

    def test_stopped_copy_review_is_skipped_by_weekly_queueing(self):
        track = {"id": "00000000-0000-4000-8000-000000000013", "artist": "Artist", "title": "Song",
                 "album": "Album", "seconds": 200, "version": ""}
        row, _ = self.store.create_or_find(
            None, track["artist"], track["title"], track["album"], track["seconds"], track["title"],
            individual=True, musicbrainz_id=track["id"],
        )
        queued, _ = self.store.confirm_format(row["id"], "mp3", row["format_revision"])
        self.assertTrue(self.store.claim(row["id"]))
        self.store.finish(row["id"], "rejected", COPY_REVIEW_MESSAGE, "")
        stopped = self.store.stop_search(row["id"], queued["format_revision"])

        self.assertEqual(self.store.queue_weekly([track]), 0)
        self.assertEqual(self.store.recent(), [stopped])
        self.assertEqual(self.store.queued(1), [])

    def test_copy_handles_are_scoped_to_the_request_revision_and_format(self):
        row, _ = self.create()
        request_id = row["id"]
        candidates = [
            {"source": "fixture", "id": "private:first", "label": "/private/first.mp3"},
            {"source": "fixture", "id": "private:second", "label": "Second", "recommended": False},
        ]
        first, second = self.store.save_copy_matches(request_id, "mp3", 0, {}, {}, candidates)
        self.assertEqual(first, {"key": first["key"], "label": "first.mp3"})
        self.assertNotIn("private", str(second))
        with self.assertRaisesRegex(ValueError, "changed or expired"):
            self.store.confirm_format(request_id, "any_format", 0, second["key"])
        queued, released = self.store.confirm_format(request_id, "mp3", 0, second["key"])
        self.assertTrue(released)
        reopened = RequestsStore(self.path)
        self.assertEqual(reopened.selected_copy(request_id, queued["format_revision"])["candidate"],
                         {"source": "fixture", "id": "private:second"})
        self.assertFalse(reopened.confirm_format(request_id, "mp3", 0, second["key"])[1])
        with self.assertRaisesRegex(ValueError, "already started"):
            reopened.confirm_format(request_id, "mp3", 0, first["key"])
        reopened.finish(request_id, "downloaded", "Ready to play", "first.mp3")
        self.assertIsNone(reopened.selected_copy(request_id, queued["format_revision"]))
        self.assertFalse(reopened.confirm_format(request_id, "mp3", 0, second["key"])[1])
        with self.assertRaisesRegex(ValueError, "already started"):
            reopened.confirm_format(request_id, "mp3", 0)

    def test_mp3_shortcut_appears_after_a_lossless_miss_and_stays_with_one_request(self):
        request, _ = self.create()
        request_id = request["id"]
        self.assertIsNone(mp3_retry(request))
        self.store.confirm_format(request_id, "alac", 0)
        self.store.finish(request_id, "error", "Search timed out", "")
        self.assertIsNone(mp3_retry(self.store.get(request_id)))
        self.store.finish(request_id, "not_found", "No copy found", "")
        self.assertEqual(mp3_retry(self.store.get(request_id)), {"id": request_id, "format_revision": 1})
        retry, released = self.store.confirm_format(request_id, "mp3", 1)
        self.assertTrue(released)
        self.assertEqual((retry["id"], retry["status"], retry["requested_format"]), (request_id, "queued", "mp3"))
        self.store.finish(request_id, "not_found", "No copy found", "")
        self.assertIsNone(mp3_retry(self.store.get(request_id)))
        self.assertFalse(self.store.confirm_format(request_id, "mp3", 1)[1])
        with self.assertRaisesRegex(ValueError, "This request changed"):
            self.store.confirm_format(request_id, "mp3", 0)

        other, _ = self.store.create_or_find(2, "Artist", "Other song", "Album", 200, "Other song", individual=True)
        self.assertEqual(other["status"], "waiting_format")
        self.assertIsNone(other["requested_format"])

    def test_concurrent_clicks_reopen_one_durable_waiting_request(self):
        with ThreadPoolExecutor(max_workers=6) as pool:
            attempts = list(pool.map(lambda _: self.create(), range(12)))
        self.assertEqual(sum(created for _, created in attempts), 1)
        ids = {row["id"] for row, _ in attempts}
        self.assertEqual(len(ids), 1)
        reopened = RequestsStore(self.path)
        reopened.reset_interrupted()
        self.assertFalse(reopened.has_queued())
        self.assertFalse(reopened.claim(ids.pop()))
        self.assertEqual(self.create(individual=False)[1], False)
        self.assertEqual(reopened.recent()[0]["status"], "waiting_format")

    def test_confirmation_is_a_single_release_and_old_replays_cannot_retry(self):
        pending, _ = self.create()
        args = pending["id"], "alac", pending["format_revision"]
        with ThreadPoolExecutor(max_workers=6) as pool:
            confirms = list(pool.map(lambda _: self.store.confirm_format(*args), range(12)))
        self.assertEqual(sum(released for _, released in confirms), 1)
        with ThreadPoolExecutor(max_workers=6) as pool:
            self.assertEqual(sum(pool.map(self.store.claim, [pending["id"]] * 12)), 1)
        self.store.finish(pending["id"], "not_found", "No ALAC", "")
        self.assertFalse(self.store.confirm_format(*args)[1])
        self.assertTrue(self.store.retry(pending["id"], "Other title"))
        retry = self.store.queued(1)[0]
        self.assertEqual(retry["requested_format"], "alac")
        self.store.finish(pending["id"], "not_found", "No ALAC", "")
        with self.assertRaises(ValueError):
            self.store.confirm_format(*args)
        changed, released = self.store.confirm_format(pending["id"], "flac", retry["format_revision"])
        self.assertTrue(released)
        self.assertEqual(changed["search_title"], "Other title")
        self.assertEqual(changed["requested_format"], "flac")

    def test_failed_history_cannot_release_a_second_search_for_an_active_song(self):
        old, _ = self.create()
        self.store.confirm_format(old["id"], "alac", 0)
        self.store.finish(old["id"], "not_found", "No ALAC", "")
        repeated, created = self.create()
        self.assertFalse(created)
        self.assertEqual(repeated["id"], old["id"])
        # Simulate a duplicate already written by an older room.
        current_id = self.store.enqueue(1, "Artist", "Song", "", 200, "Song")
        self.store.finish(current_id, "waiting_format", "", "")
        current = self.store.get(current_id)
        with self.assertRaisesRegex(ValueError, "Another request"):
            self.store.retry(old["id"], "Other title")
        with self.assertRaisesRegex(ValueError, "Another request"):
            self.store.confirm_format(old["id"], "flac", 1)
        self.assertFalse(self.store.has_queued())
        self.assertEqual(self.store.reserved_tracks(1, 5), {1})
        self.store.confirm_format(current["id"], "flac", 0)
        self.store.finish(current["id"], "not_found", "No FLAC", "")
        retried, released = self.create(individual=False)
        self.assertTrue(released)
        self.assertEqual((retried["id"], retried["requested_format"]), (current["id"], "flac"))

    def test_replacing_recording_reuses_request_format_and_invalidates_old_choices(self):
        original_id = "00000000-0000-4000-8000-000000000009"
        row, _ = self.store.create_or_find(
            None, "Artist", "Song", "Album", 200, "Song", individual=True, musicbrainz_id=original_id)
        request_id = row["id"]
        self.store.confirm_format(request_id, "any_lossy", row["format_revision"])
        self.store.finish(request_id, "not_found", "No copy found", "")
        row = self.store.get(request_id)
        revision = row["format_revision"]
        matches = self.store.save_copy_matches(request_id, "any_lossy", revision, {}, {}, [
            {"source": "fixture", "id": "original"}])

        def replace(_):
            return self.store.replace_recording(
                request_id, revision, "Artist", "Song", "Live album", 205, "Song Live",
                musicbrainz_id="00000000-0000-4000-8000-000000000010", version="Live", performance="")

        with ThreadPoolExecutor(max_workers=4) as pool:
            changes = list(pool.map(replace, range(6)))
        self.assertEqual(sum(released for _, released in changes), 1)
        updated = self.store.get(request_id)
        self.assertEqual((updated["id"], updated["requested_format"], updated["request_state"]),
                         (request_id, "any_lossy", "queued_search"))
        self.assertEqual(updated["length"], 205)
        self.assertEqual([item["id"] for item in self.store.recent()], [request_id])
        original = ("Artist", "Song", original_id)
        self.assertEqual(self.store.for_picks([original])[original]["id"], request_id)
        replacement = ("Artist", "Song", updated["musicbrainz_id"])
        self.assertEqual(set(self.store.for_picks([original, replacement], exact_recording=True)), {replacement})
        existing, created = self.store.create_or_find(
            None, "Artist", "Song", "Album", 200, "Song", individual=True, musicbrainz_id=original_id)
        self.assertEqual((existing["id"], created), (request_id, False))
        exact, created = self.store.create_or_find(
            None, "Artist", "Song", "Album", 200, "Song", individual=True, musicbrainz_id=original_id,
            exact_recording=True)
        self.assertTrue(created)
        self.assertNotEqual(exact["id"], request_id)
        repeated, created = self.store.create_or_find(
            None, "Artist", "Song", "Album", 200, "Song", individual=True, musicbrainz_id=original_id,
            exact_recording=True)
        self.assertEqual((repeated["id"], created), (exact["id"], False))
        self.store.confirm_format(exact["id"], "any_lossy", exact["format_revision"])
        self.store.finish(exact["id"], "not_found", "No copy found", "")
        self.assertTrue(self.store.retry(exact["id"]))
        self.assertEqual(self.store.get(request_id)["status"], "queued")
        with self.assertRaises(ValueError):
            self.store.confirm_format(request_id, "any_lossy", revision, matches[0]["key"])
        with self.assertRaises(ValueError):
            self.store.retry(request_id, revision=revision)

    def test_exact_indexed_intake_keeps_original_track_separate_from_its_alternate(self):
        request, _ = self.store.create_or_find(
            7, "Artist", "Song", "Album", 200, "Song", individual=True)
        replacement, _ = self.store.replace_recording(
            request["id"], request["format_revision"], "Artist", "Song", "Live album", 205, "Song Live",
            musicbrainz_id="00000000-0000-4000-8000-000000000010", version="Live", performance="")
        self.assertEqual(replacement["original_track_index"], 7)
        ordinary, created = self.store.create_or_find(
            7, "Artist", "Song", "Album", 200, "Song", individual=True)
        self.assertEqual((ordinary["id"], created), (replacement["id"], False))
        exact, created = self.store.create_or_find(
            7, "Artist", "Song", "Album", 200, "Song", individual=True, exact_recording=True)
        self.assertTrue(created)
        self.assertEqual(exact["track_index"], 7)
        self.assertNotEqual(exact["id"], replacement["id"])

    def test_copy_choice_survives_a_concurrent_browse_and_retries_in_place(self):
        row, _ = self.create()
        request_id = row["id"]
        first = self.store.save_copy_matches(request_id, "mp3", 0, {}, {}, [{"source": "fixture", "id": "first"}])
        again = self.store.save_copy_matches(request_id, "mp3", 0, {}, {}, [{"source": "fixture", "id": "second"}])
        self.assertEqual(first, again)
        queued, _ = self.store.confirm_format(request_id, "mp3", 0, first[0]["key"])
        self.assertEqual(queued["request_state"], "queued_copy")
        self.store.claim(request_id)
        self.store.defer_attempt(self.store.get(request_id), "Temporary transfer error")
        self.assertEqual(self.store.get(request_id)["request_state"], "retry_copy")
        self.assertTrue(self.store.retry(request_id, revision=queued["format_revision"]))
        self.assertEqual(self.store.get(request_id)["request_state"], "queued_copy")
        picked = self.store.selected_copy(request_id, queued["format_revision"])
        self.assertEqual(picked["candidate"]["id"], "first")

    def test_pruning_copy_previews_keeps_live_results_and_selected_copies(self):
        def browse(title):
            row, _ = self.store.create_or_find(None, "Artist", title, "", 200, title, individual=True)
            matches = self.store.save_copy_matches(row["id"], "mp3", 0, {}, {},
                                                   [{"source": "fixture", "id": title}])
            return row["id"], matches

        with patch("downloads.requests_store.time.time", return_value=1000):
            expired, _ = browse("Expired")
            selected, matches = browse("Selected")
            queued, _ = self.store.confirm_format(selected, "mp3", 0, matches[0]["key"])
        with patch("downloads.requests_store.time.time", return_value=1100):
            live, matches = browse("Live")
        with patch("downloads.requests_store.time.time", return_value=1900):
            self.assertEqual(self.store.prune_copy_previews(), 1)
            self.assertEqual(self.store.prune_copy_previews(), 0)
            self.assertIsNone(self.store.review_matches(expired, "mp3", 0, {}, {}))
            self.assertEqual(self.store.review_matches(live, "mp3", 0, {}, {}), matches)
            picked = self.store.selected_copy(selected, queued["format_revision"])
            self.assertEqual(picked["candidate"]["id"], "Selected")

    def test_failed_copy_remains_marked_after_reopen_and_refresh(self):
        row, _ = self.create()
        request_id = row["id"]
        first = {"source": "fixture", "id": "private-first", "label": "First"}
        other = {"source": "fixture", "id": "private-second", "label": "Second"}
        matches = self.store.save_copy_matches(request_id, "mp3", 0, {}, {}, [first, other])
        self.store.confirm_format(request_id, "mp3", 0, matches[0]["key"])
        self.store.claim(request_id)
        self.assertEqual(self.store.get(request_id)["request_state"], "starting_copy")
        self.store.set_phase(request_id, "downloading", 12)
        self.store.set_phase(request_id, "verifying")
        self.assertNotIn("download_percent", self.store.get(request_id))
        self.store.finish(request_id, "rejected", "The file did not decode completely.", "", copy_failure="decode")
        self.assertEqual(self.store.get(request_id)["request_state"], "copy_unavailable")

        reopened = self.store.review_matches(request_id, "mp3", 1, {}, {})
        self.assertEqual([item["label"] for item in reopened], ["Second", "First"])
        self.assertEqual(reopened[1]["failure"], "The file did not decode completely.")
        refreshed = self.store.save_copy_matches(request_id, "mp3", 1, {}, {}, [first, other], fresh=True)
        self.assertEqual([item["label"] for item in refreshed], ["Second", "First"])
        self.assertEqual(refreshed[1]["failure"], reopened[1]["failure"])
        self.assertNotIn("private-first", str(refreshed))
        self.assertNotEqual(refreshed[0]["key"], reopened[0]["key"])
        next_row, started = self.store.confirm_format(request_id, "mp3", 1, refreshed[0]["key"])
        self.assertTrue(started)
        self.assertEqual((next_row["id"], next_row["request_state"]), (request_id, "queued_copy"))
        self.store.finish(request_id, "downloaded", "Ready to play", "second.mp3")
        self.assertEqual(self.store.get(request_id)["request_state"], "ready")

    def test_recording_change_keeps_the_catalog_request_and_waits_for_unconfirmed_format(self):
        row, _ = self.create(individual=False)
        updated, released = self.store.replace_recording(
            row["id"], row["format_revision"], "Artist", "Song", "", 210, "Song",
            musicbrainz_id="00000000-0000-4000-8000-000000000010", version="", performance="")
        self.assertFalse(released)
        self.assertEqual((updated["id"], updated["request_state"], updated["requested_format"]),
                         (row["id"], "choose_format", None))
        repeated, created = self.create()
        self.assertEqual((repeated["id"], created), (row["id"], False))
        self.assertEqual(self.store.reserved_tracks(1, 5), {1})

    def test_legacy_retry_increments_revision_without_marking_a_format_confirmed(self):
        request_id = self.enqueue_track()
        self.store.finish(request_id, "not_found", "Missing", "")
        self.store.retry(request_id, "Other title")
        row = self.store.get(request_id)
        self.assertEqual((row["requested_format"], row["format_confirmed"]), ("any_lossless", 0))
        self.assertFalse(self.store.reserved_tracks(1, 5))

    def test_waiting_request_remains_visible_and_ready_rows_are_processed_first(self):
        pending, _ = self.create()
        ready = self.enqueue_custom()
        self.assertEqual(self.store.queued(1)[0]["id"], ready)
        self.assertIn(pending["id"], [r["id"] for r in self.store.recent(limit=1)])
        self.assertFalse(self.store.retry(pending["id"], "skip format"))
        self.assertIsNone(self.store.get(pending["id"])["requested_format"])

    def test_mp3_can_be_confirmed_on_first_search_or_selected_again_after_a_miss(self):
        pending, _ = self.create()
        request_id = pending["id"]
        first, released = self.store.confirm_format(request_id, "mp3", 0)
        self.assertTrue(released)
        self.assertEqual((first["requested_format"], first["status"]), ("mp3", "queued"))
        self.assertFalse(self.store.confirm_format(request_id, "mp3", 0)[1])

        self.store.finish(request_id, "not_found", "No copy found", "")
        second, released = self.store.confirm_format(request_id, "mp3", first["format_revision"])
        self.assertTrue(released)
        self.assertEqual((second["requested_format"], second["status"]), ("mp3", "queued"))

    def test_aac_preference_survives_restarts_and_new_retries_with_a_compatible_stored_format(self):
        pending, _ = self.create()
        request_id = pending["id"]
        row, released = self.store.confirm_format(request_id, "any_lossy", 0)
        self.assertTrue(released)
        self.assertEqual(row["requested_format"], "any_lossy")
        self.assertEqual(self.store.confirm_format(request_id, "any_lossy", 0), (row, False))
        self.store.finish(request_id, "not_found", "No copy found", "")
        self.assertTrue(self.store.retry(request_id, "Broader search"))
        reopened = RequestsStore(self.path)
        self.assertEqual(reopened.queued(1)[0]["requested_format"], "any_lossy")
        self.store.finish(request_id, "downloaded", "Ready to play", "song.m4a")
        self.assertEqual(reopened.downloaded_audio()[0]["requested_format"], "any_lossy")
        with closing(sqlite3.connect(self.path)) as old_room, old_room:
            self.assertEqual(old_room.execute(
                "SELECT requested_format FROM requests WHERE id=?", (request_id,)).fetchone(), ("mp3",))
            old_room.execute("UPDATE requests SET requested_format='mp3', format_revision=format_revision+1 WHERE id=?",
                             (request_id,))
        self.assertEqual(reopened.get(request_id)["requested_format"], "mp3")


class LookupTests(StoreTestCase):
    """The server's former call patterns, through the store's operations."""

    def test_has_queued_and_active_count(self):
        self.assertFalse(self.store.has_queued())
        self.assertEqual(self.store.active_count(), 0)
        first = self.enqueue_track(1)
        self.enqueue_track(2)
        self.assertTrue(self.store.has_queued())
        self.assertEqual(self.store.active_count(), 2)
        self.store.claim(first)
        self.assertEqual(self.store.active_count(), 2)
        self.store.finish(first, "downloaded", "Ready to play", "/x.mp3")
        self.assertEqual(self.store.active_count(), 1)

    def test_two_versions_keep_independent_requests_and_retries(self):
        def request(identity, version, length):
            return self.store.create_or_find(None, "Artist", "Song", "Release", length, "Song " + version,
                                             individual=True, musicbrainz_id=identity, version=version)[0]
        studio = request("studio-id", "", 185)
        self.store.finish(studio["id"], "downloaded", "Ready", "/fixture/studio.flac")
        live = request("live-id", "Live", 242)
        self.assertNotEqual(studio["id"], live["id"])
        self.assertEqual(live["id"], request("live-id", "Live", 242)["id"])
        self.store.finish(live["id"], "not_found", "No verified copy", "")
        self.assertTrue(self.store.retry(live["id"], "Song live session"))
        queued = self.store.queued(1)[0]
        self.assertEqual((queued["musicbrainz_id"], queued["version"], queued["length"]), ("live-id", "Live", 242))
        keys = [("Artist", "Song", row["musicbrainz_id"]) for row in (studio, live)]
        matches = self.store.for_picks(keys)
        self.assertIn("audio", matches[keys[0]])
        self.assertNotIn("audio", matches[keys[1]])
        self.assertEqual(matches[keys[1]]["length"], 242)
        self.assertIsNone(self.store.active_custom("Artist", "Song"))

    def test_old_deep_dive_pick_still_has_its_play_action(self):
        track = self.enqueue_custom(artist="Shelf artist", title="Shelf pick")
        self.store.finish(track, "downloaded", "Ready", "/fixture/song.flac")
        for i in range(81):
            self.enqueue_custom(title=f"Later {i}")
        self.assertNotIn(track, [row["id"] for row in self.store.recent(80)])
        pick = ("Shelf artist", "Shelf pick")
        requests = self.store.for_picks([pick, ("Unknown", "Title")])
        self.assertEqual(list(requests), [pick])
        self.assertEqual(requests[pick]["audio"], f"/api/audio/custom/{track}")
        self.assertNotIn("audio_path", requests[pick])

    def test_recent_is_newest_first_and_limited(self):
        ids = [self.enqueue_custom(title=f"T{i}") for i in range(3)]
        self.assertEqual([row["id"] for row in self.store.recent()], list(reversed(ids)))
        self.assertEqual([row["id"] for row in self.store.recent(2)], list(reversed(ids))[:2])

    def test_by_track_maps_tracks_to_their_newest_request(self):
        self.enqueue_track(5, "First")
        newest = self.enqueue_track(5, "Second")
        other = self.enqueue_track(6)
        legacy = self.enqueue_track(0)
        self.enqueue_custom()
        with closing(self.store.connect()) as connection, connection:
            connection.execute("UPDATE requests SET original_track_index=7 WHERE id=?", (legacy,))
        by_track = self.store.by_track()
        self.assertEqual({index: row["id"] for index, row in by_track.items()}, {5: newest, 6: other, 7: legacy})
        self.assertEqual(self.store.by_track([5, 5]), {5: self.store.get(newest)})
        self.assertEqual(self.store.by_track([7]), {7: self.store.get(legacy)})
        self.assertEqual(self.store.by_track([]), {})

    def test_active_for_track_prefers_the_newest_active_row(self):
        old = self.enqueue_track(7)
        self.store.finish(old, "downloaded", "Ready to play", "/x.mp3")
        current = self.enqueue_track(7)
        self.assertEqual(self.store.active_for_track(7)["id"], current)
        self.assertTrue(self.store.has_active_for_track(7))
        self.store.finish(current, "error", "boom", "")
        self.assertIsNone(self.store.active_for_track(7))
        self.assertFalse(self.store.has_active_for_track(7))

    def test_active_custom_matches_artist_and_title(self):
        request_id = self.enqueue_custom("Some Artist", "Some Title")
        self.assertEqual(self.store.active_custom("Some Artist", "Some Title")["id"],
                         request_id)
        self.assertIsNone(self.store.active_custom("Some Artist", "Other Title"))
        self.store.finish(request_id, "error", "boom", "")
        self.assertIsNone(self.store.active_custom("Some Artist", "Some Title"))

    def test_downloaded_custom_and_custom_audio(self):
        request_id = self.enqueue_custom()
        self.assertIsNone(self.store.downloaded_custom(request_id))
        self.assertEqual(self.store.custom_audio(request_id)["status"], "queued")
        self.store.finish(request_id, "downloaded", "Ready to play", "audio/custom/1.mp3")
        row = self.store.downloaded_custom(request_id)
        self.assertEqual(row["title"], "Custom Title")
        self.assertEqual(self.store.custom_audio(request_id),
                         {"status": "downloaded", "audio_path": "audio/custom/1.mp3"})
        self.assertIsNone(self.store.custom_audio(9999))


class CacheTests(StoreTestCase):
    def test_cache_round_trip_and_replace(self):
        self.assertIsNone(self.store.cache_get("missing"))
        self.store.cache_put("search:x", '{"a": 1}', 100.0)
        self.assertEqual(self.store.cache_get("search:x"),
                         {"body": '{"a": 1}', "saved_at": 100.0})
        self.store.cache_put("search:x", '{"a": 2}', 200.0)
        self.assertEqual(self.store.cache_get("search:x")["body"], '{"a": 2}')

    def test_legacy_metadata_is_packed_on_read_without_extending_its_lifetime(self):
        body = '{"lyrics":"' + "Música 夜 " * 200 + '"}'
        with closing(self.store.connect()) as db, db:
            db.execute("INSERT INTO external_cache VALUES (?,?,?)", ("lyrics:old", body, 100))
        self.assertEqual(self.store.cache_get("lyrics:old"), {"body": body, "saved_at": 100})
        with closing(sqlite3.connect(self.path)) as db, db:
            key, packed, stamp = db.execute("SELECT * FROM external_cache").fetchone()
            self.assertNotEqual(key, "lyrics:old")
            self.assertEqual(stamp, 100)
            self.assertEqual(zlib.decompress(packed).decode(), body)
            self.assertLess(len(packed), len(body.encode()))
            db.execute("INSERT INTO external_cache VALUES (?,?,?)", ("lyrics:old", "updated during rollback", 101))
        self.assertEqual(RequestsStore(self.path).cache_get("lyrics:old")["body"], "updated during rollback")

    def test_cache_reads_again_after_damaged_payload_and_evicts_oldest(self):
        self.store.cache_put("lyrics:1", "some lyrics", 1)
        with patch("downloads.requests_store.SEARCH_MAX_ENTRIES", 2):
            for stamp in (1, 2, 3):
                self.store.cache_put(f"catalog-search:{stamp}", "a search result", stamp)
        self.assertIsNone(self.store.cache_get("catalog-search:1"))
        self.assertIsNotNone(self.store.cache_get("lyrics:1"))
        with closing(sqlite3.connect(self.path)) as db, db:
            db.execute("UPDATE external_cache SET body=? WHERE saved_at=2", (b"truncated",))
        self.assertIsNone(self.store.cache_get("catalog-search:2"))
        self.store.cache_put("catalog-search:2", "recovered", 4)
        self.assertEqual(self.store.cache_get("catalog-search:2")["body"], "recovered")
        self.assertEqual(self.store.cache_get("catalog-search:3")["body"], "a search result")

    def test_cache_saved_at_supports_caller_side_ttl(self):
        # Callers expire entries by comparing saved_at to their own max
        # age; an old entry reads back as expired, a fresh one does not.
        now = time.time()
        self.store.cache_put("stale", "old", now - 90000)
        self.store.cache_put("fresh", "new", now)
        max_age = 86400
        self.assertGreaterEqual(now - self.store.cache_get("stale")["saved_at"], max_age)
        self.assertLess(now - self.store.cache_get("fresh")["saved_at"], max_age)


if __name__ == "__main__":
    unittest.main()
