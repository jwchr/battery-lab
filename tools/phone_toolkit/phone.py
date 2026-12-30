"""The one place that talks to the phone. Standard library only.

Reads are a fixed list (READS): a page can ask for one by name but can never supply a command. `change` is the only
function that changes the phone, and it knows two kinds of setting.
Error messages are written here and never include the phone's address, serial or raw output.
"""
import contextlib
import os
import re
import shutil
import socket
import subprocess
import tempfile
import threading
import time

PKG = "com.batterylab.personal"
SDK_ADB = "/opt/homebrew/share/android-commandlinetools/platform-tools/adb"
ADB = os.environ.get("ADB") or (SDK_ADB if os.path.exists(SDK_ADB) else shutil.which("adb") or SDK_ADB)


def _port(setting):
    """The one adb server the toolkit uses: this Mac's, on adb's usual port or the one ADB_SERVER_SOCKET names.
    None for a setting that isn't a port on this Mac."""
    if not setting:
        return 5037
    named = re.fullmatch(r"tcp:(?:(?:127\.0\.0\.1|localhost):)?(\d{1,5})", setting)
    return int(named.group(1)) if named and 0 < int(named.group(1)) < 65536 else None


PORT = _port(os.environ.get("ADB_SERVER_SOCKET"))
KNOWN = os.path.expanduser("~/Library/Application Support/Battery Lab/phone-id")  # Private: the phone's serial.
SERIAL = re.compile(r"[A-Za-z0-9]{4,64}")
BAD_PORT = "ADB_SERVER_SOCKET must name a port on this Mac, like tcp:127.0.0.1:5040."

PERMISSIONS = ("FINE_LOCATION", "COARSE_LOCATION", "RECORD_AUDIO", "CAMERA")
BACKGROUND = "RUN_ANY_IN_BACKGROUND"
ANIMATIONS = {"window_animation_scale": "Windows", "transition_animation_scale": "Moving between screens",
              "animator_duration_scale": "Inside apps"}
SPEED = re.compile(r"\d{1,3}(\.\d{1,12})?", re.A)


def _filtered(dump, awk):
    """A dump whose service can't be limited to one user. The filter runs on the phone, so records of a
    Secure Folder or work profile (printed as u150a12, or as a uid from 100000 up) never reach the Mac."""
    return f"set -o pipefail; {dump} | awk {awk}"


# True in awk when the uid in a line's second word is the main user's.
MAIN_USER = "$2 !~ /^u[1-9]/ && $2 !~ /^[1-9][0-9][0-9][0-9][0-9][0-9]/"

# Every read the toolkit can make. Never `batterystats --checkin`: it hands over an old finished record and
# deletes it from the phone.
READS = {
    "battery": "dumpsys battery",
    "drain": _filtered("dumpsys batterystats --usage",
                       r"""'/^    UID /{apps=1; if (""" + MAIN_USER + r""") print; next}"""
                       r""" /\(on battery/{detail=1} !apps && !detail{print}'"""),
    "since_full": _filtered("dumpsys batterystats --charged",
                            "'/^ *Time on battery/ || /^ *Total run time/ || /^ *Discharge/ || /^ *Screen off discharge/"
                            " || /^ *Screen on discharge/ || /^ *Capacity:/ || /^ *Computed drain/"
                            " || /^ *Start clock time/{print}'"),
    "counters": _filtered("dumpsys batterystats -c --charged",
                          """-F, '$4=="bt" || ($4=="awl" && $2<100000)'"""),
    "alarms": _filtered("dumpsys alarm",
                        r"""'/Runtime uptime/{print} /Alarm Stats:/{on=1; print}"""
                        r""" on && /wakeups:$/ && !/^ *(\*ACTIVE\* )?u[1-9]/"""
                        r""" && !/^ *(\*ACTIVE\* )?[1-9][0-9][0-9][0-9][0-9][0-9]/{print}'"""),
    "sleep": _filtered("dumpsys deviceidle", "'/^  Settings:/{print} /^(  [^ ].*)?$/{on = /Idling history:/} on{print}'"),
    "heat": "dumpsys thermalservice",
    "boot": "cmd package query-receivers --user 0 --brief -a android.intent.action.BOOT_COMPLETED",
    "user_apps": "pm list packages --user 0 -3 -U",
    "all_apps": "pm list packages --user 0 -U",
    "patch": "getprop ro.build.version.security_patch",
    "screen_readers": "settings --user 0 get secure enabled_accessibility_services",
    "notification_readers": "settings --user 0 get secure enabled_notification_listeners",
    # "Unplaced" tells the reader a setting stood where none is expected, so it can't pass for "never set". Lines
    # indented less only say who is watching the settings.
    **{f"ops_{name}": _filtered(f"dumpsys appops --op {name}",
                                "'/^AppOps Service state/{print} /^ ? ?[^ ]/{uid = /^  Uid /; on = (uid && "
                                f"{MAIN_USER})}} on{{print}} !uid && /^      {BACKGROUND}/{{print \"Unplaced\"}}'")
       for name in (*PERMISSIONS, BACKGROUND)},
    "animations": f"for k in {' '.join(ANIMATIONS)}; do settings --user 0 get global $k || exit 1; done",
}

