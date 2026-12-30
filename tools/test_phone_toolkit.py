"""Phone Toolkit tests. No phone needed: a made-up phone answers in place of adb. All apps, dates and numbers
here are invented.   python3 -m unittest tools/test_phone_toolkit.py"""
import contextlib
import datetime
import http.client
import os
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
from phone_toolkit import look, names, phone, readers  # noqa: E402

# Never the real phone, even for work that outlives its test.
phone.ADB = "/nowhere/adb"

TODAY = datetime.date(2026, 12, 20)

# What the made-up phone answers, by the program that would print it.
DUMPS = {
    "dumpsys battery": """Current Battery Service state:
  level: 81
  temperature: 251
  mSavedBatteryAsoc: [97]
  battery FirstUseDate: [20250110]
""",
    "dumpsys batterystats --usage": """    Estimated power use (mAh):
      Capacity: 4000, Rated: 3900, Typical: 4000, Computed drain: 200, actual drain: 205
    Global
      screen: 90.0 apps: 90.0
      ambient_display: 20.5 apps: 0
      video: 0.00231 apps: 0.00231 duration: 354ms
      (on battery, screen on)
        screen: 77.7 apps: 77.7
    UID u0a201: 60.0 fg: 40.0 (1m 2s 3ms) bg: 20.0
      screen=30.0 cpu=30.0
    UID 1000: 30.0 bg: 30.0
    UID u150a201: 55.5 bg: 55.5
    UID 15010201: 55.5 bg: 55.5
    UID u150ai1: 55.5 bg: 55.5
    UID u0a202: 2.0e-03 bg: 2.0e-03
    UID u0ai7: 1.5
    UID u0a900: 0.5
""",
    "dumpsys batterystats --charged": """Statistics since last charge:
  Time on battery: 9h 0m 0s 0ms (90.0%) realtime
  Screen off discharge: 10 mAh
  Estimated power use (mAh):
    UID u150a201: 55.5
  u150a201:
    Wake lock com.example.secret realtime
""",
    "dumpsys batterystats -c --charged": """9,0,i,vers,36,1,x,y
9,h,0,+r,wr=1
9,0,i,uid,15010201,com.example.secret
9,0,l,bt,0,36000000,1,36000000,1,0,0,0,4000,4000,4000,0
9,10201,l,awl,120000,60000
9,10202,l,awl,0,0
9,15010201,l,awl,990000,990000
""",
    "dumpsys alarm": """Current Alarm Manager state:
  Runtime uptime (elapsed): +10h0m0s0ms
  Pending: u150a201:com.example.secret
  Alarm Stats:
  u0a201:com.example.chat +1s2ms running, 50 wakeups:
    +1s2ms 50 wakes 50 alarms, last -1m2s:
  *ACTIVE* 1000:android +5ms running, 10 wakeups:
  *ACTIVE* u150s1000:com.example.secret +5ms running, 900 wakeups:
    *ACTIVE* +5ms 900 wakes 900 alarms, last -1m2s:
      *walarm*:com.example.secret/.Wake
  u150a201:com.example.secret +5ms running, 900 wakeups:
  15010201:com.example.secret +5ms running, 900 wakeups:
  u0a202:com.example.game +5ms running, 0 wakeups:
""",
    "dumpsys deviceidle": """  Settings:
    idle_to=+1h0m0s0ms
  Idling history:
         normal: -8h0m0s0ms
     light-idle: -7h0m0s0ms
    light-maint: -5h0m0s0ms
      deep-idle: -4h30m0s0ms
         normal: -1h0m0s0ms (screen)
     light-idle: 0
  Whitelist system apps:
    com.example.chat
""",
    "dumpsys thermalservice": """IsStatusOverride: false
Thermal Status: 1
Cached temperatures:
	Temperature{mValue=99.0, mType=2, mName=BAT, mStatus=0}
Current temperatures from HAL:
	Temperature{mValue=30.0, mType=2, mName=BAT, mStatus=0}
	Temperature{mValue=40.0, mType=0, mName=AP, mStatus=0}
	Temperature{mValue=0.0, mType=4, mName=USB, mStatus=0}
Current cooling devices from HAL:
Temperature limits:
	Temperature{mValue=85.0, mType=0, mName=AP, mStatus=0}
""",
    "cmd package query-receivers --user 0 --brief -a android.intent.action.BOOT_COMPLETED": """3 receivers found:
  priority=0 preferredOrder=0 match=0x108000
    com.example.chat/.Boot
  priority=0
    com.example.chat/com.example.chat.Other$Boot
    com.example.system/.Boot
""",
    "pm list packages --user 0 -3 -U": "package:com.example.chat uid:10201\npackage:com.example.game uid:10202\n",
    "pm list packages --user 0 -U": "package:com.example.chat uid:10201\npackage:com.example.game uid:10202\n"
                                    "package:com.example.system uid:1000\npackage:android uid:1000\n",
    "getprop ro.build.version.security_patch": "2026-12-05\n",
    "settings --user 0 get secure enabled_accessibility_services": "null\n",
    "settings --user 0 get secure enabled_notification_listeners":
        "com.example.chat/com.example.chat.Listen:com.example.system/.Listen\n",
}


