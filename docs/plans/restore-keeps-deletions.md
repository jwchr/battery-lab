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
2. `abandonExperiment` sets `abandoned_ms` (still only for a running test) instead of deleting.
   `deleteJournal` sets `deleted_ms` instead of deleting.
3. Every read that lists or counts tests or notes skips marked rows: `activeExperiment`,
   `experiments(n)`, `journal(n)`, Stats, Home, reports, the overdue check, and the end-of-test
   guards. The full list is made from a search of every `experiments` and `context_journal` query
   (16 and 6 today) and checked off in the PR.
4. Restore: the existing-row keys already used for dedupe include marked rows, so a backup's copy of
   a removed test or note matches and is skipped. This works for old backups too, with no format
   change.
5. Backups and CSV export write the marks (`abandoned_ms`, `deleted_ms`) as optional fields, and
   restore reads them. A backup made after a removal, restored on a new phone, keeps it removed.
   Older app versions ignore unknown fields.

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
- Pure: import keys include marked rows; a backup row matching a marked row is skipped.
- Export and import round trip carries both marks.
- Source checks that each listed query filters marks.
- On the emulator: abandon a test, back up, restore the older backup, confirm it stays abandoned and
  monitoring is not turned off.

## Reviewers
CodeRabbit plus Neon on this plan, then on the code PR.
