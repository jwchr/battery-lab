#!/usr/bin/env python3
"""Battery Lab dashboard for the Mac.

Pulls the app's database from the phone over adb (debug build: uses run-as) and serves a
read-only summary page at http://127.0.0.1:8765. Standard library only. The server listens on
localhost, and the page loads no outside scripts or fonts. Nothing leaves this Mac unless the
internet address in docs/plans/toolkit-on-phone.md is turned on (phone_toolkit/web.py).

    python3 tools/mac_dashboard.py              # pull from the phone, then serve
    python3 tools/mac_dashboard.py path/to.db   # serve an existing copy (no phone needed)

The page is refreshed from the phone each time you press "Pull again". It shows counts, recent
levels, forecasts, journal and capability status. From dumpsys it shows only a fixed list of
battery keys and the batterystats summary lines (never the per-app list).

The Phone Toolkit page (/toolkit) reads one thing from the phone each time a button is pressed. Its
results, per-app lists included, are shown once and never saved. See docs/plans/phone-toolkit.md.
"""
import atexit
import base64
import collections
import contextlib
import datetime
import hashlib
import html
import http.server
import os
import re
import secrets
import shutil
import signal
import sqlite3
import subprocess
import sys
import tempfile
import threading
import time
import urllib.parse

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from phone_toolkit import changes, history, look, names, phone, photos, readers, web  # noqa: E402  (this folder has to be on the path first)

HOST, PORT = "127.0.0.1", 8765
ALLOWED_HOSTS = {f"127.0.0.1:{PORT}", f"localhost:{PORT}"}
OUTSIDE = None  # The one internet address and the one person it is for, read when the page starts. See web.py.
SIGNED_IN = "Cf-Access-Authenticated-User-Email"
WORK = tempfile.mkdtemp(prefix="battery-lab-dash-")
atexit.register(shutil.rmtree, WORK, ignore_errors=True)  # It can hold a copy of the history.
FIXED_DB = sys.argv[1] if len(sys.argv) > 1 else None

BATTERY_KEYS = re.compile(r"^\s*(level|scale|voltage|temperature|status|Charge counter|"
                          r"mSavedBatteryAsoc|mSavedBatteryUsage):")


def pull(serial):
    """A checked copy of the phone's history in the temp folder; returns its path."""
    for end in ("", "-wal", "-shm"):
        with contextlib.suppress(FileNotFoundError):
            os.remove(os.path.join(WORK, history.DB + end))
    history.snapshot(serial, WORK)
    return os.path.join(WORK, history.DB)


def q(db, sql, args=()):
    try:
        return db.execute(sql, args).fetchall()
    except sqlite3.Error:
        return []


def kept(db, table, mark):
    """WHERE clause that hides rows the user removed (schema v8 marks them, it does not delete them)."""
    has = any(row[1] == mark for row in q(db, f"PRAGMA table_info({table})"))
    return f"WHERE {mark} IS NULL" if has else ""


def table(headers, rows):
    head = "".join(f"<th>{html.escape(str(h))}</th>" for h in headers)
    body = "".join("<tr>" + "".join(f"<td>{html.escape('' if c is None else str(c))}</td>" for c in r) + "</tr>"
                   for r in rows)
    return f"<table><tr>{head}</tr>{body or '<tr><td colspan=99>none</td></tr>'}</table>"


def sparkline(points, color):
    """Inline SVG of percent over the last 48 hours."""
    if not points:
        return "<p class=quiet>no readings</p>"
    end = time.time() * 1000
    start = end - 48 * 3600_000
    w, h = 640, 120
    pts = " ".join(f"{(t - start) / (end - start) * w:.1f},{h - p / 100 * h:.1f}" for t, p in points if t >= start)
    return (f'<svg viewBox="0 0 {w} {h}" class=spark><polyline fill=none stroke="{color}" '
            f'stroke-width=2 points="{pts}"/></svg>')


