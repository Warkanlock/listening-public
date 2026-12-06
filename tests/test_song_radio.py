import http.client
import json
import random
import sys
import tempfile
import threading
import time
import unittest
from http.server import ThreadingHTTPServer
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent / "backend"))

from fixture_environment import isolate_room_environment as setUpModule
import server
from catalog.song_radio import RADIO_SIZE, select_radio_tracks
from downloads.requests_store import RequestsStore
from library.library_protocol import write_xspf


def record(index, artist=None, title=None, active=True):
    return {"index": index, "artist": artist if artist is not None else f"Artist {index}",
            "title": title or f"Song {index}",
            "album": "", "length": 200.0, "active": active}


class SelectRadioTracksTests(unittest.TestCase):
    def setUp(self):
        self.genres = {}
        self.playable_ids = set()

    def genre_of(self, row):
        return self.genres.get(row["index"], "")

    def playable(self, row):
        return row["index"] in self.playable_ids

    def select(self, records, seed):
        return select_radio_tracks(records, seed, self.genre_of, self.playable,
                                   rng=random.Random(7))

    def test_seed_first_and_size_capped(self):
        seed = record(1)
        self.genres = {index: "Rock" for index in range(1, 90)}
        records = [seed] + [record(index) for index in range(2, 90)]
        result = self.select(records, seed)
        self.assertEqual(result[0], seed)
        self.assertEqual(len(result), RADIO_SIZE)
        self.assertEqual(len({row["index"] for row in result}), RADIO_SIZE)

    def test_genre_tier_fills_before_strangers(self):
        seed = record(1)
        self.genres = {1: "Jazz", 2: "Jazz", 3: "Jazz", 4: "Metal", 5: "Metal"}
        records = [seed] + [record(index) for index in range(2, 6)]
        result = self.select(records, seed)
        self.assertEqual([row["index"] for row in result[1:3]], [2, 3])
        self.assertEqual({row["index"] for row in result}, {1, 2, 3, 4, 5})

    def test_artist_tier_beats_catalog_when_genre_unknown(self):
        seed = record(1, artist="Seed Artist")
        records = [seed, record(2, artist="Seed Artist"), record(3, artist="Other"),
                   record(4, artist="Seed Artist"), record(5, artist="Other")]
        result = self.select(records, seed)
        self.assertEqual({row["index"] for row in result[1:3]}, {2, 4})

    def test_artist_cap_keeps_variety(self):
        seed = record(1, artist="Seed Artist")
        self.genres = {index: "Pop" for index in range(1, 30)}
        records = [seed] + [record(index, artist="One Voice") for index in range(2, 12)]
        records += [record(index, artist=f"Artist {index}") for index in range(12, 30)]
        result = self.select(records, seed)
        self.assertLessEqual(sum(1 for row in result if row["artist"] == "One Voice"), 3)

    def test_playable_songs_lead_each_tier(self):
        seed = record(1)
        self.genres = {index: "Folk" for index in range(1, 12)}
        self.playable_ids = {9, 10, 11}
        records = [seed] + [record(index) for index in range(2, 12)]
        result = self.select(records, seed)
        self.assertEqual({row["index"] for row in result[1:4]}, {9, 10, 11})

    def test_inactive_records_are_skipped(self):
        seed = record(1)
        records = [seed, record(2, active=False), record(3)]
        result = self.select(records, seed)
        self.assertEqual([row["index"] for row in result], [1, 3])


class BatchFormatTests(unittest.TestCase):
    def test_batch_requests_search_any_supported_format(self):
        with tempfile.TemporaryDirectory() as folder:
            store = RequestsStore(str(Path(folder) / "requests.sqlite3"))
            track = record(7)
            self.assertEqual(store.queue_tracks([track]), 1)
            row = store.by_track()[7]
            self.assertEqual(row["status"], "queued")
            self.assertEqual(row["requested_format"], "any_format")


