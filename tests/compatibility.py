"""Exercise both upgrade orders using a local pre-versioning snapshot and this checkout."""

import argparse
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
from xml.etree import ElementTree

ROOT = Path(__file__).resolve().parents[1]
BASELINE = "7cc8e1804868b2ee8a609f267f0c35f3fcd9ba18"
TESTS = Path("android/app/src/test/java/dev/synanc/reader")


def extract_baseline(old):
    archive = subprocess.check_output(["git", "archive", "--format=tar", BASELINE], cwd=ROOT)
    subprocess.run(["tar", "-x", "-C", old], input=archive, check=True)


def prepare_upgrade_test(old):
    # Expose the old process fixture to the new test. Leave all shipped code untouched.
    fixture = old / TESTS / "ServerTest.kt"
    fixture.write_text(fixture.read_text().replace("private class Server(", "internal class Server("))
    for name in ("UpgradeTest.kt", "TestConnection.kt"):
        shutil.copyfile(ROOT / TESTS / name, old / TESTS / name)


def build_server(source, target, options):
    command = ["cargo", "build", "--locked", "--quiet", "--target-dir", target, *options]
    subprocess.run(command, check=True, cwd=source)
    return target / "debug/synanc"


def run_phase(reader, server, data, phase, options):
    cases = [("UpgradeTest", "resumePublishedAddition")]
    if phase == "interrupt":
        # Only this phase runs with one side upgraded. Also finish real syncs in that pairing.
        cases.extend([
            ("ServerTest", "shortCodeDeliversCredentialsForPinnedHttpsOnce"),
            ("ServerTest", "thousandChangesSurviveAnInterruptedUpdate"),
            ("ServerTest", "generatedHistoriesOverHttps"),
        ])
    (data / ".synanc-upgrade-test").write_text(phase.upper())
    env = dict(
        os.environ, SYNANC_TEST_SERVER=str(server),
        SYNANC_UPGRADE_DIR=str(data), SYNANC_UPGRADE_PHASE=phase.upper(),
    )
    # The old build does not know about the phase or the preserved files as task inputs.
    command = ["./android/gradlew", "-p", "android", "-q", *options, "testDebugUnitTest", "--rerun"]
    for suite, method in cases:
        command.extend(["--tests", f"*.{suite}.{method}"])
    print(f"{data.name}: {phase}", flush=True)
    subprocess.run(command, check=True, cwd=reader, env=env)
    reports = reader / "android/app/build/test-results/testDebugUnitTest"
    for suite, method in cases:
        report = ElementTree.parse(reports / f"TEST-dev.synanc.reader.{suite}.xml")
        case = report.find(f"testcase[@name='{method}']")
        if case is None or len(case):
            raise RuntimeError(f"{suite}.{method} did not pass")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--offline", action="store_true", help="Use cached build dependencies")
    options = ["--offline"] if parser.parse_args().offline else []
    target = ROOT / "target"
    target.mkdir(exist_ok=True)
    with tempfile.TemporaryDirectory(dir=target) as name:
        work = Path(name)
        old = work / "previous"
        old.mkdir()
        extract_baseline(old)
        prepare_upgrade_test(old)
        current = build_server(ROOT, target, options)
        previous = build_server(old, target / "compat-server", options)
        for order, reader, server in [("server-first", old, current), ("reader-first", ROOT, previous)]:
            data = work / order
            data.mkdir()
            run_phase(old, previous, data, "seed", options)
            run_phase(reader, server, data, "interrupt", options)
            run_phase(ROOT, current, data, "resume", options)
    print("Both upgrade orders passed.")


if __name__ == "__main__":
    main()