def page():
    serial = None if FIXED_DB else phone.find()
    path = FIXED_DB or pull(serial)
    if not os.path.exists(path):
        return "<p>There is no database at that path.</p>"
    with contextlib.closing(sqlite3.connect(
            f"file:{urllib.parse.quote(os.path.abspath(path))}?mode=ro", uri=True)) as db:
        now = time.time() * 1000
        parts = []
        version = q(db, "PRAGMA user_version")
        parts.append(f"<p class=quiet>Schema v{version[0][0] if version else '?'} · pulled {time.strftime('%a %H:%M:%S')}</p>")

        devices = q(db, """SELECT device, source, COUNT(*), MAX(time_ms) FROM readings
                           GROUP BY device, source ORDER BY device, source""")
        parts.append("<h2>Readings</h2>" + table(["device", "source", "rows", "latest"],
            [(d, s, n, time.strftime("%a %H:%M", time.localtime(t / 1000))) for d, s, n, t in devices]))

        lines = [("Phone", "device = 'phone'", "#5b8fd6"),
                 ("Watch", "device LIKE 'watch:%'", "#74a658"),
                 ("Ring", "device LIKE 'ring:%'", "#e9a23b")]
        parts.append("<h2>Last 48 hours</h2>")
        for key, where, color in lines:
            rows = q(db, f"""SELECT time_ms, percent FROM readings WHERE {where} AND time_ms >= ?
                             ORDER BY time_ms""", (now - 48 * 3600_000,))
            parts.append(f"<h3>{key}</h3>" + sparkline(rows, color))

        parts.append("<h2>Prediction report card</h2>" + table(
            ["status", "forecasts", "mean |lab error| 4h", "mean |Android error| 4h"],
            q(db, """SELECT status, COUNT(*),
                       ROUND(AVG(ABS(MAX(0.0, start_pct - lab_rate_pp_per_hr * 4) - actual_4h_pct)), 1),
                       ROUND(AVG(CASE WHEN android_hours_to_empty > 0 THEN ABS(MAX(0.0, start_pct - start_pct / android_hours_to_empty * 4) - actual_4h_pct) END), 1)
                     FROM forecasts GROUP BY status""")))

        parts.append("<h2>Journal</h2>" + table(["when", "category", "title"],
            [(time.strftime("%a %d %b %H:%M", time.localtime(t / 1000)), c, ti)
             for t, c, ti in q(db, f"SELECT time_ms, category, title FROM context_journal {kept(db, 'context_journal', 'deleted_ms')} ORDER BY time_ms DESC LIMIT 30")]))

        parts.append("<h2>Capabilities</h2>" + table(["device", "field", "status", "units", "step"],
            q(db, "SELECT device_kind, field_key, status, units, observed_min_step FROM capability_probes ORDER BY device_kind, field_key")))

        parts.append("<h2>Experiments</h2>" + table(["mode", "start", "start %", "end %", "hours"],
            [(m, time.strftime("%a %d %b %H:%M", time.localtime(s / 1000)), sp, ep,
              None if e is None else round((e - s) / 3600_000, 1))
             for m, s, sp, e, ep in q(db, f"SELECT mode, start_ms, start_pct, end_ms, end_pct FROM experiments {kept(db, 'experiments', 'abandoned_ms')} ORDER BY start_ms DESC LIMIT 20")]))

    if not FIXED_DB:
        battery = [l.strip() for l in phone.read(serial, "battery").splitlines() if BATTERY_KEYS.match(l)]
        stats = [l.strip() for l in phone.read(serial, "since_full").splitlines()]
        parts.append("<h2>Fuel gauge (dumpsys battery)</h2><pre>" + html.escape("\n".join(battery) or "unavailable") + "</pre>")
        parts.append("<h2>Since last full charge (batterystats summary)</h2><pre>" +
                     html.escape("\n".join(dict.fromkeys(stats)) or "unavailable") + "</pre>")
    return "\n".join(parts)


