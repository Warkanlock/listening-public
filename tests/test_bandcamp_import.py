from io import BytesIO
import json
import random
from pathlib import Path
import shutil
import subprocess
import unittest
import zipfile

from fixture_environment import isolate_room_environment as setUpModule
from test_http_server import ServerFixture, server
from catalog import owned_music
from library.library_protocol import write_xspf
from library.music_intake import owned_list_path


def write_audio(file, title, album="Fixture Album"):
    subprocess.run(["ffmpeg", "-loglevel", "error", "-f", "lavfi", "-i", "sine=duration=1",
                    "-metadata", f"title={title}", "-metadata", "artist=Fixture Artist",
                    "-metadata", f"album={album}", "-b:a", "320k", file], check=True)


def make_archive(entries):
    with BytesIO() as packed:
        with zipfile.ZipFile(packed, "w", compression=zipfile.ZIP_DEFLATED) as archive:
            for name, contents in entries:
                archive.writestr(name, contents)
        return packed.getvalue()


class BandcampImportTests(ServerFixture, unittest.TestCase):
    def upload(self, body, content_type="application/zip", *, port=None, headers=None):
        return self.request(port or self.loop_port, "POST", "/api/music/import-purchase",
                            raw=body, headers={"Content-Type": content_type, **(headers or {})})

    def test_rejects_unpaired_invalid_and_truncated_uploads(self):
        cookie = self.lan_device_cookie("bandcamp-test-device")
        self.assertEqual(self.upload(b"not an album", port=self.lan_port,
                                    headers={"Cookie": cookie, "Origin": self.lan_origin()})[0], 403)
        for body, content_type in (
            (b"not a ZIP", "application/zip"),
            (make_archive([("cover.png", b"cover")]), "application/zip"),
            (b'[[".mp3",50]]\nshort', owned_music.BATCH_TYPE),
            (b'[[[".mp3"],5]]\nshort', owned_music.BATCH_TYPE),
        ):
            with self.subTest(content_type=content_type, size=len(body)):
                self.assertEqual(self.upload(body, content_type)[0], 400)

    @unittest.skipUnless(shutil.which("ffmpeg") and shutil.which("ffprobe"), "needs audio fixtures")
    def test_cover_art_does_not_raise_the_audio_bitrate(self):
        root = Path(self.tmp.name)
        cover = root / "cover.ppm"
        cover.write_bytes(b"P6\n384 384\n255\n" + random.Random(106).randbytes(384 * 384 * 3))
        song = root / "low-rate.mp3"
        subprocess.run(["ffmpeg", "-loglevel", "error", "-f", "lavfi", "-i", "sine=duration=1",
                        "-i", cover, "-map", "0:a", "-map", "1:v", "-c:v", "png",
                        "-disposition:v", "attached_pic", "-b:a", "128k", "-metadata", "title=Low bitrate",
                        "-metadata", "artist=Fixture Artist", song], check=True)
        status, _, body = self.upload(make_archive([("01.mp3", song.read_bytes())]))
        self.assertEqual((status, json.loads(body)), (200, {"added": 0, "duplicates": 0, "skipped": 1}))

    @unittest.skipUnless(shutil.which("ffmpeg") and shutil.which("ffprobe"), "needs audio fixtures")
    def test_zip_and_folder_publish_playable_owned_music_and_retry_without_duplicates(self):
        def audio(title):
            file = Path(self.tmp.name) / f"{title}.mp3"
            write_audio(file, title)
            return file.read_bytes()

        first, second = audio("First Song"), audio("Second Song")
        zipped = make_archive([("../Outside.mp3", second), ("Album/01.mp3", first),
                               ("Album/02.mp3", b"text"), ("Album/cover.png", b"cover")])
        status, _, body = self.upload(zipped)
        self.assertEqual((status, json.loads(body)), (200, {"added": 1, "duplicates": 0, "skipped": 1}))
        header = json.dumps([[".mp3", len(first)], [".mp3", len(second)]]).encode() + b"\n"
        status, _, body = self.upload(header + first + second, owned_music.BATCH_TYPE)
        self.assertEqual((status, json.loads(body)), (200, {"added": 1, "duplicates": 1, "skipped": 0}))

        def check_library():
            status, _, body = self.request(self.loop_port, "GET", "/api/overview")
            self.assertEqual(status, 200)
            owned, = [playlist for playlist in json.loads(body)["playlists"] if playlist["name"] == "Owned music"]
            self.assertEqual((owned["entries"], owned["playable"]), (2, 2))
            status, _, body = self.request(self.loop_port, "GET", f"/api/tracks?playlist={owned['id']}")
            self.assertEqual(status, 200)
            tracks = {track["title"]: track for track in json.loads(body)["tracks"]}
            self.assertEqual(set(tracks), {"First Song", "Second Song"})
            self.assertEqual(self.request(self.loop_port, "GET", tracks["First Song"]["audio"])[2], first)
            self.assertEqual(self.request(self.loop_port, "GET", tracks["Second Song"]["audio"])[2], second)

        server.publish_audio_imports()
        check_library()
        server.init(self.config_path)
        server.publish_audio_imports()
        check_library()


class ExistingOwnedMusicTests(ServerFixture, unittest.TestCase):
    @unittest.skipUnless(shutil.which("ffmpeg") and shutil.which("ffprobe"), "needs audio fixtures")
    def test_purchase_extends_the_owned_music_list_created_by_setup(self):
        root = Path(self.tmp.name)
        inbox = root / "originals"
        inbox.mkdir()
        old = inbox / "old.mp3"
        new = root / "new.mp3"
        write_audio(old, "Already owned")
        write_audio(new, "New purchase")
        source = owned_list_path(self.config_path)
        source.parent.mkdir()
        content = write_xspf("Owned music", [{"title": "Already owned", "artist": "Fixture Artist",
                                               "album": "Fixture Album", "duration_ms": 1000}])
        source.write_text(content)
        settings = json.loads(self.config_path.read_text())
        settings.update(source_files=[str(source)], music_inbox=str(inbox))
        self.config_path.write_text(json.dumps(settings))
        server.init(self.config_path)
        server.refresh_library(force=True)

        def owned():
            status, _, body = self.request(self.loop_port, "GET", "/api/overview")
            self.assertEqual(status, 200)
            playlist, = [item for item in json.loads(body)["playlists"] if item["name"] == "Owned music"]
            return playlist

        original = owned()
        self.assertEqual(original["playable"], 1)
        body = make_archive([("01.mp3", new.read_bytes())])
        self.assertEqual(self.request(self.loop_port, "POST", "/api/music/import-purchase", raw=body,
                                      headers={"Content-Type": "application/zip"})[0], 200)
        server.publish_audio_imports()
        combined = owned()
        self.assertEqual((combined["id"], combined["playable"]), (original["id"], 2))
        self.assertEqual(source.read_text(), content)
        self.assertTrue(old.is_file())