def app_ops(name, chat="foreground", game="ignore", own="allow"):
    return f"""AppOps Service state:
  Settings:
    top_state_settle_time=+5s0ms

  Profile owners:
    User #150: u150a140

  Uid u0a201:
    state=cch
      {name}: mode={chat}
    Package com.example.chat:
      {name} ({own}):
        null=[
          Access: [top-s] 2026-12-19 21:05:12.592 (-7h29m) duration=+1s
          Access: [bg-s] 2025-03-01 00:07:00.000 (-9d) duration=+1s
          Reject: [cch-s] 2026-12-20 01:00:00.000 (-1h)
        ]
  Uid u150a201:
      {name}: mode=allow
    Package com.example.secret:
      {name} (allow):
        null=[
          Access: [bg-s] 2026-12-20 02:00:00.000 (-1h) duration=+1s
        ]
  Uid 15010201:
      {name}: mode=allow
    Package com.example.secret:
      {name} (allow):
        null=[
          Access: [bg-s] 2026-12-20 02:00:00.000 (-1h) duration=+1s
        ]
  Uid u0a202:
      {name}: mode={game}
    Package com.example.game:
      {name} (allow):
"""


for _name in phone.PERMISSIONS:
    DUMPS[f"dumpsys appops --op {_name}"] = app_ops(_name)

DUMPS[f"dumpsys appops --op {phone.BACKGROUND}"] = app_ops(phone.BACKGROUND)
for _name in phone.ANIMATIONS:
    DUMPS[f"settings --user 0 get global {_name}"] = "1.0\n"

# Runs a command only when it is exactly one the toolkit is meant to send, with the made-up Android programs
# first on the path. That way the filters that belong on the phone are tested too, and nothing else can run.
FAKE_ADB = r"""#!/bin/sh
echo "$*" >> "$FAKE/log"
if [ "$1" = version ]; then echo "Android Debug Bridge version 1.0.41"; exit 0; fi
if [ "$1" = devices ]; then printf 'List of devices attached\n'; cat "$FAKE/devices"; exit 0; fi
if [ "$1 $2" = "mdns services" ]; then printf 'List of discovered mdns services\n'; cat "$FAKE/seen"; exit 0; fi
if [ "$1" = connect ]; then
  [ ! -e "$FAKE/$2.alias" ] || set -- connect "$(cat "$FAKE/$2.alias")"
  if grep -q "^$2	" "$FAKE/devices"; then echo "already connected to $2"; exit 0; fi
  [ -e "$FAKE/$2.hw" ] || { echo "failed to connect to $2"; exit 0; }
  printf '%s\tdevice\n' "$2" >> "$FAKE/devices"; echo "connected to $2"; exit 0
fi
if [ "$1" = disconnect ]; then
  grep -v "^$2	" "$FAKE/devices" > "$FAKE/left"; mv "$FAKE/left" "$FAKE/devices"; exit 0
fi
[ "$1" = -s ] && [ "$3" = shell ] && [ $# = 4 ] || exit 9
grep -qxF -- "$4" "$FAKE/allowed" || exit 9
export SERIAL="$2"
PATH="$FAKE/bin:$PATH" bash -c "$4"
"""
FAKE_ANDROID = r"""#!/bin/sh
name=$(basename "$0")
case "$name $*" in
  "getprop ro.serialno") cat "$FAKE/$SERIAL.hw"; exit;;
  "getprop ro.boot.qemu") cat "$FAKE/$SERIAL.qemu"; exit;;
  "getprop ro.build.characteristics") cat "$FAKE/$SERIAL.kind"; exit;;
  "run-as com.batterylab.personal ls databases/battery_lab.db") [ -e "$FAKE/$SERIAL.history" ]; exit;;
esac
file="$FAKE/dumps/$(printf '%s' "$name $*" | tr -c 'A-Za-z0-9' _)"
[ -e "$file" ] || { echo "Can't find service: $1"; exit 1; }
cat "$file"
[ ! -e "$file.complains" ] || cat "$file.complains" >&2
[ ! -e "$file.fails" ]
"""


STARTS = next(command for command in DUMPS if command.startswith("cmd package query-receivers"))