STYLE = """body{font:14px -apple-system,system-ui,sans-serif;max-width:760px;margin:24px auto;padding:0 16px;
color:#1e3550;background:#fbf8f2}h1{font-size:26px}h2{font-size:16px;margin-top:28px}h3{font-size:13px;margin:10px 0 2px}
table{border-collapse:collapse;width:100%;font-size:12.5px}td,th{border-bottom:1px solid #eae4da;padding:4px 6px;text-align:left}
.quiet{color:#7c8592}.spark{width:100%;height:90px;background:#fff;border:1px solid #ece5d8;border-radius:8px}
pre{background:#fff;border:1px solid #ece5d8;border-radius:8px;padding:10px;white-space:pre-wrap}
.btn{display:inline-flex;align-items:center;min-height:44px;padding:6px 16px;border-radius:14px;background:#24456b;color:#fff;text-decoration:none}
*{box-sizing:border-box}header{display:flex;flex-wrap:wrap;gap:4px 16px;align-items:baseline;justify-content:space-between}
header h1{margin:0}header .quiet{margin-left:auto}nav{display:flex;gap:8px;margin:12px 0 20px}nav a{display:inline-flex;align-items:center;min-height:44px;padding:8px 14px;border-radius:14px;color:#24456b;
text-decoration:none;border:1px solid #cdd6e0}nav a[aria-current]{background:#24456b;color:#fff;border-color:#24456b}
.tools{display:grid;grid-template-columns:repeat(auto-fit,minmax(min(100%,280px),1fr));gap:12px;padding:0;list-style:none}
.tools a{display:block;height:100%;padding:14px 16px;background:#fff;border:1px solid #ece5d8;border-radius:12px;
color:inherit;text-decoration:none}.tools a:hover,.tools a:focus-visible{border-color:#24456b}.tools b{display:block;
font-size:15px;margin-bottom:2px}.tools span{color:#5f6975}.summary{font-size:18px;line-height:1.4;margin:16px 0}
.result table{font-size:14px;margin:20px 0 8px}.result caption,.result h3{text-align:left;font-weight:600;font-size:15px;
margin:0;padding:0 0 6px}.result h3{margin-top:20px}.result td,.result th{padding:8px 6px;vertical-align:top;overflow-wrap:break-word}
.result tbody th{font-weight:400;overflow-wrap:anywhere}.result thead th{color:#5f6975;font-weight:500}.result small{display:block;color:#5f6975;
font-size:12px}form{margin:16px 0 8px}progress{width:100%;height:12px;accent-color:#24456b}button.btn{border:0;font:inherit;cursor:pointer}
.btn.plain{background:none;color:#24456b;box-shadow:inset 0 0 0 1px #cdd6e0}.result td a{display:inline-block;margin:-8px;padding:8px 14px;color:#24456b}
details{margin:8px 0}details summary{cursor:pointer;color:#24456b}.result .quiet,header .quiet{color:#5f6975;line-height:1.45}"""


STAMP = web.stamp()


def shell(title, content, toolkit):
    tabs = "".join(f"<a href='{href}'{' aria-current=page' if on else ''}>{label}</a>"
                   for href, label, on in (("/", "Battery Lab", not toolkit), ("/toolkit", "Phone Toolkit", toolkit)))
    return (f"<!doctype html><html lang=en data-version='{html.escape(STAMP)}'><meta charset=utf-8><meta name=viewport content='width=device-width'>"
            f"<title>{html.escape(title)}</title><style>{STYLE}</style><header><h1>{html.escape(title)}</h1>"
            f"<span class=quiet>{html.escape(STAMP)}</span></header><nav>{tabs}</nav>{content}<script>{FRESH}</script></html>")


# A page left open or reopened later asks which version is running, and goes to the menu when that changed or the
# sign-in ran out. The menu, because it reads nothing: a tool's page would read the phone with no button pressed.
FRESH = """const fresh = async () => {
  if (document.hidden) return;
  try {
    const now = await fetch('/version', {cache: 'no-store', redirect: 'manual'});
    if (now.type === 'opaqueredirect' || (now.ok && await now.text() !== document.documentElement.dataset.version))
      location.replace('/toolkit');
  } catch {}  // This Mac can't be reached: keep what is on the screen.
};
document.addEventListener('visibilitychange', fresh);
addEventListener('pageshow', (event) => event.persisted && fresh());"""
FRESH_HASH = base64.b64encode(hashlib.sha256(FRESH.encode()).digest()).decode()  # The only script a browser may run.
ALL_TOOLS = "<a class='btn plain' href='/toolkit'>All tools</a>"


def toolkit_menu():
    return "<h2>Look</h2><p>Nothing on the phone is changed.</p><ul class=tools>" + "".join(
        f"<li><a href='/toolkit/{key}'><b>{html.escape(title)}</b><span>{html.escape(about)}</span></a></li>"
        for key, (title, about, _) in look.TOOLS.items()) + (
        "</ul><h2>Change</h2><p>Each one asks first and can be undone.</p><ul class=tools>" + "".join(
            f"<li><a href='/toolkit/{kind}'><b>{title}</b><span>{html.escape(about)}</span></a></li>"
            for kind, (title, about) in CHANGES.items()) +
        "</ul><h2>Back up</h2><ul class=tools><li><a href='/toolkit/history'><b>Battery history</b>"
        "<span>The copy of the Battery Lab history on this Mac</span></a></li><li><a href='/toolkit/photos'>"
        "<b>Photos</b><span>Copy the phone's photos to this Mac, full quality</span></a></li></ul>")


TOKENS = collections.OrderedDict()  # {token: (page, what it does)}, one per form shown. Each works once.
NOTICE = {}  # {page: what the last button press on it did}, shown once.
FORMS = threading.Lock()  # For the two above.
READING = threading.Lock()  # Held by the one page that is reading the phone.
WORKING = set()  # Tokens of the presses still being carried out. Guarded by FORMS.
FINISHED = collections.OrderedDict()  # The last few tokens whose press was carried out. Guarded by FORMS.


