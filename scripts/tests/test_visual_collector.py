"""Collector control-flow tests only; these never run Gradle, ADB or Android."""
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


SCRIPT = Path(__file__).resolve().parents[1] / "android_visual_test.sh"
REQUIRED = [
    "01-runtime-fixture-chat.png", "02-runtime-fixture-errors-uncertain.png",
    "P2-01-fixture-confirm-dialog.png", "P2-02-fixture-presentation-reconciled.png",
]


class VisualCollectorTests(unittest.TestCase):
    def collect(self, gradle_status=0, diagnostics_only=False, missing_required=False):
        with tempfile.TemporaryDirectory(prefix="pi-pocket-collector-") as temporary:
            root = Path(temporary).resolve()
            self.assertTrue(root.name.startswith("pi-pocket-collector-"))
            output = root / "app/build/outputs/connected_android_test_additional_output"
            images = output / ("failure-diagnostics" if diagnostics_only else "business")
            images.mkdir(parents=True)
            names = list(REQUIRED)
            if missing_required:
                names[0] = "not-a-required-runtime-shot.png"
            names += ["visual-{}.png".format(i) for i in range(6)]
            for name in names:
                # Not real screenshots: only file selection/counting is under test.
                (images / name).write_bytes(b"collector-fixture-not-device-evidence")
            gradle = root / "gradlew"
            gradle.write_text("#!/bin/sh\nexit {}\n".format(gradle_status))
            gradle.chmod(0o700)
            binaries = root / "bin"
            binaries.mkdir()
            adb = binaries / "adb"
            adb.write_text("#!/bin/sh\nexit 0\n")
            adb.chmod(0o700)
            destination = root / "runner-temp"
            destination.mkdir()
            environment = dict(os.environ, RUNNER_TEMP=str(destination),
                               PATH=str(binaries) + os.pathsep + os.environ["PATH"])
            process = subprocess.run(["bash", str(SCRIPT)], cwd=str(root),
                                     env=environment, stdout=subprocess.PIPE,
                                     stderr=subprocess.PIPE, universal_newlines=True,
                                     timeout=30)
            shots = list((destination / "pi-pocket-screenshots/screenshots").glob("*.png"))
            copied_diagnostics = list((root / "app/build/outputs/androidTest-results/failure-diagnostics/instrumentation").rglob("*.png"))
            return process.returncode, process.stdout + process.stderr, len(shots), len(copied_diagnostics)

    def test_complete_business_artifacts_allow_success(self):
        status, _, count, _ = self.collect()
        self.assertEqual(0, status)
        self.assertEqual(10, count)

    def test_gradle_failure_cannot_be_hidden_by_complete_artifacts(self):
        status, _, count, _ = self.collect(gradle_status=7)
        self.assertEqual(7, status)
        self.assertEqual(10, count)

    def test_diagnostic_screenshots_never_satisfy_business_requirement(self):
        status, text, count, diagnostics = self.collect(diagnostics_only=True)
        self.assertNotEqual(0, status)
        self.assertIn("refusing false-positive acceptance", text)
        self.assertEqual(0, count)
        self.assertEqual(10, diagnostics)

    def test_count_alone_does_not_replace_required_runtime_screenshots(self):
        status, text, count, _ = self.collect(missing_required=True)
        self.assertNotEqual(0, status)
        self.assertIn("Missing runtime acceptance screenshots", text)
        self.assertEqual(10, count)


if __name__ == "__main__":
    unittest.main()
