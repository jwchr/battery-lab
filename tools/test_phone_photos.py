"""Photo backup tests. A made-up phone, made-up files and a temporary folder; no real photo is touched.
python3 -m unittest tools/test_phone_photos.py"""
import os
import re
import shlex
import shutil
import subprocess
import sys
import threading
import unittest
from unittest import mock

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import test_phone_history as earlier  # noqa: E402
import test_phone_toolkit as base  # noqa: E402
from phone_toolkit import history, phone, photos  # noqa: E402

photos.DEST = "/nowhere/photos"  # Never the real one, even after a test.

# The Mac's own find does the choosing; only the phone's way of printing is made up.
FIND = f"""#!{sys.executable}
import os, subprocess, sys
end = sys.argv.index("-printf")
found = subprocess.run(["/usr/bin/find", *sys.argv[1:end], "-print0"], stdout=subprocess.PIPE)
for name in found.stdout.split(b"\\0")[:-1]:
    facts = os.stat(name)
    sys.stdout.buffer.write(b"%d %d.123456789 %s\\0" % (facts.st_size, facts.st_mtime, name))
sys.exit(found.returncode)
"""
HEAD = """#!/bin/sh
limit=$2
shift 2
if [ -e "$FAKE/on-cat" ]; then . "$FAKE/on-cat"; fi
exec /usr/bin/head -c "$limit" "$@"
"""
HASHES = re.compile(r'for f in (.*); do sha256sum < "\$f" \|\| echo none; done; echo end', re.S)


class PhotosTest(base.ToolkitTest):
    def setUp(self):
        super().setUp()
        self.folder = os.path.realpath(self.phone.folder)
        self.store, self.dest = os.path.join(self.folder, "store"), os.path.join(self.folder, "Mac", "Phone Photos")
        for target, name, value in (
                (photos, "LIST", photos.LIST.replace(photos.PHONE, self.store)), (photos, "PHONE", self.store),
                (photos, "DEST", self.dest), (photos, "KEEP_FREE", 0), (photos, "WAIT", 0.05), (photos, "current", None),
                (history, "SUPPORT", os.path.join(self.folder, "support")),
                (history, "TURN", self.phone.write("turn.sh", earlier.TURN)), (history, "SHELL", "/bin/sh")):
            self.stack.enter_context(mock.patch.object(target, name, value))
        for name, text in {"find": FIND, "head": HEAD, "sha256sum": earlier.SHA}.items():
            self.phone.write(f"bin/{name}", text, 0o755)
        # The names differ every time, so the commands are checked after each test instead of against a list.
        self.phone.write("adb", base.FAKE_ADB.replace('grep -qxF -- "$4" "$FAKE/allowed" || exit 9\n', ""), 0o755)
        self.sent, real = [], phone.shell
        self.stack.enter_context(mock.patch.object(
            phone, "shell", lambda serial, command, *a, **k: (self.sent.append(command), real(serial, command, *a, **k))[1]))
        self.addCleanup(self.check_only_reads)
        self.phone.connect("phone:1")
        self.add("DCIM/Camera/one.jpg", b"first", 1_700_000_000)
        self.add("DCIM/Camera/two.heic", b"second")
        self.add("Pictures/Trip/three.png", b"third")
        self.add("DCIM/Camera/clip.MP4", b"a video")

    def check_only_reads(self):
        """Every command was the list, a checksum or the first bytes of one quoted file in the phone's storage."""
        for command in self.sent:
            if command in (phone.IDENTIFY, photos.LIST):
                continue
            hashes = HASHES.fullmatch(command)
            quoted = hashes[1] if hashes else re.sub(r"^head -c \d+ ", "", command)
            names = shlex.split(quoted)
            self.assertEqual(" ".join(map(shlex.quote, names)), quoted)
            self.assertTrue(hashes or (quoted != command and len(names) == 1), command)
            self.assertTrue(all(name.startswith(self.store + "/") for name in names), command)

    def add(self, name, content, when=1_600_000_000, root=None):
        path = os.path.join(root or self.store, name)
        os.makedirs(os.path.dirname(path), exist_ok=True)
        with open(path, "wb") as f:
            f.write(content)
        os.utime(path, (when, when))
        return path

    def files(self, root=None):
        found = {}
        for folder, _, names in os.walk(root or self.dest):
            for name in names:
                with open(os.path.join(folder, name), "rb") as f:
                    found[os.path.relpath(os.path.join(folder, name), root or self.dest)] = f.read()
        return found

    def copy(self, videos=False):
        """(new, already there, failed, left out, message). The phone's files must come through untouched."""
        before = self.files(self.store)
        photos.current = job = photos.Job(videos)
        job.run()
        self.assertFalse(job.running)
        self.assertEqual(before, self.files(self.store))
        if os.path.isdir(self.dest):
            self.assertEqual([], [n for n in os.listdir(self.dest) if n.startswith(photos.PARTIAL)])
        return job.copied, job.already, job.failed, job.left_out, job.message

    PHOTOS = {"DCIM/Camera/one.jpg": b"first", "DCIM/Camera/two.heic": b"second", "Pictures/Trip/three.png": b"third"}


