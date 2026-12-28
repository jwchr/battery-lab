"""Copies the Battery Lab history from the phone to the Mac. The phone side only reads.

    python3 tools/phone_toolkit/history.py run       one backup now, unless today's is already good
    python3 tools/phone_toolkit/history.py install   do that every hour, by itself (launchd)
    python3 tools/phone_toolkit/history.py remove    stop doing it by itself; backups stay

Nothing here deletes or replaces a backup. A copy only gets its final name after every check passed.
"""
import contextlib
import datetime
import fcntl
import hashlib
import json
import os
import plistlib
import re
import shutil
import signal
import sqlite3
import subprocess
import sys
import tempfile
import time

if __package__:
    from . import phone
else:
    sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
    from phone_toolkit import phone

ROOT = os.path.expanduser("~/Projects/battery-lab-backups")
SUPPORT = os.path.expanduser("~/Library/Application Support/Battery Lab")
TURN = os.path.expanduser("~/Projects/control-center/phone-turn.sh")  # Shared by the Mac chats, not in this repo.
SHELL = "/bin/zsh"  # Runs that script.
LABEL = "com.batterylab.history-backup"
AGENT = os.path.expanduser(f"~/Library/LaunchAgents/{LABEL}.plist")

# Not the -shm file: it is only an index that SQLite rebuilds from the -wal, and it can come and go at any time.
DB, WAL = FILES = ("battery_lab.db", "battery_lab.db-wal")
TABLES = {"readings", "experiments", "forecasts", "capability_probes", "probe_events", "context_journal"}
GOOD = re.compile(r"phone-db-(\d{8}-\d{4}(?:\d\d)?)")
CHECK = "-check-me"
UNFINISHED = re.compile(r"\.partial-[a-z0-9_]{8}")  # What tempfile.mkdtemp makes in backup().
SUMS = "checksums.txt"  # Saved with each backup. `shasum -a 256 -c checksums.txt` reads it too.
KEEP_FREE = 1_000_000_000
ALREADY = "today's backup is already there"

# Size and SHA-256 of each file. "none" is a file that isn't there; a file that can't be read, or a
# list that was cut off, matches neither.
FACTS = (f"run-as {phone.PKG} sh -c 'cd databases || exit 1; for f in {' '.join(FILES)}; do"
         ' if [ -e "$f" ]; then echo "$f $(stat -c %s "$f") $(sha256sum < "$f")"; else echo "$f none"; fi;'
         " done'")


class Later(phone.PhoneError):
    """Nothing is wrong; it just can't be done right now."""


def _facts(serial):
    result = phone.shell(serial, FACTS)
    lines = result.stdout.decode("utf-8", "replace").split("\n")
    found = {}
    for name, line in zip(FILES, lines):
        match = re.fullmatch(re.escape(name) + r" (?:none|(\d+) ([0-9a-f]{64})  ?-)\r?", line)
        if match:
            found[name] = (int(match[1]), match[2]) if match[1] else None
    if result.returncode != 0 or len(found) != len(FILES) or not found[DB]:
        raise phone.PhoneError("The phone did not let the history be read, so nothing was backed up.")
    return found


def digest(path):
    with open(path, "rb") as f:
        return os.path.getsize(path), hashlib.file_digest(f, "sha256").hexdigest()


def _sums(folder):
    paths = [os.path.join(folder, name) for name in FILES]
    return "".join(f"{digest(path)[1]}  {os.path.basename(path)}\n" for path in paths if os.path.exists(path))


def _unchanged(folder):
    """False when a backup is no longer what was copied, or can't prove it."""
    try:
        with open(os.path.join(folder, SUMS)) as f:
            return f.read() == _sums(folder)
    except FileNotFoundError:
        return len(os.path.basename(folder)) == len("phone-db-20260101-0000")  # Made by hand, before this tool.


def inspect(folder):
    """Row count and newest reading. Works on a second copy, because opening a database can change it."""
    with tempfile.TemporaryDirectory(prefix="battery-lab-check-") as work:
        for name in FILES:
            if os.path.exists(os.path.join(folder, name)):
                shutil.copyfile(os.path.join(folder, name), os.path.join(work, name))
        try:
            with contextlib.closing(sqlite3.connect(os.path.join(work, DB))) as db:
                if [row[0] for row in db.execute("PRAGMA integrity_check")] != ["ok"]:
                    raise phone.PhoneError("The copy failed the database check, so it was not kept.")
                have = {row[0] for row in db.execute("SELECT name FROM sqlite_master WHERE type='table'")}
                if not TABLES <= have:
                    raise phone.PhoneError("The copy is missing part of the history, so it was not kept.")
                rows, newest = db.execute("SELECT COUNT(*), MAX(time_ms) FROM readings").fetchone()
        except sqlite3.Error:
            raise phone.PhoneError("The copy could not be opened as a database, so it was not kept.") from None
    return {"readings": rows, "newest_ms": newest}


