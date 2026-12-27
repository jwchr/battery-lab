"""Turns the phone's own reports into plain facts. No adb here: every function takes text.

A reader returns None (or leaves a value None) when the phone didn't give the value, and raises
Unreadable when the report isn't in a form it knows, so a format change never looks like "none".
"""
import collections
import datetime
import re


class Unreadable(Exception):
    """The report came back but not in a form this tool knows."""


UNITS = {"d": 86_400_000, "h": 3_600_000, "m": 60_000, "s": 1_000, "ms": 1}


def duration_ms(text):
    """'-7h58m21s382ms' or '+6s39ms' as milliseconds, sign dropped."""
    body = text.lstrip("+-")
    if body == "0":  # The one duration Android prints without a unit.
        return 0
    parts = re.findall(r"(\d+)(ms|d|h|m|s)", body)
    if not parts or "".join(n + u for n, u in parts) != body:
        raise Unreadable(f"duration {text[:20]!r}")
    return sum(int(n) * UNITS[u] for n, u in parts)


def main_user(uid):
    """True for the main user. Android numbers other profiles from 100000 up."""
    return uid < 100_000


def packages(text):
    """{package: uid} from `pm list packages -U`."""
    found = {}
    for line in filter(None, map(str.strip, text.splitlines())):
        match = re.fullmatch(r"package:([A-Za-z0-9_.]+) uid:(\d+)(?:,\d+)*", line)
        if not match:
            raise Unreadable("package list")
        found[match[1]] = int(match[2])
    if not found:
        raise Unreadable("package list")
    return found


def health(text):
    if "Current Battery Service state" not in text:
        raise Unreadable("battery")

    def number(pattern):
        match = re.search(pattern, text, re.M)
        return int(match[1]) if match else None

    first = number(r"^\s*battery FirstUseDate: \[(\d{8})\]")
    try:
        first_use = datetime.datetime.strptime(str(first), "%Y%m%d").date() if first else None
    except ValueError:
        first_use = None
    asoc = number(r"^\s*mSavedBatteryAsoc: \[(-?\d+)\]")
    tenths = number(r"^\s*temperature: (-?\d+)")
    return {
        "health_percent": asoc if asoc is not None and 0 < asoc <= 100 else None,
        "first_use": first_use,
        "level": number(r"^\s*level: (\d+)"),
        "temperature_c": None if tenths is None else tenths / 10,
    }


def drain(text):
    """Android's estimate of power used per app and per part since it last restarted its battery count."""
    total = re.search(r"Computed drain: ([\d.]+),", text)
    lines = re.findall(r"^    UID .*", text, re.M)
    try:
        apps = [(uid_number(uid), float(mah))
                for uid, mah in re.findall(r"^    UID (\S+): ([\d.eE+-]+)(?!\S)", text, re.M)]
        parts = [(name, float(mah)) for name, mah in re.findall(r"^      ([a-z_]+): (\S+) apps:", text, re.M)]
    except ValueError:
        raise Unreadable("battery use") from None
    if not total or not parts or len(apps) != len(lines):
        raise Unreadable("battery use")
    return {"total_mah": float(total[1]),
            "apps": sorted(((uid, mah) for uid, mah in apps if main_user(uid)), key=lambda a: -a[1]),
            "parts": sorted(parts, key=lambda p: -p[1])}


def counters(text):
    """Hours on battery in the same count, and how long each app kept the phone awake in it."""
    hours, awake = None, []
    try:
        for row in (line.split(",") for line in text.splitlines()):
            if row[3:4] == ["bt"]:
                hours = int(row[5]) / 3_600_000
            elif row[3:4] == ["awl"] and main_user(int(row[1])):
                awake.append((int(row[1]), int(row[4])))
    except (ValueError, IndexError):
        raise Unreadable("battery counters") from None
    if hours is None:
        raise Unreadable("battery counters")
    return {"hours": hours, "awake": sorted((a for a in awake if a[1]), key=lambda a: -a[1])}


