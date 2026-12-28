"""Tests for the two tools that change the phone. A made-up phone keeps made-up settings; no real one is touched.
python3 -m unittest tools/test_phone_changes.py"""
import html
import io
import json
import os
import re
import stat
import sys
import threading
import unittest
from unittest import mock

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import test_phone_history as earlier  # noqa: E402
import test_phone_toolkit as base  # noqa: E402
from phone_toolkit import changes, history, phone  # noqa: E402

CHAT, GAME, MAPS = "com.example.chat", "com.example.game", "com.example.maps"
OP = phone.BACKGROUND
APPS = {CHAT: 10201, GAME: 10202, MAPS: 10203, phone.PKG: 10204, "com.samsung.example": 10205,
        "com.sec.android.example": 10206}

# Settings are files, so a change really changes what the next read shows. "deaf" accepts a change and ignores it.
SETTINGS = r"""#!/bin/sh
key="$FAKE/state/$5"
case "$1 $2 $3 $4" in
  "--user 0 get global") if [ -e "$key" ]; then cat "$key"; else echo null; fi;;
  "--user 0 put global") [ -e "$FAKE/refuse-$5" ] && { echo "Error: not allowed"; exit 0; }
                         [ -e "$FAKE/deaf" ] || echo "$6" > "$key";;
  "--user 0 delete global") rm -f "$key"; echo "Deleted 1 rows";;
  *) exit 9;;
esac
"""
CMD = r"""#!/bin/sh
[ "$1 $2 $3 $4 $6 $#" = "appops set --user 0 RUN_ANY_IN_BACKGROUND 7" ] || exit 9
[ -e "$FAKE/refuse" ] && exit 255
# Like Android: "allow" is what an app has with nothing set, so setting it removes the line. "default" stays as a line.
if [ ! -e "$FAKE/deaf" ]; then if [ "$7" = allow ]; then rm -f "$FAKE/state/$5"; else echo "$7" > "$FAKE/state/$5"; fi; fi
[ ! -e "$FAKE/then-gone" ] || : > "$FAKE/devices"
"""
DUMPSYS = r"""#!/bin/sh
[ "$*" = "appops --op RUN_ANY_IN_BACKGROUND" ] || exit 9
echo "AppOps Service state:"
[ -e "$FAKE/extra" ] && cat "$FAKE/extra"
while read -r package uid; do
  echo "  Uid u0a$((uid - 10000)):"
  [ -e "$FAKE/state/uid-$uid" ] && echo "      RUN_ANY_IN_BACKGROUND: mode=$(cat "$FAKE/state/uid-$uid")"
  [ ! -e "$FAKE/state/$package" ] || { echo "    Package $package:"; echo "      RUN_ANY_IN_BACKGROUND ($(cat "$FAKE/state/$package")):"; }
done < "$FAKE/apps"
exit 0
"""


