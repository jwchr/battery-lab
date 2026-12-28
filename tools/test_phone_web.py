"""Tests for opening the Phone Toolkit from outside this Mac. No phone, tunnel or Cloudflare needed. The address, the
person and the numbers are invented.   python3 -m unittest tools/test_phone_web.py"""
import base64
import contextlib
import hashlib
import http.client
import io
import json
import os
import plistlib
import re
import socket
import subprocess
import sys
import tempfile
import threading
import time
import unittest
from unittest import mock

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import test_phone_toolkit as base  # noqa: E402
from phone_toolkit import history, phone, photos, web  # noqa: E402

with mock.patch.object(sys, "argv", ["mac_dashboard.py"]):
    import mac_dashboard  # noqa: E402

HOST = "toolkit.example.com"
GOOD = {"host": HOST, "email": "John@Example.com", "team": "example-team", "audience": "a1" * 32,
        "tunnel": "01234567-89ab-cdef-0123-456789abcdef"}
SIGNED_IN = [("Host", HOST), ("Cf-Access-Authenticated-User-Email", "john@example.com"),
             ("Sec-Fetch-Site", "same-origin")]
OPENING = [("Sec-Fetch-Mode", "navigate"), ("Sec-Fetch-Dest", "document")]


def without(headers, name):
    return [(n, v) for n, v in headers if n != name]


class Folder(unittest.TestCase):
    """A private folder of its own in place of the real one."""

    def setUp(self):
        super().setUp()
        self.held = contextlib.ExitStack()
        self.addCleanup(self.held.close)
        self.folder = self.held.enter_context(tempfile.TemporaryDirectory())
        self.held.enter_context(mock.patch.object(web, "SUPPORT", self.folder))

    def save(self, values, mode=0o600, name="web.json"):
        path = os.path.join(self.folder, name)
        with open(path, "w") as f:
            f.write(values if isinstance(values, str) else json.dumps(values))
        os.chmod(path, mode)


