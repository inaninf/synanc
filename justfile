set positional-arguments

[private]
default:
    @just --list

# Build the laptop server in target/release
build:
    cargo build --release --locked

# Open the installed server's local dashboard
ui:
    synanc ui

# Create the encrypted Android signing key once, on your chosen machine
signing-key:
    @python3 -B -m tools.reader signing-key

# Sign and verify target/synanc-reader.apk (optional --offline)
apk *flags:
    @python3 -B -m tools.reader apk "$@"

# Run Rust, Python and Android host tests against a real loopback server
test: build
    cargo test --workspace --all-features --locked
    python3 -B -m unittest discover -s tests
    SYNANC_TEST_SERVER="$PWD/target/release/synanc" ./android/gradlew -p android testDebugUnitTest

# Try both upgrade orders against the previous build (optional --offline)
test-compat *flags:
    python3 -B tests/compatibility.py "$@"

# Check the local dashboard in isolated Firefox on Linux
test-dashboard: build
    python3 tests/dashboard_browser.py

# Exercise disk-full, read-only and cross-volume failures on Linux
test-storage:
    SYNANC_STORAGE_TESTS=1 ./android/gradlew -p android testDebugUnitTest --tests '*.StorageFailureTest'

# Rehearse a sync in a separate app, using --emulator SERIAL or --wireless IP:PORT
test-device +args: build
    ./android/gradlew -p android assembleProbe
    python3 tests/device_sync.py "$@"
