#!/usr/bin/env python3
"""The Phone Toolkit in the phone's own browser, behind Google sign-in. See docs/plans/toolkit-on-phone.md.

    python3 tools/phone_toolkit/web.py install page     keep the page running on this Mac (launchd)
    python3 tools/phone_toolkit/web.py install tunnel   connect it to its internet address (launchd)
    python3 tools/phone_toolkit/web.py remove           stop both; the address stops working at once

Every private value is in web.json in the folder SUPPORT names, never in this repo:
{"host": "toolkit.example.com", "email": "john@example.com", "team": "...", "audience": "...", "tunnel": "..."}
"""
import collections
import contextlib
import json
import os
import re
import shutil
import socket
import stat
import subprocess
import sys
import time

if __package__:
    from . import history, phone
else:
    sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
    from phone_toolkit import history, phone

SUPPORT = history.SUPPORT
AGENTS = os.path.dirname(history.AGENT)
PAGE, TUNNEL = "com.batterylab.toolkit-page", "com.batterylab.toolkit-tunnel"
PORT = 8765
TOOLS = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
CLOUDFLARED = next(filter(os.path.exists, ("/opt/homebrew/bin/cloudflared", "/usr/local/bin/cloudflared")), None)

# Each value has to look exactly like this. A host is a plain name: no scheme, port, path, space or *.
FORMS = {
    "host": r"(?=.{4,253}$)([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,63}",
    "email": r"[^@\s,;<>\"]+@[a-z0-9-]+(\.[a-z0-9-]+)+",
    "team": r"[a-z0-9]([a-z0-9-]*[a-z0-9])?",
    "audience": r"[0-9a-f]{64}",
    "tunnel": r"[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}",
}
Settings = collections.namedtuple("Settings", FORMS)


class Problem(Exception):
    """A message that is safe to print: it never holds a private value."""


def _private(path):
    """Stops unless only this Mac user can read the file."""
    try:
        mode = os.lstat(path).st_mode
    except OSError:
        raise Problem(f"{os.path.basename(path)} is missing.") from None
    if not stat.S_ISREG(mode) or mode & 0o077:
        raise Problem(f"{os.path.basename(path)} has to be a plain file that only you can read (chmod 600).")


def load():
    """The private settings, or a Problem that names what is wrong with them."""
    path = os.path.join(SUPPORT, "web.json")
    _private(path)
    try:
        with open(path, encoding="utf-8") as f:
            saved = json.load(f)
    except (OSError, ValueError):
        raise Problem("web.json can't be read.") from None
    values = {}
    for name, form in FORMS.items():
        value = saved.get(name) if isinstance(saved, dict) else None
        value = value.lower() if isinstance(value, str) else ""
        values[name] = value.strip() if name == "email" else value
        if not re.fullmatch(form, values[name]):
            raise Problem(f"web.json has no usable {name}.")
    return Settings(**values)


def outside():
    """The settings for the page, or None. Anything wrong with them means only this Mac can open the page."""
    with contextlib.suppress(Problem):
        return load()


def config(settings):
    """cloudflared's settings. JSON is valid YAML, so nothing has to be quoted by hand. cloudflared checks the signed
    sign-in token itself. That check has to be inside the host's own rule."""
    return {
        "tunnel": settings.tunnel,
        "credentials-file": os.path.join(SUPPORT, "tunnel.json"),
        "no-autoupdate": True,
        "ingress": [
            {"hostname": settings.host, "service": f"http://127.0.0.1:{PORT}",
             "originRequest": {"access": {"required": True, "teamName": settings.team,
                                          "audTag": [settings.audience]}}},
            {"service": "http_status:404"},
        ],
    }


def _git(*args):
    """What git says, or None if it can't say."""
    with contextlib.suppress(OSError, subprocess.TimeoutExpired):
        out = subprocess.run(["git", "-C", TOOLS, *args], capture_output=True, timeout=10,
                             env={**os.environ, "TZ": "America/New_York"})
        if out.returncode == 0:
            return out.stdout.decode("utf-8", "replace").strip()


def stamp():
    """Version and Eastern build time, like 'f415d8f3 · 261217 1616', from the commit this copy is on. An installed
    copy has no git, so the installer saves it there."""
    with contextlib.suppress(OSError):
        with open(os.path.join(TOOLS, "version.txt"), encoding="utf-8") as f:
            return f.read().strip()
    return _git("log", "-1", "--abbrev=8", "--date=format-local:%y%m%d %H%M", "--format=%h · %cd") or "version unknown"


def _folder():
    os.makedirs(SUPPORT, mode=0o700, exist_ok=True)
    os.chmod(SUPPORT, 0o700)


def _write(path, text):
    """A file only this Mac user can read, from its first moment."""
    with open(os.open(path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600), "w", encoding="utf-8") as f:
        os.fchmod(f.fileno(), 0o600)
        f.write(text)


