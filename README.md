# synanc

synanc copies a laptop directory to an Android e-reader over Wi-Fi. The Rust server runs on macOS
and Linux. The Kotlin app writes ordinary files into a folder on the reader's internal storage or
microSD card.

## Set up the laptop

Use Rust, a C compiler and the `openssl` command for the initial certificate. From this checkout,
install the CLI and choose the directory to serve. Run these commands as your login user.

```sh
cargo install --locked --path .
synanc install "$HOME/Books"
synanc status
synanc pairing
```

The first install reads every book once. It saves a private copy of the server and starts it
at login using a macOS LaunchAgent or a Linux systemd user service. Wait for `synanc status`
to say `Ready`, then run `synanc pairing` to display eight digits.

Leave the terminal open while you pair. The temporary listener closes after one successful
exchange, three attempts, two minutes or Ctrl-C. The HTTPS server keeps running. If you run out
of time, run `synanc pairing` again and browse again to find the new port.

Only `synanc pairing --print-only` prints the permanent 64-character credential without opening
a listener. Keep it secret. It grants read access to the entire collection. Redirecting
`synanc pairing` now skips discovery but still opens a short-code session.

Nearby discovery uses Bonjour on macOS and the optional `avahi-publish-service` command and
Avahi daemon on Linux. It publishes a name, host, HTTPS port and temporary pairing port on the
local network. The pairing listener binds to the same IP as HTTPS. Browse requires a
non-loopback IPv4 listener. You can also enter the address manually.

The installed server listens on **all IPv4 interfaces** on port 8787, including when you change
networks. Anyone who can reach the port can attempt a TLS handshake. To bind to one address,
add `--listen 192.168.1.10:8787` to `synanc install`. That address must be available at startup.

### Updates and service controls

From an updated checkout, replace the CLI and refresh the installed copy.

```sh
cargo install --locked --path . --force
synanc install
synanc status
```

This restarts the service with the same library, address, certificate, reader token and hash cache.
If activation fails, check the diagnostics from `synanc status` and retry `synanc install`.
`synanc stop` stops the service until the next login or `synanc start`. `synanc uninstall`
removes the login job, server copy and service settings. The CLI, books and private data remain.

The certificate, key, reader token and digest cache live in `~/Library/Application Support/synanc`
on macOS and `$XDG_STATE_HOME/synanc` on Linux (default `~/.local/state/synanc`). Keep this
directory private and outside the library. Each state directory belongs to one source directory.

For a foreground server, run `synanc "$HOME/Books" --listen 192.168.1.10:8787`.
Run `synanc pairing --listen 192.168.1.10:8787` in a second terminal with the same HTTPS
address. The foreground server defaults to `127.0.0.1:8787`. Use the same `--state-dir` on
both commands for a second library. The startup flag `--show-pairing` prints the long credential.

## Install and sync

The Android build uses JDK 17 or 21, Android SDK Platform 35, and Build Tools 35.0.0. Set
`ANDROID_HOME` to the SDK directory. Connect the Boox by USB, enable USB debugging, and run
the following commands from the checkout.