def made(folder):
    """When a backup was made, from its name. None for anything that isn't a finished, good backup."""
    match = GOOD.fullmatch(os.path.basename(folder))
    if not match:
        return None
    try:
        return datetime.datetime.strptime(match[1], "%Y%m%d-%H%M%S" if len(match[1]) > 13 else "%Y%m%d-%H%M")
    except ValueError:
        return None


def latest():
    """(folder, when, facts) of the newest good backup, or None. A damaged one is passed over."""
    with contextlib.suppress(FileNotFoundError):
        folders = [os.path.join(ROOT, name) for name in os.listdir(ROOT)]
        for folder in sorted(filter(made, folders), key=made, reverse=True):
            with contextlib.suppress(phone.PhoneError, OSError, UnicodeDecodeError):
                if _unchanged(folder):
                    return folder, made(folder), inspect(folder)
    return None


def to_check():
    """When each copy that held fewer readings was made, oldest first."""
    with contextlib.suppress(FileNotFoundError):
        names = [name.removesuffix(CHECK) for name in os.listdir(ROOT) if name.endswith(CHECK)]
        return sorted(filter(None, map(made, names)))
    return []


@contextlib.contextmanager
def lock():
    """One backup at a time, photos included."""
    os.makedirs(SUPPORT, mode=0o700, exist_ok=True)
    os.chmod(SUPPORT, 0o700)
    with open(os.path.join(SUPPORT, "backup.lock"), "w") as held:
        try:
            fcntl.flock(held, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            raise Later("A backup is already running.") from None
        yield


@contextlib.contextmanager
def turn():
    """Not while another chat is using the phone."""
    shared = os.path.exists(TURN)
    try:
        taken = not shared or subprocess.run([SHELL, TURN, "take", "Battery Lab backup"], timeout=20,
                                             capture_output=True, stdin=subprocess.DEVNULL).returncode == 0
    except subprocess.TimeoutExpired:  # Not given back: "give" would end another chat's turn too.
        taken = False
    if not taken:
        raise Later("Another chat is using the phone. The backup will wait.")
    try:
        yield
    finally:
        if shared:  # A turn that can't be given back runs out by itself, and the copy is still good.
            with contextlib.suppress(OSError, subprocess.SubprocessError):
                subprocess.run([SHELL, TURN, "give"], timeout=20, capture_output=True, stdin=subprocess.DEVNULL)


def _copy(serial, name, target):
    with open(target, "xb") as f:
        if phone.shell(serial, f"run-as {phone.PKG} cat databases/{name}", timeout=300, output=f).returncode != 0:
            raise phone.PhoneError("The copy from the phone was cut off, so it was not kept.")


def snapshot(serial, folder, before=None):
    """Copies the history into an empty folder and checks it against the phone's own checksums."""
    before = before or _facts(serial)
    for name in FILES:
        if before[name]:
            _copy(serial, name, os.path.join(folder, name))
            os.chmod(os.path.join(folder, name), 0o600)
    if _facts(serial) != before:
        raise Later("The phone saved something new during the copy. It needs another try.")
    for name in FILES:
        if before[name] and digest(os.path.join(folder, name)) != before[name]:
            raise phone.PhoneError("The copy does not match the phone's file, so it was not kept.")


def backup(now=None):
    """Makes one backup. Returns (folder, facts, good). Raises phone.PhoneError when nothing was kept."""
    now = now or datetime.datetime.now()
    if phone.server_version() is None:
        raise Later("The adb helper isn't running on this Mac, so the phone can't be reached.")
    with lock(), turn():
        serial = phone.find()
        os.makedirs(ROOT, mode=0o700, exist_ok=True)
        os.chmod(ROOT, 0o700)
        for name in filter(UNFINISHED.fullmatch, os.listdir(ROOT)):  # From a run that was cut off. Only one runs at a time.
            shutil.rmtree(os.path.join(ROOT, name), ignore_errors=True)
        before = _facts(serial)
        size = sum(fact[0] for fact in before.values() if fact)
        if shutil.disk_usage(ROOT).free < size * 2 + KEEP_FREE:
            raise phone.PhoneError("The Mac is almost out of space, so nothing was backed up.")
        last = latest()
        work = tempfile.mkdtemp(prefix=".partial-", dir=ROOT)  # Readable by this Mac user only.
        try:
            snapshot(serial, work, before)
            with open(os.path.join(work, SUMS), "x") as f:
                os.chmod(f.name, 0o600)
                f.write(_sums(work))
            facts = inspect(work)
            good = last is None or facts["readings"] >= last[2]["readings"]
            folder = os.path.join(ROOT, f"phone-db-{now:%Y%m%d-%H%M%S}" + ("" if good else CHECK))
            if os.path.exists(folder):
                raise phone.PhoneError("A backup with this time already exists, so nothing was replaced.")
            os.rename(work, folder)
        except BaseException:
            shutil.rmtree(work, ignore_errors=True)  # Only the unfinished copy made above.
            raise
    return folder, facts, good


def daily(now=None):
    """The timed job: at most one good backup a day, and no contact with the phone once it is there."""
    now = now or datetime.datetime.now()
    last = latest()
    if now.date() in {when.date() for when in to_check() + ([last[1]] if last else [])}:
        return ALREADY
    folder, _, good = backup(now)
    return "backed up" if good else "backed up, but it holds fewer readings than the last one: check it"


def last_log():
    """The last line of the timed job's log, or None."""
    with contextlib.suppress(FileNotFoundError, IndexError):
        with open(os.path.join(SUPPORT, "backup.log")) as f:
            return f.readlines()[-1].strip()
    return None


def log(text, now=None):
    """Times and results only."""
    os.makedirs(SUPPORT, mode=0o700, exist_ok=True)
    os.chmod(SUPPORT, 0o700)
    with open(os.open(os.path.join(SUPPORT, "backup.log"), os.O_WRONLY | os.O_CREAT | os.O_APPEND, 0o600), "a") as f:
        f.write(f"{now or datetime.datetime.now():%Y-%m-%d %H:%M} {text}\n")


def installed():
    return os.path.exists(AGENT)


def _launchctl(*args):
    """launchctl's exit code, or None if it can't be run or gives no answer in 30 seconds."""
    with contextlib.suppress(OSError, subprocess.TimeoutExpired):
        return subprocess.run(["/bin/launchctl", *args], capture_output=True, timeout=30,
                              stdin=subprocess.DEVNULL).returncode


def start_job(label, agent, job):
    """Hands a job to macOS in place of any earlier one. False, with nothing left behind, if macOS refuses it."""
    os.makedirs(os.path.dirname(agent), exist_ok=True)
    with open(agent, "wb") as f:
        plistlib.dump({"Label": label, **job}, f)
    domain = f"gui/{os.getuid()}"
    _launchctl("bootout", f"{domain}/{label}")
    for wait in (1, 2, 4, 0):  # macOS refuses the new job until the old one has finished closing.
        code = _launchctl("bootstrap", domain, agent)
        if code == 0:
            return True
        if code is None:
            break
        time.sleep(wait)
    os.remove(agent)
    _launchctl("bootout", f"{domain}/{label}")  # One that gave no answer may have been taken all the same.
    return False


def install():
    """Runs a copy of these files, so switching branches in the project can't break the job.
    The job uses the adb server this was run with, since macOS doesn't hand it ADB_SERVER_SOCKET."""
    if phone.PORT is None:
        raise phone.PhoneError(phone.BAD_PORT)
    home = os.path.join(SUPPORT, "phone_toolkit")
    source = os.path.dirname(os.path.abspath(__file__))
    os.makedirs(home, mode=0o700, exist_ok=True)
    for name in ("__init__.py", "phone.py", "history.py"):
        shutil.copyfile(os.path.join(source, name), os.path.join(home, name))
    if not start_job(LABEL, AGENT, {
            "ProgramArguments": [sys.executable, os.path.join(home, "history.py"), "run"],
            "EnvironmentVariables": {"ADB_SERVER_SOCKET": f"tcp:127.0.0.1:{phone.PORT}"},
            "StartInterval": 3600, "RunAtLoad": True, "ProcessType": "Background"}):
        raise phone.PhoneError("macOS did not accept the timed backup, so it was not turned on.")


def remove():
    answer = _launchctl("bootout", f"gui/{os.getuid()}/{LABEL}")
    with contextlib.suppress(FileNotFoundError):
        os.remove(AGENT)
    if answer is None:
        raise phone.PhoneError("macOS gave no answer, so the timed backup may run until the Mac restarts.")


def main(arguments):
    os.umask(0o077)
    if arguments == ["run"]:
        signal.signal(signal.SIGTERM, lambda *_: sys.exit(1))  # So a stopped run removes its unfinished copy.
        try:
            result = daily()
        except Later as e:
            result = f"waiting: {e}"
        except phone.PhoneError as e:
            result = f"not backed up: {e}"
        except Exception as e:  # the type only: the text could hold a path or an address
            result = f"not backed up: {type(e).__name__}"
        if result != ALREADY:
            log(result)
        print(result)
        return 0
    if arguments in (["install"], ["remove"]):
        try:
            install() if arguments == ["install"] else remove()
        except phone.PhoneError as e:
            print(e)
            return 1
        print("Automatic backup is on." if installed() else "Automatic backup is off. Backups were kept.")
        return 0
    print(__doc__)
    return 2


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
