#!/usr/bin/env bash
# Run from android/ via android-emulator-runner. Preserve test failures while
# collecting app-private screenshots before the action shuts the emulator down.
set -u
set +e

./gradlew --no-daemon --max-workers=2 connectedDebugAndroidTest
status=$?

screenshots_dir="${RUNNER_TEMP:?RUNNER_TEMP must be set}/pi-pocket-screenshots"
mkdir -p "$screenshots_dir"
if adb exec-out run-as io.github.geliya23.pipocket tar -cf - -C files screenshots > "$screenshots_dir/screenshots.tar" 2>/dev/null; then
  tar -xf "$screenshots_dir/screenshots.tar" -C "$screenshots_dir" || true
fi

exit "$status"
