#!/usr/bin/env bash
# CastPanel test runner (WH016 B3) — POSIX shell mirror of run_all.ps1.
#   ./run_all.sh              fast suite
#   CASTPANEL_T21=1 ./run_all.sh
#   CASTPANEL_SOAK=1 CASTPANEL_SOAK_SEC=7200 ./run_all.sh
# JDK pinned via org.gradle.java.home — do not override JAVA_HOME here.
set -euo pipefail
# gradlew needs a java to boot (org.gradle.java.home pins the daemon JVM to
# the same path); default JAVA_HOME to that pin only if unset.
export JAVA_HOME="${JAVA_HOME:-C:/Program Files/Microsoft/jdk-21.0.12.101-hotspot}"
cd "$(dirname "$0")/../android"
./gradlew :app:testDebugUnitTest :app:assembleDebug :app:lintDebug --console=plain
APK="app/build/outputs/apk/debug/app-debug.apk"
if [ -f "$APK" ]; then
  adb install -r "$APK" || true
  adb forward tcp:8790 tcp:8790 || true
fi
cd ../tests
# T-13: set CASTPANEL_EMU_SERIAL=<booted emulator serial> to run the smoke.
python3 e2e/test_p0_e2e.py