# Asked of every connected device, to pick the phone.
IDENTIFY = ("echo hw=$(getprop ro.serialno); echo qemu=$(getprop ro.boot.qemu);"
            " echo kind=$(getprop ro.build.characteristics);"
            f" run-as {PKG} ls databases/battery_lab.db >/dev/null 2>&1 && echo history=yes")


class PhoneError(Exception):
    """A message that is safe to show on the page."""


class Unreachable(PhoneError):
    """No phone answered."""


SLOW = "The phone took too long to answer. Try again."
_limit = threading.local()


@contextlib.contextmanager
def within(seconds):
    """One time limit for everything this thread asks of the phone, on top of the limit of each command."""
    _limit.end = time.monotonic() + seconds
    try:
        yield
    finally:
        _limit.end = None


def _adb(*args, timeout=60, output=subprocess.PIPE):
    if getattr(_limit, "end", None) is not None:
        timeout = min(timeout, _limit.end - time.monotonic())
        if timeout <= 0:
            raise PhoneError(SLOW)
    try:
        return subprocess.run([ADB, *args], stdout=output, stderr=subprocess.PIPE, timeout=timeout,
                              stdin=subprocess.DEVNULL,
                              env={**os.environ, "ADB_SERVER_SOCKET": f"tcp:127.0.0.1:{PORT}"})
    except FileNotFoundError:
        raise PhoneError("The adb program was not found on this Mac.") from None
    except subprocess.TimeoutExpired:
        raise PhoneError(SLOW) from None


def shell(serial, command, timeout=60, output=subprocess.PIPE):
    """Runs a command from the toolkit's own fixed text. `output` can be a file, for copying."""
    return _adb("-s", serial, "shell", command, timeout=timeout, output=output)


def change_command(kind, name, value):
    """The command that sets an app's background mode, or an animation speed (None puts it back to never set)."""
    if (kind == "background" and re.fullmatch(r"[A-Za-z]\w*(\.\w+)+", name, re.A)
            and value in ("allow", "ignore", "deny")):  # Never "default": see changes.apps.
        return f"cmd appops set --user 0 {name} {BACKGROUND} {value}"
    elif kind == "speed" and name in ANIMATIONS and value is None:
        return f"settings --user 0 delete global {name}"
    elif kind == "speed" and name in ANIMATIONS and SPEED.fullmatch(value):
        return f"settings --user 0 put global {name} {value}"
    raise PhoneError("That is not a setting this tool can change.")


def change(serial, kind, name, value):
    """Changes one setting."""
    result = shell(serial, change_command(kind, name, value), timeout=20)
    if result.returncode != 0 or re.search(rb"Error|Exception|Permission Denial", result.stdout + result.stderr):
        raise PhoneError("The phone did not accept the change.")


def server_version():
    """The running adb server's version, asked over its port so nothing gets started. None if none runs."""
    if PORT is None:
        raise PhoneError(BAD_PORT)
    try:
        with socket.create_connection(("127.0.0.1", PORT), timeout=5) as link, link.makefile("rb") as answer:
            link.sendall(b"000chost:version")
            if answer.read(4) != b"OKAY":
                raise ValueError
            return int(answer.read(int(answer.read(4), 16)), 16)
    except ConnectionRefusedError:
        return None
    except (OSError, ValueError):
        raise PhoneError("The adb helper on this Mac did not answer.") from None


def _keep_server():
    """adb replaces a running server of another version, which would cut off whoever is using it, and starts one if
    none runs. Neither is this tool's call."""
    running = server_version()
    if running is None:
        raise PhoneError("The adb helper isn't running on this Mac, so the phone can't be reached. It stops when the Mac "
                         "restarts: ask the Battery Lab chat to start it.")
    own = re.search(rb"version \d+\.\d+\.(\d+)", _adb("version", timeout=20).stdout)
    if own is None or int(own.group(1)) != running:
        raise PhoneError("Another version of the adb helper is running on this Mac, so the phone was not read. "
                         "Ask the Battery Lab chat to restart it.")