def button(path, label, action):
    """A form for something that does more than read. The page only gets a token; what it does stays here.
    A text returned by `action` is shown once on the next page. See Handler.do_POST for the checks."""
    token = secrets.token_urlsafe(24)
    with FORMS:
        TOKENS[token] = path, action
        # Counted for each button, so the copying page, which makes a new Stop every 3 seconds, can't push out a
        # button on another open page.
        for old in [t for t, (where, _) in TOKENS.items() if where == path][:-20]:
            del TOKENS[old]
        while len(TOKENS) > 400:
            TOKENS.popitem(last=False)
    return (f"<form method=post action='{html.escape(path)}'><input type=hidden name=token value='{token}'>"
            f"<button class=btn>{html.escape(label)}</button></form>")


def told(page):
    with FORMS:
        said = NOTICE.pop(page, None)
    return f"<p class=summary>{html.escape(said)}</p>" if said else ""


def history_page():
    """The backups on this Mac. Reads the Mac only; the phone is read when the button is pressed."""
    last, odd = history.latest(), history.to_check()
    if last is None:
        says, rows = "There is no backup on this Mac yet.", []
    else:
        folder, made, facts = last
        days = (datetime.datetime.now() - made).days
        says = (f"The last good backup is {days} days old. Check that the phone is on the home Wi-Fi with Wireless "
                "debugging on." if days >= 3 else "The battery history is backed up.")
        if odd and odd[-1] > made:
            says = ("A newer copy holds fewer readings than the last good backup. Both are kept. Check the history in "
                    "the Battery Lab app.")
        newest = datetime.datetime.fromtimestamp(facts["newest_ms"] / 1000) if facts["newest_ms"] else None
        rows = [("Last good backup", f"{made:%a %b %-d, %-I:%M %p}"),
                ("Newest reading in it", f"{newest:%a %b %-d, %-I:%M %p}" if newest else None),
                ("Readings", f"{facts['readings']:,}"),
                ("Folder", os.path.basename(folder))]
    rows += [("Backs up by itself", "yes, once a day" if history.installed() else "no"),
             ("Last automatic try", history.last_log() or "none yet")]
    if odd:
        rows.append(("Copies to check", f"{len(odd)} with fewer readings than the backup before"))
    return (f"<div class=result>{told('/toolkit/history')}{look.summary(says)}{look.table('Backups on this Mac', ['', ''], rows)}"
            + button("/toolkit/history", "Back up now", history_press) + "<p class=quiet>Copies the history from the phone and checks "
            "the copy. Nothing on the phone is changed, and no backup is ever deleted or replaced.</p></div>" + ALL_TOOLS)


def history_press():
    if photo_copy_running():
        return COPYING.format("no backup was made")
    try:
        folder, facts, good = history.backup()
        return (f"Backed up {facts['readings']:,} readings." if good else
                "Copied, but it holds fewer readings than the last good backup. Both are kept. Check the app's history.")
    except history.Later as e:  # A photo copy that started a moment ago is the likeliest holder of the phone.
        return COPYING.format("no backup was made") if photo_copy_running() else str(e)
    except phone.PhoneError as e:
        return str(e)
    except (OSError, subprocess.SubprocessError) as e:  # a full disk, for example; the text could hold a path
        return f"The backup did not finish ({type(e).__name__}). Earlier backups were not touched."


def count(number, word):
    return f"{number:,} {word}{'' if number == 1 else 's'}"


def size(items):
    return f"{sum(item.size for item in items) / 1e9:.1f} GB"


def photos_done(job):
    """What the last copy did, with everything it left out."""
    # "Finished" beside "could not be copied" reads as if nothing is left to do.
    done = "The copy ran to the end." if job.failed else "The copy is finished."
    parts = [job.message or done, f"Copied and checked {count(job.copied, 'new file')}."]
    if job.already:
        parts.append(f"{count(job.already, 'file')} {'was' if job.already == 1 else 'were'} already on the Mac.")
    if job.failed:
        parts.append(f"{count(job.failed, 'file')} could not be copied.")
    if job.left_out:
        parts.append(f"{count(job.left_out, 'video')} left out.")
    if job.message:
        parts.append("Finished files are kept. Start again to carry on with the rest.")
    elif job.failed:  # The next step comes last. The same button, or a video that failed would be left out.
        parts.append(f"Press {'Copy photos and videos' if job.videos else 'Copy photos'} again to try the ones that failed.")
    return " ".join(parts)


