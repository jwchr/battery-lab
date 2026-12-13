"""Synthetic fixtures for the Mac report tools. No phone is needed."""
import contextlib
import importlib.util
import os
from pathlib import Path
import re
import shutil
import sqlite3
import subprocess
import sys
import tempfile
import unittest
from unittest import mock


TOOLS = Path(__file__).resolve().parent


class DashboardRegressionTest(unittest.TestCase):
    def setUp(self):
        spec = importlib.util.spec_from_file_location("dashboard_test", TOOLS / "mac_dashboard.py")
        self.dashboard = importlib.util.module_from_spec(spec)
        with mock.patch.object(sys, "argv", ["dashboard"]):
            spec.loader.exec_module(self.dashboard)
        self.addCleanup(shutil.rmtree, self.dashboard.WORK)
        self.folder = tempfile.TemporaryDirectory()
        self.addCleanup(self.folder.cleanup)
        path = Path(self.folder.name) / "fixture ?#%.db"
        with contextlib.closing(sqlite3.connect(path)) as db:
            db.execute("CREATE TABLE forecasts(status, start_pct, lab_rate_pp_per_hr, "
                       "actual_4h_pct, android_hours_to_empty)")
            db.executemany("INSERT INTO forecasts VALUES (?, ?, ?, ?, ?)", [
                ("depleted", 20, 10.0, 0, 2.0),
                ("positive", 80, 10.0, 35, 8.0),
                ("no_android", 20, 10.0, 0, 0),
            ])
            db.commit()
        self.dashboard.FIXED_DB = str(path)

    def test_rejects_requests_for_other_host_names(self):
        import http.client, http.server, threading
        self.dashboard.page = lambda: "<p>ok</p>"
        server = http.server.HTTPServer(("127.0.0.1", 0), self.dashboard.Handler)
        self.addCleanup(server.server_close)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        self.addCleanup(server.shutdown)
        port = server.server_address[1]
        self.dashboard.ALLOWED_HOSTS = {f"127.0.0.1:{port}", f"localhost:{port}"}

        def status(host):
            conn = http.client.HTTPConnection("127.0.0.1", port, timeout=5)
            conn.request("GET", "/", headers={"Host": host})
            code = conn.getresponse().status
            conn.close()
            return code

        self.assertEqual(200, status(f"127.0.0.1:{port}"))
        self.assertEqual(200, status(f"localhost:{port}"))
        self.assertEqual(403, status(f"attacker.example:{port}"))
        self.assertEqual(200, status(f"LocalHost:{port}"))  # host names are case-insensitive
        self.assertEqual(403, status(f"localhost.attacker.example:{port}"))

    def test_clamped_errors_and_special_path(self):
        page = self.dashboard.page()
        for status, lab, android in [("depleted", "0.0", "0.0"),
                                      ("positive", "5.0", "5.0"),
                                      ("no_android", "0.0", "")]:
            self.assertIn(f"<td>{status}</td><td>1</td><td>{lab}</td><td>{android}</td>", page)

    def test_removed_notes_and_tests_stay_hidden(self):
        with contextlib.closing(sqlite3.connect(self.dashboard.FIXED_DB)) as db:
            db.execute("CREATE TABLE context_journal(time_ms, category, title, deleted_ms)")
            db.executemany("INSERT INTO context_journal VALUES (?, ?, ?, ?)", [
                (1_000, "note", "kept note", None), (2_000, "note", "removed note", 3_000)])
            db.execute("CREATE TABLE experiments(mode, start_ms, start_pct, end_ms, end_pct, abandoned_ms)")
            db.executemany("INSERT INTO experiments VALUES (?, ?, ?, ?, ?, ?)", [
                ("baseline", 1_000, 90, 5_000, 80, None), ("monitoring", 2_000, 70, None, None, 3_000)])
            db.commit()
        page = self.dashboard.page()
        self.assertIn("kept note", page)
        self.assertNotIn("removed note", page)
        self.assertIn("<td>baseline</td>", page)
        self.assertNotIn("<td>monitoring</td>", page)

    def test_older_database_without_removal_marks_still_lists_rows(self):
        with contextlib.closing(sqlite3.connect(self.dashboard.FIXED_DB)) as db:
            db.execute("CREATE TABLE context_journal(time_ms, category, title)")
            db.execute("INSERT INTO context_journal VALUES (1000, 'note', 'old schema note')")
            db.commit()
        self.assertIn("old schema note", self.dashboard.page())

    def test_connection_closes_on_success_and_exception(self):
        connect = sqlite3.connect
        connections = []

        def capture(*args, **kwargs):
            db = connect(*args, **kwargs)
            connections.append(db)
            return db

        with mock.patch.object(self.dashboard.sqlite3, "connect", side_effect=capture):
            self.dashboard.page()
            with mock.patch.object(self.dashboard, "q", side_effect=RuntimeError("fixture failure")):
                with self.assertRaisesRegex(RuntimeError, "fixture failure"):
                    self.dashboard.page()
        self.assertEqual(2, len(connections))
        for db in connections:
            with self.assertRaises(sqlite3.ProgrammingError):
                db.execute("SELECT 1")


