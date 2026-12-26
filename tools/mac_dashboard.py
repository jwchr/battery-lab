#!/usr/bin/env python3
"""Battery Lab dashboard for the Mac.

Pulls the app's database from the phone over adb (debug build: uses run-as) and serves a
read-only summary page at http://127.0.0.1:8765. Standard library only. Nothing leaves this
Mac: the server listens on localhost, and the page loads no outside scripts or fonts.

    python3 tools/mac_dashboard.py              # pull from the phone, then serve
    python3 tools/mac_dashboard.py path/to.db   # serve an existing copy (no phone needed)

The page is refreshed from the phone each time you press "Pull again". It shows counts, recent
levels, forecasts, journal and capability status. From dumpsys it shows only a fixed list of
battery keys and the batterystats summary lines (never the per-app list).

The Phone Toolkit page (/toolkit) reads one thing from the phone each time a button is pressed. Its
results, per-app lists included, are shown once and never saved. See docs/plans/phone-toolkit.md.
"""
import contextlib
import html
import http.server
import os
import re
import shutil
import sqlite3
import subprocess
import sys
import tempfile
import time
import urllib.parse

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from phone_toolkit import look, phone  # noqa: E402  (this folder has to be on the path first)

PKG = "com.batterylab.personal"
HOST, PORT = "127.0.0.1", 8765
ALLOWED_HOSTS = {f"127.0.0.1:{PORT}", f"localhost:{PORT}"}
ADB = os.environ.get("ADB") or shutil.which("adb") or "/opt/homebrew/bin/adb"
WORK = tempfile.mkdtemp(prefix="battery-lab-dash-")
FIXED_DB = sys.argv[1] if len(sys.argv) > 1 else None

BATTERY_KEYS = re.compile(r"^\s*(level|scale|voltage|temperature|status|Charge counter|"
                          r"mSavedBatteryAsoc|mSavedBatteryUsage):")
STATS_KEYS = re.compile(r"^\s*(Time on battery|Time on battery screen off|Total run time|"
                        r"Discharge|Screen off discharge|Screen on discharge|Capacity:|Computed drain|"
                        r"Start clock time)")


def adb(*args, binary=False):
    out = subprocess.run([ADB, *args], capture_output=True, timeout=60).stdout
    return out if binary else out.decode("utf-8", "replace")


def pull():
    """Copies battery_lab.db (+ -wal/-shm) into the temp folder; returns its path."""
    if FIXED_DB:
        return FIXED_DB
    for suffix in ("", "-wal", "-shm"):
        data = adb("exec-out", "run-as", PKG, "cat", f"databases/battery_lab.db{suffix}", binary=True)
        path = os.path.join(WORK, f"battery_lab.db{suffix}")
        if data and not data.startswith(b"run-as:") and not data.startswith(b"cat:"):
            with open(path, "wb") as f:
                f.write(data)
        elif os.path.exists(path):
            os.remove(path)
    return os.path.join(WORK, "battery_lab.db")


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
    path = pull()
    if not os.path.exists(path):
        return "<p>No database. Is the phone connected with USB debugging on and a debug build installed?</p>"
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
        battery = [l.strip() for l in adb("shell", "dumpsys", "battery").splitlines() if BATTERY_KEYS.match(l)]
        stats = [l.strip() for l in adb("shell", "dumpsys", "batterystats", "--charged").splitlines() if STATS_KEYS.match(l)]
        parts.append("<h2>Fuel gauge (dumpsys battery)</h2><pre>" + html.escape("\n".join(battery) or "unavailable") + "</pre>")
        parts.append("<h2>Since last full charge (batterystats summary)</h2><pre>" +
                     html.escape("\n".join(dict.fromkeys(stats)) or "unavailable") + "</pre>")
    return "\n".join(parts)


STYLE = """body{font:14px -apple-system,system-ui,sans-serif;max-width:760px;margin:24px auto;padding:0 16px;
color:#1e3550;background:#fbf8f2}h1{font-size:26px}h2{font-size:16px;margin-top:28px}h3{font-size:13px;margin:10px 0 2px}
table{border-collapse:collapse;width:100%;font-size:12.5px}td,th{border-bottom:1px solid #eae4da;padding:4px 6px;text-align:left}
.quiet{color:#7c8592}.spark{width:100%;height:90px;background:#fff;border:1px solid #ece5d8;border-radius:8px}
pre{background:#fff;border:1px solid #ece5d8;border-radius:8px;padding:10px;white-space:pre-wrap}
a.btn{display:inline-block;padding:6px 12px;border-radius:14px;background:#24456b;color:#fff;text-decoration:none}
*{box-sizing:border-box}header{display:flex;flex-wrap:wrap;gap:4px 16px;align-items:baseline;justify-content:space-between}
header h1{margin:0}nav{display:flex;gap:8px;margin:12px 0 20px}nav a{padding:8px 14px;border-radius:14px;color:#24456b;
text-decoration:none;border:1px solid #cdd6e0}nav a[aria-current]{background:#24456b;color:#fff;border-color:#24456b}
.tools{display:grid;grid-template-columns:repeat(auto-fit,minmax(min(100%,280px),1fr));gap:12px;padding:0;list-style:none}
.tools a{display:block;height:100%;padding:14px 16px;background:#fff;border:1px solid #ece5d8;border-radius:12px;
color:inherit;text-decoration:none}.tools a:hover,.tools a:focus-visible{border-color:#24456b}.tools b{display:block;
font-size:15px;margin-bottom:2px}.tools span{color:#5f6975}.summary{font-size:18px;line-height:1.4;margin:16px 0}
.result table{font-size:14px;margin:20px 0 8px}.result caption,.result h3{text-align:left;font-weight:600;font-size:15px;
margin:0;padding:0 0 6px}.result td,.result th{padding:8px 6px;vertical-align:top;overflow-wrap:break-word}
.result tbody th{font-weight:400;overflow-wrap:anywhere}.result thead th{color:#5f6975;font-weight:500}.result small{display:block;color:#5f6975;
font-size:12px}details{margin:8px 0}details summary{cursor:pointer;color:#24456b}.result .quiet,header .quiet{color:#5f6975;line-height:1.45}"""