def photos_page(copying):
    job, end = photos.current, ALL_TOOLS
    if copying:
        done = job.copied + job.already + job.failed
        rows = [("Copied", f"{job.copied:,}"), ("Already on the Mac", f"{job.already:,}"),
                ("Could not be copied", f"{job.failed:,}")]
        return (f"<div class=result>{told('/toolkit/photos')}" + look.summary(
            f"Copying: {done:,} of {job.total:,} files, {job.done_size / 1e9:.1f} of {job.total_size / 1e9:.1f} GB."
            if job.total else "Getting the list from the phone.")
            + (look.summary("Waiting for another chat to finish with the phone.") if job.waiting else "")
            + f"<progress aria-label='Copied so far' {f'max={max(job.total_size, 1)} value={job.done_size}' if job.total else ''}></progress>"
            + look.table("So far", ["", ""], rows) + button("/toolkit/photos/stop", "Stop", photos_stop) + "<p class=quiet>You can "
            "leave this page. Keep the dashboard running and the phone on the home Wi-Fi.</p></div>" + end)
    result = f"<div class=result>{told('/toolkit/photos')}{look.summary(photos_done(job)) if job else ''}"
    try:
        found = photos.listing(phone.find())
    except phone.PhoneError as e:
        return result + look.summary(str(e)) + "</div>" + end
    pictures, videos = [i for i in found if not photos.is_video(i)], [i for i in found if photos.is_video(i)]
    space = photos.free() - photos.KEEP_FREE
    rows = [("Photos on the phone", f"{len(pictures):,}, {size(pictures)}"),
            ("Videos on the phone", f"{len(videos):,}, {size(videos)}"),
            ("Room on the Mac", f"{max(space, 0) / 1e9:.1f} GB, with 10 GB kept free"),
            ("Folder", "Pictures, then Phone Photos")]
    return (result + look.table("Phone and Mac", ["", ""], rows) + button("/toolkit/photos", "Copy photos", photos_start)
            + (button("/toolkit/photos/videos", "Copy photos and videos", lambda: photos_start(videos=True)) if videos else "")
            + "<p class=quiet>Copies the camera and pictures folders. Files already on the Mac are skipped and never "
            "replaced. Nothing on the phone is changed or deleted. Photos go first, and the copy stops when only 10 GB "
            "is left free on the Mac.</p></div>" + end)


def photos_start(videos=False):
    try:
        photos.start(videos)
        return "Starting the photo copy."  # Something to show, so a second tap is not called out of date.
    except phone.PhoneError as e:
        return str(e)


def photos_stop():
    photos.stop()
    return "Stopping after this file."


MODES = {"allow": "Can run", "ignore": "Stopped", "deny": "Stopped"}


def pace(value):
    """An animation speed in plain words. Never set means normal."""
    number = 1 if value is None else float(value)
    return {0: "Off", 0.5: "Fast", 1: "Normal"}.get(number, f"{number:g} times the normal length")


def undo_list(kind):
    rows = []
    for entry in reversed(changes.saved(kind)):
        if kind == "speed":
            what = f"Animations, before: {', '.join(dict.fromkeys(map(pace, entry['before'].values())))}"
        else:
            what = look.named(names.app(next(iter(entry["before"]))))
        unsure = " (not known if it worked)" if entry["state"] == "started" else ""
        rows.append((what, look.when(entry["time"], datetime.date.today()) + unsure, look.Raw(f"<a href='/toolkit/{kind}/undo-{int(entry['id'])}'>Undo</a>")))
    return look.table("Changed from here", ["What", "When", ""], rows) if rows else ""


def background_page():
    """Tool 9. Looking at this page changes nothing: each app leads to its own confirm screen."""
    states, _ = changes.apps(phone.find())
    pairs = sorted(((names.app(p), state) for p, state in states.items()), key=lambda pair: pair[0][0].lower())
    can, stopped, other = ([p for p, state in pairs if state == s] for s in ("runs", "stopped", "elsewhere"))
    says = f"{count(len(can), 'app')} you installed can run in the background. {len(stopped):,} can't."
    more = (f"<details><summary>{count(len(stopped), 'app')} already stopped</summary>"
            + look.table("Already stopped", ["App"], [(look.named(p),) for p in stopped]) + "</details>" if stopped else "")
    if other:
        more += look.table("Change these in the phone's Settings", ["App"], [(look.named(p),) for p in other])
    return (look.summary(says) + undo_list("background")
            + look.table("Can run in the background", ["App", ""], [
                (look.named(p), look.Raw(f"<a href='/toolkit/background/{html.escape(p[1])}'>Stop</a>")) for p in can])
            + more + look.note("Samsung's own apps and Battery Lab are never listed for changing. The phone may also stop "
                               "or allow apps by itself."))