class Copying(PhotosTest):
    def test_photos_are_copied_exactly_with_their_folders_and_dates(self):
        self.assertEqual((3, 0, 0, 1, None), self.copy())
        self.assertEqual(self.PHOTOS, self.files())
        self.assertEqual(1_700_000_000, os.stat(os.path.join(self.dest, "DCIM/Camera/one.jpg")).st_mtime)

    def test_photos_go_first_when_space_runs_out(self):
        found = sorted(photos.listing(phone.find()), key=photos.is_video, reverse=True)
        self.assertTrue(photos.is_video(found[0]))
        room = mock.Mock(free=max(len(content) for content in self.PHOTOS.values()))
        with (mock.patch.object(photos, "listing", return_value=found),
              mock.patch.object(photos.shutil, "disk_usage", return_value=room)):
            self.assertIn("low on space", self.copy(videos=True)[4])
        self.assertEqual(self.PHOTOS, self.files())

    def test_a_second_run_adds_nothing(self):
        self.copy()
        self.assertEqual((0, 3, 0, 1, None), self.copy())
        self.assertEqual(self.PHOTOS, self.files())

    def test_videos_only_when_asked(self):
        self.assertEqual((4, 0, 0, 0, None), self.copy(videos=True))
        self.assertEqual(b"a video", self.files()["DCIM/Camera/clip.MP4"])

    def test_deleted_unfinished_and_linked_files_are_left_out(self):
        for name in ("DCIM/Camera/.trashed-1-a.jpg", "DCIM/Camera/.pending-1-b.jpg", "DCIM/.thumbnails/c.jpg"):
            self.add(name, b"no")
        os.symlink(self.phone.write("private.txt", "secret"), os.path.join(self.store, "DCIM/Camera/link.jpg"))
        self.copy()
        self.assertEqual(self.PHOTOS, self.files())

    def test_an_existing_file_is_never_replaced(self):
        self.add("DCIM/Camera/one.jpg", b"mine!", root=self.dest)  # The same size, so only the content differs.
        self.assertEqual((3, 0, 0, 1, None), self.copy())
        self.assertEqual((0, 3, 0, 1, None), self.copy())
        self.assertEqual({**self.PHOTOS, "DCIM/Camera/one.jpg": b"mine!", "DCIM/Camera/one (2).jpg": b"first"}, self.files())

    def test_a_file_that_appears_during_the_copy_is_not_replaced(self):
        taken = os.path.join(self.dest, "DCIM/Camera/one.jpg")
        self.phone.write("on-cat", f"case \"$1\" in */one.jpg) mkdir -p '{os.path.dirname(taken)}'; "
                                   f"printf mine > '{taken}';; esac\n")
        self.copy()
        self.assertEqual({**self.PHOTOS, "DCIM/Camera/one.jpg": b"mine", "DCIM/Camera/one (2).jpg": b"first"}, self.files())

    def test_names_that_differ_only_by_case_are_both_kept(self):
        self.add("DCIM/Camera/ONE.jpg", b"mine", root=self.dest)
        self.copy()
        self.assertEqual({b"mine", b"first"}, {v for k, v in self.files().items() if "one" in k.lower()})

    def test_hostile_names_are_only_names(self):
        names = ["DCIM/-rf.jpg", "DCIM/$(touch hacked).jpg", "DCIM/a'; touch hacked; '.jpg", "DCIM/new\nline.jpg",
                 "DCIM/`touch hacked`.jpg", "DCIM/sp ace & \"quote\".jpg", "DCIM/\u00e9t\u00e9 \U0001f3d4.jpg"]
        for name in names:
            self.add(name, name.encode())
        self.assertEqual((3 + len(names), 0, 0, 1, None), self.copy())
        self.assertEqual({**self.PHOTOS, **{name: name.encode() for name in names}}, self.files())
        self.assertFalse(os.path.exists("hacked"))

    def test_a_path_that_leads_outside_is_refused(self):
        outside = os.path.join(self.folder, "outside")
        os.makedirs(outside)
        os.makedirs(self.dest)
        os.symlink(outside, os.path.join(self.dest, "Pictures"))
        self.assertEqual((2, 0, 1, 1, None), self.copy())
        self.assertEqual([], os.listdir(outside))
        work = os.path.join(self.dest, "work")
        os.mkdir(work)
        for name in ("DCIM/../../x.jpg", "/x.jpg", "DCIM//x.jpg", "DCIM/./x.jpg"):
            with self.subTest(name), self.assertRaises(OSError):
                photos._place("phone:1", photos.Item(name, 5, 0), "0" * 64, self.dest, work)

    def test_a_git_project_inside_the_photo_folder_gets_no_photos(self):
        self.add("DCIM/.git/config", b"", root=self.dest)
        copied, *_, message = self.copy()
        self.assertEqual((0, "A folder inside the photo folder is a git project, so the copy stopped."), (copied, message))
        self.assertEqual({"DCIM/.git/config": b""}, self.files())

    def test_a_link_into_a_git_project_gets_no_photos(self):
        self.add("repo/.git/config", b"", root=self.dest)
        os.makedirs(os.path.join(self.dest, "repo", "Camera"))
        os.makedirs(os.path.join(self.dest, "DCIM"))
        os.symlink(os.path.join(self.dest, "repo", "Camera"), os.path.join(self.dest, "DCIM", "Camera"))
        copied, *_, message = self.copy()
        self.assertEqual((0, "A folder inside the photo folder is a git project, so the copy stopped."), (copied, message))
        self.assertEqual([], os.listdir(os.path.join(self.dest, "repo", "Camera")))

    def test_a_git_name_on_the_phone_never_reaches_the_mac_so_later_copies_still_work(self):
        self.add("DCIM/.git/a.jpg", b"x")
        self.add("Pictures/.GIT", b"y")
        copied, _, failed, *_ = self.copy()
        self.assertEqual((3, 2), (copied, failed))
        self.assertEqual({"DCIM/Camera/one.jpg", "DCIM/Camera/two.heic", "Pictures/Trip/three.png"}, set(self.files()))
        self.add("DCIM/Camera/four.jpg", b"fourth")
        self.assertEqual((1, 3, 2), self.copy()[:3])

    def test_a_link_on_the_mac_that_leads_into_a_git_folder_is_not_followed(self):
        os.makedirs(os.path.join(self.dest, "DCIM"))
        os.symlink(os.path.join(self.dest, "DCIM", ".git"), os.path.join(self.dest, "DCIM", "link"))  # Leads nowhere yet.
        self.add("DCIM/link/a.jpg", b"x")
        copied, _, failed, *_ = self.copy()
        self.assertEqual((3, 1), (copied, failed))
        self.assertFalse(os.path.lexists(os.path.join(self.dest, "DCIM", ".git")))

    def test_a_file_that_grew_is_cut_off_at_the_size_that_was_planned(self):
        self.add("DCIM/Camera/one.jpg", b"x" * 5000)
        work = os.path.join(self.dest, "work")
        os.makedirs(work)
        with self.assertRaisesRegex(phone.PhoneError, "does not match"):
            photos._place("phone:1", photos.Item("DCIM/Camera/one.jpg", 100, 0), "0" * 64, self.dest, work)
        self.assertEqual(101, os.path.getsize(os.path.join(work, "copy")))

    def test_a_changed_or_cut_off_copy_is_not_kept(self):
        for script in ('/usr/bin/head -c 3 "$1"; exit 0\n', "/bin/cat \"$1\" | tr f F; exit 0\n", '/bin/cat "$1"; exit 1\n'):
            self.phone.write("on-cat", f'case "$1" in */one.jpg) {script[:-1]};; esac\n')
            with self.subTest(script):
                self.assertEqual(1, self.copy()[2])
                self.assertNotIn("DCIM/Camera/one.jpg", self.files())
        self.phone.write("on-cat", "")
        self.assertEqual((1, 2, 0, 1, None), self.copy())

    def test_an_unreadable_file_is_counted(self):
        path = os.path.join(self.store, "DCIM/Camera/one.jpg")
        with mock.patch.object(photos, "_checksums", side_effect=lambda s, b: [
                None if i.path.endswith("one.jpg") else history.digest(f"{self.store}/{i.path}")[1] for i in b]):
            self.assertEqual((2, 0, 1, 1, None), self.copy())
        self.assertTrue(os.path.exists(path))

    def test_a_lost_phone_ends_the_copy_and_the_next_one_carries_on(self):
        self.phone.write("on-cat", 'case "$1" in */two.heic) : > "$FAKE/devices"; exit 1;; esac\n')
        copied, _, failed, _, message = self.copy()
        self.assertEqual(1, failed)
        self.assertIn("Can't reach the phone", message)
        self.phone.write("on-cat", "")
        self.phone.connect("phone:1")
        self.assertEqual((3 - copied, copied, 0, 1, None), self.copy())
        self.assertEqual(self.PHOTOS, self.files())

    def test_a_phone_that_comes_back_under_a_new_name_loses_one_file_not_the_rest(self):
        self.phone.write("on-cat", 'case "$1" in */one.jpg) printf "phone:2\\tdevice\\n" > "$FAKE/devices"; exit 1;; esac\n')
        for part in ("hw", "kind", "qemu", "history"):
            shutil.copy(os.path.join(self.folder, f"phone:1.{part}"), os.path.join(self.folder, f"phone:2.{part}"))
        real, used = photos._place, []

        def place(serial, *rest):
            used.append(serial)
            return real(serial, *rest)
        with mock.patch.object(photos, "_place", place):
            copied, already, failed, _, message = self.copy()
        self.assertEqual((2, 0, 1, None), (copied, already, failed, message))
        first = used.index("phone:2")
        self.assertEqual(["phone:1"] * first + ["phone:2"] * (3 - first), used)

    def test_a_new_name_between_groups_is_found(self):
        real, used = photos._checksums, []

        def checksums(serial, batch):
            used.append(serial)
            found = real(serial, batch)
            self.phone.write("devices", "phone:2\tdevice\n")
            return found
        for part in ("hw", "kind", "qemu", "history"):
            shutil.copy(os.path.join(self.folder, f"phone:1.{part}"), os.path.join(self.folder, f"phone:2.{part}"))
        with mock.patch.object(photos, "_checksums", checksums), \
                mock.patch.object(photos, "_batches", lambda items: ([i] for i in items)):
            self.assertEqual((3, 0, 0, 1, None), self.copy())
        self.assertEqual(["phone:1", "phone:2", "phone:2"], used)

    def test_a_cut_off_list_or_checksum_answer_copies_nothing(self):
        real = phone.shell
        for part, text in ((photos.LIST, "could not list"), ("for f in", "stopped answering")):
            for cut in (lambda out: out[:-5], lambda out: b"", lambda out: b"Something new\n",
                        lambda out: b"Something new\0" + out):
                def shell(serial, command, *a, **k):
                    result = real(serial, command, *a, **k)
                    if command.startswith(part):
                        result.stdout = cut(result.stdout)
                    return result
                with self.subTest(part=part), mock.patch.object(phone, "shell", shell):
                    copied, _, _, _, message = self.copy()
                self.assertEqual(0, copied)
                self.assertIn(text, message)

    def test_storage_that_cannot_be_opened_is_not_an_empty_phone(self):
        os.rename(self.store, self.store + "-locked")
        copied, *_, message = self.copy()
        os.rename(self.store + "-locked", self.store)
        self.assertEqual((0, "The phone could not list its photos, so nothing was copied."), (copied, message))

    def test_stop_between_groups_leaves_the_phone_alone(self):
        real, asked = photos._checksums, []

        def checksums(serial, batch):
            asked.append(len(batch))
            return real(serial, batch)
        with mock.patch.object(photos, "_batches", lambda items: [[item] for item in items]), \
                mock.patch.object(photos, "_checksums", checksums), \
                mock.patch.object(photos.Job, "_one", lambda job, *a: job.stopping.set()):
            self.assertEqual("Stopped.", self.copy()[4])
        self.assertEqual([1], asked)

    def test_low_space_stops_before_a_file(self):
        with mock.patch.object(photos, "KEEP_FREE", shutil.disk_usage(self.folder).free + 10 ** 12):
            self.assertEqual(0, self.copy()[0])
            self.assertIn("running low on space", photos.current.message)
        self.assertEqual({}, self.files())

    def test_a_failed_copy_takes_no_room_from_the_next_file(self):
        work = os.path.join(self.dest, "work")
        self.add("copy", b"a failed copy", root=work)
        room = lambda _: mock.Mock(free=0 if os.path.exists(os.path.join(work, "copy")) else 5)  # noqa: E731
        item = photos.Item("DCIM/Camera/one.jpg", 5, 0)
        with mock.patch.object(shutil, "disk_usage", room):
            self.assertTrue(photos._place("phone:1", item, history.digest(f"{self.store}/{item.path}")[1], self.dest, work))

    def test_places_that_publish_or_upload_are_refused(self):
        home = os.path.join(self.folder, "home")
        os.makedirs(os.path.join(self.folder, "repo", ".git"))
        places = [os.path.join(home, p, "x") for p in ("Documents", "Desktop", "Library/CloudStorage/GoogleDrive-a", "Dropbox",
                                                       "OneDrive - John", "Google Drive", "Box", "A.photoslibrary")]
        places += [os.path.join(self.folder, "repo", "photos")]
        os.makedirs(os.path.join(home, "Documents"))
        os.symlink(os.path.join(home, "Documents"), os.path.join(self.folder, "innocent"))
        places.append(os.path.join(self.folder, "innocent", "x"))
        with mock.patch.dict(os.environ, {"HOME": home}):
            for place in places:
                with self.subTest(place), mock.patch.object(photos, "DEST", place):
                    self.assertEqual(0, self.copy()[0])
                    self.assertIn("nothing was copied", photos.current.message)
                    self.assertFalse(os.path.exists(place))

    def test_a_drive_without_hard_links_is_refused(self):
        with mock.patch.object(os, "link", side_effect=OSError(45, "Operation not supported")):
            self.assertIn("formatted for the Mac", self.copy()[4])
        self.assertEqual({}, self.files())

    def test_only_its_own_leftovers_are_removed(self):
        self.add(photos.PARTIAL + "abc/copy", b"half", root=self.dest)
        self.add("mine/keep.jpg", b"keep", root=self.dest)
        self.copy()
        self.assertEqual({**self.PHOTOS, "mine/keep.jpg": b"keep"}, self.files())

    def test_groups_are_small_enough_to_share_the_phone(self):
        items = [photos.Item(f"DCIM/{n}", 1, 0) for n in range(60)] + [photos.Item("DCIM/big", 3 * 10 ** 9, 0)] * 2
        self.assertEqual([25, 25, 10, 1, 1], [len(batch) for batch in photos._batches(items)])
        self.assertEqual(items, [item for batch in photos._batches(items) for item in batch])

    def test_it_waits_while_another_chat_has_the_phone(self):
        self.phone.write("busy", "")
        for stop in (True, False):
            photos.current = None
            photos.start()
            while not photos.current.waiting:
                self.assertTrue(photos.current.running)
            self.assertEqual({}, self.files())
            photos.stop() if stop else os.remove(os.path.join(self.folder, "busy"))
            for thread in threading.enumerate():
                if thread.name == "photos":
                    thread.join(20)
            self.assertEqual(("Stopped.", {}) if stop else (None, self.PHOTOS), (photos.current.message, self.files()))
        with open(os.path.join(self.folder, "turns")) as f:
            self.assertEqual("give", f.read().split("\n")[-2])

    def test_one_backup_at_a_time(self):
        with history.lock():
            self.assertIn("already running", self.copy()[4])
        self.assertEqual({}, self.files())