class Outside(Folder, base.ToolkitTest):
    def setUp(self):
        super().setUp()
        self.phone.connect("phone:1")
        self.save(GOOD)
        server = mac_dashboard.Server(("127.0.0.1", 0), mac_dashboard.Handler)
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)
        threading.Thread(target=server.serve_forever, kwargs={"poll_interval": 0.01}, daemon=True).start()
        self.port = server.server_address[1]
        self.local = f"127.0.0.1:{self.port}"
        self.held.enter_context(mock.patch.object(mac_dashboard, "ALLOWED_HOSTS", {self.local}))
        self.held.enter_context(mock.patch.object(mac_dashboard, "OUTSIDE", web.outside()))

    def ask(self, path, headers, method="GET", body=b""):
        """Sends exactly these headers, doubled ones too."""
        link = http.client.HTTPConnection("127.0.0.1", self.port, timeout=30)
        self.addCleanup(link.close)
        link.putrequest(method, path, skip_host=True, skip_accept_encoding=True)
        for name, value in headers:
            link.putheader(name, value)
        if method == "POST":
            link.putheader("Content-Length", str(len(body)))
        link.endheaders(body or None)
        answer = link.getresponse()
        return answer, answer.read().decode()

    def test_a_broken_header_line_cannot_hide_the_headers_after_it(self):
        for lines in (f"Host: {self.local}\r\nbroken line\r\nCf-Ray: 1", f"Host: {self.local}\r\nbroken line",
                      f"Host: {self.local}\r\nX: a\r\r\nCf-Ray: 1"):  # The last: a line ended by a bare return.
            with self.subTest(lines), socket.create_connection(("127.0.0.1", self.port), timeout=30) as link:
                link.sendall(f"GET /toolkit/health HTTP/1.1\r\n{lines}\r\nConnection: close\r\n\r\n".encode())
                self.assertEqual(b"HTTP/1.0 403", link.makefile("rb").readline()[:12])
        self.assertEqual("", self.phone.log())

    def test_answers_name_no_python_version_and_tell_the_browser_not_to_guess(self):
        outside, _ = self.ask("/toolkit", SIGNED_IN)
        local, _ = self.ask("/toolkit", [("Host", self.local)])
        refused, _ = self.ask("/toolkit", [("Host", "evil.example")])
        self.assertEqual((200, 200, 403), (outside.status, local.status, refused.status))
        for answer in (outside, local, refused):
            self.assertEqual("toolkit", answer.headers["Server"].strip())
        # Every kind of answer carries them: a page, plain text, a refusal and a page that isn't there.
        version, _ = self.ask("/version", SIGNED_IN)
        denied, _ = self.ask("/toolkit", SIGNED_IN[:1])
        missing, _ = self.ask("/toolkit/none", SIGNED_IN)
        self.assertEqual((200, 403, 404), (version.status, denied.status, missing.status))
        for answer in (outside, local, refused, version, denied, missing):
            self.assertEqual("nosniff", answer.headers["X-Content-Type-Options"])
        for answer in (outside, version, denied, missing):
            self.assertEqual("max-age=31536000", answer.headers["Strict-Transport-Security"])
        for answer in (local, refused):
            self.assertIsNone(answer.headers["Strict-Transport-Security"])

    def assertRefused(self, path, headers, **more):
        self.assertEqual(403, self.ask(path, headers, **more)[0].status)
        self.assertEqual("", self.phone.log())

    def token(self, done):
        return re.search(r"value='([^']+)'", mac_dashboard.button("/toolkit/history", "Go", done))[1].encode()

    def press(self, token, headers):
        return self.ask("/toolkit/history", headers, method="POST", body=b"token=" + token)

    def test_signed_in_it_opens_the_menu_and_a_tool(self):
        for site in ("same-origin", "none"):
            headers = [*without(SIGNED_IN, "Sec-Fetch-Site"), ("Sec-Fetch-Site", site)]
            self.assertIn("Phone Toolkit", self.ask("/toolkit", headers)[1])
            answer, body = self.ask("/toolkit/health", headers)
            self.assertEqual((200, "no-store"), (answer.status, answer.headers["Cache-Control"]))
            self.assertIn("class=summary", body)
        self.assertIn("dumpsys battery", self.phone.log())

    def test_the_sign_in_name_has_to_be_the_one_person(self):
        nobody = without(SIGNED_IN, "Cf-Access-Authenticated-User-Email")
        self.assertRefused("/toolkit/health", nobody)
        for email in ("", "sam@example.com", "john@example.com.evil.example", "john@example.com, sam@example.com"):
            with self.subTest(email):
                self.assertRefused("/toolkit/health", [*nobody, ("Cf-Access-Authenticated-User-Email", email)])
        self.assertEqual(200, self.ask("/toolkit", [*nobody, ("Cf-Access-Authenticated-User-Email",
                                                             " JOHN@example.com ")])[0].status)

    def test_a_missing_or_doubled_header_is_refused(self):
        pressed = []
        post = [*SIGNED_IN, ("Origin", f"https://{HOST}")]
        for name, value in post:
            for change, headers in {"missing": without(post, name), "doubled": [*post, (name, value)]}.items():
                with self.subTest(f"{name} {change}"):
                    if name != "Origin":
                        self.assertRefused("/toolkit/health", without(headers, "Origin"))
                    token = self.token(lambda: pressed.append(1))
                    self.assertEqual(403, self.press(token, headers)[0].status)
        self.assertEqual([], pressed)

    def test_only_its_own_page_can_press_a_button(self):
        pressed = []
        for origin in (f"http://{HOST}", f"http://{self.local}", "null", "https://evil.example"):
            with self.subTest(origin):
                token = self.token(lambda: pressed.append(1))
                self.assertEqual(403, self.press(token, [*SIGNED_IN, ("Origin", origin)])[0].status)
        for site in ("none", "same-site", "cross-site"):
            with self.subTest(site):
                headers = [*without(SIGNED_IN, "Sec-Fetch-Site"), ("Sec-Fetch-Site", site), *OPENING,
                           ("Origin", f"https://{HOST}")]
                self.assertEqual(403, self.press(self.token(lambda: pressed.append(1)), headers)[0].status)
        self.assertEqual([], pressed)
        answer, _ = self.press(self.token(lambda: pressed.append(1)), [*SIGNED_IN, ("Origin", f"https://{HOST}")])
        self.assertEqual((303, "/toolkit/history", [1]), (answer.status, answer.headers["Location"], pressed))

    def test_arriving_from_sign_in_or_another_site_shows_only_the_menu(self):
        for site in ("cross-site", "same-site"):
            headers = [*without(SIGNED_IN, "Sec-Fetch-Site"), ("Sec-Fetch-Site", site)]
            with self.subTest(site):
                answer, body = self.ask("/toolkit", [*headers, *OPENING])
                self.assertEqual(200, answer.status)
                self.assertIn("Look", body)
                for path in ("/", "/toolkit/health", "/toolkit/background", "/toolkit/speed/off", "/toolkit/photos"):
                    answer, _ = self.ask(path, [*headers, *OPENING])
                    self.assertEqual((303, "/toolkit"), (answer.status, answer.headers["Location"]), path)
                for path in ("/toolkit", "/toolkit/health"):
                    for mode, dest in (("no-cors", "image"), ("no-cors", "document"), ("navigate", "iframe"),
                                       ("cors", "empty")):
                        self.assertRefused(path, [*headers, ("Sec-Fetch-Mode", mode), ("Sec-Fetch-Dest", dest)])
                    self.assertRefused(path, headers)
        self.assertEqual("", self.phone.log())

    def test_a_page_opened_later_can_ask_for_the_version_without_a_read(self):
        """The page's own script does the rest: see FRESH in mac_dashboard.py."""
        for headers in (SIGNED_IN, [("Host", self.local)]):
            answer, said = self.ask("/version", headers)
            self.assertEqual((200, "no-store", mac_dashboard.STAMP),
                             (answer.status, answer.headers["Cache-Control"], said))
            answer, body = self.ask("/toolkit", headers)
            self.assertIn(f"data-version='{said}'", body)
            script = re.findall(r"<script>(.*?)</script>", body, re.S)
            allowed = base64.b64encode(hashlib.sha256(script[0].encode()).digest()).decode()
            self.assertEqual(1, len(script))
            self.assertIn(f"script-src 'sha256-{allowed}';", answer.headers["Content-Security-Policy"])
        for site in ("cross-site", "same-site"):
            headers = [*without(SIGNED_IN, "Sec-Fetch-Site"), ("Sec-Fetch-Site", site), *OPENING]
            self.assertNotIn(mac_dashboard.STAMP, self.ask("/version", headers)[1])
        self.assertRefused("/version", without(SIGNED_IN, "Cf-Access-Authenticated-User-Email"))

    def test_the_tunnel_can_not_pass_as_this_mac(self):
        self.assertRefused("/toolkit/health", [("Host", self.local), ("Cf-Connecting-Ip", "192.0.2.7")])
        self.assertRefused("/toolkit/health", [("Host", self.local), ("Host", HOST)])

    def test_with_bad_settings_only_this_mac_gets_in(self):
        bad = {"nothing": None, "broken": "{", "a list": "[]", "readable by others": GOOD}
        bad.update({f"host {host!r}": {**GOOD, "host": host} for host in (
            "", f"https://{HOST}", f"{HOST}:443", f"{HOST}/toolkit", "*.example.com", f"{HOST} ", f"{HOST}\n",
            "localhost", "192.0.2.7", 7, None)})
        bad.update({f"no {name}": {**GOOD, name: ""} for name in GOOD})
        for what, values in bad.items():
            with self.subTest(what):
                os.remove(os.path.join(self.folder, "web.json"))
                if values is None:
                    self.assertRaisesRegex(web.Problem, "missing", web.load)
                    self.save("")
                else:
                    self.save(values, 0o644 if what.startswith("readable") else 0o600)
                self.assertIsNone(web.outside())
                with mock.patch.object(mac_dashboard, "OUTSIDE", web.outside()):
                    self.assertRefused("/toolkit", SIGNED_IN)
                    self.assertEqual(200, self.ask("/toolkit", [("Host", self.local)])[0].status)

    def test_a_slow_read_blocks_neither_stop_nor_the_menu_and_a_second_read_says_busy(self):
        started, finish = threading.Event(), threading.Event()
        self.addCleanup(finish.set)

        def slow(_):
            started.set()
            finish.wait(20)
            return "<p>slow one</p>"
        answers = []
        with mock.patch.object(mac_dashboard, "toolkit_result", slow):
            first = threading.Thread(target=lambda: answers.append(self.ask("/toolkit/health", SIGNED_IN)[1]))
            first.start()
            self.assertTrue(started.wait(10))
            self.assertEqual(200, self.ask("/toolkit", SIGNED_IN)[0].status)
            for path in ("/toolkit/drain", "/toolkit/photos", "/toolkit/background", "/"):
                self.assertIn("busy with another reading", self.ask(path, SIGNED_IN)[1], path)
            token = re.search(r"value='([^']+)'", mac_dashboard.button("/toolkit/photos/stop", "Stop",
                                                                      mac_dashboard.photos_stop))[1].encode()
            job = photos.Job(False)
            with mock.patch.object(photos, "current", job):
                self.assertEqual(303, self.ask("/toolkit/photos/stop", [*SIGNED_IN, ("Origin", f"https://{HOST}")],
                                               method="POST", body=b"token=" + token)[0].status)
                self.assertTrue(job.stopping.is_set())
                self.assertIn("Copying" if job.total else "Getting the list", self.ask("/toolkit/photos", SIGNED_IN)[1])
            finish.set()
            first.join(10)
        self.assertIn("slow one", answers[0])
        self.assertNotIn("busy", self.ask("/toolkit/health", SIGNED_IN)[1])  # The next one can read again.

    def test_what_a_button_did_is_shown_only_on_its_own_page(self):
        with mock.patch.object(photos, "current", photos.Job(False)):
            self.press(self.token(lambda: "Backed up 7 readings."), [*SIGNED_IN, ("Origin", f"https://{HOST}")])
            self.assertNotIn("Backed up 7", self.ask("/toolkit/photos", SIGNED_IN)[1])  # It reloads by itself.
        self.assertIn("Backed up 7", self.ask("/toolkit/history", SIGNED_IN)[1])
        self.assertNotIn("Backed up 7", self.ask("/toolkit/history", SIGNED_IN)[1])

    def test_an_unexpected_error_shows_no_path(self):
        with mock.patch.object(mac_dashboard, "page", side_effect=OSError(28, "No space", "/private/secret.db")):
            body = self.ask("/", SIGNED_IN)[1]
        self.assertIn("read the phone (OSError)", body)
        self.assertNotIn("secret", body)

    def test_two_presses_at_once_count_once(self):
        pressed, both = [], threading.Barrier(2)
        token = self.token(lambda: (pressed.append(1), time.sleep(0.2))[1])
        headers = [*SIGNED_IN, ("Origin", f"https://{HOST}")]

        def press():
            both.wait(10)
            self.press(token, headers)
        threads = [threading.Thread(target=press) for _ in range(2)]
        for thread in threads:
            thread.start()
        for thread in threads:
            thread.join(10)
        self.assertEqual([1], pressed)

    def test_a_page_gives_up_before_cloudflare_does(self):
        self.assertLess(mac_dashboard.PAGE_LIMIT, 125 - 30)
        self.phone.write("adb", "#!/bin/sh\nexec sleep 20\n", 0o755)
        start = time.monotonic()
        with mock.patch.object(mac_dashboard, "PAGE_LIMIT", 0.5), \
                mock.patch.object(phone, "_keep_server", lambda: None):
            self.assertIn("took too long", self.ask("/toolkit/health", SIGNED_IN)[1])
        self.assertLess(time.monotonic() - start, 10)

    def test_the_time_limit_covers_all_commands_together_and_only_its_own_thread(self):
        self.phone.write("adb", "#!/bin/sh\nsleep 0.4\n", 0o755)
        other = []
        with self.assertRaisesRegex(phone.PhoneError, "too long"), phone.within(1):
            thread = threading.Thread(target=lambda: other.append([phone._adb("x").returncode for _ in range(4)]))
            thread.start()
            for _ in range(4):
                phone._adb("x")
        thread.join(10)
        self.assertEqual([[0, 0, 0, 0]], other)
        self.assertEqual(0, phone._adb("x").returncode)  # Over once the page is done.

    def test_without_an_adb_server_the_page_says_so_and_starts_none(self):
        with mock.patch.object(phone, "server_version", return_value=None):
            for path in ("/toolkit/health", "/toolkit/photos", "/"):
                self.assertIn("adb helper isn&#x27;t running", self.ask(path, SIGNED_IN)[1], path)
        self.assertEqual("", self.phone.log())

    def test_a_failed_request_is_reported_without_addresses(self):
        said = io.StringIO()
        with mock.patch.object(sys, "stderr", said), \
                mock.patch.object(mac_dashboard, "toolkit_menu", side_effect=ValueError("phone:1 john@example.com")):
            with contextlib.suppress(http.client.HTTPException, ConnectionError):
                self.ask("/toolkit", SIGNED_IN)
            for _ in range(100):
                if said.getvalue():
                    break
                time.sleep(0.02)
        self.assertEqual("A request failed (ValueError).\n", said.getvalue())


