#!/usr/bin/env bash
# Run from android/ via android-emulator-runner. AGP copies additional test output
# before UTP removes the APKs. A green run must include visual and runtime fixture PNGs.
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
