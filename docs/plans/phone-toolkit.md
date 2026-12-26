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
| 6 | Apps that start after a restart | `cmd package query-receivers` for `BOOT_COMPLETED` |
| 7 | Privacy check | `dumpsys appops --op` for location, microphone and camera |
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
  battery page. The code is in `tools/phone_toolkit/`: `phone.py` (adb), `readers.py` (1 to 8),
  `changes.py` (9, 10), `photos.py` (11), `history.py` (12). Python standard library only.
- The page has three groups, each on its own screen: Look, Change, Back up. Every reading says in
  plain words what it means, when it was read, and "not available" when the phone gave nothing.
- The server listens on 127.0.0.1 only, as today. Pages load nothing from outside.

## Rules for every phone command
1. Commands are fixed lists in the code, never text from the page. A package name must match the
   Android name pattern and be in the list the phone just returned; remote arguments are quoted.
2. Reads and changes go through two separate functions. The change function accepts only tools 9
   and 10. A test fails if any other command could reach it.
3. The phone is named with `-s` on every command. With no phone, or more than one, the tool stops
   and says so. An emulator or the Watch is never picked: the device must report the phone build
   that has Battery Lab with its battery history.
4. Only the main user. Commands that accept `--user 0` use it. `batterystats`, `alarm` and `appops`
   have no user option, so a fixed filter runs on the phone itself, in the same command, and drops
   every record whose uid belongs to another user (100000 and up, printed as `u150a12`) and every
   line the tool doesn't need. Records of a Secure Folder or work profile never reach the Mac. Tried
   on Jeff's phone on Dec 26, 2026: its own `awk` does this and a failed read still shows as failed.
5. Reads happen when a page button is pressed. Nothing polls the phone, so the tool does not add to
   the battery drain it measures. The one timed job is tool 12.
6. Every command has a time limit. A failure is shown as a failure, never as "none found".
7. The tool never stops or restarts an adb server that is already running.

## Look (1 to 8)
- Results stay in memory for the page. They are not written to disk, logged or put in the history.
- Labels say whose number it is. Health percent is Samsung's figure and its exact meaning is not
  published. Drain by app is Android's estimate. A total is shown so a gap is visible.
- Sleep check: the phone keeps only a limited history, so the page says which hours it covers and
  separates light sleep from deep sleep. Hours outside that are "not known", not "awake".
- Privacy: shows whether an app may use location, microphone or camera and when Android last
  recorded it. Android has a setting for the uid and one for the package. Its own rule is applied:
  the uid setting decides when it is not the default, otherwise the package setting does. An unknown
  mode is shown as unknown. "No record" does not mean "never used".
- Security: an app with accessibility or notification access is listed for him to recognize, not
  called bad.

## Change (9 and 10)
- Each change needs a press and then a confirm screen that names the app or setting, the effect,
  the side effect (for example, late messages) and how to undo it.
- Requests that change something are POST only, with a random token made when the server starts,
  and the `Host` and `Origin` headers must be this server. A GET never changes anything.
- Order: read the current value, write "about to change" with that value to the undo list on the
  Mac, change it, read it back, then record the result. If the undo list can't be written, nothing
  is changed. If the read-back differs, the page lists each value as changed or not changed, and says
  the change is partial if only some took. Undo then covers the values that did change.
- Undo puts back the recorded value, including "was not set" (delete) and "default", not an assumed
  normal value. If the value has changed since, the page shows both and asks again.
- Tool 9 offers only apps the phone lists as installed by the user (`pm list packages -3`). It
  refuses system apps, every `com.samsung.` and `com.sec.` package (which covers the Watch and Ring
  companion apps) even when the phone lists it as user-installed, and Battery Lab itself. An app already stopped is shown as such, with no undo entry.
- Tool 10 offers Off, Fast (0.5) and Normal (1), and shows the current value first, since a phone
  may already be at the fastest setting. The three values are changed and undone as one item.

## Back up photos (11)
- Copies from the camera and pictures folders into a folder Jeff can see on the Mac, outside the
  repo. The tool refuses a destination inside a git folder or a known cloud folder (iCloud, Dropbox,
  Google Drive), after resolving links.
- **The phone side is read only.** The code for this tool has no delete, move or write command.
- **Nothing on the Mac is replaced.** Each file is copied to a temporary name in the destination,
  its size and SHA-256 are compared with the phone's, and it is put in place with a hard link,
  which fails if the name exists. The temporary name is then removed. Same name and same content:
  skipped. Same name, different content: kept beside it as `name (2)`.
- File names come from the phone, so they are treated as untrusted: read as NUL-separated, no
  absolute paths, no `..`, and the final path must still be inside the destination. Mac file names
  ignore case, so two names that differ only by case are handled as the same name.
- Before starting it shows the count and size and checks free space, keeping 10 GB free. It checks
  again before each file and stops with a clear message, keeping what was copied.
- Photos are the default. Videos can be many times larger, so they are counted and shown but left
  out unless he chooses them and they fit. The page never says "all backed up" when videos, failed
  files or unreadable files were left out; it lists how many of each.
- A dropped connection leaves finished files valid; the next run carries on with the rest.

## Back up the history (12)
- A `launchd` job on the Mac checks every hour whether the phone is reachable, and makes at most
  one backup a day. It reads only. If another chat has the phone turn, it waits for the next hour.
- Each backup follows the checks already in `docs/MAC.md`: copy `battery_lab.db`, `-wal` and `-shm`
  into a new folder with a temporary name; hash the first two on the phone before and after, and
  retry later if they changed; open a second copy and require `integrity_check` = ok and at least
  as many readings as the last good backup. Only then does the folder get its final name.
- A smaller row count is kept but marked "check me", never treated as the newest good backup.
- Old backups are never deleted by the tool. The page shows the last good backup, the total size,
  and a warning when the last good one is older than three days.
- The job is one file in `~/Library/LaunchAgents`, with an install and a remove command.

## Privacy
Output holds app names and habits, so none of it goes into git, a PR, a log or a cloud folder. The
undo list and backups are readable only by the Mac user (0700 folders, 0600 files). Tests use
made-up packages and values. Error text shown on the page is escaped and never includes the phone's
address or serial.

## Tests
Made-up fixtures for every reader, including empty, cut-off, refused and unknown-format output. A
fake adb for the changes and backups: value not taken, undo of "not set", connection lost mid-file,
wrong hash, name collision, case-only collision, hostile file name, full disk, protected package,
two devices. Each safety test is shown to fail with the protection removed. On the phone: 1 to 8,
11 and 12 are tried read only. 9 and 10 are tried only by Jeff's own press.

`tools/quiet-check.sh` runs these tests too, since the GitHub check does not run for `tools/`.

## Order of work
1. This plan.
2. Look (1 to 8).
3. History backup (12), which is the irreplaceable data.
4. Photos (11).
5. Changes with undo (9, 10).

## Known unknowns
- Whether macOS lets an adb server started by `launchd` reach the home network. Today's server was
  not started that way. If it can't, the job only uses a server that is already running, and the
  page says so when none is.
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