class Jobs(Folder):
    """Turning it on and off. macOS and cloudflared are stand-ins."""

    def setUp(self):
        super().setUp()
        self.running, self.asked = set(), []
        self.held.enter_context(mock.patch.object(web, "AGENTS", os.path.join(self.folder, "agents")))
        self.held.enter_context(mock.patch.object(history, "_launchctl", self.launchctl))
        self.held.enter_context(mock.patch.object(web.time, "sleep"))
        self.held.enter_context(mock.patch.object(web, "_answers", lambda: any(web.PAGE in j for j in self.running)))
        self.held.enter_context(mock.patch.object(web, "_git", lambda *a: "" if a[0] == "status" else "0a1b2c3d · 261227 2330"))
        checker = os.path.join(self.folder, "cloudflared")
        self.save('#!/bin/sh\necho "$@" >> "$0.log"\nexit $(cat "$0.exit")\n', 0o700, "cloudflared")
        self.save("0", name="cloudflared.exit")
        self.held.enter_context(mock.patch.object(web, "CLOUDFLARED", checker))

    def launchctl(self, action, target, agent=None):
        self.asked.append(action)
        label = os.path.basename(agent).removesuffix(".plist") if agent else target.rpartition("/")[2]
        known = label in self.running
        if action == "bootstrap":
            self.running.add(label)
            return 0
        if action == "bootout":
            self.running.discard(label)
        return 0 if known else 113

    def job(self, label):
        with open(os.path.join(self.folder, "agents", f"{label}.plist"), "rb") as f:
            return plistlib.load(f)

    def mode(self, *path):
        return os.stat(os.path.join(self.folder, *path)).st_mode & 0o777

    def test_the_tunnel_checks_the_sign_in_inside_the_hosts_own_rule(self):
        self.save(GOOD)
        self.save("{}", name="tunnel.json")
        web.install_tunnel()
        with open(os.path.join(self.folder, "tunnel-config.json")) as f:
            made = json.load(f)
        first, last = made["ingress"]
        self.assertEqual(HOST, first["hostname"])
        self.assertEqual("http://127.0.0.1:8765", first["service"])
        self.assertEqual({"access": {"required": True, "teamName": "example-team", "audTag": ["a1" * 32]}},
                         first["originRequest"])
        self.assertEqual({"service": "http_status:404"}, last)
        self.assertEqual(os.path.join(self.folder, "tunnel.json"), made["credentials-file"])
        self.assertEqual({0o600}, {self.mode("tunnel-config.json"), self.mode("toolkit-tunnel.log")})
        job = self.job(web.TUNNEL)
        self.assertEqual([web.CLOUDFLARED, "tunnel", "--config", os.path.join(self.folder, "tunnel-config.json"),
                          "--loglevel", "warn", "run"], job["ProgramArguments"])
        self.assertTrue(job["KeepAlive"] and job["RunAtLoad"])
        self.assertEqual({web.TUNNEL}, self.running)

    def test_the_tunnel_does_not_start_with_anything_missing(self):
        cases = {f"no {name}": lambda n=name: self.save({**GOOD, n: ""}) for name in GOOD}
        cases["a team address"] = lambda: self.save({**GOOD, "team": "https://example-team.cloudflareaccess.com"})
        cases["no key file"] = lambda: os.remove(os.path.join(self.folder, "tunnel.json"))
        cases["key file others can read"] = lambda: self.save("{}", 0o644, "tunnel.json")
        cases["settings cloudflared refuses"] = lambda: self.save("1", name="cloudflared.exit")
        for what, spoil in cases.items():
            with self.subTest(what):
                self.save(GOOD)
                self.save("{}", name="tunnel.json")
                self.save("0", name="cloudflared.exit")
                spoil()
                self.assertRaises(web.Problem, web.install_tunnel)
                self.assertEqual(set(), self.running)

    def test_the_page_runs_from_its_own_copy_and_shows_its_version(self):
        web.install_page()
        job = self.job(web.PAGE)
        program, script = job["ProgramArguments"]
        self.assertTrue(os.path.isabs(program))
        self.assertEqual(os.path.join(self.folder, "page", "mac_dashboard.py"), script)
        self.assertEqual({0o600}, {self.mode("page", "version.txt"), self.mode("toolkit-page.log")})
        self.assertEqual(0o700, self.mode("."))
        said = subprocess.run([sys.executable, "-c", "import mac_dashboard as m; print(m.STAMP, m.OUTSIDE)"],
                              cwd=os.path.dirname(script), capture_output=True, text=True)
        self.assertEqual("0a1b2c3d · 261227 2330 None", said.stdout.strip(), said.stderr)

    def test_the_page_is_not_installed_from_changed_files_or_over_another_program(self):
        for status in (" M tools/x.py", None):  # None: git couldn't say.
            with mock.patch.object(web, "_git", lambda *a: status if a[0] == "status" else "0a1b2c3d · 261227 2330"):
                self.assertRaisesRegex(web.Problem, "clean copy", web.install_page)
        with mock.patch.object(web, "_answers", lambda: True):
            self.assertRaisesRegex(web.Problem, "Another program", web.install_page)
        self.assertEqual(set(), self.running)

    def test_off_means_both_are_gone(self):
        self.save(GOOD)
        self.save("{}", name="tunnel.json")
        web.install_page()
        web.install_tunnel()
        self.assertEqual({web.PAGE, web.TUNNEL}, self.running)
        web.remove()
        self.assertEqual((set(), []), (self.running, os.listdir(os.path.join(self.folder, "agents"))))
        with mock.patch.object(history, "_launchctl", return_value=0):
            self.assertRaisesRegex(web.Problem, "tunnel is still running.*page is still running", web.remove)

    def test_a_tunnel_that_will_not_stop_still_lets_the_page_stop(self):
        real = os.remove

        def refused(path):
            if web.TUNNEL in path:
                raise PermissionError(1, "no", path)
            real(path)
        for answer, remove, said in ((0, real, "tunnel is still running"), (None, real, "no answer"),
                                     (113, refused, "tunnel may still be running .PermissionError.")):
            with self.subTest(said):
                web.install_page()

                def stuck(action, target, agent=None):
                    return answer if target.endswith(web.TUNNEL) else self.launchctl(action, target, agent)
                with mock.patch.object(history, "_launchctl", stuck), mock.patch.object(web.os, "remove", remove):
                    self.assertRaisesRegex(web.Problem, said, web.remove)
                self.assertEqual((set(), []), (self.running, os.listdir(os.path.join(self.folder, "agents"))))

    def test_a_job_that_macos_never_confirms_is_taken_back(self):
        self.save(GOOD)
        self.save("{}", name="tunnel.json")

        def silent(action, target, agent=None):
            code = self.launchctl(action, target, agent)
            return None if action == "bootstrap" else code  # macOS took it, but never said so.
        with mock.patch.object(history, "_launchctl", silent):
            self.assertRaisesRegex(web.Problem, "not turned on", web.install_tunnel)
        self.assertEqual((set(), []), (self.running, os.listdir(os.path.join(self.folder, "agents"))))

    def test_settings_that_are_refused_leave_the_running_tunnel_alone(self):
        self.save(GOOD)
        self.save("{}", name="tunnel.json")
        web.install_tunnel()
        self.save({**GOOD, "host": "other.example.com"})
        self.save("1", name="cloudflared.exit")
        self.assertRaisesRegex(web.Problem, "did not accept", web.install_tunnel)
        with mock.patch.object(web.subprocess, "run", side_effect=subprocess.TimeoutExpired("cloudflared", 30)):
            self.assertRaisesRegex(web.Problem, "too long", web.install_tunnel)
        with open(os.path.join(self.folder, "tunnel-config.json")) as f:
            self.assertEqual(HOST, json.load(f)["ingress"][0]["hostname"])
        self.assertFalse(os.path.exists(os.path.join(self.folder, "tunnel-config.json.new")))
        self.assertEqual({web.TUNNEL}, self.running)

    def test_a_git_that_fails_is_not_a_clean_copy(self):
        self.held.close()  # The real _git, on a folder that isn't a project.
        with tempfile.TemporaryDirectory() as folder, mock.patch.object(web, "TOOLS", folder):
            self.assertIsNone(web._git("status", "--porcelain"))
            self.assertEqual("version unknown", web.stamp())

    def test_messages_never_hold_a_private_value(self):
        self.save({**GOOD, "audience": "wrong"})
        said = io.StringIO()
        with contextlib.redirect_stdout(said), mock.patch("os.umask"):
            self.assertEqual(1, web.main(["install", "tunnel"]))
        self.assertEqual("web.json has no usable audience.\n", said.getvalue())


if __name__ == "__main__":
    unittest.main()