def _remember(hardware):
    """Saves which phone holds the history, so _reconnect can tell it from other devices."""
    if not SERIAL.fullmatch(hardware) or hardware == _remembered():
        return
    with contextlib.suppress(OSError):  # Only the reconnect needs it.
        folder = os.path.dirname(KNOWN)
        os.makedirs(folder, mode=0o700, exist_ok=True)
        with tempfile.NamedTemporaryFile("w", dir=folder, delete=False) as f:  # Readable by this Mac user only.
            f.write(hardware)
        os.replace(f.name, KNOWN)


def _remembered():
    with contextlib.suppress(OSError, UnicodeDecodeError), open(KNOWN) as f:
        return f.read()
    return ""


def _reconnect():
    """Connects to the remembered phone if it is on the Wi-Fi with Wireless debugging on. Returns its name in adb's
    list, or None. adb does this by itself, in the same way and by the same announced name, but only for a device in
    its own list of paired ones, and the phone can be missing there."""
    hardware = _remembered()
    if not SERIAL.fullmatch(hardware):
        return None
    with contextlib.suppress(PhoneError):  # The caller knows better what to say.
        seen = _adb("mdns", "services", timeout=10).stdout.decode("utf-8", "replace")
        # Wireless debugging announces itself as adb-<serial>-<six letters or digits>.
        names = re.findall(rf"^(adb-{hardware}-\w+)\s+(_adb-tls-connect\._tcp)\.?\s", seen, re.A | re.M)
        for name in list(dict.fromkeys(map(".".join, names)))[:3]:
            with contextlib.suppress(PhoneError):
                # adb exits with 0 even when it could not connect. "already connected" was tried by the caller.
                answer = _adb("connect", name, timeout=10).stdout.decode("utf-8", "replace").strip()
                if answer.startswith("connected to "):
                    return answer.removeprefix("connected to ")  # The name adb lists it by, perhaps with a last dot.
    return None


def find():
    """The serial of the one phone that holds the battery history. Never an emulator or the Watch."""
    _keep_server()
    try:
        return _find()
    except Unreachable:
        name = _reconnect()
        if name is None:
            raise
    try:
        return _find(name)
    except Unreachable:  # Not the phone after all.
        with contextlib.suppress(PhoneError):
            _adb("disconnect", name, timeout=10)
        raise


def _find(only=None):
    """Looks at every connected device, or at one."""
    listed = _adb("devices", timeout=20)
    if listed.returncode != 0:
        raise PhoneError("The adb helper on this Mac did not answer.")
    lines = [line.split("\t") for line in listed.stdout.decode("utf-8", "replace").splitlines()[1:] if "\t" in line]
    if only:  # The others were just asked, and one that is stuck would use up the time again.
        lines = [line for line in lines if line[0] == only]
    phones, slow = {}, False
    for serial, state in (line[:2] for line in lines):
        if state != "device":
            continue
        # One line per value, so a missing one can't shift the others.
        try:
            facts = shell(serial, IDENTIFY, timeout=20).stdout.decode("utf-8", "replace").replace("\r\n", "\n")
        except PhoneError as e:
            if str(e) != SLOW:
                raise
            slow = True  # A Watch that is out of reach but still listed must not hide the phone.
            continue
        values = dict(line.split("=", 1) for line in facts.split("\n") if "=" in line)
        if (values.get("history") == "yes" and values.get("qemu") != "1"
                and "watch" not in values.get("kind", "").split(",")):
            # USB and Wi-Fi can list the same phone twice.
            phones.setdefault(values.get("hw") or serial, serial)
    if len(phones) == 1:
        (hardware, serial), = phones.items()
        _remember(hardware)
        return serial
    if phones:
        raise PhoneError("More than one phone with Battery Lab is connected. Disconnect one and try again.")
    if slow:
        raise Unreachable(SLOW)
    if any(line[1] == "unauthorized" for line in lines):
        raise PhoneError("The phone is asking whether to trust this Mac. Unlock it and allow debugging.")
    raise Unreachable("Can't reach the phone. Check that it is on the home Wi-Fi with Wireless debugging on.")


def read(serial, name):
    """Runs one read from READS and returns its text. A failed read raises; it never looks like 'nothing found'."""
    result = shell(serial, READS[name])
    text = result.stdout.decode("utf-8", "replace").replace("\r\n", "\n")
    # None of these reads is ever silent or prints to stderr when it works, not even one that finds nothing.
    if result.returncode != 0 or result.stderr.strip() or not text or re.search(
            r"^(Error|Security exception|Permission Denial|Can't find service)", text[:400], re.M):
        raise PhoneError("The phone did not allow or could not finish this reading. Try again in a moment; "
                         "if it keeps happening, ask the Battery Lab chat.")
    return text