class FakePhone:
    def __init__(self, folder):
        self.folder = folder
        for sub in ("bin", "dumps"):
            os.mkdir(os.path.join(folder, sub))
        self.write("log", "")
        self.write("devices", "")
        self.write("seen", "")
        self.write("allowed", "\n".join([phone.IDENTIFY, *phone.READS.values()]) + "\n")
        self.adb = self.write("adb", FAKE_ADB, 0o755)
        for program in ("dumpsys", "getprop", "cmd", "pm", "settings", "run-as"):
            self.write(f"bin/{program}", FAKE_ANDROID, 0o755)
        for command, output in DUMPS.items():
            self.answer(command, output)

    def write(self, name, text, mode=0o600):
        path = os.path.join(self.folder, name)
        with open(path, "w") as f:
            f.write(text)
        os.chmod(path, mode)
        return path

    def answer(self, command, output, fails=False, complaint=""):
        name = "dumps/" + re.sub(r"[^A-Za-z0-9]", "_", command)
        self.write(name, output)
        self.write(name + ".complains", complaint)
        if fails:
            self.write(name + ".fails", "")

    def connect(self, serial, hardware="H1", kind="phone", history=True, state="device", qemu=""):
        with open(os.path.join(self.folder, "devices"), "a") as f:
            f.write(f"{serial}\t{state}\n")
        self.write(f"{serial}.hw", hardware + "\n")
        self.write(f"{serial}.kind", kind + "\n")
        self.write(f"{serial}.qemu", qemu + "\n")
        if history:
            self.write(f"{serial}.history", "")

    def log(self):
        with open(os.path.join(self.folder, "log")) as f:
            return f.read()


class ToolkitTest(unittest.TestCase):
    def setUp(self):
        self.stack = contextlib.ExitStack()
        self.addCleanup(self.stack.close)
        folder = self.stack.enter_context(tempfile.TemporaryDirectory())
        self.phone = FakePhone(folder)
        self.stack.enter_context(mock.patch.object(phone, "ADB", self.phone.adb))
        self.stack.enter_context(mock.patch.object(phone, "KNOWN", os.path.join(folder, "known", "phone-id")))
        self.stack.enter_context(mock.patch.object(phone, "PORT", self.server(b"OKAY00040029")))
        self.stack.enter_context(mock.patch.dict(os.environ, {"FAKE": folder}))

    def server(self, reply):
        """A made-up adb server that gives this answer to every question. Returns its port."""
        listener = socket.create_server(("127.0.0.1", 0))
        self.addCleanup(listener.close)

        def serve():
            with contextlib.suppress(OSError):
                while True:
                    link, _ = listener.accept()
                    with link:
                        link.recv(100)
                        link.sendall(reply)
        threading.Thread(target=serve, daemon=True).start()
        return listener.getsockname()[1]

    def show(self, tool):
        """The page as plain text, cells separated by ' | '."""
        page = re.sub(r"</t[hd]>", " | ", look.run(tool, TODAY))
        return re.sub(r"\s+", " ", re.sub(r"<[^>]+>", " ", page))

    def assertShows(self, tool, *texts):
        page = self.show(tool)
        for text in texts:
            self.assertIn(text, page)
        return page