class SongRadioEndpointTests(unittest.TestCase):
    """POST /api/playlists/radio over real HTTP, in the playlist
    merge harness shape: real list files, a real library build."""

    def setUp(self):
        self.folder = tempfile.TemporaryDirectory()
        self.addCleanup(self.folder.cleanup)
        base = Path(self.folder.name)
        self.workspace = base / "room"
        self.lists = self.workspace / "lists"
        self.lists.mkdir(parents=True)
        self.config_dir = base / "config"
        self.config_dir.mkdir()
        rows = [{"title": title, "artist": artist, "album": "", "duration_ms": 180000,
                 "identifier": "", "isrc": "", "image": "", "location": ""}
                for title, artist in (("Seed Song", "Seed Artist"),
                                      ("Second Song", "Other Artist"),
                                      ("Third Song", "Seed Artist"),
                                      ("Fourth Song", "Fourth Artist"),
                                      ("Seed Song!", "Punctual Artist"))]
        (self.lists / "seedbed.xspf").write_text(write_xspf("Seedbed", rows), encoding="utf-8")
        config_path = self.config_dir / "config.json"
        config_path.write_text(json.dumps(
            {"folder": str(self.workspace), "lists_folder": str(self.lists),
             "source_files": [], "source_folders": []}), encoding="utf-8")
        server.init(config_path)
        server.refresh_library(force=True)
        self.httpd = ThreadingHTTPServer(("127.0.0.1", 0), server.Handler)
        self.addCleanup(self.httpd.server_close)
        self.addCleanup(self.httpd.shutdown)
        threading.Thread(target=self.httpd.serve_forever, daemon=True).start()
        self.port = self.httpd.server_address[1]
        self.seed = next(row for row in server.catalog.records if row["title"] == "Seed Song")

    def wait_for_file(self, path):
        # The endpoint publishes the list on a thread (publishing
        # reconciles the whole library in production), so the file
        # lands shortly after the response, not inside it.
        for _ in range(200):
            if path.exists():
                return
            time.sleep(0.05)
        self.fail(f"{path} was not published")

    def post_radio(self, body):
        connection = http.client.HTTPConnection("127.0.0.1", self.port, timeout=30)
        connection.request("POST", "/api/playlists/radio", json.dumps(body),
                           {"Content-Type": "application/json"})
        response = connection.getresponse()
        payload = json.loads(response.read() or b"{}")
        connection.close()
        return response.status, payload

    def test_radio_writes_a_portable_playlist_with_the_seed_first(self):
        status, data = self.post_radio({"track_id": self.seed["index"]})
        self.assertEqual(status, 200)
        self.assertEqual(data["name"], "Seed Song · Radio")
        self.assertEqual(data["tracks"], 5)
        written = self.lists / f"{data['playlist']}.xspf"
        self.wait_for_file(written)
        # The endpoint does not refresh inline; the maintenance
        # watchdog's build adopts the list. Simulate that build.
        server.refresh_library(force=True)
        indices = server.catalog.playlists[data["playlist"]]
        titles = [server.catalog.records[index - 1]["title"] for index in indices]
        self.assertEqual(titles[0], "Seed Song")
        self.assertEqual(set(titles), {"Seed Song", "Second Song", "Third Song",
                                       "Fourth Song", "Seed Song!"})

    def test_colliding_seed_titles_get_separate_radios(self):
        status, first = self.post_radio({"track_id": self.seed["index"]})
        self.assertEqual(status, 200)
        # The collision guard reads the first radio's file, so it
        # must be published before the second seed starts.
        self.wait_for_file(self.lists / f"{first['playlist']}.xspf")
        other = next(row for row in server.catalog.records if row["title"] == "Seed Song!")
        status, second = self.post_radio({"track_id": other["index"]})
        self.assertEqual(status, 200)
        self.assertNotEqual(first["playlist"], second["playlist"])
        self.wait_for_file(self.lists / f"{second['playlist']}.xspf")
        # Re-starting the first seed still lands on its own radio.
        status, again = self.post_radio({"track_id": self.seed["index"]})
        self.assertEqual(status, 200)
        self.assertEqual(again["playlist"], first["playlist"])

    def test_radio_reports_not_synced_until_the_library_adopts_it(self):
        # The endpoint answers as soon as the list is written; the
        # library build that adopts it runs outside the request (the
        # maintenance watchdog in production), so a new radio reports
        # synced False and a re-started one, already in the catalog,
        # reports True.
        status, data = self.post_radio({"track_id": self.seed["index"]})
        self.assertEqual(status, 200)
        self.assertFalse(data["synced"])
        self.wait_for_file(self.lists / f"{data['playlist']}.xspf")
        server.refresh_library(force=True)
        status, again = self.post_radio({"track_id": self.seed["index"]})
        self.assertEqual(status, 200)
        self.assertTrue(again["synced"])

    def test_radio_avoids_a_stem_with_a_publish_in_flight(self):
        # A colliding seed whose radio is still publishing (its file
        # has not landed yet) diverts the new radio to its own stem.
        server.RADIO_PUBLISHING["Seed_Song_Radio"] = ("Seed Song! · Radio", 1)
        self.addCleanup(server.RADIO_PUBLISHING.pop, "Seed_Song_Radio", None)
        status, data = self.post_radio({"track_id": self.seed["index"]})
        self.assertEqual(status, 200)
        self.assertEqual(data["playlist"], f"Seed_Song_Radio_{self.seed['index']}")
        self.wait_for_file(self.lists / f"{data['playlist']}.xspf")

    def test_radio_rejects_an_unknown_song(self):
        status, _data = self.post_radio({"track_id": 99999})
        self.assertEqual(status, 400)


if __name__ == "__main__":
    unittest.main()
