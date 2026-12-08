#!/usr/bin/env bash
# Run from android/ via android-emulator-runner. AGP copies additional test output
# before UTP removes the APKs. A green run must include visual and runtime fixture PNGs.
set -u
set +e

./gradlew --no-daemon --max-workers=2 connectedDebugAndroidTest
status=$?

# The in-test captures preserve the failing app before ActivityScenario cleanup.
# These host captures add the post-test system state, while the emulator is still alive.
# Keep evidence under androidTest-results, which the existing workflow always uploads.
diagnostics_dir="app/build/outputs/androidTest-results/failure-diagnostics"
if [ "$status" -ne 0 ]; then
  mkdir -p "$diagnostics_dir"
  timeout 15s adb exec-out screencap -p > "$diagnostics_dir/screen-after-tests.png" 2> "$diagnostics_dir/screencap.log"
  printf 'screencap exit=%s\n' "$?" >> "$diagnostics_dir/screencap.log"
  if timeout 15s adb shell uiautomator dump /sdcard/pi-pocket-failure.xml > "$diagnostics_dir/hierarchy-after-tests.log" 2>&1; then
    timeout 15s adb pull /sdcard/pi-pocket-failure.xml "$diagnostics_dir/hierarchy-after-tests.xml" >> "$diagnostics_dir/hierarchy-after-tests.log" 2>&1
  fi
  for service in window power activity accessibility; do
    timeout 15s adb shell dumpsys "$service" > "$diagnostics_dir/$service-after-tests.txt" 2>&1
    printf '\ndumpsys exit=%s\n' "$?" >> "$diagnostics_dir/$service-after-tests.txt"
  done
fi

screenshots_dir="${RUNNER_TEMP:?RUNNER_TEMP must be set}/pi-pocket-screenshots/screenshots"
mkdir -p "$screenshots_dir"
python3 - "$screenshots_dir" <<'PY'
import pathlib, shutil, sys
source = pathlib.Path('app/build/outputs/connected_android_test_additional_output')
# Failure PNGs can never satisfy the ten required business screenshots.
files = [path for path in source.rglob('*.png') if 'failure-diagnostics' not in path.parts]
for index, directory in enumerate(source.rglob('failure-diagnostics')):
    destination = pathlib.Path('app/build/outputs/androidTest-results/failure-diagnostics/instrumentation') / str(index)
    for evidence in directory.rglob('*'):
        if evidence.is_file():
            target = destination / evidence.relative_to(directory)
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(evidence, target)
for path in files:
    shutil.copy2(path, pathlib.Path(sys.argv[1]) / path.name)
print('Collected actual Android screenshots:', len(files))
if len(files) < 10:
    raise SystemExit('Expected six visual, two P1 runtime and two P2 runtime screenshots; refusing false-positive acceptance')
required = {'01-runtime-fixture-chat.png', '02-runtime-fixture-errors-uncertain.png',
            'P2-01-fixture-confirm-dialog.png', 'P2-02-fixture-presentation-reconciled.png'}
missing = required - {path.name for path in files}
if missing:
    raise SystemExit('Missing runtime acceptance screenshots: ' + ', '.join(sorted(missing)))
PY
collection_status=$?
if [ "$status" -ne 0 ]; then exit "$status"; fi
exit "$collection_status"