class Finding(ToolkitTest):
    def test_the_phone_is_picked_not_the_watch_or_an_emulator(self):
        self.phone.connect("watch:1", "W", kind="nosdcard,watch")
        self.phone.connect("emulator-1", "E", qemu="1")
        self.phone.connect("emulator-2", "E2", qemu="1\r")  # Some connections end lines the Windows way.
        self.phone.connect("other:1", "O", history=False)
        self.phone.connect("phone:1", "P")
        self.assertEqual("phone:1", phone.find())

    def test_same_phone_on_cable_and_wifi_counts_once_but_two_phones_stop_it(self):
        self.phone.connect("usb1", "P")
        self.phone.connect("wifi:1", "P")
        self.assertEqual("usb1", phone.find())
        self.phone.connect("wifi:2", "Q")
        with self.assertRaisesRegex(phone.PhoneError, "More than one"):
            phone.find()

    def test_a_listed_device_that_never_answers_does_not_hide_the_phone(self):
        real = subprocess.run

        def run(command, **more):
            if "watch:1" in command:
                raise subprocess.TimeoutExpired(command, 20)
            return real(command, **more)
        self.phone.connect("watch:1", "W", kind="watch")
        with mock.patch.object(phone.subprocess, "run", run):
            with self.assertRaisesRegex(phone.PhoneError, "too long"):  # Not "Can't reach": it could be the phone.
                phone.find()
            self.phone.connect("phone:1", "P")
            self.assertEqual("phone:1", phone.find())

    WIFI = "._adb-tls-connect._tcp"

    def drop(self, *seen, still=()):
        """The connections are lost, except `still`. These names are on the Wi-Fi."""
        self.phone.write("devices", "".join(f"{serial}\tdevice\n" for serial in still))
        self.phone.write("log", "")
        self.phone.write("seen", "".join(
            (name if "\t" in name else f"{name}\t_adb-tls-connect._tcp") + "\t192.0.2.7:41001\n" for name in seen))

    def tried(self):
        return re.findall("^connect (.*)", self.phone.log(), re.M)

    def stuck(self, *words):
        """These never answer. Each wait costs what it would for real, on a made-up clock."""
        real, clock = subprocess.run, [time.monotonic()]

        def run(command, **more):
            if any(command[1:1 + len(word)] == word for word in words):
                self.phone.write("log", self.phone.log() + " ".join(command[1:4]) + "\n")
                clock[0] += more["timeout"]
                raise subprocess.TimeoutExpired(command, more["timeout"])
            return real(command, **more)
        self.stack.enter_context(mock.patch.object(phone.subprocess, "run", run))
        self.stack.enter_context(mock.patch.object(phone.time, "monotonic", lambda: clock[0]))

    def test_a_phone_that_dropped_off_is_connected_again(self):
        self.phone.connect("192.0.2.7:41001", "PHONE1")
        self.phone.connect("192.0.2.8:41002", "WATCH1", kind="watch")
        self.assertEqual("192.0.2.7:41001", phone.find())
        self.assertEqual([], self.tried())  # Not while it is there.
        self.assertEqual(0o600, os.stat(phone.KNOWN).st_mode & 0o777)
        self.phone.connect("adb-PHONE1-abc123" + self.WIFI, "PHONE1")
        self.drop("adb-WATCH1-abc123", "adb-PHONE12-abc123", "adb-PHONE1-def456\t_adb-tls-pairing._tcp",
                  "adb-PHONE1-abc123")
        self.assertEqual("adb-PHONE1-abc123" + self.WIFI, phone.find())
        self.assertEqual(["adb-PHONE1-abc123" + self.WIFI], self.tried())

    def test_a_name_that_adb_lists_with_a_last_dot_is_found(self):
        name = "adb-PHONE1-abc123" + self.WIFI
        self.phone.connect(name + ".", "PHONE1")
        phone.find()
        self.phone.write(f"{name}.alias", name + ".")
        self.drop("adb-PHONE1-abc123\t_adb-tls-connect._tcp.")
        self.assertEqual(name + ".", phone.find())

    def test_a_stuck_old_connection_is_not_asked_twice_when_the_phone_is_back(self):
        old, new = "adb-PHONE1-old111" + self.WIFI, "adb-PHONE1-new222" + self.WIFI
        self.phone.connect(old, "PHONE1")
        phone.find()
        self.phone.connect(new, "PHONE1")
        self.drop("adb-PHONE1-old111", "adb-PHONE1-new222", still=[old])
        self.stuck(["-s", old])
        with phone.within(30):
            self.assertEqual(new, phone.find())
        self.assertEqual([old, new], self.tried())  # The old one is "already connected": not the end of the search.
        self.assertEqual(1, self.phone.log().count(f"-s {old} shell"))

    def test_a_connect_that_hangs_goes_on_to_the_next_name_and_keeps_the_advice(self):
        old, new = "adb-PHONE1-old111" + self.WIFI, "adb-PHONE1-new222" + self.WIFI
        self.phone.connect(new, "PHONE1")
        phone.find()
        self.drop("adb-PHONE1-old111", "adb-PHONE1-new222")
        self.stuck(["connect", old])
        self.assertEqual(new, phone.find())
        self.drop("adb-PHONE1-old111")
        with self.assertRaisesRegex(phone.PhoneError, "Wireless debugging"):
            phone.find()
        self.assertEqual([old], self.tried())

    def test_a_phone_that_cannot_be_connected_again_says_what_to_do(self):
        name = "adb-PHONE1-abc123"
        self.drop(name)
        with self.assertRaisesRegex(phone.PhoneError, "Wireless debugging"):  # Never seen before.
            phone.find()
        self.assertEqual([], self.tried())
        self.phone.connect("192.0.2.7:41001", "PHONE1")
        phone.find()
        for seen in ((), (name,)):  # Away, then there but refusing.
            self.drop(*seen)
            with self.subTest(seen), self.assertRaisesRegex(phone.PhoneError, "Wireless debugging"):
                phone.find()
            self.assertEqual([one + self.WIFI for one in seen], self.tried())

    def test_a_device_that_only_has_the_phones_name_is_let_go(self):
        self.phone.connect("192.0.2.7:41001", "PHONE1")
        phone.find()
        self.phone.connect("adb-PHONE1-abc123" + self.WIFI, "OTHER", history=False)
        self.drop("adb-PHONE1-abc123")
        with self.assertRaisesRegex(phone.PhoneError, "Wireless debugging"):
            phone.find()
        self.assertIn("disconnect adb-PHONE1-abc123" + self.WIFI, self.phone.log())

    def test_a_phone_that_does_not_give_its_serial_is_not_remembered(self):
        self.phone.connect("192.0.2.7:41001", "PHONE1")
        phone.find()
        self.drop()
        self.phone.connect("192.0.2.7:41001", "")
        self.assertEqual("192.0.2.7:41001", phone.find())
        self.assertEqual("PHONE1", phone._remembered())

    def test_no_phone_and_untrusted_mac_say_what_to_do(self):
        with self.assertRaisesRegex(phone.PhoneError, "Wireless debugging"):
            phone.find()
        self.phone.connect("phone:1", state="unauthorized")
        with self.assertRaisesRegex(phone.PhoneError, "allow debugging"):
            phone.find()

    def test_the_adb_server_named_in_the_setting_is_used(self):
        for setting, port in {None: 5037, "": 5037, "tcp:127.0.0.1:5040": 5040, "tcp:localhost:5040": 5040,
                              "tcp:5041": 5041, "tcp:192.0.2.7:5037": None, "tcp:127.0.0.1:0": None,
                              "tcp:127.0.0.1:70000": None, "localfilesystem:/x": None}.items():
            with self.subTest(setting):
                self.assertEqual(port, phone._port(setting))
        # Read when a program starts, and handed on to adb.
        show = self.phone.write("show.sh", '#!/bin/sh\necho "$ADB_SERVER_SOCKET"\n', 0o755)
        code = "from phone_toolkit import phone; print(phone.PORT, phone.shell('x', 'y').stdout.decode())"
        said = subprocess.run([sys.executable, "-c", code], capture_output=True, text=True,
                              cwd=os.path.dirname(os.path.abspath(__file__)),
                              env={**os.environ, "ADB": show, "ADB_SERVER_SOCKET": "tcp:localhost:5040"}).stdout
        self.assertEqual("5040 tcp:127.0.0.1:5040", said.strip())

    def test_a_setting_that_is_not_on_this_mac_stops_before_adb_runs(self):
        self.phone.connect("phone:1")
        with mock.patch.object(phone, "PORT", None), self.assertRaisesRegex(phone.PhoneError, "ADB_SERVER_SOCKET"):
            phone.find()
        self.assertEqual("", self.phone.log())

    def test_a_server_of_another_version_is_left_alone(self):
        self.phone.connect("phone:1")
        for reply in (b"OKAY00040028", b"FAIL0000", b""):
            with self.subTest(reply), mock.patch.object(phone, "PORT", self.server(reply)):
                with self.assertRaisesRegex(phone.PhoneError, "adb helper"):
                    phone.find()
        self.assertNotRegex(self.phone.log(), "devices|shell")


