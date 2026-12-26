"""The eight look-only tools. Each one reads the phone and returns page content; nothing is kept."""
import collections
import datetime
import html

from . import names, phone, readers


class Raw(str):
    """Text that is already safe HTML."""


def cell(value):
    return value if isinstance(value, Raw) else html.escape("not available" if value is None else str(value))


def table(caption, headers, rows, empty="None found."):
    if not rows:
        return f"<h3>{cell(caption)}</h3><p>{cell(empty)}</p>"
    head = "".join(f"<th scope=col>{cell(h)}</th>" for h in headers)
    body = "".join(f"<tr><th scope=row>{cell(row[0])}</th>" + "".join(f"<td>{cell(c)}</td>" for c in row[1:])
                   + "</tr>" for row in rows)
    return f"<table><caption>{cell(caption)}</caption><thead><tr>{head}</tr></thead><tbody>{body}</tbody></table>"


def summary(text):
    return f"<p class=summary>{cell(text)}</p>"


def note(text):
    return f"<p class=quiet>{cell(text)}</p>"


def named(pair):
    name, package = pair
    return Raw(html.escape(name) + (f"<small>{html.escape(package)}</small>" if package and package != name else ""))


def span(ms):
    minutes = round(ms / 60_000)
    if minutes < 1:
        return "under 1 min"
    hours, minutes = divmod(minutes, 60)
    return f"{hours} h {minutes} min" if hours else f"{minutes} min"


def count(number, word, plural=None):
    return f"{number} {word if number == 1 else plural or word + 's'}"


def when(text, today):
    """Android's '2026-01-02 15:04:05' as 'Jan 2, 3:04 PM', with the year when it isn't this one."""
    if not text:
        return "no record"
    at = datetime.datetime.strptime(text, "%Y-%m-%d %H:%M:%S")
    year = "" if at.year == today.year else f"{at.year}, "
    return f"{at:%b} {at.day}, {year}{at.hour % 12 or 12}:{at:%M %p}"


def day(date):
    return f"{date:%B} {date.day}, {date.year}"


def by_uid(packages):
    owners = collections.defaultdict(list)
    for package, uid in packages.items():
        owners[uid].append(package)
    return owners


def age(start, today):
    months = max(0, (today.year - start.year) * 12 + today.month - start.month - (today.day < start.day))
    years, months = divmod(months, 12)
    parts = [count(n, word) for n, word in ((years, "year"), (months, "month")) if n]
    return " and ".join(parts) or "less than a month"


def health(read, today):
    facts = readers.health(read("battery"))
    percent, first, temperature = facts["health_percent"], facts["first_use"], facts["temperature_c"]
    says = (f"Samsung rates this battery at {percent}% health." if percent is not None
            else "The phone did not give a health figure.")
    return summary(says) + table("Battery now", ["", "Value"], [
        ("Health", None if percent is None else f"{percent}%"),
        ("First used", None if first is None else f"{day(first)} ({age(first, today)} ago)"),
        ("Charge", None if facts["level"] is None else f"{facts['level']}%"),
        ("Temperature", None if temperature is None else degrees(temperature)),
    ]) + note("The health figure is Samsung's own. Samsung doesn't publish exactly how it is worked out; "
              "100% means as good as new.")


def degrees(celsius):
    return f"{celsius * 9 / 5 + 32:.0f}°F"


PARTS = {"cpu": "Processor", "ambient_display": "Always-on display", "mobile_radio": "Mobile data",
         "wakelock": "Staying awake for apps", "phone": "Phone signal", "gnss": "GPS", "wifi": "Wi-Fi"}
SHOWN = 15


def drain(read, today):
    used = readers.drain(read("drain"))
    hours = readers.counters(read("counters"))["hours"]
    owners = by_uid(readers.packages(read("all_apps")))
    total = used["total_mah"]

    def share(mah):
        return f"{mah / total * 100:.0f}%" if total else None

    apps = [a for a in used["apps"] if a[1] >= 0.05]
    rest = sum(mah for _, mah in used["apps"]) - sum(mah for _, mah in apps[:SHOWN])
    rows = [(named(names.owner(uid, owners)), f"{mah:.1f}\u00a0mAh", share(mah)) for uid, mah in apps[:SHOWN]]
    if rest >= 0.05:
        rows.append(("All other apps together", f"{rest:.1f}\u00a0mAh", share(rest)))
    parts = [(PARTS.get(name, name.replace("_", " ").capitalize()), f"{mah:.1f}\u00a0mAh", share(mah))
             for name, mah in used["parts"] if mah >= 0.05]
    return (summary(f"About {total:.0f} mAh used over {span(hours * 3_600_000)} on battery.")
            + (note("That is a short time, so the order of the list can still change a lot.") if hours < 6 else "")
            + table("By app", ["App", "Used", "Share"], rows)
            + table("By part of the phone", ["Part", "Used", "Share"], parts)
            + note("These are Android's estimates since it last restarted its count, normally at a full charge. "
                   "The two lists are the same power counted two ways, so don't add them together. The app list can "
                   "come to less than the total because some power, like the always-on display, belongs to no app, "
                   "and a Secure Folder or work profile is left out."))