class ChangesTest(base.ToolkitTest):
    def setUp(self):
        super().setUp()
        self.support = os.path.join(self.phone.folder, "support")
        self.stack.enter_context(mock.patch.object(history, "SUPPORT", self.support))
        self.stack.enter_context(mock.patch.object(history, "TURN", self.phone.write("turn.sh", earlier.TURN)))
        self.stack.enter_context(mock.patch.object(history, "SHELL", "/bin/sh"))
        os.mkdir(os.path.join(self.phone.folder, "state"))
        for name, text in {"settings": SETTINGS, "cmd": CMD, "dumpsys": DUMPSYS}.items():
            self.phone.write(f"bin/{name}", text, 0o755)
        self.install(APPS)
        # Every change these tests may make, spelled out. The made-up adb runs nothing else.
        with open(os.path.join(self.phone.folder, "allowed"), "a") as f:
            for package in (CHAT, GAME, MAPS):
                for mode in ("ignore", "allow", "deny", "default"):
                    f.write(f"cmd appops set --user 0 {package} RUN_ANY_IN_BACKGROUND {mode}\n")
            for name in ("window_animation_scale", "transition_animation_scale", "animator_duration_scale"):
                f.write(f"settings --user 0 delete global {name}\n")
                for value in ("0", "0.5", "1", "1.0", "0.75"):
                    f.write(f"settings --user 0 put global {name} {value}\n")
        self.phone.connect("phone:1")

    def install(self, packages):
        self.phone.write("apps", "".join(f"{package} {uid}\n" for package, uid in packages.items()))
        self.phone.answer("pm list packages --user 0 -3 -U",
                          "".join(f"package:{package} uid:{uid}\n" for package, uid in packages.items()))

    def set(self, name, value):
        self.phone.write(f"state/{name}", value + "\n")

    def state(self):
        folder = os.path.join(self.phone.folder, "state")
        found = {}
        for name in sorted(os.listdir(folder)):
            with open(os.path.join(folder, name)) as f:
                found[name] = f.read().strip()
        return found

    def made(self):
        """The changes sent to the phone."""
        return re.findall(r"shell ((?:cmd appops set|settings --user 0 (?:put|delete)).*)", self.phone.log())

    def refused(self, text, action, *args):
        before = self.state()
        with self.assertRaisesRegex(changes.Refused, text):
            action(*args)
        self.assertEqual((before, []), (self.state(), self.made()))