class Reading(ToolkitTest):
    def setUp(self):
        super().setUp()
        self.phone.connect("phone:1")

    def test_health(self):
        self.assertShows("health", "at 97% health", "January 10, 2025 (1 year and 11 months ago)", "81%", "77°F")

    def test_missing_health_is_not_available_not_zero(self):
        self.phone.answer("dumpsys battery", "Current Battery Service state:\n  mSavedBatteryAsoc: [-1]\n")
        self.assertShows("health", "did not give a health figure", "Health | not available", "Charge | not available")

    def test_drain(self):
        page = self.assertShows("drain", "About 200 mAh used over 10 h 0 min", "com.example.chat | 60.0 mAh | 30%",
                                "Android system | 30.0 mAh | 15%", "Always-on display | 20.5 mAh | 10%",
                                "Screen | 90.0 mAh | 45%", "Part of an app, run separately | 1.5 mAh",
                                "An app that was removed | 0.5 mAh")
        self.assertNotIn("short time", page)

    def test_a_line_that_cannot_be_read_stops_the_tool_instead_of_being_left_out(self):
        for tool, command, line, broken in (
                ("drain", "dumpsys batterystats --usage", "UID 1000: 30.0", "UID 1000: 30,0"),
                ("drain", "dumpsys batterystats --usage", "UID 1000: 30.0", "UID 1000: 3-0"),
                ("drain", "dumpsys batterystats --usage", "UID 1000: 30.0", "UID x9: 30.0"),
                ("waking", "dumpsys alarm", "1000:android +5ms", "1000:android"),
                ("sleep", "dumpsys deviceidle", "deep-idle: -4h30m0s0ms", "deep-idle; -4h30m0s0ms"),
                ("sleep", "dumpsys deviceidle", "deep-idle: -4h", "napping: -4h"),
                ("startup", STARTS, "    com.example.system/.Boot", "    com.example.system component=.Boot"),
                ("startup", STARTS, DUMPS[STARTS].partition("\n")[2], ""),
                ("startup", "pm list packages --user 0 -3 -U", "uid:10202", "uid:10202 flags:0x1"),
                ("privacy", "dumpsys appops --op CAMERA", "Uid u0a202", "Uid u0x202")):
            with self.subTest(broken), self.assertRaisesRegex(phone.PhoneError, "doesn't know"):
                self.assertIn(line, DUMPS[command])
                self.phone.answer(command, DUMPS[command].replace(line, broken))
                look.run(tool, TODAY)
            self.phone.answer(command, DUMPS[command])

    def test_waking(self):
        page = self.assertShows("waking", "60 times in the 10 h 0 min", "com.example.chat | 50 | 5.0",
                                "com.example.chat | 2 min")
        self.assertNotIn("com.example.game", page)

    def test_sleep_counts_deep_light_and_awake_apart(self):
        self.assertShows("sleep", "Asleep 5 h 30 min of the last 8 h 0 min (69%)", "Deep sleep | 3 h 30 min",
                         "Light sleep | 2 h 0 min", "Not asleep | 2 h 0 min",
                         "Longest stretch without being woken | 6 h 0 min", "Screen turned on | 1")

    def test_no_sleep_history_yet_is_not_shown_as_no_sleep(self):
        self.phone.answer("dumpsys deviceidle", "  Settings:\n    idle_to=+1h0m0s0ms\n  Whitelist system apps:\n")
        self.assertShows("sleep", "gave no sleep history")
        self.phone.answer("dumpsys deviceidle", "  Settings:\n  Idling history:\n\n")
        with self.assertRaises(phone.PhoneError):
            look.run("sleep", TODAY)

    def test_heat_uses_current_values_and_skips_empty_sensors(self):
        page = self.assertShows("heat", "Slightly warm", "Processor | 104°F", "Battery | 86°F")
        self.assertNotIn("Charging port", page)
        self.assertNotIn("210", page)

    def test_startup(self):
        self.assertShows("startup", "1 app you installed can start", "com.example.chat", "1 more app that came")

    def test_privacy(self):
        page = self.assertShows("privacy", "No app you installed is listed as able to use these at any time.",
                                "com.example.chat | while in use | Dec 19, 9:05 PM | Mar 1, 2025, 12:07 AM")
        self.assertNotIn("com.example.game", page)

    def test_an_app_android_gives_no_setting_for_is_unknown_not_allowed(self):
        self.phone.answer("dumpsys appops --op CAMERA", app_ops("CAMERA").split("  Uid u0a202:")[0])
        self.assertShows("privacy", "1 more app with no use on file", "com.example.game | unknown",
                         "Android gives no answer for 1 app, shown as unknown.")
        self.phone.answer("dumpsys appops --op CAMERA", app_ops("CAMERA"))
        self.assertNotIn("gives no answer", self.show("privacy"))

    def test_approximate_location_alone_still_counts_as_location(self):
        self.phone.answer("dumpsys appops --op FINE_LOCATION", app_ops("FINE_LOCATION", chat="ignore"))
        self.phone.answer("dumpsys appops --op COARSE_LOCATION", app_ops("COARSE_LOCATION", chat="allow"))
        self.assertShows("privacy", "location 1 app.", "com.example.chat | allowed")

    def test_security(self):
        self.assertShows("security", "current enough: December 5, 2026", "No app can. That is the safest",
                         "com.example.system")
        self.phone.answer("getprop ro.build.version.security_patch", "2026-08-01\n")
        self.assertShows("security", "more than three months old")
        self.phone.answer("getprop ro.build.version.security_patch", "\n")
        self.assertShows("security", "did not give its security update date")

    def test_security_answers_in_an_unknown_form_are_errors(self):
        for command in (c for c in DUMPS if c.startswith(("settings --user 0 get secure", "getprop"))):
            for output in ("Something new\n", "com.example.chat\n", "com.example.chat/.A:junk\n"):
                with self.subTest(command=command, output=output), self.assertRaises(phone.PhoneError):
                    self.phone.answer(command, output)
                    look.run("security", TODAY)
            self.phone.answer(command, DUMPS[command])

    def test_other_profiles_are_dropped_on_the_phone(self):
        for name in phone.READS:
            self.assertNotRegex(phone.read("phone:1", name), r"secret|u150|15010201", name)
        for tool in look.TOOLS:
            self.assertNotIn("secret", self.show(tool), tool)

    def test_a_failed_read_never_looks_like_nothing_found(self):
        for name, sent in phone.READS.items():
            sent = sent.replace("$k", next(iter(phone.ANIMATIONS)))
            command = next(c for c in sorted(DUMPS, key=len, reverse=True) if c in sent)
            self.phone.answer(command, DUMPS[command], fails=True)
            with self.subTest(name), self.assertRaises(phone.PhoneError):
                phone.read("phone:1", name)

    def test_a_read_that_complains_or_says_nothing_is_an_error_even_when_it_ends_well(self):
        for command in ("settings --user 0 get secure enabled_accessibility_services",
                        "settings --user 0 get secure enabled_notification_listeners",
                        "getprop ro.build.version.security_patch"):
            for output, complaint in (("", "Permission Denial: reading\n"), ("null\n", "cmd: Failure\n"), ("", "")):
                with self.subTest(command, output=output, complaint=complaint):
                    self.phone.answer(command, output, complaint=complaint)
                    with self.assertRaisesRegex(phone.PhoneError, "did not allow or could not finish"):
                        look.run("security", TODAY)
            self.phone.answer(command, DUMPS[command])
        self.show("security")

    def test_refused_empty_or_unknown_output_is_an_error_not_a_result(self):
        reads = {"health": ["dumpsys battery"],
                 "drain": ["dumpsys batterystats --usage", "dumpsys batterystats -c --charged",
                           "pm list packages --user 0 -U"],
                 "waking": ["dumpsys alarm"], "sleep": ["dumpsys deviceidle"], "heat": ["dumpsys thermalservice"],
                 "startup": [c for c in DUMPS if "BOOT_COMPLETED" in c], "privacy": ["dumpsys appops --op CAMERA"]}
        for tool, commands in reads.items():
            for command in commands:
                for output in ("", "Something new\n", "Permission Denial: not allowed\n"):
                    self.phone.answer(command, output)
                    with self.subTest(tool=tool, command=command, output=output):
                        with self.assertRaises(phone.PhoneError):
                            look.run(tool, TODAY)
                self.phone.answer(command, DUMPS[command])

    def test_text_from_the_phone_is_escaped(self):
        self.phone.answer("dumpsys deviceidle", "  Idling history:\n     normal: -2h0m0s0ms\n light-idle: -1h0m0s0ms\n"
                          " normal: -5m0s0ms (<script>alert(1)</script>)\n")
        page = look.run("sleep", TODAY)
        self.assertIn("&lt;script&gt;", page)
        self.assertNotIn("<script", page)

    @staticmethod
    def only_reads(command):
        """True for a whole command that is one known report, alone or through one awk filter that only prints."""
        dump = (r"dumpsys (battery|batterystats --usage|batterystats( -c)? --charged|alarm|deviceidle|thermalservice|"
                r"appops --op [A-Z_]+)")
        plain = (r"pm list packages --user 0( -3)? -U|getprop [a-z_.]+|settings --user 0 get secure \w+|"
                 r"cmd package query-receivers --user 0 --brief -a [A-Za-z_.]+")
        loop = r"for k in( [a-z_]+)+; do settings --user 0 get global \$k \|\| exit 1; done"
        match = re.fullmatch(rf"{dump}|{plain}|{loop}|set -o pipefail; {dump} \| awk (-F, )?'(?P<filter>[^']*)'", command)
        return bool(match) and not re.search(r"system|getline|close|>|(?<!\|)\|(?!\|)", match["filter"] or "")

    def test_only_the_fixed_reads_are_sent_and_none_can_change_the_phone(self):
        for tool in look.TOOLS:
            look.run(tool, TODAY)
        sent = {line.split(" shell ", 1)[1] for line in self.phone.log().splitlines() if " shell " in line}
        # These belong to other pages, with their own tests in test_phone_history.py and test_phone_changes.py.
        others = {phone.READS[name] for name in ("since_full", "ops_" + phone.BACKGROUND, "animations")}
        self.assertEqual({phone.IDENTIFY, *phone.READS.values()} - others, sent)
        for command in phone.READS.values():
            self.assertTrue(self.only_reads(command), command)
        for command in ("dumpsys battery; reboot", "dumpsys battery && reboot", "dumpsys battery reset",
                        "dumpsys batterystats --reset", "dumpsys batterystats --checkin", "dumpsys deviceidle force-idle",
                        "dumpsys battery $(reboot)", "dumpsys battery `reboot`", "dumpsys battery > /sdcard/x",
                        "pm list packages --user 0 -U\nreboot", "settings --user 0 put secure a b", "pm clear a",
                        "set -o pipefail; dumpsys alarm | awk '{system(\"reboot\")}'",
                        "set -o pipefail; dumpsys alarm | awk '{print | \"sh\"}'",
                        "set -o pipefail; dumpsys alarm | awk '{print > \"/sdcard/x\"}'",
                        "set -o pipefail; dumpsys alarm | awk '{print}' | sh",
                        "set -o pipefail; dumpsys alarm | awk '{print}'; reboot"):
            self.assertFalse(self.only_reads(command), command)
        with self.assertRaises(KeyError):
            phone.read("phone:1", "dumpsys battery")