def alarms(text):
    """Times each app woke the phone with an alarm since the phone restarted."""
    up = re.search(r"^\s*Runtime uptime \(elapsed\): (\S+)", text, re.M)
    _, found, stats = text.partition("Alarm Stats:")
    if not up or not found:
        raise Unreadable("alarms")
    counts = collections.Counter()
    for line in re.findall(r"^.* wakeups:$", stats, re.M):
        match = re.fullmatch(r"  (?:\*ACTIVE\* )?(\S+?):(\S+) \S+ running, (\d+) wakeups:", line)
        if not match:
            raise Unreadable("alarms")
        if main_user(uid_number(match[1])):
            counts[match[2]] += int(match[3])
    if not counts:
        raise Unreadable("alarms")
    return {"hours": duration_ms(up[1]) / 3_600_000,
            "apps": [(package, n) for package, n in counts.most_common() if n]}


def uid_number(text):
    """'1000' or 'u0a367' as a number. The bases are Android's own (UserHandle.formatUid)."""
    if text.isdigit():
        return int(text)
    match = re.fullmatch(r"u(\d+)(ai|a|i|s)(\d+)", text)
    if not match:
        raise Unreadable("app number")
    base = {"a": 10_000, "ai": 90_000, "i": 99_000, "s": 0}[match[2]]
    return int(match[1]) * 100_000 + base + int(match[3])


def sleep(text):
    """How long the phone slept in the part of the day its history still covers. None if it gave no history:
    Android prints that heading only once there is something under it."""
    _, found, history = text.partition("Idling history:")
    if not found and text.startswith("  Settings:"):
        return None
    steps = []
    for line in history.rstrip().splitlines()[1:]:
        match = re.fullmatch(r"\s+([a-z-]+): (-\S+|0)(?: \((.*)\))?", line)
        if not match:
            raise Unreadable("sleep")
        steps.append((match[1], duration_ms(match[2]), match[3]))
    if not steps or any(a[1] < b[1] for a, b in zip(steps, steps[1:])):
        raise Unreadable("sleep")
    spent, longest, run = collections.Counter(), 0, 0
    for (state, start, _), end in zip(steps, [s[1] for s in steps[1:]] + [0]):
        # Maintenance is a short check-in between two sleeps, so it counts as neither.
        kind = {"light-idle": "light", "deep-idle": "deep", "normal": "awake"}.get(state)
        if kind is None and not state.endswith("-maint"):
            raise Unreadable("sleep")
        spent[kind or "check-in"] += start - end
        run = 0 if state == "normal" else run + start - end
        longest = max(longest, run)
    woke = collections.Counter(reason or "not given" for state, _, reason in steps[1:] if state == "normal")
    return {"hours": steps[0][1] / 3_600_000, "light_ms": spent["light"], "deep_ms": spent["deep"],
            "awake_ms": spent["awake"], "longest_ms": longest, "interruptions": woke.most_common()}


HEAT_PARTS = {0: "Processor", 1: "Graphics", 2: "Battery", 3: "Phone surface", 4: "Charging port",
              5: "Cell radio"}


def heat(text):
    status = re.search(r"^Thermal Status: (\d+)", text, re.M)
    _, found, now = text.partition("Current temperatures from HAL:")
    if not status or not found:
        raise Unreadable("heat")
    now = re.split(r"\n(?=\S)", now, maxsplit=1)[0]  # Up to the next heading, which may list limits, not readings.
    parts = {}
    for value, kind in re.findall(r"^\s+Temperature\{mValue=(-?[\d.]+), mType=(\d+),", now, re.M):
        # Exactly 0.0 is a sensor this phone doesn't fill in, not a frozen part.
        if float(value) != 0 and int(kind) in HEAT_PARTS:
            name = HEAT_PARTS[int(kind)]
            parts[name] = max(float(value), parts.get(name, -273.0))
    return {"status": int(status[1]), "parts": sorted(parts.items(), key=lambda p: -p[1])}