def speed_page():
    """Tool 10."""
    now = changes.speeds(phone.find())
    links = "".join(f"<li><a href='/toolkit/speed/{key}'><b>{label}</b><span>{about}</span></a></li>" for key, label, about in (
        ("off", "Off", "Quickest. Some loading circles stand still"),
        ("fast", "Fast", "Half the normal time"), ("normal", "Normal", "As the phone came")))
    return (look.table("Animations now", ["", ""], [(label, pace(now[name])) for name, label in phone.ANIMATIONS.items()])
            + undo_list("speed") + f"<h3>Change to</h3><ul class=tools>{links}</ul>"
            + look.note("This makes the phone feel quicker. It does not change the battery much."))


def confirm_page(kind, choice):
    """What a change would do. Only the button on it changes anything."""
    if number := re.fullmatch(r"undo-(\d{1,9})", choice):
        change, label = changes.undo(kind, int(number[1])), "Put it back"
        says, effect = "Put this back the way it was?", "This stays in the undo list until the phone shows the old setting."
    elif kind == "speed":
        change, label = changes.speed(choice), f"Set to {changes.SPEEDS[choice][0]}"
        says = f"Set animations to {changes.SPEEDS[choice][0]}?"
        effect = ("With animations off, loading circles in some apps stand still, which can look frozen. "
                  if choice == "off" else "") + "You can undo this from the Faster animations page."
    else:
        change, label = changes.stop(choice), "Stop it in the background"
        says = f"Stop {names.app(choice)[0]} from running in the background?"
        effect = ("It still works when you open it. Its messages, alerts, alarms or syncing can come late, or only when "
                  "you open it. You can undo this from the Stop background apps page.")
    if kind == "speed":
        rows = [(phone.ANIMATIONS[n], pace(old), pace(change.wanted[n])) for n, old in change.before.items()]
    else:
        rows = [(look.named(names.app(n)), MODES[old], MODES[change.wanted[n]]) for n, old in change.before.items()]
    if not rows:
        says, label = "That app is no longer on the phone. Take it off the undo list?", "Take it off"
        effect = "Nothing on the phone changes."
    return (look.summary(says) + (look.table("What changes", ["", "Now", "After"], rows) if rows else "") + look.note(effect)
            + button(f"/toolkit/{kind}/{choice}", label, lambda: change_press(change)))


COPYING = "The photo copy is using the phone, so {}. Stop the copy on the Photos page, or wait for it to finish."


def photo_copy_running():
    return bool(photos.current and photos.current.running)


def change_press(change):
    if photo_copy_running():
        return COPYING.format("nothing was changed")
    try:
        return changes.run(change)
    except changes.Busy as e:  # A photo copy that started a moment ago is the likeliest holder of the phone.
        return COPYING.format("nothing was changed") if photo_copy_running() else str(e)
    except phone.PhoneError as e:
        return str(e)
    except readers.Unreadable:
        return "The phone answered in a form this tool doesn't know, so nothing was changed."
    except Exception as e:  # keep serving; the type only, because the text can hold a path
        return f"The change did not finish ({type(e).__name__}). Check it here before trying again."


def change_page(path):
    """Tools 9 and 10: the page itself, or the confirm screen for one choice."""
    kind, _, choice = path.partition("/")
    try:
        content = confirm_page(kind, choice) if choice else {"background": background_page, "speed": speed_page}[kind]()
    except phone.PhoneError as e:
        content = look.summary(str(e))
    except readers.Unreadable:
        content = look.summary("The phone answered, but in a form this tool doesn't know. Nothing was changed.")
    back = f"<a class='btn plain' href='/toolkit/{kind}'>Back</a> " if choice else ""
    return f"<div class=result>{told(f'/toolkit/{kind}')}{content}</div>{back}{ALL_TOOLS}"


CHANGES = {"background": ("Stop background apps", "Keep an app from running when you aren't using it"),
           "speed": ("Faster animations", "Make screens open and close quicker")}
CHANGE_PATH = re.compile(r"/toolkit/(background(/[A-Za-z][A-Za-z0-9_.]{0,250}|/undo-\d{1,9})?|speed(/(off|fast|normal|undo-\d{1,9}))?)")
PRESSED = {"/toolkit/history", "/toolkit/photos", *(f"/toolkit/{kind}" for kind in CHANGES)}  # Pages with buttons.