class Background(ChangesTest):
    def test_which_apps_can_be_changed(self):
        self.set(GAME, "ignore")
        self.set("uid-10203", "ignore")
        states, _ = changes.apps("phone:1")
        self.assertEqual({CHAT: "runs", GAME: "stopped", MAPS: "elsewhere"}, states)
        for package in ("com.samsung.example", "com.sec.android.example", phone.PKG, "android", "com.example.nothere"):
            with self.subTest(package):
                self.refused("can't be changed here", changes.stop, package)
        self.refused("already stopped", changes.stop, GAME)
        self.refused("another setting", changes.stop, MAPS)

    def test_no_app_with_a_setting_is_a_real_answer_but_an_unknown_form_is_not(self):
        self.assertEqual({"allow"}, set(changes.apps("phone:1")[1].values()))
        for extra in ("  User u0a201:\n      RUN_ANY_IN_BACKGROUND (ignore):\n",
                      "  Uid u0a201:\n    Package com.example.chat:\n      RUN_ANY_IN_BACKGROUND = ignore\n"):
            self.phone.write("extra", extra)
            with self.subTest(extra), self.assertRaises(changes.readers.Unreadable):
                changes.apps("phone:1")
        for extra in ("  Uid u150a201:\n    Package com.example.chat:\n      RUN_ANY_IN_BACKGROUND = ignore\n",
                      "  Op mode watchers:\n    Op RUN_ANY_IN_BACKGROUND:\n      #0: ModeCallback{op=RUN_ANY_IN_BACKGROUND}\n"):
            self.phone.write("extra", extra)
            with self.subTest(extra):
                self.assertEqual("allow", changes.apps("phone:1")[1][CHAT])

    def test_stop_and_undo_put_back_exactly_what_was_there(self):
        self.set(GAME, "deny")
        change = changes.stop(CHAT)
        self.assertEqual({GAME: "deny"}, self.state())
        self.assertIn("Done.", changes.run(change))
        self.assertEqual({CHAT: "ignore", GAME: "deny"}, self.state())
        entry, = changes.saved()
        self.assertEqual(({CHAT: "allow"}, "done"), (entry["before"], entry["state"]))
        self.assertIn("Put back", changes.run(changes.undo("background", entry["id"])))
        # No line is left for the app, as before. "default" written out would keep it stopped on a real phone.
        self.assertEqual({GAME: "deny"}, self.state())
        self.assertEqual([f"cmd appops set --user 0 {CHAT} {OP} ignore", f"cmd appops set --user 0 {CHAT} {OP} allow"],
                         self.made())
        self.assertEqual([], changes.saved())
        with self.assertRaisesRegex(changes.Refused, "no longer in the undo list"):
            changes.undo("background", entry["id"])

    def test_default_written_out_is_never_sent_and_never_counts_as_running(self):
        with self.assertRaisesRegex(phone.PhoneError, "not a setting"):
            phone.change_command("background", CHAT, "default")
        self.set(CHAT, "default")
        self.set("uid-10202", "default")
        self.assertEqual({CHAT: "elsewhere", GAME: "elsewhere", MAPS: "runs"}, changes.apps("phone:1")[0])
        self.refused("another setting", changes.stop, CHAT)
        os.makedirs(self.support)
        self.phone.write("support/changes.json", json.dumps([{
            "id": 1, "kind": "background", "state": "done", "time": "2026-12-01 10:00:00", "before": {MAPS: "default"}}]))
        # An older version wrote "default" for an app with nothing set. It is read as "allow", never sent as it is.
        self.assertEqual({MAPS: "allow"}, changes.saved()[0]["before"])
        self.phone.write("support/changes.json", json.dumps([{
            "id": 1, "kind": "background", "state": "done", "time": "2026-12-01 10:00:00", "before": {MAPS: "foreground"}}]))
        self.refused("can't be read", changes.undo, "background", 1)

    def test_the_old_value_is_saved_before_the_phone_is_touched(self):
        with mock.patch.object(phone, "change", side_effect=KeyboardInterrupt), self.assertRaises(KeyboardInterrupt):
            changes.run(changes.stop(CHAT))
        entry, = changes.saved()
        self.assertEqual(({CHAT: "allow"}, "started"), (entry["before"], entry["state"]))
        self.assertEqual(0o600, stat.S_IMODE(os.stat(os.path.join(self.support, "changes.json")).st_mode))

    def test_an_undo_cut_short_is_not_known_to_have_worked(self):
        changes.run(changes.stop(CHAT))
        entry, = changes.saved()
        self.assertEqual("done", entry["state"])
        with mock.patch.object(phone, "change", side_effect=KeyboardInterrupt), self.assertRaises(KeyboardInterrupt):
            changes.run(changes.undo("background", entry["id"]))
        self.assertEqual([{**entry, "state": "started"}], changes.saved())
        self.assertIn("Put back", changes.run(changes.undo("background", entry["id"])))
        self.assertEqual([], changes.saved())

    def test_an_app_named_like_the_readers_mark_is_read(self):
        text = "AppOps Service state:\n  Uid u0a201:\n    Package com.example.Unplaced:\n" \
               "      RUN_ANY_IN_BACKGROUND (ignore):\n"
        self.assertEqual({"com.example.Unplaced": "ignore"}, changes.readers.modes(text)[1])
        with self.assertRaises(changes.readers.Unreadable):
            changes.readers.modes(text + "Unplaced\n")

    def test_a_list_that_cannot_be_saved_or_read_means_no_change(self):
        change = changes.stop(CHAT)
        with mock.patch.object(os, "replace", side_effect=OSError):
            self.refused("can't be saved", changes.run, change)
        window = next(iter(phone.ANIMATIONS))
        soon = {"id": 1, "kind": "speed", "state": "done", "time": "soon", "before": {window: "1"}}
        wrong = [soon] + [dict(soon, time="2026-12-01 10:00:00", kind=kind, before=before) for kind, before in (
            ("background", [CHAT]), ("background", {CHAT: "null"}), ("speed", {"font_scale": "1"}),
            ("speed", {window: 1}), ("other", {window: "1"}))]
        for text in ("{", "{}", '""', '[{"id": 1}]', "[1]", *(json.dumps([entry]) for entry in wrong)):
            self.phone.write("support/changes.json", text)
            with self.subTest(text):
                self.refused("can't be read", changes.run, change)
                self.refused("can't be read", changes.undo, "background", 1)

    def test_an_undo_that_cannot_be_saved_does_not_touch_the_phone(self):
        changes.run(changes.stop(CHAT))
        back, before = changes.undo("background", 1), (self.state(), self.made(), changes.saved())
        with mock.patch.object(os, "replace", side_effect=OSError), self.assertRaisesRegex(changes.Refused, "can't be saved"):
            changes.run(back)
        self.assertEqual(before, (self.state(), self.made(), changes.saved()))

    def test_an_old_undo_page_cannot_undo_a_newer_change_with_the_same_number(self):
        changes.run(changes.stop(CHAT))
        old_page = changes.undo("background", 1)
        changes.run(changes.undo("background", 1))
        changes.run(changes.stop(GAME))
        changes.run(changes.stop(CHAT))
        left = (self.state(), self.made(), changes.saved())
        self.assertEqual([{GAME: "allow"}, {CHAT: "allow"}], [entry["before"] for entry in left[2]])
        with self.assertRaisesRegex(changes.Refused, "no longer in the undo list"):
            changes.run(old_page)
        self.assertEqual(left, (self.state(), self.made(), changes.saved()))

    def test_a_phone_that_changed_after_the_confirm_screen_is_left_alone(self):
        change = changes.stop(CHAT)
        self.set(CHAT, "deny")
        self.refused("changed since", changes.run, change)
        self.assertEqual([], changes.saved())

    def test_no_change_while_another_chat_or_a_backup_has_the_phone(self):
        change = changes.stop(CHAT)
        self.phone.write("busy", "")
        self.refused("nothing was changed", changes.run, change)
        os.remove(os.path.join(self.phone.folder, "busy"))
        with history.lock():
            self.refused("nothing was changed", changes.run, change)
        changes.run(change)
        with open(os.path.join(self.phone.folder, "turns")) as f:
            self.assertEqual(["take Battery Lab backup", "give"], f.read().split("\n")[:-1])

    def test_a_change_the_phone_refuses_or_ignores_is_not_called_done(self):
        for trouble in ("refuse", "deaf"):
            path = self.phone.write(trouble, "")
            with self.subTest(trouble):
                self.assertIn("Nothing was changed.", changes.run(changes.stop(CHAT)))
                self.assertEqual(({}, []), (self.state(), changes.saved()))
            os.remove(path)

    def test_a_phone_lost_after_the_change_leaves_the_undo(self):
        self.phone.write("then-gone", "")
        with mock.patch.object(phone, "read", side_effect=self.lost_after(phone.read)):
            self.assertIn("not known if", changes.run(changes.stop(CHAT)))
        self.assertEqual("started", changes.saved()[0]["state"])

    def lost_after(self, real):
        def read(serial, name):
            if self.made():
                raise phone.PhoneError("gone")
            return real(serial, name)
        return read

    def test_undo_for_an_app_that_was_removed_only_clears_the_list(self):
        changes.run(changes.stop(CHAT))
        self.install({GAME: 10202})
        sent = self.made()
        self.assertIn("no longer on the phone", changes.run(changes.undo("background", 1)))
        self.assertEqual((sent, []), (self.made(), changes.saved()))

    def test_only_the_two_known_settings_can_be_sent(self):
        for args in (("background", "a.b; reboot", "ignore"), ("background", "a.b\n", "ignore"), ("background", "a.b", "x"),
                     ("background", "a.b", None), ("background", "--uid", "ignore"), ("background", "nodots", "ignore"),
                     ("speed", "adb_enabled", "0"), ("speed", "adb_enabled", None),
                     ("speed", "window_animation_scale", "0; reboot"), ("speed", "window_animation_scale", "-1"),
                     ("other", "window_animation_scale", "0")):
            with self.subTest(args), self.assertRaisesRegex(phone.PhoneError, "not a setting"):
                phone.change("phone:1", *args)
        self.assertEqual("", self.phone.log())