class Rules(unittest.TestCase):
    """Android's own rule for a permission: the uid setting decides unless it is the default."""

    def rule(self, **modes):
        return readers.app_op(app_ops("CAMERA", **modes), {"com.example.chat": 10201})["com.example.chat"][0]

    def test_rules(self):
        self.assertEqual("while in use", self.rule(chat="foreground", own="ignore"))
        self.assertEqual("no", self.rule(chat="ignore", own="allow"))
        self.assertEqual("no", self.rule(chat="allow", own="ignore"))
        self.assertEqual("allowed", self.rule(chat="allow", own="allow"))
        self.assertEqual("unknown", self.rule(chat="somethingnew"))

    def test_durations(self):
        self.assertEqual(93_784_005, readers.duration_ms("-1d2h3m4s5ms"))
        for text in ("", "5", "3x", "1h junk"):
            with self.subTest(text), self.assertRaises(readers.Unreadable):
                readers.duration_ms(text)

    def test_names(self):
        self.assertEqual(("Gmail", "com.google.android.gm"), names.app("com.google.android.gm"))
        self.assertEqual(("com.example.a, com.example.bb", ""),
                         names.owner(10300, {10300: ["com.example.bb", "com.example.a"]}))
        self.assertEqual(("Gmail, com.example.a, com.example.bb and 1 more", "com.google.android.gm"),
                         names.owner(10300, {10300: ["com.example.bb", "com.example.a", "com.google.android.gm",
                                                     "com.example.ccc"]}))
        self.assertEqual("An app that was removed", names.owner(10999, {})[0])
        for uid in (20201, 90007, 99001):
            self.assertEqual("Part of an app, run separately", names.owner(uid, {})[0])

    def test_uid_forms_are_androids_own(self):
        for text, uid in (("1000", 1000), ("u0a367", 10367), ("u0ai7", 90007), ("u0i3", 99003), ("u150s1000", 15001000)):
            self.assertEqual(uid, readers.uid_number(text))