def toolkit_result(key):
    try:
        content = look.run(key)
    except phone.PhoneError as e:
        content = f"<p class=summary>{html.escape(str(e))}</p>"
    except Exception as e:  # keep serving; the type is enough to look into it and can't hold phone data
        content = f"<p class=summary>Something went wrong in this tool ({type(e).__name__}). Nothing was changed.</p>"
    return (f"<div class=result>{content}</div><p class=quiet>Read {time.strftime('%a %b %-d, %-I:%M %p')}</p>"
            f"<a class=btn href='/toolkit/{key}'>Read again</a> {ALL_TOOLS}")


BUSY = "The phone is busy with another reading. Try again in a moment."
PAGE_LIMIT = 90  # Seconds. Cloudflare gives up on a page after 125.


def content(path, title, copying):
    """What goes on a page. One page at a time reads the phone; it keeps the lock until it is done with the copy of
    the history too, because the next one replaces that copy."""
    if path == "/toolkit":
        return toolkit_menu()
    if path == "/toolkit/history":
        return history_page()
    if copying:
        return photos_page(copying)
    if not READING.acquire(blocking=False):
        return f"<div class=result>{told(path)}{look.summary(BUSY)}</div>{ALL_TOOLS}"
    try:
        if path == "/toolkit/photos":
            return photos_page(copying)
        if CHANGE_PATH.fullmatch(path):
            return change_page(path.removeprefix("/toolkit/"))
        if title != "Battery Lab":
            return toolkit_result(path.removeprefix("/toolkit/"))
        try:
            return "<a class=btn href='/'>Pull again</a>" + page()
        except phone.PhoneError as e:
            return f"<p>Couldn't read the phone: {html.escape(str(e))}</p>"
        except Exception as e:  # keep serving; the type only, because the text can hold a path
            return f"<p>Couldn't read the phone ({type(e).__name__}).</p>"
    finally:
        READING.release()


class Server(http.server.ThreadingHTTPServer):
    """Answers each request beside the others, so a slow phone can't block Stop or the menu."""

    def handle_error(self, request, client_address):
        """The kind of error only. The usual report holds addresses, and can hold what was being read."""
        print(f"A request failed ({sys.exc_info()[0].__name__}).", file=sys.stderr)


