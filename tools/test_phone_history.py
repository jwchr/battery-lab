"""History backup tests. A made-up phone and a made-up history; no real phone, folder or timed job is touched.
python3 -m unittest tools/test_phone_history.py"""
import contextlib
import datetime
import os
import plistlib
import re
import shutil
import sqlite3
import subprocess
import sys
import unittest
from unittest import mock

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import test_phone_toolkit as base  # noqa: E402
from phone_toolkit import history, phone  # noqa: E402

history.ROOT = history.SUPPORT = history.TURN = "/nowhere/history"  # Never the real ones, even after a test.

NOW = datetime.datetime(2026, 12, 20, 15, 4, 5)
NAME = "phone-db-20261220-150405"

# Programs the made-up phone runs. A test can put its own script in on-cat to break a copy.
RUN_AS = r"""#!/bin/sh
shift
cd "$FAKE/data" || exit 1
if [ "$1" = cat ] && [ -e "$FAKE/on-cat" ]; then . "$FAKE/on-cat"; fi
exec "$@"
"""
STAT = '#!/bin/sh\nwc -c < "$3" | tr -d " "\n'
SHA = "#!/bin/sh\nexec python3 -c 'import hashlib,sys; print(hashlib.sha256(sys.stdin.buffer.read()).hexdigest()+\"  -\")'\n"
TURN = """if [ "$1" = take ]; then [ -e "$FAKE/busy" ] && exit 1; echo "take $2" >> "$FAKE/turns"; fi
[ "$1" = give ] && echo give >> "$FAKE/turns"
exit 0
"""