class SoakReportRegressionTest(unittest.TestCase):
    def test_wal_and_empty_foreground_history(self):
        sqlite_cli = shutil.which("sqlite3")
        self.assertIsNotNone(sqlite_cli, "sqlite3 CLI is required for this check")
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            path = root / "fixture.db"
            db = sqlite3.connect(path)
            self.addCleanup(db.close)
            db.executescript("""
                CREATE TABLE readings(id INTEGER, device TEXT, time_ms INTEGER,
                                      percent INTEGER, charging INTEGER, source TEXT);
                CREATE TABLE probe_events(time_ms INTEGER);
                CREATE TABLE experiments(id INTEGER);
            """)
            db.execute("PRAGMA journal_mode=WAL")
            db.execute("PRAGMA wal_autocheckpoint=0")
            db.execute("INSERT INTO readings VALUES (1, 'test', 1000, 20, 0, 'test_source')")
            db.commit()
            self.assertGreater(Path(str(path) + "-wal").stat().st_size, 0)
            adb = root / "adb"
            adb.write_text("#!" + sys.executable + "\n" + '''
import os
from pathlib import Path
import sys
args = sys.argv[1:]
if args == ["get-state"]:
    sys.exit(0)
if args[0] == "shell" and "test -s" in args[-1]:
    print(os.environ.get("WAL_PRESENT", "absent"))
    sys.exit(0)
if args[0] == "exec-out":
    suffix = args[-1].split("battery_lab.db", 1)[1]
    mode = os.environ["SIDECAR_MODE"]
    if not suffix:
        # Count main-database copies; "once" changes the 2nd copy (a checkpoint between the
        # first pair), "always" changes every re-check, so no pair ever matches.
        counter = Path(os.environ["COUNTER"])
        n = int(counter.read_text() or "0") + 1 if counter.exists() else 1
        counter.write_text(str(n))
        race = os.environ.get("MAIN_RACE", "none")
        data = Path(os.environ["FIXTURE_DB"]).read_bytes()
        if (race == "once" and n == 2) or (race == "always" and n % 2 == 0):
            data += b"checkpointed"
        sys.stdout.buffer.write(data)
        sys.exit(0)
    if suffix and mode != "valid":
        if mode == "error":
            print("cat: unavailable")
        if mode == "partial":
            sys.stdout.buffer.write(b"partial")
        if mode == "other_error":
            print("/system/bin/sh: denied")
        sys.exit(1 if mode in ("missing", "partial") else 0)
    sys.stdout.buffer.write(Path(os.environ["FIXTURE_DB"] + suffix).read_bytes())
elif args[1:3] == ["dumpsys", "usagestats"]:
    print(os.environ["USAGE_TEXT"])
''')
            adb.chmod(0o755)
            sqlite_wrapper = root / "sqlite3"
            sqlite_wrapper.write_text("#!" + sys.executable + "\n" + '''
import os
from pathlib import Path
import sys
path = sys.argv[1]
if os.environ["SIDECAR_MODE"] != "valid":
    assert not Path(path + "-wal").exists()
# Never a pulled -shm: sqlite3 rebuilds it from the -wal that was pulled.
assert not Path(path + "-shm").exists()
os.execv(os.environ["REAL_SQLITE"], [os.environ["REAL_SQLITE"], *sys.argv[1:]])
''')
            sqlite_wrapper.chmod(0o755)
            for mode in ("valid", "missing", "empty", "error", "other_error", "partial"):
                for usage in ("", "package=com.batterylab.personal type=ACTIVITY_PAUSED",
                              "package=com.batterylab.personal type=ACTIVITY_RESUMED"):
                    with self.subTest(sidecars=mode, usage=usage):
                        env = dict(os.environ, ADB=str(adb), FIXTURE_DB=str(path),
                                   SIDECAR_MODE=mode, USAGE_TEXT=usage, REAL_SQLITE=sqlite_cli,
                                   COUNTER=str(root / f"count-{mode}-{len(usage)}"),
                                   PATH=str(root) + os.pathsep + os.environ["PATH"])
                        result = subprocess.run(["bash", str(TOOLS / "soak_report.sh")],
                                                env=env, capture_output=True, text=True, timeout=20)
                        self.assertEqual(0, result.returncode, result.stderr)
                        self.assertIn("App foreground starts logged: 0", result.stdout)
                        if mode == "valid":
                            self.assertRegex(result.stdout, re.compile(r"dev1\s+test_source\s+1\s+1"))
            base = dict(os.environ, ADB=str(adb), FIXTURE_DB=str(path), USAGE_TEXT="",
                        REAL_SQLITE=sqlite_cli, PATH=str(root) + os.pathsep + os.environ["PATH"])

            def run(name, **extra):
                env = dict(base, COUNTER=str(root / f"count-{name}"), **extra)
                return subprocess.run(["bash", str(TOOLS / "soak_report.sh")],
                                      env=env, capture_output=True, text=True, timeout=60)

            with self.subTest("a -wal the phone has but that didn't copy is never skipped"):
                for mode in ("partial", "error", "missing"):
                    result = run(f"present-{mode}", SIDECAR_MODE=mode, WAL_PRESENT="present")
                    self.assertEqual(1, result.returncode, result.stdout)
                    self.assertIn("after 3 tries", result.stderr)
            with self.subTest("can't tell whether the phone has a -wal: fail, don't guess"):
                result = run("unknown", SIDECAR_MODE="partial", WAL_PRESENT="")
                self.assertEqual(1, result.returncode, result.stdout)
            with self.subTest("a checkpoint between copies is retried"):
                result = run("race-once", SIDECAR_MODE="valid", MAIN_RACE="once")
                self.assertEqual(0, result.returncode, result.stderr)
                self.assertRegex(result.stdout, re.compile(r"dev1\s+test_source\s+1\s+1"))
                self.assertEqual("4", (root / "count-race-once").read_text())
            with self.subTest("a database that keeps changing gives a clear error, not a report"):
                result = run("race-always", SIDECAR_MODE="valid", MAIN_RACE="always")
                self.assertEqual(1, result.returncode, result.stdout)
                self.assertIn("after 3 tries", result.stderr)
                self.assertNotIn("App foreground", result.stdout)


if __name__ == "__main__":
    unittest.main()
