"""Copies the phone's photos to the Mac, full quality. The phone side only reads.

Nothing on the Mac is replaced: a file is copied under a temporary name, checked against the phone's own
checksum, and only then given its name, in a way that fails if the name is taken.
"""
import collections
import contextlib
import itertools
import os
import re
import shlex
import shutil
import tempfile
import threading

from . import history, phone

DEST = os.path.expanduser("~/Pictures/Phone Photos")
PHONE = "/storage/emulated/0"  # The main user's storage, never a Secure Folder's.
KEEP_FREE = 10_000_000_000
WAIT = 10  # Seconds between tries while another chat has the phone.
PARTIAL = ".unfinished-copy-"
VIDEOS = tuple(".3g2 .3gp .avi .flv .insv .m2ts .m4v .mkv .mov .mp4 .mpeg .mpg .mts .ts .webm .wmv".split())
CLOUD = re.compile(r"(dropbox|onedrive|google drive|box|box sync|icloud)\b.*|.*\.photoslibrary", re.I)

# Size, time and name of each file, closed off by a word that shows the list wasn't cut short.
LIST = (f"cd {PHONE} || exit 1; for d in DCIM Pictures; do if [ -e $d ]; then find $d"
        r" \( -name '.trashed-*' -o -name '.pending-*' -o -name .thumbnails \) -prune"
        r" -o -type f -printf '%s %T@ %p\0' || exit 1; fi; done; printf 'end\0'")

Item = collections.namedtuple("Item", "path size time")


class Stop(phone.PhoneError):
    """Ends the whole copy, not just one file."""


def listing(serial):
    result = phone.shell(serial, LIST)
    records = result.stdout.split(b"\0")
    found = [re.fullmatch(rb"(\d+) (-?\d+)(?:\.\d+)? ((?:DCIM|Pictures)/.+)", record, re.S) for record in records[:-2]]
    if result.returncode != 0 or records[-2:] != [b"end", b""] or None in found:
        raise Stop("The phone could not list its photos, so nothing was copied.")
    return [Item(match[3].decode("utf-8", "surrogateescape"), int(match[1]), int(match[2])) for match in found]


def is_video(item):
    return item.path.lower().endswith(VIDEOS)


def free():
    folder = DEST
    while not os.path.exists(folder):
        folder = os.path.dirname(folder)
    return shutil.disk_usage(folder).free


def _prepare():
    """The real destination, made and tested. Refuses places that would publish or upload the photos."""
    dest, home = os.path.realpath(DEST), os.path.realpath(os.path.expanduser("~"))
    synced = [os.path.join(home, name) for name in ("Desktop", "Documents", "Library")]
    above = [dest]
    while above[-1] != os.path.dirname(above[-1]):
        above.append(os.path.dirname(above[-1]))
    if any(folder in synced or CLOUD.fullmatch(os.path.basename(folder)) or os.path.exists(os.path.join(folder, ".git"))
           for folder in above):
        raise Stop("The photo folder is inside a project or a folder that syncs to the internet, so nothing was copied.")
    os.makedirs(dest, exist_ok=True)
    for name in os.listdir(dest):  # Only what an earlier run of this tool left unfinished.
        if name.startswith(PARTIAL):
            shutil.rmtree(os.path.join(dest, name), ignore_errors=True)
    work = tempfile.mkdtemp(prefix=PARTIAL, dir=dest)
    try:
        with open(os.path.join(work, "a"), "x"):
            os.link(os.path.join(work, "a"), os.path.join(work, "b"))
    except OSError:
        shutil.rmtree(work, ignore_errors=True)
        raise Stop("This drive can't protect existing files from being replaced. It must be formatted for the Mac.") from None
    return dest, work


def _batches(items):
    """Small groups, so the phone's checksums are asked for together and another chat can get a turn between."""
    batch = []
    for item in items:
        if batch and (len(batch) == 25 or sum(i.size for i in batch) + item.size > 2_000_000_000):
            yield batch
            batch = []
        batch.append(item)
    if batch:
        yield batch