class Speed(ChangesTest):
    WINDOW, MOVING, INSIDE = phone.ANIMATIONS

    def test_change_and_undo_with_mixed_and_never_set_values(self):
        self.set(self.WINDOW, "0.75")
        self.set(self.MOVING, "1.0")
        before = self.state()
        self.assertIn("Done.", changes.run(changes.speed("off")))
        self.assertEqual(dict.fromkeys(sorted(phone.ANIMATIONS), "0"), self.state())
        self.assertIn("Put back", changes.run(changes.undo("speed", 1)))
        self.assertEqual((before, []), (self.state(), changes.saved()))

    def test_never_set_counts_as_normal(self):
        self.refused("already set to Normal", changes.speed, "normal")
        self.set(self.WINDOW, "0.5")
        self.assertEqual("1", changes.speed("normal").wanted[self.WINDOW])

    def test_a_partly_done_change_says_so_and_undo_covers_only_that_part(self):
        self.phone.write(f"refuse-{self.MOVING}", "")
        says = changes.run(changes.speed("fast"))
        self.assertIn("Only part of it changed. Windows: as asked. Moving between screens: not changed.", says)
        self.assertEqual({self.WINDOW: None}, changes.saved()[0]["before"])
        changes.run(changes.undo("speed", 1))
        self.assertEqual(({}, []), (self.state(), changes.saved()))

    def test_a_refused_undo_of_one_part_says_what_happened(self):
        self.set(self.WINDOW, "1")
        self.phone.write(f"refuse-{self.MOVING}", "")
        changes.run(changes.speed("fast"))
        os.remove(os.path.join(self.phone.folder, f"refuse-{self.MOVING}"))
        self.phone.write(f"refuse-{self.WINDOW}", "")
        left = changes.saved()
        self.assertEqual({self.WINDOW: "1"}, left[0]["before"])
        self.assertIn("Nothing was changed. The phone did not accept", changes.run(changes.undo("speed", 1)))
        self.assertEqual(left, changes.saved())

    def test_an_answer_in_an_unknown_form_is_an_error(self):
        for value in ("", "fast", "1\n1", "-1"):
            self.set(self.INSIDE, value)
            with self.subTest(value), self.assertRaises(changes.readers.Unreadable):
                changes.speeds("phone:1")