def _agent(label):
    return os.path.join(AGENTS, f"{label}.plist")


def _start(label, program, **more):
    log = os.path.join(SUPPORT, f"{label.rpartition('.')[2]}.log")
    _write(log, "")
    if not history.start_job(label, _agent(label), {
            "ProgramArguments": program, "RunAtLoad": True, "KeepAlive": True, "ThrottleInterval": 30,
            "Umask": 0o077, "StandardOutPath": log, "StandardErrorPath": log, **more}):
        raise Problem("macOS did not accept the job, so it was not turned on.")


def _stop(label):
    """Stops a job and makes sure it is gone."""
    target = f"gui/{os.getuid()}/{label}"
    history._launchctl("bootout", target)
    with contextlib.suppress(FileNotFoundError):
        os.remove(_agent(label))
    for _ in range(30):  # Longer than the page gets to finish a photo.
        code = history._launchctl("print", target)
        if code is None:
            raise Problem(f"macOS gave no answer, so {label} may still be running. Restart the Mac to stop it.")
        if code != 0:
            return
        time.sleep(1)
    raise Problem(f"{label} is still running. Restart the Mac to stop it.")


def _answers():
    with contextlib.suppress(OSError), socket.create_connection(("127.0.0.1", PORT), timeout=2):
        return True
    return False


def install_page():
    """Runs a copy of the page, so switching branches in the project can't break or change it."""
    if phone.PORT is None:
        raise Problem(phone.BAD_PORT)
    version = stamp()
    if version == "version unknown" or _git("status", "--porcelain", "--", TOOLS) != "":
        raise Problem("Install from a clean copy of the project, so the version on the page is true.")
    _folder()
    _stop(PAGE)
    if _answers():
        raise Problem(f"Another program is using port {PORT}. Close the page that was started by hand, then try again.")
    home = os.path.join(SUPPORT, "page")
    os.makedirs(os.path.join(home, "phone_toolkit"), mode=0o700, exist_ok=True)
    for name in ["mac_dashboard.py", *(os.path.join("phone_toolkit", n) for n in
                                       sorted(os.listdir(os.path.join(TOOLS, "phone_toolkit"))) if n.endswith(".py"))]:
        shutil.copyfile(os.path.join(TOOLS, name), os.path.join(home, name))
    _write(os.path.join(home, "version.txt"), version)
    _start(PAGE, [sys.executable, os.path.join(home, "mac_dashboard.py")],
           ExitTimeOut=25,  # Time to finish the photo it is copying.
           EnvironmentVariables={"ADB_SERVER_SOCKET": f"tcp:127.0.0.1:{phone.PORT}"})
    for _ in range(20):
        if _answers():
            return
        time.sleep(0.5)
    raise Problem("The page was installed but doesn't answer. Look in toolkit-page.log.")


def install_tunnel():
    """Connects the address to this Mac. Refuses to start without every part of the sign-in check."""
    settings = load()
    _private(os.path.join(SUPPORT, "tunnel.json"))
    if CLOUDFLARED is None:
        raise Problem("cloudflared was not found on this Mac.")
    _folder()
    path = os.path.join(SUPPORT, "tunnel-config.json")
    new = path + ".new"  # The one in use is replaced only by one that cloudflared accepts.
    try:
        _write(new, json.dumps(config(settings), indent=1))
        if subprocess.run([CLOUDFLARED, "tunnel", "--config", new, "ingress", "validate"], capture_output=True,
                          timeout=30, stdin=subprocess.DEVNULL).returncode != 0:
            raise Problem("cloudflared did not accept the settings, so nothing was changed.")
        os.replace(new, path)
    except subprocess.TimeoutExpired:
        raise Problem("cloudflared took too long to check the settings, so nothing was changed.") from None
    finally:
        with contextlib.suppress(FileNotFoundError):
            os.remove(new)
    _start(TUNNEL, [CLOUDFLARED, "tunnel", "--config", path, "--loglevel", "warn", "run"])


def remove():
    """The off switch. If one of the two won't stop, the other still does, and either is enough to cut the address off."""
    problems = []
    for label in (TUNNEL, PAGE):
        try:
            _stop(label)
        except Problem as e:
            problems.append(str(e))
        except OSError as e:
            problems.append(f"{label} may still be running ({type(e).__name__}).")
    if problems:
        raise Problem(" ".join(problems))


def main(arguments):
    os.umask(0o077)
    jobs = {("install", "page"): (install_page, f"The page is on: http://127.0.0.1:{PORT}/toolkit"),
            ("install", "tunnel"): (install_tunnel, "The tunnel is on."),
            ("remove",): (remove, "Both are off. The address and its sign-in rule are still on Cloudflare.")}
    if tuple(arguments) not in jobs:
        print(__doc__)
        return 2
    job, done = jobs[tuple(arguments)]
    try:
        job()
    except (Problem, phone.PhoneError) as e:
        print(e)
        return 1
    print(done)
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
