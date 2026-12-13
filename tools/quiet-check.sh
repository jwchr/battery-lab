#!/bin/sh
# The quiet check from CLAUDE.md: every module builds, all unit tests, lint (new errors only).
# Prints only failures; the exit code is Gradle's.
#   tools/quiet-check.sh              # uses `gradle` on PATH (CI) ...
#   GRADLE=/path/to/gradle tools/quiet-check.sh   # ... or a chosen Gradle (the project has no wrapper)
# JAVA_HOME (Java 17) and ANDROID_HOME must be set; on the Mac see docs/MAC.md.
cd "$(dirname "$0")/.." || exit 1
exec "${GRADLE:-gradle}" --no-daemon -q --continue \
  :rf:test :app:assembleDebug :app:testDebugUnitTest :wear:testDebugUnitTest \
  :app:lintDebug :wear:lintDebug :wear:assembleDebug :widgetprobe:assembleDebug "$@"