class HistoryTest(base.ToolkitTest):
    def setUp(self):
        super().setUp()
        self.folder = self.phone.folder
        self.root = os.path.join(self.folder, "backups")
        self.support = os.path.join(self.folder, "support")
        for name, value in {"ROOT": self.root, "SUPPORT": self.support,
                            "AGENT": os.path.join(self.folder, "agents", "job.plist"),
                            "TURN": self.phone.write("turn.sh", TURN), "SHELL": "/bin/sh"}.items():
            self.stack.enter_context(mock.patch.object(history, name, value))
        # Nothing here may reach the Mac's real timed jobs.
        self.launchctl = self.stack.enter_context(mock.patch.object(history, "_launchctl"))
        self.launchctl.return_value = 0
        self.stack.enter_context(mock.patch.object(history.time, "sleep"))
        for name, text in {"run-as": RUN_AS, "stat": STAT, "sha256sum": SHA}.items():
            self.phone.write(f"bin/{name}", text, 0o755)
        self.copies = [f"run-as {phone.PKG} cat databases/{name}" for name in history.FILES]
        self.phone.write("allowed", "\n".join([phone.IDENTIFY, history.FACTS, *self.copies]) + "\n")
        self.phone.connect("phone:1")
        self.data = os.path.join(self.folder, "data", "databases")
        self.save(100)

    def save(self, rows, tables=history.TABLES):
        """The phone's history: half the readings in the database file, half only in the -wal file."""
        shutil.rmtree(self.data, ignore_errors=True)
        os.makedirs(self.data)
        source = os.path.join(self.folder, "source.db")
        for name in (source, source + "-wal", source + "-shm"):
            with contextlib.suppress(FileNotFoundError):
                os.remove(name)
        with contextlib.closing(sqlite3.connect(source)) as db:
            db.execute("PRAGMA journal_mode=WAL")
            db.execute("PRAGMA wal_autocheckpoint=0")
            for table in tables:
                db.execute(f"CREATE TABLE {table} (time_ms INTEGER)")
            for part in (range(rows // 2), range(rows // 2, rows)):
                if "readings" in tables:
                    db.executemany("INSERT INTO readings VALUES (?)", [(1_700_000_000_000 + i,) for i in part])
                db.commit()
                if part.start == 0:
                    db.execute("PRAGMA wal_checkpoint(TRUNCATE)")
            for end in ("", "-wal", "-shm"):
                shutil.copyfile(source + end, os.path.join(self.data, "battery_lab.db" + end))

    def kept(self):
        return sorted(os.listdir(self.root)) if os.path.isdir(self.root) else []

    def turns(self):
        with contextlib.suppress(FileNotFoundError), open(os.path.join(self.folder, "turns")) as f:
            return f.read().split("\n")[:-1]
        return []

    def assertNothingKept(self, error, text):
        before = self.kept()
        with self.assertRaisesRegex(error, text):
            history.backup(NOW)
        self.assertEqual(before, self.kept())


class Backup(HistoryTest):
    def test_a_good_backup_is_an_exact_private_copy_with_the_wal_applied(self):
        os.makedirs(self.root, 0o755)
        folder, facts, good = history.backup(NOW)
        self.assertEqual(([NAME], True), (self.kept(), good))
        self.assertEqual({"readings": 100, "newest_ms": 1_700_000_000_099}, facts)
        self.assertEqual(0o700, os.stat(folder).st_mode & 0o777)
        self.assertEqual(0o700, os.stat(self.root).st_mode & 0o777)
        for name in history.FILES:
            with open(os.path.join(folder, name), "rb") as mine, open(os.path.join(self.data, name), "rb") as theirs:
                self.assertEqual(theirs.read(), mine.read(), name)
            self.assertEqual(0o600, os.stat(os.path.join(folder, name)).st_mode & 0o777)
        self.assertEqual(["take Battery Lab backup", "give"], self.turns())

    def test_a_cut_off_wal_is_refused_though_sqlite_would_accept_it(self):
        self.phone.write("on-cat", 'case "$2" in *-wal) head -c 3000 "$2"; exit 0;; esac\n')
        self.assertNothingKept(phone.PhoneError, "does not match")
        self.assertEqual("give", self.turns()[-1])

    def test_a_failed_copy_is_refused(self):
        self.phone.write("on-cat", 'exit 1\n')
        self.assertNothingKept(phone.PhoneError, "cut off")

    def test_a_change_during_the_copy_waits_for_another_time(self):
        self.phone.write("on-cat", 'case "$2" in *-wal) printf x >> databases/battery_lab.db-wal;; esac\n')
        self.assertNothingKept(history.Later, "saved something new")

    def test_a_missing_wal_is_fine_but_an_unreadable_one_is_not(self):
        wal = os.path.join(self.data, "battery_lab.db-wal")
        os.chmod(wal, 0)
        self.assertNothingKept(phone.PhoneError, "did not let")
        os.remove(wal)
        self.assertEqual(50, history.backup(NOW)[1]["readings"])
        self.assertFalse(os.path.exists(os.path.join(self.root, NAME, "battery_lab.db-wal")))

    def test_a_cut_off_list_of_files_is_refused(self):
        real = phone.shell

        def shell(serial, command, **more):
            result = real(serial, command, **more)
            if command == history.FACTS:
                result.stdout = result.stdout[:cut]
            return result
        whole = len(real("phone:1", history.FACTS).stdout)
        for cut in (0, 20, whole // 2, whole - 3):
            with self.subTest(cut), mock.patch.object(phone, "shell", shell):
                self.assertNothingKept(phone.PhoneError, "did not let")

    def test_a_damaged_or_incomplete_history_is_refused(self):
        self.save(100, history.TABLES - {"experiments"})
        self.assertNothingKept(phone.PhoneError, "missing part")
        self.save(100)
        os.remove(os.path.join(self.data, "battery_lab.db-wal"))
        with open(os.path.join(self.data, "battery_lab.db"), "r+b") as f:  # opens and counts fine, but is damaged
            f.seek(36)
            f.write(b"\0\0\0\7")
        self.assertNothingKept(phone.PhoneError, "failed the database check")
        with open(os.path.join(self.data, "battery_lab.db"), "wb") as f:
            f.write(b"not a database" * 1000)
        self.assertNothingKept(phone.PhoneError, "could not be opened")

    def test_fewer_readings_are_kept_apart_and_never_count_as_the_good_one(self):
        history.backup(NOW - datetime.timedelta(days=1))
        self.save(40)
        folder, _, good = history.backup(NOW)
        self.assertEqual((NAME + "-check-me", False), (os.path.basename(folder), good))
        self.assertEqual(100, history.latest()[2]["readings"])
        os.mkdir(os.path.join(self.root, "notes-check-me"))  # Not a backup.
        self.assertEqual([NOW], history.to_check())
        self.assertEqual(history.ALREADY, history.daily(NOW + datetime.timedelta(hours=1)))

    def test_an_existing_backup_is_never_replaced(self):
        history.backup(NOW)
        self.save(200)
        self.assertNothingKept(phone.PhoneError, "nothing was replaced")
        self.assertEqual(100, history.latest()[2]["readings"])

    def test_a_damaged_newest_backup_is_passed_over_and_made_again(self):
        """A shortened or lost -wal still opens as a healthy database, only with readings missing."""
        yesterday = history.backup(NOW - datetime.timedelta(days=1))[0]
        for hours, damage in enumerate((lambda f: os.truncate(os.path.join(f, "battery_lab.db"), 100),
                                        lambda f: os.truncate(os.path.join(f, "battery_lab.db-wal"), 32),
                                        lambda f: os.remove(os.path.join(f, "battery_lab.db-wal")),
                                        lambda f: os.remove(os.path.join(f, history.SUMS)))):
            with self.subTest(hours):
                now = NOW + datetime.timedelta(hours=hours)
                self.assertEqual("backed up", history.daily(now))
                self.assertEqual(history.ALREADY, history.daily(now))
                damage(history.latest()[0])
                self.assertEqual(yesterday, history.latest()[0])

    def test_checksums_can_be_checked_without_this_tool(self):
        folder = history.backup(NOW)[0]
        tool = ["sha256sum"] if shutil.which("sha256sum") else ["shasum", "-a", "256"]
        subprocess.run([*tool, "-c", history.SUMS], cwd=folder, check=True, capture_output=True)
        self.assertEqual(0o600, os.stat(os.path.join(folder, history.SUMS)).st_mode & 0o777)

    def test_a_backup_made_by_hand_has_no_checksums_and_still_counts(self):
        folder = history.backup(NOW)[0]
        os.remove(os.path.join(folder, history.SUMS))
        by_hand = os.path.join(self.root, "phone-db-20261219-0900")
        os.rename(folder, by_hand)
        self.assertEqual(by_hand, history.latest()[0])

    def test_looking_at_backups_does_not_change_them(self):
        folder = history.backup(NOW)[0]
        before = {name: history.digest(os.path.join(folder, name)) for name in os.listdir(folder)}
        history.latest()
        self.assertEqual(before, {name: history.digest(os.path.join(folder, name)) for name in os.listdir(folder)})

    def test_a_copy_that_was_cut_off_is_cleared_by_the_next_backup_and_nothing_else_is(self):
        good = os.path.basename(history.backup(NOW - datetime.timedelta(days=1))[0])
        for name in (".partial-ab_12cd3", ".partial-my own notes", "phone-db-20261201-0900-check-me"):
            os.mkdir(os.path.join(self.root, name))
            shutil.copyfile(os.path.join(self.data, history.DB), os.path.join(self.root, name, history.DB))
        with history.lock():  # A backup that is running keeps its unfinished copy.
            self.assertNothingKept(history.Later, "already running")
        history.backup(NOW)
        self.assertEqual([".partial-my own notes", "phone-db-20261201-0900-check-me", good, NAME], self.kept())

    def test_full_disk(self):
        with mock.patch.object(history.shutil, "disk_usage", return_value=mock.Mock(free=history.KEEP_FREE)):
            self.assertNothingKept(phone.PhoneError, "out of space")
        self.assertNotIn(" cat ", self.phone.log())

    def test_a_busy_phone_is_left_alone(self):
        self.phone.write("busy", "")
        self.assertNothingKept(history.Later, "Another chat")
        self.assertEqual(("", []), (self.phone.log(), self.turns()))

    def test_a_turn_that_takes_too_long_waits_and_ends_no_other_chats_turn(self):
        real, asked = subprocess.run, []

        def run(command, **more):
            if history.TURN in command:
                asked.append(command[2])
                raise subprocess.TimeoutExpired(command, 20)
            return real(command, **more)
        with mock.patch.object(history.subprocess, "run", run):
            self.assertNothingKept(history.Later, "Another chat")
        self.assertEqual(["take"], asked)

    def test_a_turn_that_cannot_be_given_back_does_not_fail_a_good_backup(self):
        real = subprocess.run

        def run(command, **more):
            if command[-1] == "give":
                raise subprocess.TimeoutExpired(command, 20)
            return real(command, **more)
        with mock.patch.object(history.subprocess, "run", run):
            self.assertTrue(history.backup(NOW)[2])
        self.assertEqual([NAME], self.kept())

    def test_the_index_file_is_not_needed(self):
        os.remove(os.path.join(self.data, "battery_lab.db-shm"))
        self.assertEqual(100, history.backup(NOW)[1]["readings"])

    def test_two_backups_at_once(self):
        with history.lock():
            self.assertNothingKept(history.Later, "already running")
        self.assertEqual("", self.phone.log())

    def test_only_fixed_reads_are_sent(self):
        history.backup(NOW)
        sent = {line.split(" shell ", 1)[1] for line in self.phone.log().splitlines() if " shell " in line}
        self.assertEqual({phone.IDENTIFY, history.FACTS, *self.copies}, sent)
        for command in (history.FACTS, *self.copies):
            self.assertNotRegex(command, r"\b(rm|mv|cp|dd|tee|touch|sqlite3|chmod)\b|>")


class Job(HistoryTest):
    def test_once_a_day_and_no_contact_with_the_phone_after_that(self):
        self.assertEqual("backed up", history.daily(NOW))
        self.phone.write("log", "")
        with mock.patch.object(phone, "server_version", side_effect=AssertionError):
            self.assertEqual(history.ALREADY, history.daily(NOW + datetime.timedelta(hours=8)))
        self.assertEqual("", self.phone.log())
        self.assertEqual("backed up", history.daily(NOW + datetime.timedelta(days=1)))

    def test_a_folder_that_only_looks_like_a_backup_does_not_stop_the_day(self):
        os.makedirs(os.path.join(self.root, "phone-db-20261220-notes-check-me"))
        self.assertEqual("backed up", history.daily(NOW))

    def test_no_adb_server_means_it_waits_and_starts_none(self):
        with mock.patch.object(phone, "server_version", return_value=None):
            self.assertNothingKept(history.Later, "isn't running")
        self.assertEqual(("", []), (self.phone.log(), self.turns()))

    def run_job(self):
        with contextlib.redirect_stdout(None):
            self.assertEqual(0, history.main(["run"]))
        return history.last_log()

    def test_log_is_private_and_holds_no_address(self):
        self.addCleanup(os.umask, os.umask(0o022))
        os.makedirs(self.support, 0o755)
        history.log("a line")
        self.assertEqual(0o700, os.stat(self.support).st_mode & 0o777)
        self.phone.write("devices", "192.0.2.7:5555\toffline\n")
        self.assertIn("not backed up: Can't reach the phone", self.run_job())
        with mock.patch.object(history, "daily", side_effect=OSError("192.0.2.7")):
            self.assertRegex(self.run_job(), r"^\d{4}-\d\d-\d\d \d\d:\d\d not backed up: OSError$")
        path = os.path.join(self.support, "backup.log")
        with open(path) as f:
            self.assertNotIn("192.0.2", f.read())
        self.assertEqual(0o600, os.stat(path).st_mode & 0o777)
        self.assertEqual(0o700, os.stat(self.support).st_mode & 0o777)

    def test_turning_it_on_and_off(self):
        history.install()
        with open(history.AGENT, "rb") as f:
            job = plistlib.load(f)
        self.assertEqual((3600, "run"), (job["StartInterval"], job["ProgramArguments"][-1]))
        self.assertEqual({"ADB_SERVER_SOCKET": f"tcp:127.0.0.1:{phone.PORT}"}, job["EnvironmentVariables"])
        script = job["ProgramArguments"][1]
        self.assertTrue(script.startswith(self.support))
        # The copy has to work on its own, away from the project.
        done = subprocess.run([sys.executable, script, "help"], capture_output=True, text=True, cwd="/")
        self.assertEqual((2, ""), (done.returncode, done.stderr))
        history.remove()
        self.assertFalse(history.installed())

    def test_a_job_with_no_usable_adb_server_is_not_turned_on(self):
        with mock.patch.object(phone, "PORT", None), self.assertRaisesRegex(phone.PhoneError, "ADB_SERVER_SOCKET"):
            history.install()
        self.assertFalse(history.installed())

    def test_a_job_macos_refuses_is_not_shown_as_on(self):
        self.launchctl.return_value = 5
        with self.assertRaisesRegex(phone.PhoneError, "not turned on"):
            history.install()
        self.assertFalse(history.installed())

    def test_turning_it_on_again_waits_for_the_old_job_to_close(self):
        self.launchctl.side_effect = [0, 5, 5, 0]  # bootout, then three tries
        history.install()
        self.assertTrue(history.installed())
        self.assertEqual(4, self.launchctl.call_count)

    def test_no_answer_from_macos_leaves_nothing_that_could_start_later(self):
        self.launchctl.side_effect = [0, None, 0]
        with self.assertRaisesRegex(phone.PhoneError, "not turned on"):
            history.install()
        self.assertFalse(history.installed())
        self.assertEqual(["bootout", "bootstrap", "bootout"], [call.args[0] for call in self.launchctl.call_args_list])
        self.launchctl.side_effect = [None]
        with self.assertRaisesRegex(phone.PhoneError, "may run until"):
            history.remove()

    def test_a_launchctl_that_hangs_is_no_answer(self):
        self.stack.close()  # The real _launchctl.
        for error in (subprocess.TimeoutExpired("launchctl", 30), FileNotFoundError()):
            with mock.patch.object(history.subprocess, "run", side_effect=error):
                self.assertIsNone(history._launchctl("print", "x"))


class Button(HistoryTest, base.Page):
    def setUp(self):
        super().setUp()
        self.origin = f"http://127.0.0.1:{self.port}"

    def press(self, token, path="/toolkit/history", **headers):
        headers = {"Origin": self.origin, **headers}
        return self.get(path, "POST", f"token={token}", **{k: v for k, v in headers.items() if v is not None})[0]

    def token(self):
        return re.search(r"name=token value='([^']+)'", self.get("/toolkit/history")[1])[1]

    def test_a_press_backs_up_once(self):
        self.assertIn("There is no backup", self.get("/toolkit/history")[1])
        self.assertEqual("", self.phone.log())
        token = self.token()
        answer = self.press(token)
        self.assertEqual((303, "/toolkit/history"), (answer.status, answer.headers["Location"]))
        page = self.get("/toolkit/history")[1]
        self.assertIn("Backed up 100 readings.", page)
        self.assertNotIn("Backed up 100", self.get("/toolkit/history")[1])
        self.assertEqual(303, self.press(token).status)
        self.assertIn("nothing was done", self.get("/toolkit/history")[1])
        self.assertEqual(1, len(self.kept()))

    def test_other_sites_cannot_press_it(self):
        token = self.token()
        for headers in ({"Origin": None}, {"Origin": "null"}, {"Origin": "https://evil.example"},
                        {"Host": "evil.example", "Origin": "http://evil.example"}, {"Sec_Fetch_Site": "cross-site"}):
            with self.subTest(headers):
                self.assertEqual(403, self.press(token, **headers).status)
        self.assertEqual(404, self.press(token, "/toolkit/health").status)
        self.assertEqual(303, self.press("guess").status)
        self.assertEqual(("", []), (self.phone.log(), self.kept()))

    def test_a_mac_problem_is_told_without_its_path(self):
        with mock.patch.object(history, "backup", side_effect=OSError(28, "full", "/Users/name/secret")):
            self.press(self.token())
        page = self.get("/toolkit/history")[1]
        self.assertIn("did not finish (OSError)", page)
        self.assertNotIn("secret", page)

    def test_an_old_backup_is_called_out(self):
        history.backup(datetime.datetime.now() - datetime.timedelta(days=5))
        self.assertIn("5 days old", self.get("/toolkit/history")[1])

    def test_a_newer_copy_with_fewer_readings_is_the_first_thing_it_says(self):
        now = datetime.datetime.now()
        history.backup(now - datetime.timedelta(days=1))
        self.assertIn("is backed up", self.get("/toolkit/history")[1])
        self.save(40)
        history.backup(now)
        page = self.get("/toolkit/history")[1]
        self.assertIn("<p class=summary>A newer copy holds fewer readings", page)
        self.assertNotIn("is backed up", page)
        self.save(120)  # Solved later: only the table still lists it.
        history.backup(now + datetime.timedelta(minutes=1))
        page = self.get("/toolkit/history")[1]
        self.assertIn("is backed up", page)
        self.assertIn("1 with fewer readings", page)


class BatteryPage(HistoryTest, base.Page):
    """The older Battery Lab page uses the same checked phone and copy."""

    def setUp(self):
        super().setUp()
        self.phone.write("allowed", "\n".join([phone.IDENTIFY, history.FACTS, *self.copies, phone.READS["battery"],
                                               phone.READS["since_full"]]) + "\n")

    def test_it_shows_the_checked_copy_and_only_summary_lines(self):
        for rows in (100, 60):  # The second time shows that nothing of an earlier copy is left over.
            self.save(rows)
            response, body = self.get("/")
            self.assertEqual(200, response.status)
            self.assertNotIn("read the phone", body)
            self.assertIn("level: 81", body)
            self.assertIn("Screen off discharge: 10 mAh", body)
            self.assertNotIn("secret", body)
            with contextlib.closing(sqlite3.connect(os.path.join(sys.modules["mac_dashboard"].WORK, history.DB))) as db:
                self.assertEqual((rows,), db.execute("SELECT COUNT(*) FROM readings").fetchone())
        self.assertEqual([], self.kept())

    def test_a_bad_copy_or_no_phone_is_an_error_without_the_address(self):
        self.phone.write("on-cat", 'head -c 100 "$2"; exit 0')
        self.assertIn("does not match", self.get("/")[1])
        os.remove(os.path.join(self.folder, "on-cat"))
        self.phone.write("devices", "")
        body = self.get("/")[1]
        self.assertIn("reach the phone", body)
        self.assertNotIn("phone:1", body)


def load_tests(loader, tests, pattern):
    """Leaves out the tests inherited from the other file, which runs them itself."""
    suite = unittest.TestSuite()
    for case in HistoryTest.__subclasses__():
        suite.addTests(case(name) for name in vars(case) if name.startswith("test_"))
    return suite


if __name__ == "__main__":
    unittest.main()
