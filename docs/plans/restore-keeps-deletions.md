# Plan: restore keeps tests and notes you removed (issue #119 C2)

Status: plan for review. Risky (database and restore), so it is reviewed before any code.

## The problem
Abandoning a running test and deleting a journal note both delete the row. Restore only adds rows
that are missing. So restoring a backup made before the removal brings the row back:
- An abandoned test returns as running. `afterImport` then turns Ring monitoring off. If the test is
  older than 14 hours, the next check abandons it again, which never turns monitoring back on.
- A deleted journal note reappears.

## The fix: keep the row, mark it removed
1. Database version 8 adds two nullable columns (additive, like versions 2 to 7):
   - `experiments.abandoned_ms`
   - `context_journal.deleted_ms`
2. `abandonExperiment` sets `abandoned_ms` instead of deleting, only for a running test that isn't
   already marked (`end_ms IS NULL AND abandoned_ms IS NULL`); `end_ms` stays NULL, so the row's
   restore key never changes. `deleteJournal` sets `deleted_ms` only when it is NULL. A repeat call
   keeps the first timestamp.
3. Every read that lists or counts tests or notes skips marked rows: `activeExperiment`,
   `experiments(n)`, `journal(n)`, Stats, Home, reports, the overdue check, and the end-of-test
   guards (finish and abandon also require `abandoned_ms IS NULL`), and `afterImport`, which relies on
   `activeExperiment`. The full list is made from a search of every `experiments` and
   `context_journal` query (16 and 6 today) and checked off in the PR.
   `statsVersion()` today uses `MAX(id)` and `COUNT(*)` of `context_journal`, which an UPDATE doesn't
   change; it adds `COUNT(deleted_ms)` and `COUNT(abandoned_ms)` so a removal clears the Stats cache.
4. Restore: the dedupe keys today are `device|mode|start_ms` for tests and `device|time_ms|title` for
   notes; neither includes the new columns. The existing-row key sets include marked rows, so a
   backup's copy of a removed test or note matches and is skipped. This works for old backups too,
   with no format change. Marks only move forward: when a backup row carries a mark and the matching
   local row has none, restore copies the mark onto the local row (so restoring a newer backup onto a
   phone that still shows the item removes it). A mark is never cleared by restore.
   The schema has no UNIQUE index on `experiments` (or `context_journal`), so an abandoned row with
   `end_ms` NULL can't block starting a new test; the "one running test" rule lives in code
   (`activeExperiment() != null`), which step 3 filters.
5. The CSV export and the backup are the same file (`exportCsv`). It writes the marks as two optional
   columns, `abandoned_utc` and `deleted_utc`, so a spreadsheet shows which rows were removed, and
   restore reads them. A backup made after a removal, restored on a new phone, keeps it removed.
   Downgrade caveat: an older app version ignores the new columns, so restoring a new backup there
   brings removed tests back as running and removed notes back as shown. Accepted for a personal app;
   installs never downgrade (install -r of newer builds only).

## What stays the same
- Readings are untouched. No row is ever physically deleted by this change.
- A backup made before a removal and restored on a brand-new phone still brings the item back; that
  phone never knew it was removed. Accepted.
- The abandon-and-restore path of Ring monitoring is unchanged except that a removed test can no longer
  come back.

## Failure modes checked
- Migration interrupted: SQLite runs `onUpgrade` in one transaction; adding nullable columns cannot
  lose rows.
- A query missed in step 3 would show a removed test or note. Guard: a unit test runs every
  public read in `BatteryStore` against rows with marks, using the existing source-string test style
  where a database isn't available on the JVM, plus a mutation check that removing one filter fails.
- Space: removed rows stay. Tests and notes are a few rows a week; no cleanup needed.

## Tests
- Pure: import keys include marked rows; a backup row matching a marked row is skipped; marks move
  forward only (unmarked local plus marked backup becomes marked; marked local plus unmarked backup
  stays marked).
- Export and import round trip carries both marks.
- Source checks that each listed query filters marks, with a mutation check that removing one fails.
- `statsVersion()` source check includes both mark counts.
- On the emulator (real SQLite): upgrade a version 7 database to 8 and confirm every row survives with
  NULL marks; abandon a test, back up, restore an older backup, confirm it stays abandoned and Ring
  monitoring isn't turned off; start a new test right after abandoning one; delete a journal note
  and restore an older backup; restore a newer marked backup onto an unmarked row; confirm Stats
  refreshes after a removal.

## Reviewers
CodeRabbit plus Neon on this plan, then on the code PR.
