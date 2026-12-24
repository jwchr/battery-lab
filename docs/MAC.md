# Working with the phone and watch from the Mac

- **adb:** the phone is held by the Android SDK's adb server on **port 5040**, not the Homebrew adb on 5037:

  ```bash
  ADB_SERVER_SOCKET=tcp:127.0.0.1:5040 /opt/homebrew/share/android-commandlinetools/platform-tools/adb devices
  ```

- **Watch:** pair over Wireless debugging from **Terminal.app** with a separate helper (`adb -P 5041 pair <ip>:<pairing pop-up port>`, then `connect` to the main screen's port). A Claude-launched adb helper is blocked from the local network by macOS.
- **Before any `adb shell input`:** Battery Lab must be the resumed activity and the screen awake.
- **Timing logs:** `ADB_SERVER_SOCKET=tcp:127.0.0.1:5040 /opt/homebrew/share/android-commandlinetools/platform-tools/adb logcat -s BatteryLabStats BatteryLabMain`.
- **Soak readout:** `ADB=/opt/homebrew/share/android-commandlinetools/platform-tools/adb ADB_SERVER_SOCKET=tcp:127.0.0.1:5040 tools/soak_report.sh`. It prints timestamps, percent changes and counts, but its last section (fuel gauge) prints the phone's current level, voltage and temperature: remove that section before sharing the output in a commit, issue or PR.
- **Mac build and tests** (the quiet check; Gradle 9.9.4 is unpacked under `~/.gradle/dists-manual`, since the project has no wrapper):

  ```bash
  JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home ANDROID_HOME=/opt/homebrew/share/android-commandlinetools GRADLE=$HOME/.gradle/dists-manual/gradle-9.9.4/bin/gradle tools/quiet-check.sh
  ```
- **Database and restore tests** (real Android SQLite, on an emulator only, never the phone: the task installs and then removes a debug build). With an emulator running, name it so a phone on wireless adb is never picked:

  ```bash
  ANDROID_SERIAL=emulator-5584 JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home ANDROID_HOME=/opt/homebrew/share/android-commandlinetools $HOME/.gradle/dists-manual/gradle-9.9.4/bin/gradle -q :app:connectedDebugAndroidTest
  ```

  It fails when a test fails, and `app/build/outputs/androidTest-results/connected/debug/` holds the count. A count of 0 means the tests did not run. The quiet check does not run these; on GitHub the `device-tests` check does, for non-draft PRs that touch `app/`, the root Gradle files or the workflow itself.
- **Mac tool tests:** `python3 -m unittest tools/test_mac_tool_regressions.py` (no phone needed).