class Pages(ChangesTest, base.Page):
    def token(self, body):
        return re.search(r"name=token value='([^']+)'", body)[1]

    def press(self, path, token):
        return self.get(path, "POST", f"token={token}", Origin=f"http://127.0.0.1:{self.port}")[0]

    def test_stop_and_undo_through_the_pages(self):
        body = self.get("/toolkit/background")[1]
        self.assertIn("3 apps you installed can run in the background.", body)
        self.assertNotIn("samsung", body)
        self.assertNotIn(phone.PKG, body)
        self.assertNotIn("<form", body)
        link = f"/toolkit/background/{CHAT}"
        self.assertIn(f"href='{link}'", body)
        body = self.get(link)[1]
        self.assertIn(f"Stop {CHAT} from running in the background?", body)
        self.assertIn("late", body)
        self.assertEqual(({}, []), (self.state(), self.made()))  # Looking changed nothing.
        token = self.token(body)
        answer = self.press(link, token)
        self.assertEqual((303, "/toolkit/background"), (answer.status, answer.headers["Location"]))
        body = self.get("/toolkit/background")[1]
        self.assertIn("Done. The phone shows the new setting.", body)
        self.assertIn("1 app already stopped", body)
        self.press(link, token)
        self.assertIn("That page was out of date", self.get("/toolkit/background")[1])  # A token works once.
        self.assertEqual(1, len(self.made()))
        self.press(link, "made-up")
        self.assertIn("That page was out of date", self.get("/toolkit/background")[1])
        self.assertEqual(1, len(self.made()))
        undo = re.search(r"href='(/toolkit/background/undo-\d+)'", body)[1]
        body = self.get(undo)[1]
        self.assertEqual({CHAT: "ignore"}, self.state())
        self.press(undo, self.token(body))
        self.assertEqual({}, self.state())
        self.assertNotIn("undo-", self.get("/toolkit/background")[1])

    def test_a_second_tap_while_the_first_is_at_work_is_not_called_out_of_date(self):
        # The real page answers requests side by side, so the second tap arrives while the first is at work.
        mac_dashboard = sys.modules["mac_dashboard"]
        web = mac_dashboard.Server(("127.0.0.1", 0), mac_dashboard.Handler)
        self.addCleanup(web.server_close)
        self.addCleanup(web.shutdown)
        threading.Thread(target=web.serve_forever, kwargs={"poll_interval": 0.01}, daemon=True).start()
        self.port = web.server_address[1]
        self.enterContext(mock.patch.object(mac_dashboard, "ALLOWED_HOSTS", {f"127.0.0.1:{self.port}"}))
        link = f"/toolkit/background/{CHAT}"
        token = self.token(self.get(link)[1])
        started, finish, real = threading.Event(), threading.Event(), changes.run

        def slow(change):
            started.set()
            finish.wait(20)
            return real(change)
        with mock.patch.object(changes, "run", slow):
            first = threading.Thread(target=self.press, args=(link, token))
            first.start()
            self.assertTrue(started.wait(20))
            answer = self.press(link, token)
            self.assertEqual((303, "/toolkit/background"), (answer.status, answer.headers["Location"]))
            body = self.get("/toolkit/background")[1]
            self.assertIn("Still working on it", body)
            self.assertNotIn("out of date", body)
            finish.set()
            first.join(20)
        self.assertIn("Done. The phone shows the new setting.", self.get("/toolkit/background")[1])
        self.assertEqual(1, len(self.made()))
        self.assertEqual(set(), mac_dashboard.WORKING)

    def test_a_second_tap_just_after_the_first_finished_leaves_the_real_result_on_the_page(self):
        link = f"/toolkit/background/{CHAT}"
        token = self.token(self.get(link)[1])
        self.press(link, token)
        answer = self.press(link, token)
        self.assertEqual((303, "/toolkit/background"), (answer.status, answer.headers["Location"]))
        body = self.get("/toolkit/background")[1]
        self.assertIn("Done. The phone shows the new setting.", body)
        self.assertNotIn("out of date", body)
        self.assertEqual(1, len(self.made()))

    def test_a_press_that_breaks_is_not_left_marked_as_working(self):
        dashboard = sys.modules["mac_dashboard"]
        link = f"/toolkit/background/{CHAT}"
        self.get(link)
        with dashboard.FORMS:
            dashboard.TOKENS["broken"] = (link, mock.Mock(side_effect=RuntimeError))
        with mock.patch.object(dashboard.sys, "stderr", io.StringIO()), self.assertRaises(OSError):
            self.press(link, "broken")
        self.assertEqual(set(), dashboard.WORKING)
        self.assertNotIn("Still working", self.get("/toolkit/background")[1])

    def test_a_photo_copy_that_starts_in_between_is_still_named_as_the_reason(self):
        dashboard = sys.modules["mac_dashboard"]
        busy = history.Later("Another chat is using the phone. The backup will wait.")
        with mock.patch.object(dashboard, "photo_copy_running", side_effect=[False, True, False, True]), \
                mock.patch.object(changes, "_run", side_effect=busy), mock.patch.object(history, "backup", side_effect=busy):
            self.assertIn("photo copy is using the phone, so nothing was changed", dashboard.change_press(None))
            self.assertIn("photo copy is using the phone, so no backup was made", dashboard.history_press())
        with mock.patch.object(changes, "_run", side_effect=busy):
            self.assertIn("A backup or another chat is using the phone, so nothing was changed.", dashboard.change_press(None))

    def test_a_running_photo_copy_is_named_as_the_reason(self):
        dashboard = sys.modules["mac_dashboard"]
        change = changes.stop(CHAT)
        with mock.patch.object(dashboard.photos, "current", mock.Mock(running=True)):
            self.assertIn("photo copy is using the phone, so nothing was changed", dashboard.change_press(change))
            self.assertIn("photo copy is using the phone, so no backup was made", dashboard.history_press())
        self.assertEqual(({}, []), (self.state(), self.made()))

    def test_speed_through_the_pages(self):
        body = self.get("/toolkit/speed")[1]
        self.assertEqual(["off", "fast", "normal"], re.findall(r"href='/toolkit/speed/(\w+)'", body))
        body = self.get("/toolkit/speed/off")[1]
        self.assertIn("look frozen", body)
        self.assertEqual({}, self.state())
        self.press("/toolkit/speed/off", self.token(body))
        self.assertEqual({"0"}, set(self.state().values()))
        self.assertIn("undo-1", self.get("/toolkit/speed")[1])

    def test_a_button_only_does_what_its_own_page_showed(self):
        token = self.token(self.get(f"/toolkit/background/{CHAT}")[1])
        for path in (f"/toolkit/background/{GAME}", "/toolkit/speed/off", "/toolkit/history", "//evil.example/x"):
            with self.subTest(path):
                self.assertEqual(404, self.press(path, token).status)
        for path in ("//evil.example/x", "/toolkit/health", "/"):
            with self.subTest(path):
                self.assertEqual(404, self.press(path, "guess").status)
        self.assertEqual(({}, []), (self.state(), self.made()))
        self.assertEqual(303, self.press(f"/toolkit/background/{CHAT}", token).status)
        self.assertEqual({CHAT: "ignore"}, self.state())

    def test_names_that_are_not_offered_get_no_button(self):
        for path in ("com.samsung.example", phone.PKG, "com.example.nothere", "undo-7"):
            with self.subTest(path):
                self.assertNotIn("<form", self.get(f"/toolkit/background/{path}")[1])
        for path in ("background/a%20b", "background/a/b", "background/undo-1x", "speed/slow", "speed/", "background/"):
            with self.subTest(path):
                self.assertEqual(404, self.get(f"/toolkit/{path}")[0].status)

    def test_an_undo_is_only_offered_on_its_own_tool(self):
        changes.run(changes.stop(CHAT))
        self.assertIn("<form", self.get("/toolkit/background/undo-1")[1])
        body = self.get("/toolkit/speed/undo-1")[1]
        self.assertIn("no longer in the undo list", body)
        self.assertNotIn("<form", body)

    def test_a_removed_app_can_be_taken_off_the_list(self):
        changes.run(changes.stop(CHAT))
        self.install({GAME: 10202})
        body = self.get("/toolkit/background/undo-1")[1]
        self.assertIn("Take it off the undo list?", body)
        self.assertNotIn("stays in the undo list", body)
        self.press("/toolkit/background/undo-1", self.token(body))
        self.assertIn("only taken off the undo list", self.get("/toolkit/background")[1])

    def test_an_unfinished_change_is_marked(self):
        os.makedirs(self.support)
        self.phone.write("support/changes.json", json.dumps([
            {"id": 3, "kind": "background", "state": "started", "time": "2026-12-20 10:00:00", "before": {CHAT: "allow"}}]))
        self.assertIn("not known if it worked", html.unescape(self.get("/toolkit/background")[1]))
        self.assertNotIn("undo-", self.get("/toolkit/speed")[1])

    def test_a_problem_is_told_in_plain_words(self):
        for output, says in (("", "did not allow or could not finish"),
                             ("AppOps Service state:\n  Uid 1000:\n      SOMETHING new\n", "form this tool doesn")):
            self.phone.write("odd", output)
            self.phone.write("bin/dumpsys", f"#!/bin/sh\ncat '{self.phone.folder}/odd'\n", 0o755)
            with self.subTest(output):
                self.assertIn(says, self.get("/toolkit/background")[1])
        body = self.get("/toolkit/speed/off")[1]
        with mock.patch.object(changes, "run", side_effect=OSError(5, "x", "/Users/name/secret")):
            self.press("/toolkit/speed/off", self.token(body))
        body = self.get("/toolkit/speed")[1]
        self.assertIn("did not finish (OSError)", body)
        self.assertNotIn("secret", body)


# The shared tests in the borrowed classes already run in their own files.
def load_tests(loader, tests, pattern):
    suite = unittest.TestSuite()
    for case in (Background, Speed, Pages):
        suite.addTests(case(name) for name in loader.getTestCaseNames(case) if name in vars(case))
    return suite


if __name__ == "__main__":
    unittest.main()