```sh
cd android
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Build updates with the same Android signing key to keep the app's index across upgrades.

1. On the Boox, grant synanc all-files access. Select the volume and the book folder relative to
   that volume. For migration, choose the folder that already contains the Syncthing copy and
   pause Syncthing for that folder.
2. Connect both devices to home Wi-Fi. Tap Browse and select the laptop, or enter an address
   such as `Study-Mac.local:8787` or `192.168.1.10:8787`. Prefer the Mac's local hostname so the
   address keeps working after an IP change. If you saved an IP, browse again when it changes.
3. Enter the code from the laptop and tap Sync. For later syncs, just tap Sync.
4. Keep synanc in the foreground during the initial verification. The app keeps the screen awake.
   Leaving the app requests cancellation. Tap Sync again to resume from completed files.

Browsing only suggests an address. The code contains the SHA-256 fingerprint of the laptop's
self-signed certificate and a random 128-bit token. The app checks that exact certificate before
sending the token. The server requires the token to list or download files. Sync starts only when
requested and uses the active Wi-Fi connection.

## Replace a reader

If a reader is lost or the code is exposed, rotate the shared token on the laptop.

```sh
synanc pairing --rotate
```

Pair each reader you still use with its own short session. Run `synanc pairing` without
`--rotate` for each additional reader. The running server rejects the old token on
the next request, even over an open connection. An authorized transfer can finish. Files on a
lost reader remain there. Rotation keeps the certificate, library identity and cached hashes.
Stop any older server that lacks live rotation support first. The foreground startup option
`--rotate-pairing` prints the long credential and still requires exclusive access to the state directory.

On a replacement reader, select an empty folder to download the library or choose the old
folder on a surviving card to reuse matching files. A fresh installation cannot tell which
extra files it used to manage, so it leaves them on the card. Annotations stored only on
the lost reader cannot be recovered from the laptop.

## What gets copied

All regular files under the source directory are eligible, including hidden files. Symlinks are
skipped. To exclude files, put a `.synancignore` file at the source root. It uses gitignore
patterns and is excluded from the collection itself. This example excludes Finder and Syncthing
metadata.

```gitignore
.DS_Store
._*
.stfolder
.stignore
.stversions/
.syncthing.*.tmp
```

On first sync the reader compares existing files at matching paths by size and SHA-256. It adopts
identical copies and replaces differing ones with the laptop version. A download goes into a
staging directory on the selected volume. The app verifies the length and digest before renaming
the file into place. A retry downloads an interrupted file from its beginning.

Later syncs compare one laptop manifest with the reader's private SQLite index. The laptop checks
file metadata and hashes only files whose metadata changed. The reader trusts previously installed
files and fetches changed content. Select "Recheck previously synced files" to repair books
edited or deleted on the reader.

For a rename or move to a new path, synanc checks the old managed copy against the laptop's
digest. If it matches, synanc moves the file locally after the downloads finish. Missing or
changed copies are downloaded. Removing a laptop file removes its previously managed copy.
Newly ignored files and reader-only files, such as annotation sidecars, stay where they are.
If a directory and a file need the same name, sync reports the conflict so the existing contents
can be moved safely.

## Test

Run `cargo test --locked` for the server. From the repository root, run the following to test
the Kotlin sync engine against the Rust server over loopback. No emulator is needed.

```sh
cargo build --release --locked
SYNANC_TEST_SERVER="$PWD/target/release/synanc" ./android/gradlew -p android testDebugUnitTest
```

The tests cover a 5,000-file first sync on an empty reader, rebuilding the index from a surviving
card, a one-book addition and an interrupted 1,000-file update with nested additions, moves,
edits and removals. They check that a retry after a server restart only fetches unfinished work.

The host tests use temporary directories, a real SQLite catalog on the server and an in-memory
index on the reader. They interrupt transfers and index writes, including recovery of an
interrupted move. Android permissions, cancellation when leaving the app and SQLite persistence
on the reader still need an installed app.

### Exercise more sync histories

The default tests generate 32 Rust catalog histories and 64 Kotlin reader histories. Each history
applies several batches of changes to one library. The tests check the files and transfers against
an independent model after each batch. The loopback suite also runs four reader histories over HTTPS.

To run a longer sample from the repository root, choose a positive case count.

```sh
SYNANC_TEST_CASES=2000 cargo test --locked --test catalog_history
SYNANC_TEST_CASES=2000 ./android/gradlew -p android testDebugUnitTest --tests '*.HistoryTest'
```

To replay a failure, use the same revision and set `SYNANC_TEST_SEED` to the reported number.
With no case count, this runs one history. The Rust and Kotlin generators use separate sequences.
The last command replays a reader history against the release server built above.

```sh
SYNANC_TEST_SEED=48 cargo test --locked --test catalog_history
SYNANC_TEST_SEED=25 ./android/gradlew -p android testDebugUnitTest --tests '*.HistoryTest'
SYNANC_TEST_SEED=25 SYNANC_TEST_SERVER="$PWD/target/release/synanc" \
    ./android/gradlew -p android testDebugUnitTest --tests '*.ServerTest.generatedHistoriesOverHttps'
```

The seed reproduces the edits. Filesystem timing can still vary between runs. For a failed reader
assertion, `HistoryTest` also tries removing batches and reports a shorter history if the same
assertion fails with the same message.
