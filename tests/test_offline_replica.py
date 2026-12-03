import hashlib
import json
import shutil
import sqlite3
import subprocess
import tempfile
import time
import unittest
from pathlib import Path
from unittest import mock

from fixture_environment import isolate_room_environment as setUpModule
from test_http_server import ServerFixture, server
from catalog import offline_replica
from catalog.catalog_store import CatalogStore
from catalog.collection_snapshot import create_snapshot, restore_snapshot


class OfflineReplicaTests(ServerFixture, unittest.TestCase):
    def test_permission_is_per_pairing_and_host_controlled(self):
        cookie = self.lan_device_cookie("offline-test-phone")
        headers = {"Cookie": cookie, "Origin": self.lan_origin()}
        allow = {"id": "offline-test-phone", "allowed": True}
        self.assertEqual(self.request(self.lan_port, "GET", "/api/replica", headers=headers)[0], 403)
        self.assertEqual(self.request(self.lan_port, "POST", "/api/devices/offline", allow, headers)[0], 403)
        self.assertEqual(self.request(self.loop_port, "POST", "/api/devices/offline", allow)[0], 200)
        self.assertEqual(self.request(self.lan_port, "GET", "/api/replica", headers=headers)[0], 200)
        other = self.lan_device_cookie("other-test-phone")
        self.assertEqual(self.request(self.lan_port, "GET", "/api/replica", headers={"Cookie": other})[0], 403)
        self.assertEqual(self.request(self.loop_port, "POST", "/api/devices/offline", {**allow, "allowed": False})[0], 200)
        self.assertEqual(self.request(self.lan_port, "GET", "/api/replica", headers=headers)[0], 403)

    def test_identity_belongs_to_music_collection_and_survives_a_portable_copy(self):
        first = offline_replica.collection_id(server.CONFIG.media_database)
        other = Path(self.tmp.name) / "other-room" / "media.sqlite3"
        self.assertNotEqual(offline_replica.collection_id(other), first)
        snapshot = Path(self.tmp.name) / "replica-snapshot.sqlite3"
        create_snapshot(self.config_path, snapshot)
        restored = Path(self.tmp.name) / "restored-room"
        restore_snapshot(snapshot, restored)
        self.assertEqual(offline_replica.collection_id(restored / "collection.sqlite3"), first)

    def test_reused_custom_request_number_keeps_both_recordings(self):
        root = Path(self.tmp.name)
        first = root / "first.mp3"
        second = root / "second.mp3"
        first.write_bytes(b"previous original")
        second.write_bytes(b"different original")
        def key(path):
            entry = ("request:7", {"audio": "/api/audio/custom/7", "artist": "A", "title": "Song"}, path.name)
            return offline_replica.manifest([entry], "", root, None)["tracks"][0]["key"]
        self.assertNotEqual(key(first), key(second))

    @unittest.skipUnless(shutil.which("ffmpeg") and shutil.which("ffprobe"), "needs audio fixtures")
    def test_phone_original_survives_restart_and_replay_with_one_copy(self):
        cookie = self.lan_device_cookie("replica-roundtrip")
        headers = {"Cookie": cookie, "Origin": self.lan_origin()}
        self.request(self.loop_port, "POST", "/api/devices/offline", {"id": "replica-roundtrip", "allowed": True})
        def page():
            status, _, data = self.request(self.lan_port, "GET", "/api/replica", headers=headers)
            self.assertEqual(status, 200)
            return json.loads(data)
        original = Path(self.tmp.name) / "phone.mp3"
        subprocess.run(["ffmpeg", "-loglevel", "error", "-f", "lavfi", "-i", "sine=frequency=240:duration=2",
                        "-metadata", "title=Off Grid", "-metadata", "artist=Fixture", "-b:a", "320k", str(original)], check=True)
        payload = original.read_bytes()
        key = hashlib.sha256(payload).hexdigest()
        upload = {**headers, "Content-Type": "application/octet-stream", "X-Audio-Sha256": key,
                  "X-Audio-Suffix": ".mp3", "X-Audio-Title": "Off Grid", "X-Audio-Duration": "2",
                  "X-Listening-Collection": page()["collection"]}
        def send(changes=None):
            return self.request(self.lan_port, "POST", "/api/replica/original", raw=payload, headers={**upload, **(changes or {})})
        for changes in ({"X-Listening-Collection": "another"}, {"X-Audio-Sha256": "0" * 64},
                        {"X-Audio-Duration": "700"}, {"X-Audio-Title": "Oranges"}):
            self.assertEqual(send(changes)[0], 400)
        # A worker must use the active server config even when the caller has another one.
        unrelated = Path(self.tmp.name) / "unrelated.json"
        unrelated.write_text('{"audio_store": "files"}')
        with mock.patch.dict("os.environ", {"LISTENING_ROOM_CONFIG": str(unrelated)}):
            self.assertEqual(server.runner_environment()["LISTENING_ROOM_CONFIG"], str(self.config_path))
            for _ in range(2):
                status, _, data = send()
                self.assertEqual(status, 200, data)
            server.init(self.config_path)
            server.publish_audio_imports()
        self.assertEqual(server.MEDIA.store().count(), 1)
        result = page()
        self.assertEqual(result["collection"], upload["X-Listening-Collection"])
        self.assertEqual(len(result["tracks"]), 1)
        track = result["tracks"][0]
        self.assertEqual(track["key"], "phone:" + key)
        self.assertEqual(track["original"], {"hash": key, "size": len(payload), "suffix": ".mp3"})
        route = track["audio"].replace("/api/audio/", "/api/replica/audio/")
        self.assertEqual(self.request(self.lan_port, "GET", route, headers=headers)[0], 409)
        self.assertEqual(self.request(self.lan_port, "GET", route, headers=upload)[2], payload)
        self.request(self.loop_port, "POST", "/api/devices/offline", {"id": "replica-roundtrip", "allowed": False})
        self.assertEqual(self.request(self.lan_port, "GET", route, headers=upload)[0], 403)
        self.assertEqual(self.request(self.lan_port, "GET", track["audio"], headers=headers)[2], payload)