def boot(text, user_apps):
    """User-installed apps that ask Android to start them after a restart, and how many others do."""
    count = re.search(r"^(\d+) receivers? found:", text, re.M)
    names = re.findall(r"^\s+([A-Za-z0-9_.]+)/[A-Za-z0-9_.$]+\s*$", text, re.M)
    if int(count[1]) != len(names) if count else "No receivers found" not in text:
        raise Unreadable("start-up list")
    asked = set(names)
    return {"apps": sorted(asked & set(user_apps)), "system": len(asked - set(user_apps))}


RULES = {"allow": "allowed", "default": "allowed", "foreground": "while in use",
         "ignore": "no", "deny": "no", "errored": "no"}
ACCESS = re.compile(r"\s+Access: \[([a-z]+)-[a-z]+\] (\d{4}-\d\d-\d\d \d\d:\d\d:\d\d)")


def _app_ops(text):
    """The main user's part of one `dumpsys appops` report: {uid: mode}, {package: mode}, and two of last uses."""
    if "AppOps Service state" not in text:
        raise Unreadable("privacy")
    uid_rule, own_rule, used, background = {}, {}, {}, {}
    uid = package = None
    for line in text.splitlines():
        if match := re.fullmatch(r"  Uid (\S+):", line):
            uid, package = uid_number(match[1]), None
        elif match := re.fullmatch(r"    Package (\S+):", line):
            package = match[1]
        elif uid is None or not main_user(uid):  # None: still above the first uid.
            continue
        elif package is None and (match := re.match(r"      [A-Z_]+: mode=([a-z]+)", line)):
            uid_rule[uid] = match[1]
        elif package and (match := re.match(r"      [A-Z_]+ \(([a-z]+)", line)):
            own_rule[package] = match[1]
        elif package and (match := ACCESS.match(line)):
            used[package] = max(match[2], used.get(package, ""))
            if match[1] in ("bg", "cch"):
                background[package] = max(match[2], background.get(package, ""))
        elif re.match(r" {6}[A-Z]", line):  # A setting in a form this does not know.
            raise Unreadable("privacy")
    return uid_rule, own_rule, used, background


def modes(text):
    """The settings themselves, by uid and by package. One that is not listed is at its default, so none at all is
    a real answer here."""
    if "Unplaced" in text.splitlines():  # The whole line: an app's own name could hold the word.
        raise Unreadable("background")
    return _app_ops(text)[:2]


def app_op(text, uids):
    """One permission: {package: (rule, last use, last use in the background)} for the main user.

    `uids` is {package: uid}. Android's own rule: the setting for the uid decides unless it is the
    default (allow, for these permissions); then the package's setting does.
    """
    uid_rule, own_rule, used, background = _app_ops(text)
    if not uid_rule and not own_rule:
        raise Unreadable("privacy")
    result = {}
    for name, number in uids.items():
        rule = uid_rule.get(number, "allow")
        if rule in ("allow", "default"):
            rule = own_rule.get(name, uid_rule.get(number))
        rule = RULES.get(rule, "unknown")
        result[name] = (rule, used.get(name), background.get(name))
    return result


def wider(first, second):
    """Combines two app_op results for the same thing, like exact and approximate location."""
    order = ["no", "unknown", "while in use", "allowed"]
    both = {}
    for name in first.keys() | second.keys():
        a, b = first.get(name, ("no", None, None)), second.get(name, ("no", None, None))
        both[name] = (max(a[0], b[0], key=order.index),
                      max(a[1] or "", b[1] or "") or None, max(a[2] or "", b[2] or "") or None)
    return both


def security_patch(text):
    try:
        return datetime.date.fromisoformat(text.strip()) if text.strip() else None
    except ValueError:
        raise Unreadable("security update date") from None


def components(text):
    """Packages in a colon-separated list of package/component names. 'null' or empty means none."""
    text = text.strip()
    if text in ("", "null"):
        return []
    items = [re.fullmatch(r"([A-Za-z0-9_.]+)/[A-Za-z0-9_.$]+", item) for item in text.split(":") if item]
    if not all(items):
        raise Unreadable("list of apps")
    return sorted({item[1] for item in items})
