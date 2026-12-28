#!/bin/sh
# The quiet check from CLAUDE.md: every module builds, all unit tests, lint (new errors only).
# Also the Mac tools' Python tests, which run alongside Gradle. Prints only failures; fails if any part fails.
#   tools/quiet-check.sh              # uses `gradle` on PATH (CI) ...
#   GRADLE=/path/to/gradle tools/quiet-check.sh   # ... or a chosen Gradle (the project has no wrapper)
# JAVA_HOME (Java 17) and ANDROID_HOME must be set; on the Mac see docs/MAC.md.
cd "$(dirname "$0")/.." || exit 1
logs=$(mktemp -d) || exit 1
trap 'rm -rf "$logs"' EXIT
python3 -m unittest tools/test_phone_toolkit.py >"$logs/toolkit" 2>&1 & toolkit=$!
python3 -m unittest tools/test_phone_history.py >"$logs/history" 2>&1 & history=$!
python3 -m unittest tools/test_phone_photos.py >"$logs/photos" 2>&1 & photos=$!
python3 -m unittest tools/test_phone_changes.py >"$logs/changes" 2>&1 & changes=$!
python3 -m unittest tools/test_phone_web.py >"$logs/web" 2>&1 & web=$!
python3 -m unittest tools/test_mac_tool_regressions.py >"$logs/reports" 2>&1 & reports=$!
"${GRADLE:-gradle}" --no-daemon -q --continue \
  :rf:test :app:assembleDebug :app:testDebugUnitTest :wear:testDebugUnitTest \
  :app:lintDebug :wear:lintDebug :wear:assembleDebug :widgetprobe:assembleDebug "$@"
result=$?
wait "$toolkit" || { cat "$logs/toolkit"; result=1; }
wait "$history" || { cat "$logs/history"; result=1; }
wait "$photos" || { cat "$logs/photos"; result=1; }
wait "$changes" || { cat "$logs/changes"; result=1; }
wait "$web" || { cat "$logs/web"; result=1; }
wait "$reports" || { cat "$logs/reports"; result=1; }
exit "$result"