class IdentityIndexTests(unittest.TestCase):
    """ADR 0017: replica identities resolve back to play-event rows."""

    class Catalog:
        def __init__(self, records):
            self.records = records

        def active_record_at(self, index):
            record = self.records[index - 1]
            return record if record["active"] else None

    class Requests:
        def __init__(self, rows):
            self.rows = rows

        def replica_customs(self, after, limit):
            return [row for row in self.rows if row["id"] > after][:limit]

    def test_track_phone_and_request_identities(self):
        root = Path(tempfile.mkdtemp())
        (root / "song.mp3").write_bytes(b"custom original")
        records = [
            {"index": 1, "key": "key-1", "active": True, "length": 200},
            {"index": 2, "key": "urn:listening:phone:" + "a" * 64, "active": True, "length": 90},
            {"index": 3, "key": "key-3", "active": False, "length": 10},
        ]
        rows = [{"id": 7, "artist": "A", "title": "Song", "length": 12, "audio_path": "song.mp3"}]
        index = offline_replica.identity_index(self.Catalog(records), self.Requests(rows), root)
        track = index["track:" + hashlib.sha256(b"key-1").hexdigest()]
        self.assertEqual((track["ref"], track["track_index"], track["record_key"], track["duration"]),
                         ("1", 1, "key-1", 200))
        phone = index["phone:" + "a" * 64]
        self.assertEqual(phone["record_key"], "urn:listening:phone:" + "a" * 64)
        self.assertEqual(phone["track_index"], 2)
        self.assertNotIn("track:" + hashlib.sha256(b"key-3").hexdigest(), index)
        entry = ("request:7", {"audio": "/api/audio/custom/7", "artist": "A", "title": "Song"}, "song.mp3")
        manifest_key = offline_replica.manifest([entry], "", root, None)["tracks"][0]["key"]
        self.assertEqual(index[manifest_key]["request_id"], 7)
        self.assertEqual(index[manifest_key]["ref"], "custom-7")


