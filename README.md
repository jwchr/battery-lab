# Battery Lab — Samsung phone + Galaxy Watch8 + Galaxy Ring

Experimental, local-first Android battery historian, with phone app, Watch8 companion,
Ring Bluetooth battery probe, discharge estimates, and paired baseline/monitoring tests.

## Status / important limitations

- **In daily use on one set of devices** (Galaxy S26 Ultra, Galaxy Watch8, Galaxy Ring). It is a
  personal project, not a store app; other phones and firmware are untested.
- **Ring and Watch percentages come from Samsung's own Battery widget**, which Battery Lab
  hosts with your approval and reads about every 15 minutes. This uses no Bluetooth and causes
  no extra wearable wakeups. Each device is labeled once in the app. Evidence, limits and
  source priority are in [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md).
- Phone: samples native Android battery charge %, charging status, temperature, voltage, and
  optional **remaining charge** (µAh). Remaining charge is *not* true full battery capacity,
  degradation, or battery health.
- Watch: an optional Wear OS app reports its own battery over Google's Wear Data Layer about
  every **2 hours**, as a cross-check on the widget. Both apps use the same application ID and
  must be signed compatibly.
- Ring over Bluetooth: an optional fallback, **off by default**. It uses Samsung DATA service
  `0x1B1B`, enables notifications, writes only the 3-byte battery sync request `0B 0B 03`, and
  closes the connection within 20 seconds. **No gesture, firmware, health-sensor, or account
  commands are sent.** It runs only when you ask for it (a button, monitoring you turned on, or
  a test you started).
- Background jobs use Android JobScheduler and are **not exact-interval timers**. Checks are
  about every 15 minutes; Android battery optimization may defer them. The app records the
  actual timestamp and does not fabricate missing readings. Set Battery Lab's battery usage to
  Unrestricted for steady checks; the app shows a reminder when it is not.
- No internet permission, telemetry, account, subscription or server of its own. Data stays in
  the app's local SQLite database. Copies leave the phone three ways: Android's own backup
  to your Google account (history only, as a compressed CSV), a Google Drive folder you pick
  through Android's file dialog, and a CSV export you start.

## Getting an APK

The repository includes `.github/workflows/build-apks.yml`. Use the public GitHub
repository `jwchr/battery-lab` and run
**Actions → Build Battery Lab APKs → Run workflow**. Upon successful compilation, download
both artifacts (phone and Wear OS APK). The repository is public, so the build costs nothing.

Alternatively, open this folder as a project in Android Studio with Java 17, Android SDK 37.2,
and Gradle 9.9.4, and build the `app` and `wear` debug variants. This project intentionally
omits a Gradle wrapper binary; CI provisions Gradle 9.9.4 directly. `tools/quiet-check.sh` runs the same build, tests and lint
as CI.

Install the `app` APK on the Samsung phone and the `wear` APK on the paired Galaxy Watch8.
Apps have matching `applicationId` and need matching signing (debug keys from a single
CI runner are used by both APKs). If separate builders sign each APK using
separate debug keystores, cross-device Wear Data Layer discovery may fail; use the same
keystore/signing certificate for both.

On first launch:
1. Tap **Connect Samsung's Battery widget** and approve Android's prompt, then label which
   slot is the Ring and which is the Watch.
2. Set Battery Lab's battery usage to **Unrestricted** (the app links to the setting).
3. The phone starts logging by itself. Open the Wear OS app once if you want the Watch's own
   readings as a cross-check.
4. Optional, under **Show lab tools**: choose the paired Ring for direct Bluetooth reads
   (needs `BLUETOOTH_CONNECT`, "Nearby devices"), or enter a Ring % by hand. Ring monitoring
   over Bluetooth stays **OFF** until you turn it on.

### How the A/B experiment works

- **Baseline A (12h target):** Ring is worn normally; Battery Lab's periodic ring polling
  is OFF. Start and finish readings come from Samsung's widget (or a percentage you enter).
