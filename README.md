# synanc

synanc copies a laptop directory to an Android e-reader over Wi-Fi. The Rust server runs on macOS
and Linux. The Kotlin app writes ordinary files into a folder on the reader's internal storage or
microSD card.

## Start the laptop server

Build with Rust and a C compiler. The first start also uses the `openssl` command to generate the
laptop's TLS certificate. Supply the laptop's Wi-Fi address and the directory containing the books.

```sh
cargo run --release --locked -- "/path/to/Books" --listen 192.168.1.10:8787 --show-pairing
```

The first scan reads the collection once. When the server is ready, it prints its address and a
secret pairing code. Paste that code into the reader app. On subsequent starts, omit
`--show-pairing`. The default listen address is `127.0.0.1:8787`.

The certificate, reader token and digest cache live in `~/Library/Application Support/synanc` on
macOS and `$XDG_STATE_HOME/synanc` on Linux (default `~/.local/state/synanc`). Use `--state-dir`
for a second library. Each state directory belongs to one source directory.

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
2. Enter the laptop address and pairing code, connect to home Wi-Fi, and tap Sync.
3. Keep synanc in the foreground during the initial verification. The app keeps the screen awake.
   Leaving the app requests cancellation. Tap Sync again to resume from completed files.

The app pins the laptop certificate before sending its reader token. The server requires that
token to list or download files. Sync starts only when requested and uses the selected Wi-Fi
connection.

## Replace a reader

If a reader is lost or the code is exposed, stop every server using that state directory.
Start the server once with `--rotate-pairing`, using the same library and any custom
`--state-dir` you used before.

```sh
cargo run --release --locked -- "/path/to/Books" --listen 192.168.1.10:8787 --rotate-pairing
```

The server prints a new code and starts serving. Enter it on every reader you still use.
The old code can no longer fetch books. Files already on a lost reader remain there.
Rotation keeps the laptop certificate, library identity and cached file hashes. While this
server runs, it has exclusive use of the state directory. Omit the flag on later starts.
To see the current code again without changing it, use `--show-pairing`.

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
