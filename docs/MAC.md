# Working with the phone and watch from the Mac

- **adb:** over Wi-Fi the phone is on the usual adb server, port 5037. If it isn't there, look on 5040 (USB). The Watch is on 5037 too, or on 5041 after the fallback below:

  ```bash
  ADB_SERVER_SOCKET=tcp:127.0.0.1:5037 /opt/homebrew/share/android-commandlinetools/platform-tools/adb devices
  ```

  The commands below say 5037; use the port that lists the device. The Watch and an emulator can be on the same port, so where a command says `<phone>`, put the phone's name from the `devices` list (and never write it in a commit, issue or PR). After a Mac restart no server is running: start one with `/opt/homebrew/share/android-commandlinetools/platform-tools/adb -P 5037 start-server` (`-P 5040` for USB), in the Claude app's Terminal panel or in Terminal.app. If Wi-Fi devices don't show up on a server started from the Claude app, start it from Terminal.app instead.

- **Watch:** with Wireless debugging on, it shows up on 5037 by itself if it was paired before. If it drops, run `/opt/homebrew/share/android-commandlinetools/platform-tools/adb -P 5037 connect <ip>:<main screen's port>` with the address on its Wireless debugging screen. Only if that fails, use a separate helper from **Terminal.app**: `/opt/homebrew/share/android-commandlinetools/platform-tools/adb -P 5041 pair <ip>:<pairing pop-up port>`, then `/opt/homebrew/share/android-commandlinetools/platform-tools/adb -P 5041 connect <ip>:<main screen's port>`. The Watch is then on 5041. macOS can block an adb helper that Claude starts from the local network.
- **Installing an update** (the rule is "Phone and Watch installs" in `CLAUDE.md`): set `ADB_SERVER_SOCKET` to the adb server that lists the device (5037, 5040 or 5041, see the top of this file), name the device with `-s` on every command, and never write its serial or address in a commit, issue or PR.
  1. `git fetch origin`, then check that `git status` is clean and `HEAD` equals both `origin/main` and the merge commit GitHub shows for the PR; build the APKs there with `:app:assembleDebug` and `:wear:assembleDebug`.
  2. Phone: go on only if `dumpsys power` does not say `mWakefulness=Awake`, or Jeff said to go ahead.
  3. Phone: copy `battery_lab.db`, `-wal` and `-shm` into one new folder in `~/Projects/battery-lab-backups`; each file's size matches the phone's.
  4. Check a second copy of that folder, so the backup itself is never opened. All must hold: `PRAGMA integrity_check` says `ok`; `readings` has at least as many rows as the last backup; the newest `time_ms` is from the last few hours; and `SELECT COUNT(*) FROM experiments WHERE end_ms IS NULL AND abandoned_ms IS NULL` is 0 (no test is open). If one fails, do not install.
  5. Phone, right before the install: step 2 still holds, and `sha256sum` of `battery_lab.db` and `-wal` on the phone (through `run-as`) still equals the backup's. A difference means something was written during or after the copy (a reading, a checkpoint or a new test), so start again at step 3.
  6. `adb -s <device> install -r <apk>`, nothing stronger. The Watch needs only steps 1, 6 and 7: it stores only its own job counters, and the history lives on the phone.
  7. Open the app once and check that the version stamp shows the commit from step 1 and there is no crash in `logcat`. Phone: also check that the row count did not drop.
- **Before any `adb shell input`:** Battery Lab must be the resumed activity and the screen awake.
- **Timing logs:** `ANDROID_SERIAL=<phone> ADB_SERVER_SOCKET=tcp:127.0.0.1:5037 /opt/homebrew/share/android-commandlinetools/platform-tools/adb logcat -s BatteryLabStats BatteryLabMain`.
- **Soak readout:** `ANDROID_SERIAL=<phone> ADB=/opt/homebrew/share/android-commandlinetools/platform-tools/adb ADB_SERVER_SOCKET=tcp:127.0.0.1:5037 tools/soak_report.sh`. It prints timestamps, percent changes and counts, but its last section (fuel gauge) prints the phone's current level, voltage and temperature: remove that section before sharing the output in a commit, issue or PR.
- **Mac build and tests** (the quiet check; Gradle 9.9.4 is unpacked under `~/.gradle/dists-manual`, since the project has no wrapper):

  ```bash
  JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home ANDROID_HOME=/opt/homebrew/share/android-commandlinetools GRADLE=$HOME/.gradle/dists-manual/gradle-9.9.4/bin/gradle tools/quiet-check.sh
  ```
- **Database and restore tests** (real Android SQLite, on an emulator only, never the phone: the task installs and then removes a debug build). With an emulator running, name it so a phone on wireless adb is never picked:

  ```bash
  ANDROID_SERIAL=emulator-5584 JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home ANDROID_HOME=/opt/homebrew/share/android-commandlinetools $HOME/.gradle/dists-manual/gradle-9.9.4/bin/gradle -q :app:connectedDebugAndroidTest
  ```

  It fails when a test fails, and `app/build/outputs/androidTest-results/connected/debug/` holds the count. A count of 0 means the tests did not run. The quiet check does not run these; on GitHub the `device-tests` check does, for non-draft PRs that touch `app/`, the root Gradle files or the workflow itself.
- **Mac tool tests:** `python3 -m unittest tools/test_mac_tool_regressions.py tools/test_phone_toolkit.py tools/test_phone_history.py tools/test_phone_photos.py tools/test_phone_changes.py` (no phone needed; `tools/quiet-check.sh` runs all five).
- **Phone Toolkit:** open `http://127.0.0.1:8765/toolkit` while `tools/mac_dashboard.py` is running. The eight "look" buttons only read. It uses the adb server on 5037, or the one `ADB_SERVER_SOCKET` names when `tools/mac_dashboard.py` is started. Plan and limits: `docs/plans/phone-toolkit.md`.
- **Automatic history backup:** `python3 tools/phone_toolkit/history.py install` turns it on, `remove` turns it off, `run` does one now. It tries every hour and keeps one checked copy a day in `~/Projects/battery-lab-backups`, when the phone is on the home Wi-Fi with Wireless debugging on. It never starts adb, never deletes a backup, and waits while another chat has the phone turn. Results are in `~/Library/Application Support/Battery Lab/backup.log`. It runs a copy of the files, so run `install` again after `history.py` or `phone.py` changes, or to use another adb server (it keeps the one `ADB_SERVER_SOCKET` named at install, else 5037). A folder ending in `-check-me` held fewer readings than the backup before it. Each backup has a `checksums.txt`; one whose files no longer match it is left where it is, no longer counts, and a new one is made. It does not replace the checks right before an install (above).
- **Photo backup:** the Photos page in the toolkit copies `DCIM` and `Pictures` from the phone to `~/Pictures/Phone Photos` when its button is pressed. Every file is checked against the phone's SHA-256, nothing on the Mac is replaced, 10 GB stays free, and videos are only copied when asked, after the photos. It gives the phone turn back between groups of files. Jeff presses this button himself; chats don't open his photos.
- **Changes with an undo:** Stop background apps and Faster animations each show a confirm screen first, save the old values in `~/Library/Application Support/Battery Lab/changes.json`, then change the phone and read it back. Only Jeff presses these; a chat tests them on an emulator, never on his phone.
