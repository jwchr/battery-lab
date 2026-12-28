"""The two tools that change the phone, each with an undo kept on this Mac.

A change is prepared for its confirm screen, then run only if the phone still shows the same values. The old values
are saved before anything is changed, and read back after, so an undo puts back what was really there.
"""
import collections
import datetime
import json
import os
import re

from . import history, phone, readers

SPEEDS = {"off": ("Off", "0"), "fast": ("Fast", "0.5"), "normal": ("Normal", "1")}
TIME = "%Y-%m-%d %H:%M:%S"
SAMSUNG = re.compile(r"com\.(samsung|sec|osp|knox|wssyncmldm|ws)\b.*|.*samsung.*", re.I)

# `before` and `wanted` hold one value per setting. `undoes` is the saved change this puts back.
Change = collections.namedtuple("Change", "kind before wanted undoes")


class Refused(phone.PhoneError):
    """Nothing was changed."""


class Busy(Refused):
    """Something else holds the phone. The page says what, when it knows."""


def same(a, b):
    try:
        return float(a) == float(b)
    except (TypeError, ValueError):
        return a == b


def apps(serial):
    """{package: "runs", "stopped" or "elsewhere"} and {package: mode}, for the apps tool 9 may touch."""
    mine = readers.packages(phone.read(serial, "user_apps"))
    whole, own = readers.modes(phone.read(serial, "ops_" + phone.BACKGROUND))
    states, modes = {}, {}
    for package, uid in mine.items():
        if package == phone.PKG or SAMSUNG.fullmatch(package):
            continue
        # An app with no line of its own may run: that is what Android does when nothing is set. A line that says
        # "default" is not the same thing. Android only lets an app run in the background when the setting is
        # exactly "allow" or missing, so "default" written out stops it, and this tool never writes it.
        mode = modes[package] = own.get(package, "allow")
        # Android ignores the app's own setting when there is one for its uid.
        states[package] = ("elsewhere" if whole.get(uid, "allow") != "allow" else
                           "runs" if mode == "allow" else
                           "stopped" if mode in ("ignore", "deny") else "elsewhere")
    return states, modes


def speeds(serial):
    """{setting: value}, None for one that was never set."""
    lines = phone.read(serial, "animations").split("\n")
    if len(lines) != len(phone.ANIMATIONS) + 1 or lines[-1] or not all(
            line == "null" or phone.SPEED.fullmatch(line) for line in lines[:-1]):
        raise readers.Unreadable("animations")
    return {name: None if line == "null" else line for name, line in zip(phone.ANIMATIONS, lines)}


def _now(serial, kind, settings):
    """The phone's values now. An app that was removed is left out."""
    if kind == "speed":
        return speeds(serial)
    states, modes = apps(serial)
    if any(states.get(name) == "elsewhere" for name in settings):
        raise Refused("Android has another setting for this app that decides. Change it in the phone's Settings, "
                      "Apps, then the app, Battery.")
    return {name: modes[name] for name in settings if name in modes}


def _file():
    return os.path.join(history.SUPPORT, "changes.json")


def saved(kind=None):
    """The changes that can be undone, oldest first."""
    try:
        with open(_file(), encoding="utf-8") as f:
            entries = json.load(f)
        if not isinstance(entries, list) or not all(
                e["id"] > 0 and e["before"] and isinstance(e["before"], dict) and e["state"]
                and datetime.datetime.strptime(e["time"], TIME) for e in entries):
            raise ValueError
        for entry in entries:
            for name, old in entry["before"].items():
                if entry["kind"] == "background" and old == "default":
                    # Written by an older version for an app with nothing set, which is "allow": see apps().
                    entry["before"][name] = old = "allow"
                phone.change_command(entry["kind"], name, old)  # Refuses what this tool could never put back.
    except FileNotFoundError:
        return []
    except (OSError, ValueError, TypeError, KeyError, phone.PhoneError):
        raise Refused("The undo list on this Mac can't be read, so nothing was changed. "
                      "Ask the Battery Lab chat to look at it.") from None
    return [entry for entry in entries if kind in (None, entry["kind"])]