class Page(ToolkitTest):
    def setUp(self):
        super().setUp()
        with mock.patch.object(sys, "argv", ["mac_dashboard.py"]):
            import mac_dashboard
        self.web = mac_dashboard.http.server.HTTPServer(("127.0.0.1", 0), mac_dashboard.Handler)
        self.addCleanup(self.web.server_close)
        self.addCleanup(self.web.shutdown)
        threading.Thread(target=self.web.serve_forever, kwargs={"poll_interval": 0.01}, daemon=True).start()
        self.port = self.web.server_address[1]
        self.stack.enter_context(mock.patch.object(mac_dashboard, "ALLOWED_HOSTS", {f"127.0.0.1:{self.port}"}))

    def get(self, path, method="GET", body=None, **headers):
        connection = http.client.HTTPConnection("127.0.0.1", self.port, timeout=30)
        self.addCleanup(connection.close)
        connection.request(method, path, body, headers={k.replace("_", "-"): v for k, v in headers.items()})
        response = connection.getresponse()
        return response, response.read().decode()

    def test_menu_reads_nothing_and_every_button_works(self):
        self.phone.connect("phone:1")
        response, body = self.get("/toolkit")
        self.assertEqual(200, response.status)
        self.assertIn("default-src 'none'", response.headers["Content-Security-Policy"])
        self.assertRegex(body, r"[0-9a-f]{8} · \d{6} \d{4}")
        self.assertEqual("", self.phone.log())
        links = [f"/toolkit/{tool}" for tool in look.TOOLS]
        self.assertEqual([*links, "/toolkit/background", "/toolkit/speed", "/toolkit/history",
                          "/toolkit/photos"], re.findall(r"href='(/toolkit/\w+)'", body))
        for link in links:
            response, body = self.get(link)
            self.assertEqual(200, response.status)
            self.assertIn("class=summary", body)
            self.assertNotIn("Something went wrong", body)

    def test_errors_never_show_the_phones_address(self):
        self.phone.connect("192.0.2.7:5555")
        self.phone.answer("dumpsys battery", "Error: 192.0.2.7:5555 refused\n")
        _, body = self.get("/toolkit/health")
        self.assertIn("did not allow", body)
        self.assertNotIn("192.0.2.7", body)

    def test_other_sites_and_unknown_pages_are_refused_without_a_read(self):
        self.phone.connect("phone:1")
        self.assertEqual(403, self.get("/toolkit/health", Sec_Fetch_Site="cross-site")[0].status)
        self.assertEqual(403, self.get("/toolkit/health", Host="evil.example")[0].status)
        self.assertEqual(404, self.get("/toolkit/nope")[0].status)
        self.assertEqual(403, self.get("/toolkit/health", method="POST")[0].status)
        self.assertEqual("", self.phone.log())


if __name__ == "__main__":
    unittest.main()