def waking(read, today):
    woke = readers.alarms(read("alarms"))
    held = readers.counters(read("counters"))
    owners = by_uid(readers.packages(read("all_apps")))
    total, hours = sum(n for _, n in woke["apps"]), woke["hours"]
    per_hour = f", about {total / hours:.0f} an hour" if hours >= 1 else ""
    return (summary(f"Apps woke the phone {count(total, 'time')} in the {span(hours * 3_600_000)} since it "
                    f"restarted{per_hour}.")
            + table("Wake-ups by alarm since the restart", ["App", "Times", "Per hour"],
                    [(named(names.app(package)), n, f"{n / hours:.1f}" if hours >= 1 else "too soon")
                     for package, n in woke["apps"][:SHOWN]])
            + table(f"Kept the phone awake, over the last {span(held['hours'] * 3_600_000)} on battery",
                    ["App", "Time"],
                    [(named(names.owner(uid, owners)), span(ms)) for uid, ms in held["awake"][:SHOWN]])
            + note(f"Each list shows at most {SHOWN} apps. The two lists cover different times because Android restarts "
                   "one count when the phone restarts and the other normally at a full charge."))


REASONS = {"screen": "Screen turned on", "unlocked": "Phone unlocked", "charging": "Charger plugged in",
           "motion": "Phone moved", "alarm": "An alarm was due", "not given": "No reason given"}


def sleep(read, today):
    slept = readers.sleep(read("sleep"))
    if not slept["hours"]:
        return summary("The phone has no sleep history yet.") + note("It starts again each time the phone restarts.")
    total = slept["light_ms"] + slept["deep_ms"]
    covered = slept["hours"] * 3_600_000
    return (summary(f"Asleep {span(total)} of the last {span(covered)} ({total / covered * 100:.0f}%)."
                    if total else f"No sleep recorded in the last {span(covered)}.")
            + table("What it did", ["", "Time"], [
                ("Deep sleep", span(slept["deep_ms"]) if slept["deep_ms"] else "none"),
                ("Light sleep", span(slept["light_ms"]) if slept["light_ms"] else "none"),
                ("Not asleep", span(slept["awake_ms"])),
                ("Longest stretch without being woken", span(slept["longest_ms"]) if slept["longest_ms"] else "none"),
            ])
            + table("What ended its sleep", ["Reason", "Times"],
                    [(REASONS.get(reason, reason.capitalize()), n) for reason, n in slept["interruptions"]],
                    "Nothing in this time.")
            + note("The phone keeps only a short history, so check in the morning to see the night. Anything before "
                   "this time is not known. Deep sleep needs the phone to lie still, unplugged, with the screen off."))


HEAT = ["Normal. The phone is not slowing itself down for heat.", "Slightly warm. No effect you would notice.",
        "Warm. The phone is slowing itself down a little.", "Hot. The phone is slowing itself down a lot.",
        "Very hot. Let it cool down.", "Dangerously hot. Turn it off and let it cool.",
        "Too hot. The phone is about to shut itself off."]


def heat(read, today):
    now = readers.heat(read("heat"))
    status = HEAT[now["status"]] if now["status"] < len(HEAT) else "The phone gave a heat level this tool doesn't know."
    return (summary(status) + table("Temperatures", ["Part", "Now"], [(n, degrees(c)) for n, c in now["parts"]],
                                    "The phone gave no temperatures.")
            + note("The first line is the phone's own judgment. This is one moment, not a history."))


