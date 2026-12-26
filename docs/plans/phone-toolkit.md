# Plan: Phone Toolkit (12 tools, run from the Mac)

Status: plan for review. Risky (privacy, security, deletion and overwrite of files, changes to a
phone), so it is reviewed before any code. Jeff approved these 12 tools on Dec 26, 2026.

## What it is
A page on the Mac that reads the phone over wireless debugging on the home Wi-Fi. Nothing is
installed on the phone and the Battery Lab app does not change.

| # | Tool | Reads or changes |
|---|---|---|
| 1 | Battery health and age | `dumpsys battery` (Samsung's health figure, first-use date) |
| 2 | Drain by app since last charge | `dumpsys batterystats --usage` (Android's estimate per app), hours from `-c --charged` |
| 3 | What keeps waking the phone | `dumpsys alarm`, wake-lock totals in `dumpsys batterystats -c --charged` |
| 4 | Overnight sleep check | "Idling history" in `dumpsys deviceidle` |
| 5 | Heat | `dumpsys thermalservice` |
| 6 | Apps that start after a restart | `cmd package query-receivers --user 0` for `BOOT_COMPLETED` |
| 7 | Privacy check | `dumpsys appops --op` for `FINE_LOCATION`, `COARSE_LOCATION`, `RECORD_AUDIO`, `CAMERA` |
| 8 | Security check | patch date, accessibility services, notification listeners |
| 9 | Stop an app running in the background | `cmd appops set --user 0 PKG RUN_ANY_IN_BACKGROUND ignore` |
| 10 | Faster animations | the three `settings put global ..._scale` values |
| 11 | Copy photos to the Mac | read the phone's photo folders, write new files on the Mac |
| 12 | Battery Lab history backup | copy the database when the phone is home |

Not included: disabling or removing apps, anything done to Samsung's apps, Shizuku or any other
helper app, `pm grant`, revoking permissions, `batterystats --reset` (it erases Android's data) and
`batterystats --checkin` (it returns an older, finished record when one is waiting, then deletes it).

## Where it lives
- One address for everything: `tools/mac_dashboard.py` gets a "Phone Toolkit" page next to the
  battery page. That older page has its own adb calls, without `-s` or the checks below. They move
  to `phone.py` with tool 12, so there is one way to reach the phone. The code is in
  `tools/phone_toolkit/`: `phone.py` (adb), `readers.py` (1 to 8), `changes.py` (9, 10), `photos.py`
  (11), `history.py` (12). Python standard library only.
- The page has three groups, each on its own screen: Look, Change, Back up. Every reading says in
  plain words what it means, when it was read, and "not available" when the phone gave nothing.
- The server listens on 127.0.0.1 only, as today. Pages load nothing from outside.

## Rules for every phone command
1. Commands are fixed lists in the code, never text from the page. A package name must match the
   Android name pattern and be in the list the phone just returned; remote arguments are quoted.
2. Reads and changes go through two separate functions. The change function accepts only tools 9
   and 10. A test fails if any other command could reach it.
3. The phone is named with `-s` on every command. Emulators and watches are dropped first (by
   `ro.boot.qemu` and `ro.build.characteristics`), then devices without Battery Lab's history. If
   anything but exactly one phone is left, the tool stops and says so. The same phone listed twice
   (cable and Wi-Fi) counts once.
4. Only the main user. Commands that accept `--user 0` use it. `batterystats`, `alarm` and `appops`
   have no user option, so a fixed filter runs on the phone itself, in the same command, and drops
   every record whose uid belongs to another user: a plain number from 100000 up, or any `u` form
   that doesn't start with `u0` (`u150a12`, `u150s1000`, `u150i3`, `u150ai3`), also after the word
   `*ACTIVE*`. The filter lets through only the lines the tool needs, so a line it doesn't know is
   dropped. Lines under a uid heading can name an app without its uid. So for `appops` the whole
   block goes with its heading, and for `alarm` only the headings pass, never the lines under them.
   A test feeds each filter another user's records, those lines included. `pipefail` is set, so a
   failed `dumpsys` is not hidden by the filter. Records of a Secure Folder or work profile never
   reach the Mac. Tried on Jeff's phone on Dec 26, 2026: its own `awk` does this and a failed read
   still shows as failed.
5. Reads happen when a page button is pressed. Nothing polls the phone, so the tool does not add to
   the battery drain it measures. The one timed job is tool 12.
6. Every command has a time limit. A failure is shown as a failure, never as "none found".
7. The tool never stops or restarts an adb server that is already running. It uses the SDK's adb
   (the one in `docs/MAC.md`) and one server port on this Mac (5037, or the one
   `ADB_SERVER_SOCKET` names), both set in one place. An adb of another
   version would replace the running server, so the server's version is read over its port first and
   a different one stops the tool. The timed job also stops when no server is listening, so it never
   starts one by accident.

## Look (1 to 8)
- Results stay in memory for the page. They are not written to disk, logged or put in the history.
- Labels say whose number it is. Health percent is Samsung's figure and its exact meaning is not
  published. Drain by app is Android's estimate. A total is shown so a gap is visible.
- Sleep check: the phone keeps only a limited history, so the page says which hours it covers and
  separates light sleep from deep sleep. Hours outside that are "not known", not "awake". It also
  says that a phone on a charger does not go into deep sleep, so a night on the charger looks awake.
- Apps that start after a restart: the page says it lists apps that ask Android for that signal, and
  that Android can still hold one back or start others in other ways.
- One uid can belong to several apps. The page then names them together, not just the first.
- Privacy: shows whether an app may use location, microphone or camera and when Android last
  recorded it. Android has a setting for the uid and one for the package. Its own rule is applied:
  the uid setting decides when it is not the default, otherwise the package setting does. An unknown
  mode is shown as unknown. "No record" does not mean "never used".
- Security: an app with accessibility or notification access is listed for him to recognize, not
  called bad.

## Change (9 and 10)
- Each change needs a press and then a confirm screen that names the app or setting, the effect,
  the side effect (for example, late messages, or frozen loading circles with animations Off) and
  how to undo it.
- Requests that change something, or start a backup, are POST only. Each confirm screen carries its
  own random token that works once, and the `Host` and `Origin` headers must be this server; a
  missing `Origin` is refused. The answer is a redirect, so reloading the page can't repeat it. A GET
  never changes anything. One change runs at a time, under a lock.
- Order: read the current value, write "about to change" with that value to the undo list on the
  Mac, change it, read it back, then record the result. If the undo list can't be written, nothing
  is changed. If the read-back differs, the page lists each value as changed or not changed, and says
  the change is partial if only some took. Undo then covers the values that did change.
- Undo puts back the recorded value, not an assumed normal value. If the value has changed since,
  the page shows both and asks again.
- Tool 9 offers only apps the phone lists as installed by the user (`pm list packages --user 0 -3`),
  checked again on the Mac side when the change is confirmed. It refuses system apps, Battery Lab,
  and Samsung's apps even when they count as user-installed: names starting with `com.samsung.`,
  `com.sec.`, `com.osp.`, `com.knox.`, `com.wssyncmldm` or `com.ws.`, and any name containing
  `samsung`. It reads both the uid setting and the package setting. An app already stopped by either
  one is shown as such, with no undo entry. The tool writes the package setting, which Android
  ignores when the uid setting is anything but the default. For such an app (uid setting `allow`,
  for example) it writes nothing and says to change it in the phone's Settings. Undo sets the
  recorded mode for this one permission (`default` if that is what it was), never `appops reset`,
  which would wipe the app's other settings.
- Tool 10 offers Off, Fast (0.5) and Normal (1), and shows all three current values first, since a
  phone may already be at the fastest setting. They are changed and undone as one item, but recorded
  one by one. A value that was not set is put back with `settings delete`. Values are compared as
  numbers, since `1` can read back as `1.0`.

## Back up photos (11)
- Copies from the camera and pictures folders into a folder Jeff can see on the Mac, outside the
  repo. The tool refuses a destination inside a git folder or a cloud folder, after resolving links:
  `~/Library/CloudStorage`, `~/Library/Mobile Documents`, Dropbox, OneDrive, Box and Google Drive
  folders, the Photos library, and Desktop and Documents, which iCloud can sync without it showing in
  the path.
- Subfolders are kept as on the phone. Deleted items (`.trashed-*`), unfinished ones (`.pending-*`),
  `.thumbnails` and links are left out. Every other file that isn't a video is copied, whatever its
  type, so no photo format is missed.
- **The phone side is read only.** The code for this tool has no delete, move or write command.
- **Nothing on the Mac is replaced.** Each file is copied to a temporary name in the destination,
  its size and SHA-256 are compared with the phone's, and it is put in place with a hard link,
  which fails if the name exists. The temporary name is then removed. Same name and same content:
  skipped. Same name, different content: kept beside it as `name (2)`, after checking that no
  existing `name (2)`, `name (3)` and so on already holds that content, so a second run adds nothing.
  Some external drives (exFAT) can't make hard links. The tool tests this before it starts and says
  the drive must be formatted for the Mac, instead of falling back to something that could overwrite.
- File names come from the phone, so they are treated as untrusted: read as NUL-separated, passed
  after `--` so a name starting with `-` isn't taken as an option, hashes read without the name, no
  absolute paths, no `..`, and the final path must still be inside the destination. Mac file names
  ignore case, so two names that differ only by case are handled as the same name.
- Before starting it shows the count and size and checks free space, keeping 10 GB free. It checks
  again before each file, counting that file's size, and stops with a clear message, keeping what was
  copied. The copy runs in one background worker, so the page still answers and shows progress. A
  second start while it runs is refused.
- Photos are the default. Videos can be many times larger, so they are counted and shown but left
  out unless he chooses them and they fit. The page never says "all backed up" when videos, failed
  files or unreadable files were left out; it lists how many of each.
- A dropped connection leaves finished files valid; the next run carries on with the rest.

## Back up the history (12)
- A `launchd` job on the Mac runs every hour and makes at most one backup a day. Once today's is
  good it stops before touching adb, so the phone is not woken again. It reads only. It takes the
  phone turn with the Mac chats' existing `phone-turn.sh` (outside this repo, also taken for
  installs) and gives it back; if another chat has the turn, it waits for the next hour.
- Each backup follows the checks already in `docs/MAC.md`: copy `battery_lab.db` and `-wal` (not
  `-shm`, which SQLite rebuilds) into a new folder with a temporary name; hash both on the phone before and after, and
  retry later if they changed. **The Mac copies must have the same size and SHA-256 as the phone's.**
  This matters because SQLite skips a cut-off end of a `-wal` file and still says ok. Any failed adb
  command stops the backup, and a `-wal` that isn't there is told apart from one that couldn't be
  read. Then a second copy is opened so the `-wal` is applied, and must show `integrity_check` = ok,
  the expected tables, and at least as many readings as the last good backup. Only then does the
  folder get its final name. The page shows the time of the newest reading beside the backup's age.
- A smaller row count is kept but marked "check me", never treated as the newest good backup. The job
  keeps at most one of these a day, then waits for tomorrow, so a phone that lost its history can't
  fill the Mac with copies.
- Old backups are never deleted by the tool. The page shows the last good backup, the total size,
  and a warning when the last good one is older than three days.
- The job is one file in `~/Library/LaunchAgents`, with an install and a remove command.

## Privacy
Output holds app names and habits, so none of it goes into git, a PR, a log or a cloud folder. The
undo list, the timed job's log and the backups are readable only by the Mac user (0700 folders, 0600
files), outside git and cloud folders: the undo list and log in `~/Library/Application
Support/Battery Lab/`. The log holds times and results only. Tests use made-up packages and values.
Error text shown on the page is escaped and never includes the phone's address or serial.

## Tests
Made-up fixtures for every reader, including empty, cut-off, refused and unknown-format output. A
fake adb for the changes and backups: value not taken, undo of "not set", connection lost mid-file,
wrong hash, name collision, case-only collision, hostile file name, full disk, protected package, an
app whose uid setting overrides the package one, two devices, an emulator with Battery Lab on it, a
block of another user's records, a failed `dumpsys` behind the filter, a cut-off `-wal`, a second
photo run after a name collision, two confirms at once, and a request with no `Origin`. Each safety
test is shown to fail with the protection removed. On the phone: 1 to 8, 11 and 12 are tried read
only. 9 and 10 are tried only by Jeff's own press.

`tools/quiet-check.sh` runs these tests too, since the GitHub check does not run for `tools/`.

## Order of work
1. This plan.
2. Look (1 to 8).
3. History backup (12), which is the irreplaceable data.
4. Photos (11).
5. Changes with undo (9, 10).

## Known unknowns
- How often an adb server is already running when the hourly job looks. The job never starts one
  (rule 7), so with none running it makes no backup, and the page's three-day warning shows it.
- Whether the phone reconnects by itself after a restart of the phone or the Mac.
- How often Samsung puts back a background setting that tool 9 changed.

## Checked before building (Dec 26, 2026)
- The existing dashboard, `soak_report.sh` and `docs/MAC.md` steps: reused.
- [better-adb-sync](https://github.com/jb2170/better-adb-sync): Apache-2.0, last push July 2024.
  Not used: built as a two-way sync with delete options, and we want copy-only with a hash check.
- [adb-sync](https://github.com/google/adb-sync) and
  [Battery Historian](https://github.com/google/battery-historian): archived. Not used.
- [UAD-ng](https://github.com/Universal-Debloater-Alliance/universal-android-debloater-next-generation):
  GPL-3.0, active. Not used: it disables and removes apps, which is outside this approval.
- [adbutils](https://github.com/openatx/adbutils): MIT, active. Not used: the `adb` program already
  does the few commands needed, with no new dependency.