class PhotoPage(PhotosTest, base.Page):
    def setUp(self):
        super().setUp()
        self.addCleanup(self.finish)

    @staticmethod
    def finish():
        for thread in threading.enumerate():
            if thread.name == "photos":
                thread.join(20)

    def press(self, label):
        page = self.get("/toolkit/photos")[1]
        action, token = re.search(rf"action='([^']+)'><input type=hidden name=token value='([^']+)'><button class=btn>"
                                  rf"{label}<", page).groups()
        answer = self.get(action, "POST", f"token={token}", Origin=f"http://127.0.0.1:{self.port}")[0]
        self.assertEqual((303, "/toolkit/photos"), (answer.status, answer.headers["Location"]))

    def test_looking_copies_nothing(self):
        response, page = self.get("/toolkit/photos")
        self.assertIn("Photos on the phone", page)
        self.assertIn("Copy photos and videos", page)
        self.assertIsNone(response.headers["Refresh"])
        self.assertFalse(os.path.exists(self.dest))

    def test_a_press_copies_and_reports_what_was_left_out(self):
        self.press("Copy photos")
        self.finish()
        page = self.get("/toolkit/photos")[1]
        self.assertIn("The copy is finished. Copied and checked 3 new files. 1 video left out.", page)
        self.assertEqual(self.PHOTOS, self.files())
        self.press("Copy photos and videos")
        self.finish()
        self.assertIn("Copied and checked 1 new file. 3 files were already on the Mac.", self.get("/toolkit/photos")[1])

    def test_videos_are_offered_even_when_the_mac_is_nearly_full(self):
        with mock.patch.object(photos, "free", return_value=0):  # Some may be on the Mac already; the copy checks each.
            self.assertIn("Copy photos and videos", self.get("/toolkit/photos")[1])

    def test_progress_a_second_start_and_stop(self):
        wait = os.path.join(self.folder, "wait")
        self.phone.write("wait", "")
        self.phone.write("on-cat", f"case \"$1\" in {self.store}/*) : > '{self.folder}/started'; "
                                   f"while [ -e '{wait}' ]; do sleep 0.02; done;; esac\n")
        self.press("Copy photos")
        while not os.path.exists(os.path.join(self.folder, "started")):
            self.assertTrue(photos.current.running)
        response, page = self.get("/toolkit/photos")
        self.assertEqual("3", response.headers["Refresh"])
        self.assertIn("Copying: 0 of 3 files", page)
        with self.assertRaisesRegex(phone.PhoneError, "already running"):
            photos.start()
        self.press("Stop")
        os.remove(wait)
        self.finish()
        self.assertEqual(1, len(self.files()))
        self.assertIn("Stopped. Copied and checked 1 new file.", self.get("/toolkit/photos")[1])

    def test_the_copying_page_does_not_wear_out_a_button_on_another_page(self):
        dash = sys.modules["mac_dashboard"]
        pressed = []
        token = re.search("value='([^']+)'", dash.button("/toolkit/history", "Back up now", lambda: pressed.append(1)))[1]
        for _ in range(50):
            dash.button("/toolkit/photos/stop", "Stop", dash.photos_stop)
        self.assertEqual(20, sum(path == "/toolkit/photos/stop" for path, _ in dash.TOKENS.values()))
        self.get("/toolkit/history", "POST", f"token={token}", Origin=f"http://127.0.0.1:{self.port}")
        self.assertEqual([1], pressed)

    def test_a_copy_that_left_files_behind_does_not_call_itself_finished(self):
        dashboard = sys.modules["mac_dashboard"]
        job = mock.Mock(message=None, copied=3, already=0, failed=2, left_out=0, videos=False)
        self.assertEqual("The copy ran to the end. Copied and checked 3 new files. 2 files could not be copied. "
                         "Press Copy photos again to try the ones that failed.", dashboard.photos_done(job))
        job.left_out = 1  # The next step stays last.
        self.assertTrue(dashboard.photos_done(job).endswith(
            "2 files could not be copied. 1 video left out. Press Copy photos again to try the ones that failed."))
        job.videos, job.left_out = True, 0  # The retry has to include videos, or a video that failed is never tried again.
        self.assertTrue(dashboard.photos_done(job).endswith("Press Copy photos and videos again to try the ones that failed."))
        job.failed = 0
        self.assertEqual("The copy is finished. Copied and checked 3 new files.", dashboard.photos_done(job))
        job.message, job.failed = "Stopped.", 1
        said = dashboard.photos_done(job)
        self.assertTrue(said.startswith("Stopped. ") and said.endswith("Start again to carry on with the rest."), said)
        self.assertIn("1 file could not be copied.", said)
        self.assertNotIn("Press Copy photos", said)

    def test_a_second_tap_on_copy_is_not_called_out_of_date(self):
        page = self.get("/toolkit/photos")[1]
        action, token = re.search(r"action='([^']+)'><input type=hidden name=token value='([^']+)'><button class=btn>"
                                  r"Copy photos<", page).groups()
        for _ in range(2):
            self.get(action, "POST", f"token={token}", Origin=f"http://127.0.0.1:{self.port}")
        page = self.get("/toolkit/photos")[1]
        self.assertIn("Starting the photo copy.", page)
        self.assertNotIn("out of date", page)
        self.finish()
        self.assertEqual(self.PHOTOS, self.files())

    def test_a_copy_that_ends_while_the_page_is_made_still_refreshes(self):
        dashboard, photos.current = sys.modules["mac_dashboard"], photos.Job(False)
        real = dashboard.photos_page

        def page(*args):
            content = real(*args)
            photos.current.running = False
            return content
        with mock.patch.object(dashboard, "photos_page", page):
            response, text = self.get("/toolkit/photos")
        self.assertIn("Getting the list", text)
        self.assertEqual("3", response.headers["Refresh"])

    def test_an_unexpected_error_shows_no_file_name(self):
        with mock.patch.object(photos, "_prepare", side_effect=PermissionError(13, "Permission denied", "/x/one.jpg")):
            self.press("Copy photos")
            self.finish()
        page = self.get("/toolkit/photos")[1]
        self.assertIn("The copy stopped (PermissionError).", page)
        self.assertNotIn("one.jpg", page)

    def test_a_lost_phone_is_told_and_no_name_is_shown(self):
        self.phone.write("devices", "")
        page = self.get("/toolkit/photos")[1]
        self.assertIn("reach the phone", page)
        self.assertNotIn("one.jpg", page)


def load_tests(loader, tests, pattern):
    """Leaves out the tests inherited from the other file, which runs them itself."""
    suite = unittest.TestSuite()
    for case in PhotosTest.__subclasses__():
        suite.addTests(case(name) for name in vars(case) if name.startswith("test_"))
    return suite


if __name__ == "__main__":
    unittest.main()
