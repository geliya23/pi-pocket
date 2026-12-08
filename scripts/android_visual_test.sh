#!/usr/bin/env bash
# Run from android/ via android-emulator-runner. AGP copies additional test output
# before UTP removes the APKs. A green run must include all six actual PNGs.
set -u
set +e

./gradlew --no-daemon --max-workers=2 connectedDebugAndroidTest
status=$?

screenshots_dir="${RUNNER_TEMP:?RUNNER_TEMP must be set}/pi-pocket-screenshots/screenshots"
mkdir -p "$screenshots_dir"
python3 - "$screenshots_dir" <<'PY'
import pathlib, shutil, sys
source = pathlib.Path('app/build/outputs/connected_android_test_additional_output')
files = list(source.rglob('*.png'))
for path in files:
    shutil.copy2(path, pathlib.Path(sys.argv[1]) / path.name)
print('Collected actual Android screenshots:', len(files))
if len(files) < 6:
    raise SystemExit('Expected all six Android screenshots; refusing false-positive visual acceptance')
PY
collection_status=$?
if [ "$status" -ne 0 ]; then exit "$status"; fi
exit "$collection_status"