def _checksums(serial, batch):
    names = " ".join(shlex.quote(f"{PHONE}/{item.path}") for item in batch)
    result = phone.shell(serial, f'for f in {names}; do sha256sum < "$f" || echo none; done; echo end',
                         timeout=60 + sum(item.size for item in batch) // 20_000_000)
    lines = result.stdout.decode("utf-8", "replace").split("\n")
    found = [re.fullmatch(r"none|([0-9a-f]{64})  ?-", line) for line in lines[:-2]]
    if result.returncode != 0 or lines[-2:] != ["end", ""] or len(found) != len(batch) or None in found:
        raise Stop("The phone stopped answering.")
    return [match[1] for match in found]


def _place(serial, item, checksum, dest, work):
    """Copies one file. False when the Mac already has it."""
    folder, name = os.path.split(os.path.join(dest, item.path))
    folder = os.path.realpath(folder)  # A link in the photo folder could lead somewhere else.
    parts = item.path.split("/")
    # A file or folder named .git on the phone would make the photo folder look like a project, and stop every
    # later copy. It is left on the phone and counted as not copied.
    if {"", ".", ".."} & set(parts) or ".git" in map(str.lower, parts) or os.path.commonpath([folder, dest]) != dest:
        raise OSError("outside the photo folder")
    if ".git" in os.path.relpath(folder, dest).lower().split(os.sep):  # A link on the Mac that leads into one.
        raise OSError("outside the photo folder")
    inside = folder
    while inside != dest:
        if os.path.exists(os.path.join(inside, ".git")):
            raise Stop("A folder inside the photo folder is a git project, so the copy stopped.")
        inside = os.path.dirname(inside)
    stem, end = os.path.splitext(name)
    names = (os.path.join(folder, name if n == 1 else f"{stem} ({n}){end}") for n in itertools.count(1))
    wanted = (item.size, checksum)
    for target in names:
        if not os.path.lexists(target):
            break
        if (os.path.isfile(target) and not os.path.islink(target) and os.path.getsize(target) == item.size
                and history.digest(target) == wanted):
            return False
    temporary = os.path.join(work, "copy")
    with contextlib.suppress(FileNotFoundError):
        os.remove(temporary)
    if shutil.disk_usage(dest).free < item.size + KEEP_FREE:
        raise Stop("The Mac is running low on space, so the copy stopped with 10 GB still free.")
    with open(temporary, "xb") as f:
        # One byte more than expected, so a file that grew is noticed without filling the Mac.
        result = phone.shell(serial, f"head -c {item.size + 1} " + shlex.quote(f"{PHONE}/{item.path}"),
                             timeout=300 + item.size // 1_000_000, output=f)
    if result.returncode != 0 or history.digest(temporary) != wanted:
        raise phone.PhoneError("The copy does not match the phone's file.")
    os.utime(temporary, (item.time, item.time))
    os.makedirs(folder, exist_ok=True)
    while True:
        try:
            os.link(temporary, target)  # Unlike a rename, this never replaces a file.
            return True
        except FileExistsError:
            target = next(names)


class Job:
    """One copy, run beside the page so the page can show how far it is."""

    def __init__(self, videos):
        self.videos, self.message, self.running, self.waiting = videos, None, True, False
        self.total = self.total_size = self.done_size = 0
        self.copied = self.already = self.failed = self.left_out = 0
        self.stopping = threading.Event()

    def run(self):
        try:
            with history.lock():
                self._run()
        except phone.PhoneError as e:
            self.message = str(e)
        except Exception as e:  # the type only: the text could hold a file name
            self.message = f"The copy stopped ({type(e).__name__})."
        finally:
            self.running = False

    @contextlib.contextmanager
    def _turn(self):
        """The phone, once no other chat is using it. A long copy gives it back between groups."""
        with contextlib.ExitStack() as held:
            while True:
                if self.stopping.is_set():
                    raise Stop("Stopped.")
                try:
                    held.enter_context(history.turn())
                    break
                except history.Later:
                    self.waiting = True
                    self.stopping.wait(WAIT)
            self.waiting = False
            yield

    def _run(self):
        with self._turn():
            everything = listing(phone.find())
        items = [item for item in everything if self.videos or not is_video(item)]
        items.sort(key=is_video)  # Photos first, in case the Mac runs out of room.
        self.left_out = len(everything) - len(items)
        self.total, self.total_size = len(items), sum(item.size for item in items)
        dest, work = _prepare()
        try:
            for batch in _batches(items):
                with self._turn():
                    self.serial = phone.find()  # Each time: after a dropped link the phone can have a new name.
                    for item, checksum in zip(batch, _checksums(self.serial, batch)):
                        if self.stopping.is_set():
                            raise Stop("Stopped.")
                        self._one(item, checksum, dest, work)
                        self.done_size += item.size
        finally:
            shutil.rmtree(work, ignore_errors=True)  # Only the unfinished copy.

    def _one(self, item, checksum, dest, work):
        try:
            if checksum is None:
                self.failed += 1
            elif _place(self.serial, item, checksum, dest, work):
                self.copied += 1
            else:
                self.already += 1
        except Stop:
            raise
        except phone.PhoneError:
            self.failed += 1
            self.serial = phone.find()  # Ends the copy, with the reason, if the phone is gone.
        except OSError:
            self.failed += 1


current = None  # The copy that is running, or the last one.
_starting = threading.Lock()


def start(videos=False):
    global current
    with _starting:
        if current and current.running:
            raise phone.PhoneError("A copy is already running.")
        current = Job(videos)
        threading.Thread(target=current.run, daemon=True, name="photos").start()


def stop(wait=0):
    """Ends the copy after the file it is on. Finished files stay."""
    if current and current.running:
        current.stopping.set()
        for thread in threading.enumerate():
            if wait and thread.name == "photos":
                thread.join(wait)