- **Monitoring B (12h target):** Same Ring and typical wear, comparable starting charge,
  ambient temperature, phone proximity, and overnight/activity conditions. Battery Lab's
  ring polling is ON, with *requested* 15-minute interval.
- Start with the same battery percentage if possible, preferably from similar charge
  levels. Charging during either test invalidates a direct comparison.
- Press **Finish active test** after the target duration. The app stores the timestamp,
  percentages, actual elapsed time, and computes percentage points per hour.
- Repeat ABBA or BAAB. Compare mean rates, rather than relying on one pair.
- The observed difference is not proof of causation: radio environment, skin temperature,
  overnight sensing, changing state of charge and scheduler delays can affect drain.

### Predictions

The app estimates percent-per-hour from a recent contiguous noncharging discharge
segment of ≥1 hour and ≥4 percentage points lost, then shows remaining runtime and
full-charge equivalent. It does not estimate physical Ring battery capacity in mAh or
provide a validated state-of-health percentage. Short-window estimates may vary.

### CSV export

One file contains rows tagged `reading` and `experiment`. All timestamps are UTC ISO 8601.
Charging may be empty for manually entered Ring percentages or Ring firmware that does
not expose it. Exported values preserve their data sources and actual timestamps.

### RF Lab

"Open RF Lab" on the main screen opens a separate screen that shows signal strength in dBm
for up to 10 minutes (90 seconds by default). "My links" records the phone's Wi-Fi link
(through the network-state permission the app already has, reading no network name) and the
link signal of the Ring chosen in Battery Lab, read once per second over a connection that
exists only during the session. "My devices" adds a Bluetooth scan: rows for the Ring only,
and for every other device just a count and the strongest signal each second, with no
address or name. "Everything nearby" (Android 12 or later) records every Bluetooth device and
Wi-Fi network in range, including other people's, each with a number; a Wi-Fi scan is
requested at most once every 31 seconds. Names are saved unless "Store names" is switched off
for that session, and exports leave them out unless "Include device names" is ticked. A
device list shows each one's strongest signal; "Pin as my device" gives a Bluetooth device a
short name so My devices sessions keep its rows. Pinning never connects or pairs. A
read-only card lists what this phone's radios support. Sessions are
files under the app's private `files/rf/` folder, which no backup includes, and can be
marked, replayed, exported and imported as a zip through the system file dialogs. A
simulated session shows how it works without a radio. Each session adds two lines to the
diagnostics log (scope and length) and nothing else to the battery database.

RF Lab scanning also needs Nearby devices and Precise location, because Android requires them
for scan results, and the Wi-Fi scan uses the Wi-Fi state permissions (no internet access).
Battery Lab reads no GPS position.

## Design and security

- Java/Kotlin Android API + Android SQLite, no third-party charting stack.
- Play Services Wearable Data Layer is used only for watch-to-phone sync.
- No health sensor data is accessed.
- The Ring's Bluetooth address is saved only on the phone, to reconnect to the Ring you chose.
  Battery history exports name the Ring with one fixed ID (`ring:samsung_widget`), not its address; older
  exports that carried an address are folded into that ID on restore.
- Scanning happens only inside an RF Lab session you start, never in the background. The battery features still use only bonded devices you select.
- On Ring BLE failure, sampling logs the error and does not attempt rapid reconnect loops.

## References

- Independent, reverse-engineered Ring protocol (RFC-SGR-001):
  https://github.com/TheVellichor/SamsungOpenRing/blob/master/docs/RFC-SGR-001-Samsung-Galaxy-Ring-Protocol.md
- Wear OS Data Layer:
  https://developer.android.com/training/wearables/data/overview
- Android battery API:
  https://developer.android.com/reference/android/os/BatteryManager
- Android background scheduling:
  https://developer.android.com/develop/background-work/background-tasks/persistent/getting-started/define-work