def stamp():
    """Version and Eastern build time, like 'f415d8f3 · 261217 1616', from the commit this copy is on."""
    try:
        out = subprocess.run(["git", "-C", os.path.dirname(os.path.abspath(__file__)), "log", "-1",
                              "--abbrev=8", "--date=format-local:%y%m%d %H%M", "--format=%h · %cd"],
                             capture_output=True, timeout=10, env={**os.environ, "TZ": "America/New_York"})
        return out.stdout.decode("utf-8", "replace").strip() or "version unknown"
    except (OSError, subprocess.TimeoutExpired):
        return "version unknown"


STAMP = stamp()


def shell(title, content, toolkit):
    tabs = "".join(f"<a href='{href}'{' aria-current=page' if on else ''}>{label}</a>"
                   for href, label, on in (("/", "Battery Lab", not toolkit), ("/toolkit", "Phone Toolkit", toolkit)))
    return (f"<!doctype html><html lang=en><meta charset=utf-8><meta name=viewport content='width=device-width'>"
            f"<title>{html.escape(title)}</title><style>{STYLE}</style><header><h1>{html.escape(title)}</h1>"
            f"<span class=quiet>{html.escape(STAMP)}</span></header><nav>{tabs}</nav>{content}</html>")


def toolkit_menu():
    return "<p>Press one to read it from the phone. Nothing on the phone is changed.</p><ul class=tools>" + "".join(
        f"<li><a href='/toolkit/{key}'><b>{html.escape(title)}</b><span>{html.escape(about)}</span></a></li>"
        for key, (title, about, _) in look.TOOLS.items()) + "</ul>"


def toolkit_result(key):
    try:
        content = look.run(key)
    except phone.PhoneError as e:
        content = f"<p class=summary>{html.escape(str(e))}</p>"
    except Exception as e:  # keep serving; the type is enough to look into it and can't hold phone data
        content = f"<p class=summary>Something went wrong in this tool ({type(e).__name__}). Nothing was changed.</p>"
    return (f"<div class=result>{content}</div><p class=quiet>Read {time.strftime('%a %b %-d, %-I:%M %p')}</p>"
            f"<a class=btn href='/toolkit/{key}'>Read again</a> <a class=btn href='/toolkit'>All tools</a>")


class Handler(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        # Only answer requests addressed to this machine by name, so a web page can't reach the
        # dashboard through DNS rebinding (a hostile name re-pointed at 127.0.0.1).
        if self.headers.get("Host", "").strip().lower() not in ALLOWED_HOSTS:
            self.send_error(403)
            return
        tool = self.path.removeprefix("/toolkit/")
        if self.path in ("/", "/index.html"):
            title = "Battery Lab"
        elif self.path == "/toolkit" or (self.path.startswith("/toolkit/") and tool in look.TOOLS):
            title = "Phone Toolkit" if self.path == "/toolkit" else look.TOOLS[tool][0]
        else:
            self.send_error(404)
            return
        # Another website can't start a phone read by linking or embedding this address.
        if self.headers.get("Sec-Fetch-Site", "none") not in ("none", "same-origin"):
            self.send_error(403)
            return
        if self.path == "/toolkit":
            content = toolkit_menu()
        elif title != "Battery Lab":
            content = toolkit_result(tool)
        else:
            try:
                content = "<a class=btn href='/'>Pull again</a>" + page()
            except Exception as e:  # keep serving if adb or the copy fails
                content = f"<p>Couldn't read the phone: {html.escape(str(e))}</p>"
        body = shell(title, content, title != "Battery Lab").encode()
        self.send_response(200)
        self.send_header("Content-Type", "text/html; charset=utf-8")
        self.send_header("Cache-Control", "no-store")
        self.send_header("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'; frame-ancestors 'none'")
        self.send_header("Referrer-Policy", "no-referrer")
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *args):
        pass


if __name__ == "__main__":
    print(f"Battery Lab dashboard on http://{HOST}:{PORT}  (Ctrl-C to stop)")
    try:
        http.server.HTTPServer((HOST, PORT), Handler).serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        shutil.rmtree(WORK, ignore_errors=True)