class ReplicaListensTests(ServerFixture, unittest.TestCase):
    """ADR 0017: a phone reports the listens it heard offline."""

    @classmethod
    def setUpClass(cls):
        super().setUpClass()
        records = [{"index": index, "key": f"key-{index}", "uri": f"uri-{index}",
                    "artist": f"Artist {index}", "title": f"Title {index}", "album": "",
                    "length": 100 * index, "isrc": "", "first_playlist": "mix", "active": True}
                   for index in (1, 2)]
        store = CatalogStore(server.DB)
        store.write_build({"records": records, "playlists": {"mix": [1, 2]},
                           "issues": [], "covers": {}, "list_names": {"mix": "Mix"}})
        store.write_coverage([{"index": record["index"], "status": "verified",
                               "artist": record["artist"], "title": record["title"],
                               "uri": record["uri"], "path": "", "reason": ""}
                              for record in records])
        server.catalog.reload()
        server.catalog.refresh()

    def test_browser_receipts_respect_the_paired_device_offline_allowance(self):
        cookie = self.lan_device_cookie("browser-listens")
        headers = {"Cookie": cookie, "Origin": self.lan_origin(), "X-Listening-Account": "paired"}
        batch = {"listens": [{"id": "a" * 32, "phase": "started", "track": 1, "recording": "0" * 64,
                              "started": 1700000000, "listened": 0}]}
        route = "/api/hiking/listens"
        self.assertEqual(self.request(self.lan_port, "POST", route, batch, headers)[0], 403)
        self.request(self.loop_port, "POST", "/api/devices/offline", {"id": "browser-listens", "allowed": True})
        status, _, data = self.request(self.lan_port, "POST", route, batch, headers)
        self.assertEqual(status, 200, data)
        self.assertEqual(json.loads(data)["unknown"], ["a" * 32 + ":start"])

    def test_listens_are_gated_recorded_once_and_clamped(self):
        cookie = self.lan_device_cookie("listens-phone")
        headers = {"Cookie": cookie, "Origin": self.lan_origin()}
        batch = {"listens": [{"id": "listen-0001",
                              "key": "track:" + hashlib.sha256(b"key-1").hexdigest(),
                              "started": 1700000000.0, "listened": 250.0, "completed": True}]}
        self.assertEqual(self.request(self.lan_port, "POST", "/api/replica/listens", batch, headers)[0], 403)
        self.request(self.loop_port, "POST", "/api/devices/offline",
                     {"id": "listens-phone", "allowed": True})
        status, _, data = self.request(self.lan_port, "POST", "/api/replica/listens", batch, headers)
        self.assertEqual(status, 200, data)
        self.assertEqual(json.loads(data), {"accepted": ["listen-0001"], "duplicates": [], "unknown": []})
        self.assertEqual(server.play_events.stats("key-1"), (1, 1700000000.0))
        connection = sqlite3.connect(str(server.play_events.database))
        try:
            heard = connection.execute(
                "SELECT listened FROM play_events WHERE record_key = 'key-1' AND kind = 'completed'"
            ).fetchone()[0]
        finally:
            connection.close()
        # key-1 is 100 seconds long: the reported 250 heard seconds clamp to it.
        self.assertEqual(heard, 100.0)
        # A retried batch is a duplicate, never a second listen.
        status, _, data = self.request(self.lan_port, "POST", "/api/replica/listens", batch, headers)
        self.assertEqual(json.loads(data), {"accepted": [], "duplicates": ["listen-0001"], "unknown": []})
        self.assertEqual(server.play_events.stats("key-1")[0], 1)
        # An identity the room does not know is settled as unknown.
        unknown = {"listens": [{"id": "listen-0002", "key": "track:" + "0" * 64,
                                "started": 1700000000.0, "listened": 5.0, "completed": False}]}
        status, _, data = self.request(self.lan_port, "POST", "/api/replica/listens", unknown, headers)
        self.assertEqual(json.loads(data), {"accepted": [], "duplicates": [], "unknown": ["listen-0002"]})

    def test_future_timestamps_clamp_to_now(self):
        cookie = self.lan_device_cookie("listens-future-phone")
        headers = {"Cookie": cookie, "Origin": self.lan_origin()}
        self.request(self.loop_port, "POST", "/api/devices/offline",
                     {"id": "listens-future-phone", "allowed": True})
        batch = {"listens": [{"id": "listen-0003",
                              "key": "track:" + hashlib.sha256(b"key-2").hexdigest(),
                              "started": 4102444800.0, "listened": 10.0, "completed": True}]}
        status, _, data = self.request(self.lan_port, "POST", "/api/replica/listens", batch, headers)
        self.assertEqual(status, 200, data)
        self.assertEqual(json.loads(data)["accepted"], ["listen-0003"])
        # The phone's clock claimed 2100; the room keeps its own now.
        count, started = server.play_events.stats("key-2")
        self.assertEqual(count, 1)
        self.assertLessEqual(started, time.time())
        self.assertGreater(started, 1700000000.0)