def _save(entries):
    """Written whole beside the old one, then swapped in, so a crash can't leave half a list."""
    temporary = _file() + ".new"
    try:
        with open(os.open(temporary, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600), "w", encoding="utf-8") as f:
            json.dump(entries, f, indent=1)
            f.flush()
            os.fsync(f.fileno())
        os.replace(temporary, _file())
    except OSError:
        raise Refused("The undo list on this Mac can't be saved. Look at the setting here before trying again.") from None


def stop(package):
    """Tool 9: this app may no longer run in the background."""
    before = _now(phone.find(), "background", [package])
    if not before:
        raise Refused("That app can't be changed here.")
    if before[package] in ("ignore", "deny"):
        raise Refused("That app is already stopped in the background.")
    return Change("background", before, {package: "ignore"}, None)


def speed(choice):
    """Tool 10: all three animation speeds as one change."""
    label, value = SPEEDS[choice]
    before = speeds(phone.find())
    if all(same("1" if old is None else old, value) for old in before.values()):
        raise Refused(f"Animations are already set to {label}.")
    return Change("speed", before, dict.fromkeys(before, value), None)


def undo(kind, number):
    entry = next((e for e in saved(kind) if e["id"] == number), None)
    if entry is None:
        raise Refused("That change is no longer in the undo list.")
    now = _now(phone.find(), entry["kind"], entry["before"])
    return Change(entry["kind"], {name: now[name] for name in entry["before"] if name in now}, entry["before"], entry)


def run(change):
    """Makes the change that was confirmed and says what really happened."""
    try:
        return _run(change)
    except history.Later:
        raise Busy("A backup or another chat is using the phone, so nothing was changed. "
                   "Try again in a few minutes.") from None


def _run(change):
    with history.lock(), history.turn():
        serial = phone.find()
        now = _now(serial, change.kind, change.before)
        if {n: now.get(n) for n in change.before} != change.before:
            raise Refused("The phone changed since that page was shown, so nothing was done. Look at it again.")
        entries = saved()
        # The whole saved change has to match: its number alone can belong to a newer one by now.
        entry = next((e for e in entries if e == change.undoes), None)
        if change.undoes is None:
            entry = {"id": max((e["id"] for e in entries), default=0) + 1, "kind": change.kind, "state": "started",
                     "time": datetime.datetime.now().strftime(TIME), "before": change.before, "after": change.wanted}
            entries.append(entry)
        elif entry is None:
            raise Refused("That change is no longer in the undo list.")
        entry["state"] = "started"  # Until the phone answers again, an undo cut short is not known to have worked.
        _save(entries)  # For an undo too: a list that can't be saved must stop it before the phone is touched.
        problem = None
        try:
            for name, old in change.before.items():
                if not same(old, change.wanted[name]):
                    phone.change(serial, change.kind, name, change.wanted[name])
        except phone.PhoneError as e:
            problem = str(e)
        try:
            now = _now(serial, change.kind, change.before)
        except (phone.PhoneError, readers.Unreadable):
            return "The phone stopped answering, so it is not known if the change worked. It is in the undo list."
        # What still differs from the values before this tool touched them.
        first = change.before if change.undoes is None else entry["before"]
        left = {name: old for name, old in first.items() if name in now and not same(now[name], old)}
        if left:
            entry.update(before=left, after={name: now[name] for name in left}, state="done")
        else:
            entries.remove(entry)
        _save(entries)
    if not change.before:
        return "That app is no longer on the phone, so it was only taken off the undo list."
    took = [name for name in change.before if name in now and same(now[name], change.wanted[name])]
    if len(took) == len(change.before):
        return "Put back the way it was." if change.undoes else "Done. The phone shows the new setting."
    if change.kind == "speed" and any(not same(now[name], old) for name, old in change.before.items()):
        return ("Only part of it changed. " + " ".join(
            f"{phone.ANIMATIONS[name]}: {'as asked' if name in took else 'not changed'}." for name in change.before))
    return "Nothing was changed. " + (problem or "The phone kept its old setting.")