class Handler(http.server.BaseHTTPRequestHandler):
    timeout = 30  # For a connection that goes quiet.
    server_version, sys_version = "toolkit", ""  # Not the Python version, on any answer.

    def one(self, name):
        """A header that was sent exactly once, or None."""
        values = self.headers.get_all(name, [])
        return values[0].strip() if len(values) == 1 else None

    def visitor(self):
        """(where the request came in, what it may open): "page" for anything, "menu" for the menu only, None for
        nothing. The host name is checked first, so a web page can't reach the dashboard through DNS rebinding (a
        hostile name re-pointed at 127.0.0.1)."""
        # A broken line, or a line ended by a bare return, hides every header after it from the checks below.
        if self.headers.defects or self.headers.get_payload():
            return None, None
        host = (self.one("Host") or "").lower()
        if host in ALLOWED_HOSTS:
            # Cloudflare's own headers mean it came through the tunnel, whatever name it carries.
            tunnel = any(name.lower().startswith("cf-") for name in self.headers)
            # Another website can't start a phone read by linking or embedding this address.
            own = self.headers.get("Sec-Fetch-Site", "none") in ("none", "same-origin")
            return f"http://{host}", "page" if own and not tunnel else None
        # Cloudflare and the tunnel have both checked the sign-in by now. This is the third check.
        if OUTSIDE is None or host != OUTSIDE.host or (self.one(SIGNED_IN) or "").lower() != OUTSIDE.email:
            return None, None
        site = self.one("Sec-Fetch-Site")
        if site in ("none", "same-origin"):
            return f"https://{host}", "page"
        # How a browser arrives after signing in, or from a link on another site.
        if (site in ("cross-site", "same-site") and self.one("Sec-Fetch-Mode") == "navigate"
                and self.one("Sec-Fetch-Dest") == "document"):
            return f"https://{host}", "menu"
        return None, None

    def end_headers(self):
        """Every answer, refusals and redirects too, tells the browser not to guess a file type; over the outside
        name it also says to come back by https only."""
        self.send_header("X-Content-Type-Options", "nosniff")
        headers = getattr(self, "headers", None)  # Missing when the first line of the request was unreadable.
        if OUTSIDE is not None and headers is not None and (self.one("Host") or "").lower() == OUTSIDE.host:
            self.send_header("Strict-Transport-Security", "max-age=31536000")
        super().end_headers()

    def go(self, page):
        self.send_response(303)
        self.send_header("Location", page)
        self.send_header("Cache-Control", "no-store")
        self.send_header("Content-Length", "0")
        self.end_headers()

    def do_GET(self):
        _, may_open = self.visitor()
        if may_open is None:
            self.send_error(403)
            return
        if self.path == "/version" and may_open == "page":
            self.send_response(200)
            self.send_header("Content-Type", "text/plain; charset=utf-8")
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            self.wfile.write(STAMP.encode())
            return
        tool = self.path.removeprefix("/toolkit/")
        if self.path in ("/", "/index.html"):
            title = "Battery Lab"
        elif self.path == "/toolkit/history":
            title = "Battery history backup"
        elif self.path == "/toolkit/photos":
            title = "Photo backup"
        elif CHANGE_PATH.fullmatch(self.path):
            title = CHANGES[tool.split("/")[0]][0]
        elif self.path == "/toolkit" or (self.path.startswith("/toolkit/") and tool in look.TOOLS):
            title = "Phone Toolkit" if self.path == "/toolkit" else look.TOOLS[tool][0]
        else:
            self.send_error(404)
            return
        if may_open == "menu" and self.path != "/toolkit":
            self.go("/toolkit")
            return
        # Asked once, so a page that says "Copying" always looks again by itself.
        copying = self.path == "/toolkit/photos" and photo_copy_running()
        with phone.within(PAGE_LIMIT):
            body = shell(title, content(self.path, title, copying), title != "Battery Lab").encode()
        self.send_response(200)
        self.send_header("Content-Type", "text/html; charset=utf-8")
        self.send_header("Cache-Control", "no-store")
        self.send_header("Content-Security-Policy", f"default-src 'none'; script-src 'sha256-{FRESH_HASH}'; "
                         "connect-src 'self'; style-src 'unsafe-inline'; form-action 'self'; base-uri 'none'; frame-ancestors 'none'")
        # Not "no-referrer": with that, browsers send "Origin: null" with a form, and do_POST needs the real one.
        self.send_header("Referrer-Policy", "same-origin")
        if copying:
            self.send_header("Refresh", "3")
        self.end_headers()
        self.wfile.write(body)

    def do_POST(self):
        """Buttons that do more than read. Only a form this page just showed can press one, and only once."""
        origin, may_open = self.visitor()
        length = self.headers.get("Content-Length", "")
        if (may_open != "page" or self.one("Origin") != origin
                or self.headers.get("Sec-Fetch-Site", "same-origin") != "same-origin"
                or not length.isdecimal() or int(length) > 1000):
            self.send_error(403)
            return
        token = urllib.parse.parse_qs(self.rfile.read(int(length)).decode("utf-8", "replace")).get("token", [""])[0]
        page = "/".join(self.path.split("/")[:3])
        with FORMS:
            path, action = TOKENS.get(token, (self.path, None))
            if page in PRESSED and path == self.path:
                TOKENS.pop(token, None)
                if action:
                    WORKING.add(token)
                elif token in WORKING:
                    # A second tap on a button that is still at work. "Nothing was done" would be false.
                    NOTICE[page] = "Still working on it. Open this page again in a moment to see the result."
                    page, again = None, page
                elif token in FINISHED and page in NOTICE:
                    # A second tap that arrived just after the first finished. The real result is still waiting to be
                    # shown, and "nothing was done" must not replace it.
                    page, again = None, page
            else:
                page, again = None, None
        if page is None:
            self.go(again) if again else self.send_error(404)
            return
        said = None
        try:
            with phone.within(PAGE_LIMIT):
                said = action() if action else "That page was out of date, so nothing was done. Press the button again."
        finally:
            with FORMS:  # One step, so a second tap never lands between "not working" and the result.
                WORKING.discard(token)
                if action:
                    FINISHED[token] = None
                    while len(FINISHED) > 20:
                        FINISHED.popitem(last=False)
                if said is not None:
                    NOTICE[page] = said
        self.go(page)  # Reloading the next page can't repeat this.

    def log_message(self, *args):
        pass


if __name__ == "__main__":
    print(f"Battery Lab dashboard on http://{HOST}:{PORT}  (Ctrl-C to stop)")
    OUTSIDE = web.outside()
    signal.signal(signal.SIGTERM, lambda *_: sys.exit())  # Cleans up when it is stopped this way too.
    with contextlib.suppress(KeyboardInterrupt):
        try:
            Server((HOST, PORT), Handler).serve_forever()
        finally:
            photos.stop(wait=20)
