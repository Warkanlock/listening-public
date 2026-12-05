import contextlib
import io
import json
import os
import shutil
import socketserver
import subprocess
import tempfile
import threading
import unittest
from pathlib import Path
from unittest import mock

from fixture_environment import isolate_room_environment as setUpModule
from test_runner_reliability import WorkspaceTestCase, runner
from downloads import engine_contract


class EngineRunnerTests(WorkspaceTestCase):
    def setUp(self):
        super().setUp()
        self.staging = self.root / "engine-staging"
        self.staging.mkdir()
        socket_dir = tempfile.TemporaryDirectory(prefix="listening-engine-", dir="/tmp")
        self.addCleanup(socket_dir.cleanup)
        environment = {"LISTENING_ENGINE_SOCKET": socket_dir.name + "/fleet.sock",
                       "LISTENING_ENGINE_STAGING": str(self.staging)}
        self.enterContext(mock.patch.dict(os.environ, environment))
        self.enterContext(mock.patch.object(runner, "MIN_FREE", 0))
        self.selection = {"search": "fixture-catalog", "fetch": "fixture-fetch"}
        (self.root / "settings.json").write_text(json.dumps({"download_engines": self.selection}))
        self.requests = []
        self.mode = "normal"
        self.media = {}

        tests = self

        class Handler(socketserver.StreamRequestHandler):
            def handle(self):
                request = json.loads(self.rfile.readline())
                response = tests.respond(request)
                self.wfile.write(json.dumps(response).encode() + b"\n")

        manager = socketserver.UnixStreamServer(environment["LISTENING_ENGINE_SOCKET"], Handler)
        thread = threading.Thread(target=manager.serve_forever, daemon=True)
        thread.start()
        self.addCleanup(thread.join, 2)
        self.addCleanup(manager.server_close)
        self.addCleanup(manager.shutdown)

    def respond(self, request):
        self.requests.append(request)
        action = request["action"]
        if action == "status":
            return {"ok": True, "health_check": self.mode != "old-manager", "engines": [
                {"id": role, "capabilities": [capability], "enabled": True, "ready": True,
                 "sources": {capability: ["unrelated" if self.mode == "incompatible" and capability == "fetch"
                                          else "fixture"]}}
                for capability, role in self.selection.items()
            ]}
        if action == "search":
            if self.mode == "empty":
                return {"ok": True, "candidates": []}
            if self.mode == "login":
                return {"ok": False, "code": "login_unavailable", "error": "sensitive provider text"}
            if self.mode == "interrupted" or (self.mode == "second" and request["recording"]["id"] == "key-2"):
                return {"ok": False, "retryable": True, "error": "sensitive provider text"}
            source = "undeclared" if self.mode == "undeclared" else "fixture"
            return {"ok": True, "candidates": [{"source": source, "id": name}
                                               for name in self.media]}
        if action == "health":
            if self.mode == "health-busy" and request["engine"] == self.selection["fetch"]:
                return {"ok": False, "code": "busy", "error": "sensitive provider text"}
            return {"ok": True}
        if action == "fetch" and request["candidate"]["id"] == "slow-peer.mp3":
            return {"ok": False, "code": "timeout", "retryable": True}
        folder = self.staging / request["job"]
        name = request["candidate"]["id"]
        if self.mode == "progress" and request.get("report_progress"):
            (folder / engine_contract.PROGRESS_FILE).write_text("46")
            self.progress_received.wait(3)
        if self.mode == "traversal":
            return {"ok": True, "file": "../" + name}
        if self.mode == "symlink":
            (folder / name).symlink_to(self.media[name])
        else:
            shutil.copyfile(self.media[name], folder / name)
        return {"ok": True, "file": name}

    def test_progress_is_available_before_the_manager_returns_the_file(self):
        self.mode = "progress"
        self.progress_received = threading.Event()
        fixture = self.root / "example.mp3"
        fixture.write_bytes(b"fixture")
        self.media = {fixture.name: fixture}
        percentages = []

        def progress(percent):
            percentages.append(percent)
            self.progress_received.set()

        with engine_contract.fetch_recording(
                self.selection, {"formats": [".mp3"]}, state=self.state, free_bytes=lambda: 512,
                reserve=0, estimate=7, timeout=10, accept=lambda path, remaining: path.read_bytes() == b"fixture",
                chosen={"source": "fixture", "id": fixture.name}, on_progress=progress) as result:
            self.assertIsNotNone(result)
            self.assertEqual(percentages, [46])
        self.assertEqual(list(self.staging.iterdir()), [])

    def test_progress_ignores_a_directory_and_closes_its_descriptor(self):
        (self.staging / engine_contract.PROGRESS_FILE).mkdir()
        before = len(list(Path("/dev/fd").iterdir()))
        for _ in range(8):
            self.assertIsNone(engine_contract.read_transfer_percent(self.staging))
        self.assertEqual(len(list(Path("/dev/fd").iterdir())), before)

    def test_status_requires_both_selected_capabilities(self):
        self.assertTrue(engine_contract.engines_ready({"download_engines": self.selection}))
        self.assertFalse(engine_contract.engines_ready({"download_engines": {"search": "fixture-catalog"}}))
        self.assertEqual(engine_contract.engine_selection({}), {})
        self.assertEqual(engine_contract.engine_selection({"download_engines": None}), {})
        self.assertEqual(self.requests[0]["server_release"], engine_contract.release_version(engine_contract.ROOT))

    def test_listener_summary_omits_manager_details_and_checks_source_compatibility(self):
        settings = {"download_engines": self.selection}
        engines = self.respond({"action": "status"})["engines"]
        engines[0].update(version="1.0", previous={"image": "private"}, configured_settings=["password"])
        with mock.patch.object(engine_contract, "manager_call", return_value={"engines": engines}) as status:
            summary = engine_contract.source_summary(settings)
            status.assert_called_once_with("status")
        self.assertEqual(summary["state"], "ready")
        self.assertTrue(summary["inventory_available"])
        with mock.patch.object(engine_contract, "manager_call", side_effect=engine_contract.EngineError("Offline")):
            unselected = engine_contract.source_summary({})
        self.assertEqual(unselected["state"], "unconfigured")
        self.assertFalse(unselected["inventory_available"])
        self.assertEqual(summary["selection"], self.selection)
        self.assertEqual(set(summary["installed"][0]), {"id", "version", "capabilities", "enabled", "ready", "sources"})
        self.mode = "incompatible"
        self.assertEqual(engine_contract.source_summary(settings)["state"], "unavailable")
        self.assertEqual(engine_contract.source_summary({})["state"], "unconfigured")
        self.assertEqual(engine_contract.source_summary({"download_engines": {}})["state"], "unconfigured")

    def test_health_checks_selected_providers_without_searching_or_transferring(self):
        self.mode = "health-busy"
        result = engine_contract.extension_health({"download_engines": self.selection})
        self.assertEqual([check["state"] for check in result["checks"][-2:]], ["ready", "unverified"])
        self.assertEqual([request["action"] for request in self.requests], ["status", "health", "health"])
        self.assertNotIn("sensitive provider text", str(result))

    def test_health_never_runs_the_legacy_manager_test_action(self):
        self.mode = "old-manager"
        result = engine_contract.extension_health({"download_engines": self.selection})
        self.assertEqual(result["checks"][-1]["state"], "unverified")
        self.assertEqual([request["action"] for request in self.requests], ["status"])

    def test_selected_source_pause_prevents_search_when_only_the_fetcher_is_paused(self):
        engines = self.respond({"action": "status"})["engines"]
        settings = {"download_engines": self.selection}
        deadline = int(engine_contract.time.time()) + 300
        engines.append({**engines[1], "id": "another-fetcher", "retry_at": deadline + 600})
        with mock.patch.object(engine_contract, "manager_call", return_value={"engines": engines}):
            self.assertEqual(engine_contract.source_summary(settings)["state"], "ready")
            engines[1]["retry_at"] = deadline
            self.assertEqual(engine_contract.source_summary(settings)["retry_at"], deadline)
            self.assertEqual(engine_contract.source_summary(settings)["state"], "cooldown")
            self.assertTrue(engine_contract.engines_ready(settings))
            self.assertFalse(engine_contract.engines_ready(settings, for_acquisition=True))
            with self.assertRaisesRegex(engine_contract.EngineError, "requests stay queued"):
                engine_contract.selected_engine_sources(self.selection, for_acquisition=True)

    def test_incompatible_sources_pause_before_search_and_keep_the_cursor(self):
        record = self.record(1, "First Light")
        self.write_manifest([record])
        self.mode = "incompatible"
        self.assertFalse(engine_contract.engines_ready({"download_engines": self.selection}))
        self.assertFalse(runner.run_batch(0, 1))
        self.assertEqual(runner.cursor_offset(), 0)
        self.retryable_download_error(record)
        self.assertTrue(all(request["action"] == "status" for request in self.requests))

    def test_undeclared_candidate_source_never_reaches_the_fetcher(self):
        record = self.record(1, "First Light")
        self.write_manifest([record])
        self.media["first-light.flac"] = self.root / "ignored.flac"
        self.mode = "undeclared"
        self.retryable_download_error(record)
        self.assertEqual([request["action"] for request in self.requests], ["status", "search"])

    def test_source_login_failure_keeps_request_and_shows_room_owned_recovery(self):
        record = self.record(1, "First Light")
        self.mode = "login"
        reason = self.retryable_download_error(record)
        self.assertIn("sign in", reason)
        self.assertIn("Extensions", reason)
        self.assertNotIn("sensitive provider text", reason)

    def test_empty_search_finishes_without_attempting_a_transfer(self):
        self.mode = "empty"
        record = self.record(1, "First Light")
        self.assertEqual(self.assert_download(record, status="not_found"), ("not_found", "No copy found", ""))
        self.assertIn("search", [request["action"] for request in self.requests])
        self.assertNotIn("fetch", [request["action"] for request in self.requests])

    def test_transient_failure_leaves_current_track_and_request_pending(self):
        record = self.record(1, "First Light")
        self.write_manifest([record])
        self.write_cursor(0)
        self.mode = "interrupted"
        self.assertFalse(runner.run_batch(0, 1))
        self.assertEqual(runner.cursor_offset(), 0)
        error = self.retryable_download_error(record)
        self.assertNotIn("sensitive provider text", error)

    def test_room_without_selected_plugins_keeps_its_download_cursor(self):
        self.write_manifest([self.record(1, "First Light")])
        (self.root / "settings.json").write_text("{}")
        self.assertFalse(runner.run_batch(0, 1))
        self.assertEqual(runner.cursor_offset(), 0)
        self.assertEqual(self.requests, [])

    def test_bulk_resumes_at_the_first_unfinished_recording(self):
        self.write_manifest([self.record(1, "First Light"), self.record(2, "Second Light")])
        self.mode = "second"
        self.assertFalse(runner.run_batch(0, 2))
        self.assertEqual(runner.cursor_offset(), 1)

        self.requests.clear()
        self.mode = "empty"
        self.assertTrue(runner.run_batch(runner.cursor_offset(), 1))
        self.assertEqual(runner.cursor_offset(), 2)
        self.assertEqual([request["recording"]["id"] for request in self.requests
                          if request["action"] == "search"], ["key-2"])

    def test_scoped_retry_preserves_the_job_and_attempted_recording_keys(self):
        records = [self.record(1, "First Light"), self.record(2, "Second Light")]
        self.write_manifest(records, playlists={"mix": [1, 2]})
        queue = runner.JobQueue(runner.host_database(runner.REQUESTS_DB, runner.STATE))
        job = queue.enqueue("downloads", {"type": "list", "id": "mix"})
        queue.mark_running(job["id"])
        self.mode = "second"
        with mock.patch.dict(os.environ, {"LISTENING_DOWNLOAD_JOB_ID": str(job["id"])}):
            runner.run_scoped("mix")
            progress = queue.get(job["id"])["progress"]
            self.assertEqual(progress["scoped_attempted"], ["key-1"])
            self.assertTrue(progress["engine_retry"])
            queue.record_progress(job["id"], {"scoped_attempted": progress["scoped_attempted"]})
            self.requests.clear()
            self.mode = "normal"
            runner.run_scoped("mix")
        self.assertEqual([request["recording"]["id"] for request in self.requests
                          if request["action"] == "search"], ["key-2"])
        self.assertEqual(queue.get(job["id"])["progress"]["scoped_attempted"], ["key-1", "key-2"])

    def test_storage_reserve_pauses_the_same_managed_job_before_search(self):
        self.write_manifest([self.record(1, "First Light")])
        queue = runner.JobQueue(runner.host_database(runner.REQUESTS_DB, runner.STATE))
        job = queue.enqueue("downloads", {"type": "all"})
        queue.mark_running(job["id"])
        with mock.patch.dict(os.environ, {"LISTENING_DOWNLOAD_JOB_ID": str(job["id"])}), mock.patch.object(
                runner, "free_bytes", return_value=0):
            self.assertFalse(runner.run_batch(0, 1))
        self.assertEqual(runner.cursor_offset(), 0)
        self.assertIn("free space", queue.get(job["id"])["progress"]["engine_retry"])
        self.assertEqual(self.requests, [])

    def test_requests_pause_without_losing_the_request_or_job_id(self):
        record = self.record(1, "First Light")
        self.write_manifest([record])
        store = runner.requests_store()
        request = store.enqueue(1, record["artist"], record["title"], record["album"], 200, "")
        queue = runner.JobQueue(runner.host_database(runner.REQUESTS_DB, runner.STATE))
        job = queue.enqueue("requests", {})
        queue.mark_running(job["id"])
        self.mode = "login"
        with mock.patch.dict(os.environ, {"LISTENING_DOWNLOAD_JOB_ID": str(job["id"])}):
            runner.run_requests()
        self.assertEqual(store.get(request)["status"], "queued")
        self.assertEqual(store.get(request)["retry_count"], 0)
        self.assertTrue(queue.get(job["id"])["progress"]["engine_retry"])

    def test_refuses_provider_path_escape_and_symlinks(self):
        record = self.record(1, "First Light")
        self.write_manifest([record])
        external = self.root / "audio-outside-staging.flac"
        external.write_bytes(b"not for the runner")
        self.media["example.flac"] = external
        for mode in ("traversal", "symlink"):
            with self.subTest(mode=mode):
                self.mode = mode
                self.retryable_download_error(record)
                self.assertEqual(list(self.staging.iterdir()), [])
                self.assertEqual(external.read_bytes(), b"not for the runner")

    def make_audio(self, filename, title, *, duration=1, artist=""):
        path = self.root / filename
        codec = {
            ".flac": ["-c:a", "flac"],
            ".mp3": ["-c:a", "libmp3lame", "-b:a", "256k"],
            ".m4a": ["-c:a", "aac", "-b:a", "320k"],
        }[path.suffix]
        subprocess.run(["ffmpeg", "-nostdin", "-loglevel", "error", "-f", "lavfi",
                        "-i", f"anoisesrc=d={duration}:c=white", "-ac", "2", *codec,
                        "-metadata", f"title={title}", "-metadata", f"artist={artist}", str(path)], check=True)
        self.media[filename] = path

    @unittest.skipUnless(shutil.which("ffmpeg") and shutil.which("ffprobe"), "FFmpeg required")
    def test_bulk_verifies_owned_staging_and_request_recovers_without_another_fetch(self):
        record = self.record(1, "First Light", length=1)
        self.write_manifest([record])
        self.make_audio("candidate-with-no-title.mp3", "")
        self.make_audio("first-light.mp3", "First Light")
        self.assertTrue(runner.run_batch(0, 1))
        self.assertEqual(runner.cursor_offset(), 1)
        search = next(request for request in self.requests if request["action"] == "search")
        self.assertEqual(search["recording"]["formats"][0], ".mp3")
        self.assertEqual(search["engine"], "fixture-catalog")
        self.assertEqual([request["candidate"]["id"] for request in self.requests if request["action"] == "fetch"],
                         ["candidate-with-no-title.mp3", "first-light.mp3"])
        self.assertEqual(self.run_report()["verified"], 1)
        self.assertEqual(len(list(self.library.glob("*.mp3"))), 1)
        self.assertEqual(list(self.staging.iterdir()), [])

        self.make_audio("first-light.flac", "First Light")
        with mock.patch.object(runner, "audio_store_mode", return_value="database"):
            status, _, path = self.assert_download(record)
            self.assertTrue(path.startswith("blob:"))
            requests = len(self.requests)
            self.assertEqual(self.assert_download(record)[2], path)
            self.assertEqual(len(self.requests), requests)

    @unittest.skipUnless(shutil.which("ffmpeg") and shutil.which("ffprobe"), "FFmpeg required")
    def test_fetch_timeout_retries_another_peer_and_preserves_the_job_if_none_succeeds(self):
        record = self.record(1, "First Light", length=1)
        self.write_manifest([record])
        self.media["slow-peer.mp3"] = None
        self.assertFalse(runner.run_batch(0, 1))
        self.assertEqual(runner.cursor_offset(), 0)
        self.assertEqual(list(self.staging.iterdir()), [])

        self.make_audio("first-light.mp3", "First Light")
        self.assertTrue(runner.run_batch(0, 1))
        self.assertEqual(runner.cursor_offset(), 1)
        self.assertEqual(self.run_report()["verified"], 1)
        self.assertEqual(list(self.staging.iterdir()), [])

    @unittest.skipUnless(shutil.which("ffmpeg") and shutil.which("ffprobe"), "FFmpeg required")
    def test_mp3_retry_downloads_and_decodes_through_the_selected_engine(self):
        record = self.record(1, "First Light", length=2)
        self.write_manifest([record])
        self.make_audio("first-light.mp3", "First Light", duration=2)
        store = runner.requests_store()
        row, _ = store.create_or_find(1, record["artist"], record["title"], record["album"],
                                      2, "", individual=True)
        store.confirm_format(row["id"], "any_lossless", 0)
        self.mode = "empty"
        runner.run_requests()
        self.assertEqual(store.get(row["id"])["status"], "not_found")

        self.mode = "normal"
        store.confirm_format(row["id"], "mp3", 1)
        with mock.patch.object(runner, "decode_audio", wraps=runner.decode_audio) as decode:
            runner.run_requests()
            decode.assert_called_once()
        result = store.get(row["id"])
        self.assertEqual((result["status"], result["requested_format"]), ("downloaded", "mp3"))
        searches = [item["recording"]["formats"] for item in self.requests if item["action"] == "search"]
        self.assertEqual(searches, [[".flac", ".m4a"], [".mp3"]])

    @unittest.skipUnless(shutil.which("ffmpeg") and shutil.which("ffprobe"), "FFmpeg required")
    def test_lossy_request_lands_aac_through_the_selected_engine_when_mp3_is_absent(self):
        record = self.record(1, "First Light", length=2)
        self.write_manifest([record])
        self.make_audio("first-light.m4a", "First Light", duration=2)
        store = runner.requests_store()
        row, _ = store.create_or_find(1, record["artist"], record["title"], record["album"],
                                      2, "", individual=True)
        store.confirm_format(row["id"], "any_lossy", 0)
        with mock.patch.object(runner, "decode_audio", wraps=runner.decode_audio) as decode:
            runner.run_requests()
            decode.assert_called_once()
        result = store.get(row["id"])
        self.assertEqual((result["status"], result["requested_format"]), ("downloaded", "any_lossy"))
        search = next(item["recording"] for item in self.requests if item["action"] == "search")
        self.assertEqual((search["formats"], search["preferred_format"]), ([".mp3", ".m4a"], "mp3"))
        self.assertEqual(runner.probe(self.library / result["audio_path"])["codec"], "aac")

    @unittest.skipUnless(shutil.which("ffmpeg") and shutil.which("ffprobe"), "FFmpeg required")
    def test_uncertain_copy_waits_for_review_then_uses_the_selected_candidate(self):
        record = self.record(1, "First Light", length=2)
        self.write_manifest([record])
        self.make_audio("good.mp3", "First Light", duration=2)
        store = runner.requests_store()
        row, _ = store.create_or_find(1, record["artist"], record["title"], record["album"], 2, "", individual=True)
        request_id = row["id"]
        row, _ = store.confirm_format(request_id, "mp3", 0)
        candidate = {"source": "fixture", "id": "good.mp3", "label": "First Light.mp3", "recommended": False}
        with mock.patch.object(engine_contract, "search_recording", return_value=[candidate]):
            runner.run_requests()
        review = store.get(request_id)
        self.assertTrue(review["copy_review"])
        self.assertFalse(any(call["action"] == "fetch" for call in self.requests))
        recording = engine_contract.request_recording(review, record, "mp3")
        matches = store.review_matches(request_id, "mp3", 1, recording, self.selection)
        store.confirm_format(request_id, "mp3", 1, matches[0]["key"])
        runner.run_requests()
        self.assertEqual(store.get(request_id)["status"], "downloaded")

    @unittest.skipUnless(shutil.which("ffmpeg") and shutil.which("ffprobe"), "FFmpeg required")
    def test_selected_copy_transfers_exact_candidate_and_still_checks_the_title(self):
        record = self.record(1, "First Light", length=2)
        self.write_manifest([record])
        self.make_audio("good.mp3", "First Light", duration=2)
        self.make_audio("wrong.mp3", "Unrelated Song", duration=2)
        shutil.copyfile(self.media["good.mp3"], self.library / "1 - existing.mp3")
        store = runner.requests_store()
        row, _ = store.create_or_find(1, record["artist"], record["title"], record["album"],
                                      2, "", individual=True)
        request_id = row["id"]
        earlier = runner.STATE / "requests" / "verified" / str(request_id) / "incoming-earlier.mp3"
        earlier.parent.mkdir(parents=True)
        shutil.copyfile(self.media["good.mp3"], earlier)
        for revision, index, expected in ((0, 1, "copy_unavailable"), (1, 0, "ready")):
            current = store.get(request_id)
            recording = engine_contract.request_recording(current, record, "mp3")
            matches = store.save_copy_matches(request_id, "mp3", revision, recording, self.selection,
                                              [{"source": "fixture", "id": name} for name in self.media])
            store.confirm_format(request_id, "mp3", revision, matches[index]["key"])
            runner.run_requests()
            self.assertEqual(store.get(request_id)["request_state"], expected)
        operations = [(call["action"], call.get("candidate", {}).get("id"))
                      for call in self.requests if call["action"] in ("search", "fetch")]
        self.assertEqual(operations, [("fetch", "wrong.mp3"), ("fetch", "good.mp3")])

    def test_copy_search_sends_title_and_artist_and_omits_unrelated_peers(self):
        record = self.record(1, "Aurora", length=2)
        recording = engine_contract.engine_recording(record, record["title"], [".mp3"], "mp3")
        respond = self.respond
        def listed(request):
            if request["action"] != "search":
                return respond(request)
            self.requests.append(request)
            return {"ok": True, "candidates": [
                {"id": "unrelated", "source": "fixture", "label": "Other Artist - Aurora.mp3", "recommended": False},
                {"id": "match", "source": "fixture", "label": "Aurora.mp3", "recommended": False,
                 "identity_match": True},
            ]}
        with mock.patch.object(self, "respond", side_effect=listed):
            copies = engine_contract.search_recording(self.selection, recording)
        search = next(call for call in self.requests if call["action"] == "search")
        self.assertEqual(search["recording"]["search_query"], "aurora artist 1")
        self.assertEqual([copy["id"] for copy in copies], ["match"])

    def test_simplify_title_strips_only_trailing_version_descriptors(self):
        cases = {
            "Starter - Remastered in 192 KHz": "Starter",
            "2000 Blacks Got to Be Free - Edit": "2000 Blacks Got to Be Free",
            "A Felicidade (Vocal Version)": "A Felicidade",
            "Song - Radio Edit": "Song",
            "Song - Single Version": "Song",
            "Song - Radio Mix": "Song",
            "Song (Extended Mix)": "Song",
            "Song (2011 Remaster)": "Song",
            "Karina (Domingo no Grajaú)": "Karina (Domingo no Grajaú)",
            "Song - My Version of You": "Song - My Version of You",
            "Song - A Version of Events": "Song - A Version of Events",
            "Song (Mix Tape)": "Song (Mix Tape)",
            "Edit the Sad Parts": "Edit the Sad Parts",
            "Song - Part 2": "Song - Part 2",
            "Song - Live": "Song - Live",
            "因果": "因果",
        }
        for title, expected in cases.items():
            with self.subTest(title=title):
                self.assertEqual(engine_contract.simplify_title(title), expected)

    def test_search_query_uses_the_simplified_title_and_first_artist(self):
        cases = (
            ("Starter - Remastered in 192 KHz", "Lucio Dalla", "starter lucio dalla"),
            ("2000 Blacks Got to Be Free - Edit", "Fela Kuti, Roy Ayers",
             "2000 blacks got to be free fela kuti"),
            ("A Felicidade (Vocal Version)", "Antônio Carlos Jobim, Luiz Bonfá",
             "a felicidade antônio carlos jobim"),
            ("Bem Bom", "Liniker e os Caramelows, Liniker, Caramelows, Mahmundi",
             "bem bom liniker e os caramelows"),
        )
        respond = self.respond

        def listed(request):
            if request["action"] != "search":
                return respond(request)
            self.requests.append(request)
            return {"ok": True, "candidates": []}

        with mock.patch.object(self, "respond", side_effect=listed):
            for title, artist, expected in cases:
                with self.subTest(title=title):
                    record = {"key": 7, "title": title, "artist": artist, "album": "", "length": 0}
                    recording = engine_contract.engine_recording(record, title, [".flac"], "flac")
                    self.requests.clear()
                    engine_contract.search_recording(self.selection, recording)
                    search = next(call for call in self.requests if call["action"] == "search")
                    self.assertEqual(search["recording"]["search_query"], expected)

    def test_search_query_ignores_version_words_appended_to_the_search_title(self):
        record = {"key": 9, "title": "Song", "artist": "Artist 1", "album": "", "length": 0}
        recording = engine_contract.engine_recording(record, "Song 2011 Remaster", [".flac"], "flac")
        recording["version"] = "2011 Remaster"
        respond = self.respond

        def listed(request):
            if request["action"] != "search":
                return respond(request)
            self.requests.append(request)
            return {"ok": True, "candidates": []}

        with mock.patch.object(self, "respond", side_effect=listed):
            engine_contract.search_recording(self.selection, recording)
        search = next(call for call in self.requests if call["action"] == "search")
        self.assertEqual(search["recording"]["search_query"], "song artist 1")
        self.assertEqual(search["recording"]["version"], "2011 Remaster")

    @unittest.skipUnless(shutil.which("ffmpeg") and shutil.which("ffprobe"), "FFmpeg required")
    def test_replacement_keeps_old_audio_until_a_verified_copy_takes_its_place(self):
        record = self.record(1, "玻璃", length=2)
        self.write_manifest([record], {"mix": [1]})
        self.make_audio("old.mp3", "玻璃", duration=2, artist=record["artist"])
        self.make_audio("uncredited.mp3", "玻璃", duration=2)
        self.make_audio("wrong.mp3", "玻璃", duration=2, artist="Another Artist")
        self.make_audio("other-title.mp3", "Another song", duration=2, artist=record["artist"])
        self.make_audio("new.mp3", "玻璃", duration=2, artist=record["artist"])
        original = self.library / "1 - original.mp3"
        shutil.copyfile(self.media["old.mp3"], original)
        self.run_report()
        coverage = runner.catalog_store()
        initial = coverage.read_coverage()[0]["path"]
        store = runner.requests_store()
        request = store.prepare_copy_replacement(record)
        self.assertEqual(store.prepare_copy_replacement(record)["id"], request["id"])
        with self.assertRaisesRegex(ValueError, "Choose a verified replacement"):
            store.confirm_format(request["id"], "mp3", 0)
        for revision, name in enumerate(("uncredited.mp3", "wrong.mp3", "other-title.mp3", "new.mp3")):
            current = store.get(request["id"])
            recording = engine_contract.request_recording(current, record, "mp3")
            matches = store.save_copy_matches(current["id"], "mp3", revision, recording, self.selection,
                                              [{"source": "fixture", "id": name}], fresh=True)
            store.confirm_format(current["id"], "mp3", revision, matches[0]["key"])
            self.assertEqual(coverage.read_coverage()[0]["path"], initial)
            runner.run_requests()
            current = store.get(current["id"])
            if name != "new.mp3":
                self.assertEqual(current["request_state"], "copy_unavailable")
                self.assertEqual(coverage.read_coverage()[0]["path"], initial)
        self.assertEqual(current["track_index"], 1)
        self.assertEqual(current["status"], "downloaded")
        self.assertNotEqual(coverage.read_coverage()[0]["path"], initial)
        self.assertEqual((self.library / current["audio_path"]).read_bytes(), self.media["new.mp3"].read_bytes())

    def test_replacement_rejects_conflicting_edition_credit_and_unicode_title(self):
        facts = {"duration": 2, "bitrate": 320000, "stream_bitrate": 320000, "codec": "mp3",
                 "container": "mp3", "title": "दिन", "artist": "Main artist feat. Right guest"}
        def matches(media):
            return runner.judge_download("दिन", 2, media, ".mp3", "mp3",
                                         expected_artist=facts["artist"], require_identity=True).ok
        self.assertTrue(matches(facts))
        self.assertFalse(matches({**facts, "version": "Live"}))
        self.assertFalse(matches({**facts, "artist": "Main artist feat. Wrong guest"}))
        self.assertFalse(matches({**facts, "title": "दीन"}))
        for title, accepted in (("Live and Let Die", False), ("Medley - Live and Let Die (Studio)", False),
                                ("Song (Live)", True), ("Song - Live", True)):
            self.assertEqual(runner.judge_download(
                title, 2, {**facts, "title": title, "version": "Live"}, ".mp3", "mp3",
                expected_artist=facts["artist"], require_identity=True).ok, accepted)

    def test_cancelling_optional_replacement_keeps_future_missing_copy_search_available(self):
        record = self.record(1, "First Light", length=2)
        store = runner.requests_store()
        row = store.prepare_copy_replacement(record)
        self.assertEqual(store.stop_search(row["id"], row["format_revision"])["status"], "unavailable")
        self.assertNotIn(1, store.by_track())
        self.assertFalse(store.reserved_tracks(1, 1))
        self.assertEqual(store.queue_tracks([record]), 1)
        self.assertEqual(store.by_track()[1]["status"], "queued")

    def test_large_batch_does_not_hide_an_older_copy_review(self):
        store = runner.requests_store()
        older = store.enqueue(1, "Fixture Artist", "Needs review", "", 2, "")
        store.finish(older, "rejected", "Choose a copy to continue", "")
        tracks = [self.record(index, f"Song {index}", length=2) for index in range(2, 84)]
        self.assertEqual(store.queue_tracks(tracks), len(tracks))
        self.assertIn(older, {row["id"] for row in store.recent() if row["request_state"] == "choose_copy"})

    @unittest.skipUnless(shutil.which("ffmpeg") and shutil.which("ffprobe"), "FFmpeg required")
    def test_broad_request_searches_all_formats_once_and_lands_a_verified_aac(self):
        record = self.record(1, "First Light", length=2)
        self.write_manifest([record])
        self.make_audio("first-light.m4a", "First Light", duration=2)
        store = runner.requests_store()
        row, _ = store.create_or_find(1, record["artist"], record["title"], record["album"],
                                      2, "", individual=True)
        store.confirm_format(row["id"], "any_format", 0)
        runner.run_requests()
        result = store.get(row["id"])
        self.assertEqual((result["status"], result["requested_format"]), ("downloaded", "any_format"))
        search, = (item["recording"] for item in self.requests if item["action"] == "search")
        self.assertEqual(search["formats"], [".flac", ".m4a", ".mp3"])
        self.assertEqual(runner.probe(self.library / result["audio_path"])["codec"], "aac")

    def test_search_budget_includes_the_worker_deadline(self):
        record = self.record(1, "First Light", length=1)
        self.write_manifest([record])
        with mock.patch.object(engine_contract, "manager_call", wraps=engine_contract.manager_call) as call:
            self.assertTrue(runner.run_batch(0, 1))
        search = next(request for request in call.call_args_list if request.args == ("search",))
        self.assertGreater(search.kwargs["timeout"], engine_contract.WORKER_TIMEOUT_SECONDS["search"])

    @unittest.skipUnless(shutil.which("ffmpeg") and shutil.which("ffprobe"), "FFmpeg required")
    def test_full_decode_timeout_is_retryable_and_reports_the_stage(self):
        record = self.record(1, "First Light", length=1)
        self.write_manifest([record])
        self.make_audio("first-light.flac", "First Light")
        output = io.StringIO()
        with (contextlib.redirect_stdout(output),
              mock.patch.object(runner, "decode_audio", side_effect=subprocess.TimeoutExpired("ffmpeg", 45))):
            message = self.retryable_download_error(record)
        self.assertIn("decoding the audio", message)
        self.assertEqual(list(self.staging.iterdir()), [])
        self.assertIn("search completed in", output.getvalue())
        self.assertIn("transfer 1 completed in", output.getvalue())
        self.assertIn("full decode timed out in", output.getvalue())

        self.make_audio("second-peer.flac", "First Light")
        self.requests.clear()
        timeout = subprocess.TimeoutExpired("ffmpeg", runner.FULL_DECODE_TIMEOUT)
        with mock.patch.object(runner, "decode_audio", wraps=runner.decode_audio,
                               side_effect=[timeout, mock.DEFAULT]):
            self.assert_download(record)
        self.assertEqual([request["candidate"]["id"] for request in self.requests if request["action"] == "fetch"],
                         ["first-light.flac", "second-peer.flac"])

    @unittest.skipUnless(shutil.which("ffmpeg") and shutil.which("ffprobe"), "FFmpeg required")
    def test_request_rejects_a_lossless_track_truncated_at_a_complete_frame(self):
        record = self.record(1, "First Light", length=20)
        self.write_manifest([record])
        self.make_audio("truncated.flac", "First Light", duration=20)
        path = self.media["truncated.flac"]
        packets = subprocess.run(["ffprobe", "-v", "error", "-select_streams", "a:0",
                                  "-show_entries", "packet=pos,pts_time", "-of", "json", str(path)],
                                 capture_output=True, text=True, check=True).stdout
        packet = next(packet for packet in json.loads(packets)["packets"] if float(packet["pts_time"]) >= 12)
        path.write_bytes(path.read_bytes()[:int(packet["pos"])])
        self.assertTrue(runner.judge_download("First Light", 20, runner.probe(path), ".flac").ok)
        self.assert_download(record, status="rejected")
        self.assertEqual(list(self.staging.iterdir()), [])

    @unittest.skipUnless(shutil.which("ffmpeg") and shutil.which("ffprobe"), "FFmpeg required")
    def test_recording_deadline_caps_verification_and_prevents_another_transfer(self):
        record = self.record(1, "First Light", length=1)
        self.write_manifest([record])
        self.make_audio("first-peer.flac", "First Light")
        self.make_audio("second-peer.flac", "First Light")
        clock = 100

        def exhaust_deadline(path, *, timeout, **durations):
            nonlocal clock
            self.assertEqual(timeout, 10)
            clock += timeout
            raise subprocess.TimeoutExpired("ffmpeg", timeout)

        with (mock.patch.object(runner, "REQUEST_TIMEOUT", 10),
              mock.patch.object(engine_contract, "time", wraps=engine_contract.time) as timings,
              mock.patch.object(runner, "probe", wraps=runner.probe) as probe,
              mock.patch.object(runner, "decode_audio", side_effect=exhaust_deadline)):
            timings.monotonic.side_effect = lambda: clock
            reason = self.retryable_download_error(record)

        self.assertIn("time limit for this recording", reason)
        self.assertEqual(probe.call_args.kwargs["timeout"], 10)
        self.assertEqual([r["candidate"]["id"] for r in self.requests if r["action"] == "fetch"],
                         ["first-peer.flac"])
        self.assertEqual(list(self.staging.iterdir()), [])

    def test_transport_timeout_waits_for_the_manager_instead_of_starting_another_peer(self):
        record = self.record(1, "First Light", length=1)
        self.write_manifest([record])
        self.media.update({"idle-peer.mp3": None, "other-peer.mp3": None})
        manager_call = engine_contract.manager_call

        def time_out_on_fetch(action, **kwargs):
            if action == "fetch":
                raise engine_contract.EngineTimeout("The download engine timed out while downloading a candidate.")
            return manager_call(action, **kwargs)

        with mock.patch.object(engine_contract, "manager_call", side_effect=time_out_on_fetch) as call:
            self.assertFalse(runner.run_batch(0, 1))
        fetches = [request for request in call.call_args_list if request.args == ("fetch",)]
        self.assertEqual(len(fetches), 1)
        self.assertEqual(runner.cursor_offset(), 0)
        self.assertEqual(list(self.staging.iterdir()), [])

    def assert_download(self, record, status="downloaded"):
        row = {"id": 7, "search_title": "", "requested_format": "flac", "format_confirmed": True}
        result = runner.run_request(row, record)
        self.assertEqual(result[0], status)
        return result

    def retryable_download_error(self, record):
        row = {"id": 7, "search_title": "", "requested_format": "flac", "format_confirmed": True}
        with self.assertRaises(engine_contract.EngineError) as caught:
            runner.run_request(row, record)
        self.assertTrue(caught.exception.retryable)
        return str(caught.exception)