def startup(read, today):
    found = readers.boot(read("boot"), readers.packages(read("user_apps")))
    return (summary(f"{count(len(found['apps']), 'app')} you installed can start after a restart.")
            + table("Apps you installed", ["App"], [(named(names.app(p)),) for p in found["apps"]])
            + note(f"{count(found['system'], 'more app')} that came with the phone do too. Being listed means the app asks "
                   "Android to start it. Android can still refuse, and many apps start only for a moment."))


PRIVACY = [("Location", ("FINE_LOCATION", "COARSE_LOCATION")), ("Microphone", ("RECORD_AUDIO",)),
           ("Camera", ("CAMERA",))]


def privacy(read, today):
    everything, mine = readers.packages(read("all_apps")), readers.packages(read("user_apps"))
    parts, always, unclear = [], [], set()
    for title, operations in PRIVACY:
        found = {}
        for operation in operations:
            found = readers.wider(found, readers.app_op(read("ops_" + operation), everything))
        own = sorted(((p, *facts) for p, facts in found.items() if p in mine),
                     key=lambda f: (f[1] == "allowed", f[2] or ""), reverse=True)
        rows = [(named(names.app(p)), rule, when(used, today), when(background, today))
                for p, rule, used, background in own if rule == "allowed" or used]
        idle = [(named(names.app(p)), rule) for p, rule, used, _ in own if rule not in ("allowed", "no") and not used]
        always += [title] * sum(row[1] == "allowed" for row in rows)
        unclear |= {p for p, rule, *_ in own if rule == "unknown"}
        system = sum(1 for p, (_, used, _) in found.items() if p not in mine and used)
        parts.append(table(f"{title}: apps you installed", ["App", "Allowed", "Last used", "Last used in background"], rows)
                     + (f"<details><summary>{count(len(idle), 'more app')} with no use on file</summary>"
                        + table(f"{title}: no use on file", ["App", "Allowed"], idle) + "</details>" if idle else "")
                     + note(f"{count(system, 'app')} that came with the phone also used it."))
    tally = collections.Counter(always)
    says = ("No app you installed is listed as able to use these at any time." if not tally else
            "Allowed at any time, even when you aren't using the app: "
            + ", ".join(f"{title.lower()} {count(n, 'app')}" for title, n in tally.items()) + ".")
    if unclear:
        says += f" Android gives no answer for {count(len(unclear), 'app')}, shown as unknown."
    return (summary(says) + "".join(parts)
            + note("\"No record\" means Android has no use on file; it keeps this only for a limited time. "
                   "To change a permission: phone Settings, Security and privacy, Permission manager."))


def security(read, today):
    patch = readers.security_patch(read("patch"))
    screen = readers.components(read("screen_readers"))
    notifications = readers.components(read("notification_readers"))
    if patch is None:
        says = "The phone did not give its security update date."
    elif (today - patch).days > 92:
        says = f"The security update is from {day(patch)}, more than three months old. Check for a software update."
    else:
        says = f"The security update is current enough: {day(patch)}."
    return (summary(says)
            + table("Can read or control the screen", ["App"], [(named(names.app(p)),) for p in screen],
                    "No app can. That is the safest setting.")
            + table("Can read your notifications", ["App"], [(named(names.app(p)),) for p in notifications],
                    "No app can.")
            + note("Being listed is not bad by itself: a watch app needs notifications, for example. Look for any app "
                   "you don't recognize. To change it: phone Settings, search for Accessibility or Notification access."))


# Page address: (title, what the button says it does, the tool).
TOOLS = {
    "health": ("Battery health and age", "Samsung's health figure and when it was first used", health),
    "drain": ("Battery use by app", "What used the battery since the last charge", drain),
    "waking": ("What wakes the phone", "Apps that wake it or keep it awake", waking),
    "sleep": ("Overnight sleep", "How long it slept and what woke it", sleep),
    "heat": ("Heat", "How warm it is and whether it is slowing down", heat),
    "startup": ("Starts after a restart", "Apps that start by themselves", startup),
    "privacy": ("Privacy check", "Who can use location, microphone and camera", privacy),
    "security": ("Security check", "Update date, and apps that can read the screen or notifications", security),
}


def run(tool, today=None):
    """One tool's page content. Raises phone.PhoneError with a message that is safe to show."""
    serial = phone.find()
    try:
        return TOOLS[tool][2](lambda name: phone.read(serial, name), today or datetime.date.today())
    except readers.Unreadable:
        raise phone.PhoneError("The phone answered, but in a form this tool doesn't know. A phone update may have "
                               "changed it. Nothing is shown because it could be wrong.") from None
