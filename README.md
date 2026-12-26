# synanc

synanc copies a laptop directory to an Android e-reader over Wi-Fi. The Rust server runs on macOS
and Linux. The Kotlin app writes ordinary files into a folder on the reader's internal storage or
microSD card.

Run `just` in the checkout to list the build, test and management commands.

## Set up the laptop

Use Rust, a C compiler and the `openssl` command for the initial certificate. From this checkout,
install the CLI and choose the directory to serve. Run these commands as your login user.

```sh
cargo install --locked --path .
synanc install "$HOME/Books"
synanc ui
```

The first install reads every book once. It saves a private copy of the server and starts it
at login using a macOS LaunchAgent or a Linux systemd user service. Wait for **Ready** in
the dashboard or `synanc status` before pairing.

On macOS, **Login Items** can show two background jobs. `synanc server` serves the
library. `synanc dashboard` keeps the [pinned dashboard](#pin-the-dashboard-in-firefox)
available even when the book server is stopped. Updates reuse the same jobs.

The installed server listens on **all IPv4 interfaces** on port 8787, including when you change
networks. Anyone who can reach the port can attempt a TLS handshake. To bind to one address,
add `--listen 192.168.1.10:8787` to `synanc install`. That address must be available at startup.

### Manage the library

Run `synanc ui` to open the dashboard in your default browser. On macOS you can also double-click
[Synanc.command](launchers/Synanc.command) in Finder and leave its Terminal window open.
On Linux, copy [dev.synanc.desktop](launchers/dev.synanc.desktop) into
`~/.local/share/applications/` to launch synanc from your application menu.
Both shortcuts use the installed copy, so update it before using them for the first time.

The dashboard shows the configured folder, file counts, size and reader service status.
You can stop and start the service, pair a reader or revoke access for all readers.
While the service is starting or stopped, the dashboard offers both **Start service** and
**Stop service** so you can interrupt a long startup scan.
Closing the dashboard leaves the service alone.

While the reader syncs, the dashboard shows the same overall progress as the reader, plus
the current step, file count, elapsed time and estimated time left in that step.
Updates arrive every few seconds. After 30 seconds without an update, the dashboard
shows when it last heard from the reader and hides the estimate.
Open the reader app to check the result. Older versions can still sync without reporting
progress. The installed service keeps just the latest report in its private status file,
without book names or paths.

Opening the dashboard or clicking **Rescan** compares the folder with a snapshot of the
server's digest cache. Each check reads the contents of new files and files whose metadata
changed. A move can appear as a missing path and an addition. A server restart or a reader
request can refresh the cache independently of the dashboard. Only the reader knows which
files it has installed. Tap **Sync** there to apply changes.

Use **Ignore rules** to edit `.synancignore` in the library root. **Save rules** validates
the patterns and refreshes the preview. The next sync leaves newly ignored copies in place.
Removing a rule can let the reader replace or remove a previously managed file.
If another editor changed the file, copy your draft and reopen the rules before retrying.
Avoid simultaneous saves in other editors. If another save lands during the replacement,
the dashboard activates your rules, refreshes the preview and shows the backup path for the
other edit until you dismiss it. Dismissing the notice leaves the backup on disk.

The dashboard edits ordinary, writable UTF-8 files up to 256 KiB owned by your account.
Use a text editor for larger or hard-linked files, or if the library is a separate mount
and synanc cannot stage the replacement outside the library on the same filesystem. The staging
parent must belong to your account and have no group or other write permissions.
Replacing an existing file also requires a filesystem that supports atomic file exchange.

By default, management uses a temporary HTTP port on `127.0.0.1`. Each launch uses a fresh
key. The dashboard exits after two minutes without authenticated requests. If the browser
doesn't open, run `synanc ui --no-open` and open the printed link on the same laptop.
Keep that link private. It grants control of the service while the dashboard is running.

### Pin the dashboard in Firefox

If you're upgrading, [update the CLI and installed server](#updates-and-service-controls)
before requesting a new browser code. If the running dashboard cannot confirm support
for new codes, synanc leaves browser access alone. Retry `synanc install` before running
`synanc ui --pin` again. Keep the current reader app and pairing.

1. Run `synanc ui --pin` on the laptop. This enables a separate per-user login job for the
   dashboard. It opens a stable HTTPS address on `127.0.0.1` and prints a certificate
   fingerprint and a single-use browser code. Use `--no-open` to open the URL yourself.
2. In a normal Firefox window, check the address and port against Terminal. On the first
   certificate warning, choose **Advanced** and **View Certificate**. Compare the entire
   SHA-256 fingerprint with the one printed by synanc. Only if they match, return to the
   warning and proceed for this site. The certificate belongs only to this dashboard.
   You don't need to install a root certificate.
3. Paste the browser code into **Remember this browser** within ten minutes and click
   **Connect**. Once the library appears, right-click this new HTTPS tab and choose
   **Pin Tab**. You can close Terminal and any old temporary dashboard tab.

The URL contains no secret. Firefox saves a separate credential in site storage for that
HTTPS address and port. Anyone using this Firefox profile can manage synanc. Connecting a
new profile replaces the previous one. To revoke access and any unused setup code, run
`synanc ui --revoke`. Synanc rejects requests that are still uploading when you revoke
access. Actions already accepted can finish. To reconnect after revocation or clearing site data, run
`synanc ui --pin --no-open` and paste the new code into the dashboard.

The tab stays usable when the reader service is stopped. If Firefox starts before the
dashboard, a local service worker shows a waiting page and retries. It never caches library
data or queues actions. If you disabled service workers, reload the tab after login.
If a connection drops during an action, check the result before trying again.

The first pinned dashboard loaded its script separately. If its controls stay unresponsive
after an upgrade, reload the tab once. Firefox keeps the existing browser access. Newer
versions include the reconnect code in the page itself.

Run `synanc ui` to reopen the same address and verify its certificate. If you get another
certificate warning, check the fingerprint again before proceeding. If the port is in use
or the ten-year certificate expires, close the old tab, run `synanc ui --unpin` and repeat
setup for a fresh address and certificate. `--unpin` removes the dashboard login
job, certificate and browser access. The reader service and pairing are unchanged.

### Updates and service controls

The server and reader can be updated independently. See the [sync protocol](PROTOCOL.md)
for the compatibility rules and how the reader distinguishes ignored files from deletions.
Different releases that speak the same protocol sync normally. When the reader detects
a protocol mismatch, it tells you which side to update. Keep the saved pairing and try again afterward.

Tap **Show details** on a paired reader to see its build, protocol and the last server
version it received. Open **Help** in the dashboard to see the running server,
its protocol and the last reader build seen since startup. Earlier builds omit version
details.

After updating the checkout, run `just update-server`. You can also run the same commands directly.

```sh
cargo install --locked --path . --force
synanc install
synanc status
```

This restarts the service with the same library, address, certificate, reader token and hash cache.
It also updates the pinned dashboard if enabled, preserving its URL, certificate and browser access.
If activation fails, `synanc status` reports where an older server is still listening, even
if the address stayed the same. Retry `synanc install` and wait for `Ready` before pairing.
`synanc stop` stops the service until the next login or `synanc start`. `synanc uninstall`
removes both login jobs, the installed server copy, service settings and pinned dashboard credentials.
The CLI, books, reader pairing and digest cache remain.

The certificate, key, reader token and digest cache live in `~/Library/Application Support/synanc`
on macOS and `$XDG_STATE_HOME/synanc` on Linux (default `~/.local/state/synanc`). Keep this
directory private and outside the library. Each state directory belongs to one source directory.

For a foreground server, run `synanc "$HOME/Books" --listen 192.168.1.10:8787`.
Run `synanc pairing --listen 192.168.1.10:8787` in a second terminal with the same HTTPS
address. The foreground server defaults to `127.0.0.1:8787`. Use the same `--state-dir` on
both commands for a second library. The startup flag `--show-pairing` prints the long credential.

## Install the reader app

The ARM64 APK uses JDK 17 or 21, Android SDK Platform 35, Build Tools 35.0.0, the Android NDK
and Rust. Set `ANDROID_HOME` to the SDK directory and `ANDROID_NDK_HOME` to your unpacked NDK.
The latter defaults to `$ANDROID_HOME/ndk/31.0.16996043` (r31 beta 1, used on ARM64 Linux).
Gradle builds the native pairing library. For signed builds use Python 3.9+ and `just`.

### Set up the signing key once

On the machine where you want to build releases, run the following from the checkout.

```sh
rustup target add aarch64-linux-android
just signing-key
```

Enter a strong password at the `keytool` prompts. Back up the encrypted file
`~/.config/synanc-signing/reader.p12` and store its password separately. This key
signs app updates. It is independent of the laptop's TLS certificate and reader pairing.
For a different location, set `SYNANC_SIGNING_KEY` to an absolute path outside the
checkout before setup and each build. Keep it outside the synced book directory.

To change build machines, securely restore the same file on the new one. A new key
cannot update an existing installation. This also applies to a debug APK signed with
a different key. Uninstalling loses the reader index and saved pairing.

If you already installed a test build with `assembleDebug`, keep its original debug
keystore. To update that installation in place, set `SYNANC_SIGNING_KEY` to the
absolute path of that single-key keystore for `just update-reader`. Use its original
password. The signing tool accepts any single key alias. The updated app still uses
the debug signing identity. Choose a private release key before the first install on
a new reader.

`just apk` checks the package name, version name and build number in the APK against
Gradle's release metadata. It prompts for the password, signs a private copy and
checks the signed APK again before writing `target/synanc-reader.apk`.
Use `just apk --offline` with cached dependencies. The password goes directly to the
Android signing tools. Keep it out of repository files, Gradle properties and shell history.
For each new reader release, increase `versionCode` and set `versionName` in
`android/app/build.gradle.kts`. A server-only release needs no reader change.

### Install or update over Wi-Fi

Install Android SDK Platform Tools and put `adb` on your path. On a trusted network,
enable **Wireless debugging** in Android's developer options. This is separate from
pairing the synanc app with your library.

1. On first use, select **Pair device with pairing code**. Run
   `adb pair 192.168.1.20:41317` with the address and port from that dialog.
   Enter Android's code at the prompt.
2. Return to the main **Wireless debugging** screen. Use its **IP address & port**
   in the command below. This second port can change each time you enable debugging.

```sh
just install-reader 192.168.1.20:37123
```

For subsequent releases, finish any sync, enable wireless debugging and run the update
command with the current address. There is no need to run `just apk` first.

```sh
just update-reader 192.168.1.20:37123
```

Both commands keep an ADB shell open to the selected reader while building and signing.
Before sending the APK, synanc checks that the original connection is still live and
the Android user is unchanged. It verifies the installation afterward. Turn off wireless
debugging when done. For testing, a running emulator serial such as `emulator-5554` also works.

The update checks the installed synanc APK's signature and build number before
replacing it in place. It keeps the pairing and index. A different signer, a downgrade
or a changed APK with the same build number stops the update. If the connection drops,
check the reader's current address and run the command again. Synanc won't switch to
a new connection mid-install. An identical installed APK needs no further action.

Synanc allows one reader installation at a time per laptop user, across checkouts. If another
install is in progress, wait for it to finish and retry. Avoid installing the same app from
another computer, login or tool during an update. Those installations do not share the lock.

## Pair and sync

1. Connect the laptop and reader to the same Wi-Fi. Click **Pair reader** in the dashboard
   or run `synanc pairing` and leave the terminal open. On a reader with a saved laptop,
   tap **Settings** and then **Pair again** to replace it.
2. Tap Browse, select the laptop, enter the eight digits and tap Pair laptop. For manual entry,
   use the laptop's local hostname or Wi-Fi IP and the **temporary port** shown on the laptop.
   The reader switches to the HTTPS port automatically. Pairing checks access to the library
   before saving the new credentials. No books are copied yet.
3. Grant synanc all-files access. Select the volume and the book folder relative to that volume.
   For migration, choose the folder that already contains the Syncthing copy and pause Syncthing
   for that folder.
4. Tap Sync. Keep synanc in the foreground during the initial verification. The app keeps the
   screen awake. It first checks destination paths, then verifies or downloads files.

The overall bar counts completed work. Each path check, file to sync and old path to move or
clean up counts once. The total stays fixed for this run. A large book can take much longer
than a path check, so 50% complete may still leave most of the time ahead.
Each step shows its own count and, once enough measurements are available, a time estimate
based on this run. For a large file, the reader also shows how much it has read or downloaded.

Tap Cancel or leave the app to stop. Tap Sync again with the same folder to resume. The bar
starts over for the remaining work. The reader may first verify one interrupted file before
it can count that work. During this check the overall bar stays at zero and the dashboard
shows a one-file step. The reader can repeat path checks and restarts an interrupted file
from the beginning. It skips files already verified and recorded unless the laptop copy
changed or you selected **Recheck previously synced files**.

For later syncs, check the laptop and book folder on the main screen and tap **Sync**.
Tap **Settings** to change either one. You can sync directly from there or tap **Done**
to check the destination first. A Mac's local hostname usually survives an IP change.
If you saved an IP, run `synanc pairing` and use **Browse** in Settings to refresh the address.

Use Page Up and Page Down to move through long screens or the nearby laptop list.
If the reader's side buttons change the volume, enable **Use volume buttons to turn pages**
during pairing or in **Settings**. This applies only inside synanc.

Use separate destination folders. For example, if synanc already manages `Books`, it refuses
to manage `Books/Shelf` separately because both indexes could claim the same files.

The temporary pairing listener closes after one successful exchange, three attempts, two minutes
or cancellation. HTTPS keeps running. If you run out of time, start pairing again and browse again.
Keep the pairing tab open. If the dashboard loses contact with that tab for five seconds,
it ends the session. Use **Cancel pairing** for immediate cancellation. If credentials have
already been sent, Cancel reports that. If the reply is lost, the tab checks for a result
without keeping the code alive or repeating Cancel. The dashboard keeps the result until
the next pairing attempt or dashboard restart. If the result is unavailable, check the
reader or use **Revoke access** if you're unsure.
Close pairing before stopping, updating or uninstalling the service or revoking credentials.
This also applies to sessions opened in another dashboard or terminal.
If a firewall blocks the temporary port, select Use a long code. Enter the normal HTTPS address
and port (for example `Study-Mac.local:8787`) and the output of `synanc pairing --print-only`.
Keep that 64-character credential secret. It grants read access to the entire collection.
Redirecting `synanc pairing` now skips discovery but still opens a short-code session.

### How pairing establishes trust

Browse uses Bonjour on macOS and the optional `avahi-publish-service` command and Avahi daemon
on Linux. It publishes the service name, host and both ports while pairing. It needs a
non-loopback IPv4 listener. The temporary listener binds to the same IP as HTTPS.

Discovery only suggests an address. The laptop and reader use the same pinned revision of
[1Password's CPace library](https://github.com/1Password/cpace) to confirm that both know the
eight digits without transmitting them. Each attempt uses a fresh exchange. After key confirmation,
the laptop sends the HTTPS port and long credential encrypted with ChaCha20-Poly1305 under a
key derived with HKDF-SHA256. The reader saves the long credential in app-private preferences.

That credential contains the SHA-256 fingerprint of the laptop's self-signed certificate and
a random 128-bit token. The reader checks the exact certificate before sending the token.
The server requires the token for every listing and download. Sync runs on request over Wi-Fi.

## Replace a reader

If a reader is lost or the code is exposed, click **Revoke access** on the laptop and confirm.
Then use **Pair reader** for each reader you still use. To revoke access and start a pairing
session from the terminal, run the following command.

```sh
synanc pairing --rotate
```

Rotation takes effect when the session opens, even if you cancel it. To revoke access with
the service stopped, use `synanc pairing --rotate --print-only` and keep its output private.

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
skipped. To exclude files, use **Ignore rules** or put a `.synancignore` file at the source
root. It uses gitignore patterns and is excluded from the collection itself. This example
excludes Finder and Syncthing metadata.

```gitignore
.DS_Store
._*
.stfolder
.stignore
.stversions/
.syncthing.*.tmp
```

### Names on Android

Reader 0.2.2 and later use full-width equivalents for `"`, `*`, `:`, `<`, `>`, `?`,
`\` and `|` in file and folder names. For example, `Shelf: A/What?.epub` becomes
`Shelf： A/What？.epub`. ASCII control characters and trailing spaces become visible symbols.
Trailing periods become full-width periods. Laptop names stay unchanged. Write ignore
rules using the laptop names.

If an earlier sync stopped with "Operation not permitted" while moving a download,
update the reader in place to 0.2.3 or later. Remove temporary ignore rules for the affected names.
Keep the same book folder and leave **Recheck previously synced files** off to reuse
completed checks. The existing server and pairing still work.

If two laptop names would share a reader path, the reader stops before transfers.
It also checks that each name fits 255 UTF-8 bytes and the full path fits 4095 bytes.
Rename one of the conflicting names on the laptop or shorten the long path.
An unrecognized file already at a translated path must match the book to be adopted.
If it differs, move it aside on the reader and retry.
When the translated path is free, synanc can move a verified copy from the original
spelling. It leaves differing originals and reader-only sidecars in place.
If you ignore the book after its original has moved into staging, the reader finishes
the rename to the translated path and leaves that copy unmanaged.

### First sync and recovery

On first sync the reader compares existing files by size and SHA-256. It adopts identical
copies. At an exact laptop path it replaces a differing file with the laptop version.
Translated names have the extra checks described above. A download goes into a staging
directory on the selected volume. The app verifies the length and digest before renaming
the file into place. A retry downloads an interrupted file from its beginning.

The reader can remove a copy only after it has installed or adopted that path. Before
transfers start, it saves the names of new files it plans to create at empty locations.
It keeps that list until a sync succeeds and journals the individual operation in progress.
If a file appears at a planned location, sync stops even if the contents match. Set the
file aside on the reader and retry. This protects the other planned locations too, even if
an unrelated download fails first.
It also reserves names vacated by a move or removal until the sync succeeds. This includes
managed copies it discovers are missing, for example after you move a conflicting folder aside.
On a case-insensitive card, a reservation also protects other spellings of the same file.
Older reader versions could combine distinct names in one reservation. After an upgrade, those
older reservations keep their broader protection until a sync succeeds.

During a rename or removal, the reader moves the book into staging before forgetting its old
path. After an interruption it rechecks an unstaged source and gives up the old name if the
book is missing or different. Once staged, the book can finish moving without touching a new
file at the old name. If the laptop restores the old path before the sync completes and a reader
file has taken its place, sync stops until you move that file aside.

For a laptop rename, the destination may disappear, become ignored or turn into a directory
during an interruption. The reader keeps the staged copy available for the new layout.
It can still move the book locally even if the laptop changed its name again.

Keep the hidden `.synanc-*` staging folder in place. If it disappears, the reader rebuilds
its index by checking matching files and leaves unrecognized copies alone. An upgrade from
an older index also preserves files whose ownership was unclear after an interruption.

Later syncs compare one laptop manifest with the reader's private SQLite index. The laptop hashes
only files whose metadata changed. Before publishing the manifest, it rechecks the metadata of
the files, directories and ignore rules it used. If a change interrupts the scan, let the laptop
finish updating the library and sync again. The reader trusts previously installed
files and fetches changed content. Select "Recheck previously synced files" to repair books
edited or deleted on the reader.

After a sync, tap **Show details** to see where the last attempt spent time, even if it
stopped early. Manifest time includes the laptop scan, transfer and parsing. Local
checks count bytes read to verify books. Downloads count received book bytes and include
hashing and writing to staging. Planning and files covers path checks, moves and removals.
Index and setup includes opening the folder and SQLite operations. The times do not overlap.
The breakdown disappears when you start another sync, pair again or recreate the screen.
It contains no filenames and is neither saved nor sent to the laptop.

For a rename or move to a new path, synanc checks the old managed copy against the laptop's
digest. If it matches, synanc moves the file locally after the downloads finish. Missing or
changed copies are downloaded. Removing a laptop file removes its previously managed copy.
Newly ignored files and reader-only files, such as annotation sidecars, stay where they are.
If a directory and a file need the same name, sync stops at the conflict. Move the conflicting
file or directory somewhere safe on the reader, then sync again to install the new layout.

## Test

[CI](.github/workflows/ci.yml) runs on pushes to `main` and on pull requests.
You can also start it from the Actions tab on GitHub.
Both the macOS and Linux jobs test the Rust server.
The Linux job also runs rustfmt and Clippy, builds the Android APKs and runs
`just test`, `just test-compat` and `just test-signing`.

`just test` runs the Rust, Python and Android host suites, including real loopback syncs.
Run `just test-dashboard`, `just test-storage` and `just test-device` locally for the
Firefox, isolated volume and device checks described below.
The [sync correctness trials](verification/reader-recovery/report.md) summarize the
catalog and reader checks, the fixes they led to and their limits.

`just test-compat` builds both sides at the last pre-versioning commit (`7cc8e18`)
and from the current checkout. Keep that commit in local Git history. Add `--offline`
to use cached dependencies. In each upgrade order, it starts with both older builds,
updates one side, interrupts a sync after publication but before the index commit,
then updates the other side and resumes. The tests reuse the original credential,
library, Android SQLite database and destination. Before retry, the reader must reject
an incompatible empty manifest without losing its pending addition or retiring managed
files. Each mixed pair also tests short-code pairing, runs generated sync histories
over HTTPS and completes an interrupted 1,000-file update.

`just test-signing` checks that mismatched and debuggable APKs are rejected, then signs
both releases and verifies each against the disposable key's certificate. It builds in temporary
directories and leaves any personal key and release APK alone. Both checks accept
`--offline` and run without a device.

Run `cargo test --locked` for the server. To exercise the dashboard in Firefox on Linux,
build the release binary and run `python3 tests/dashboard_browser.py` from the repository
root. This requires Bubblewrap and Firefox or Firefox ESR. It uses an isolated network, a
temporary browser profile, synthetic books and a stub service manager. It also restarts
Firefox and the pinned dashboard in both orders, checks recovery after a lost reply and
tests rejection of a different certificate on the same port.

From the repository root, run the following to test
the Kotlin sync engine against the Rust server over loopback. No emulator is needed.

```sh
cargo build --release --locked
SYNANC_TEST_SERVER="$PWD/target/release/synanc" ./android/gradlew -p android testDebugUnitTest
```

The tests cover a 5,000-file first sync on an empty reader, rebuilding the index from a surviving
card, a one-book addition and an interrupted 1,000-file update with nested additions, moves,
edits and removals. They check that a retry after a server restart only fetches unfinished work.

The host tests use temporary directories and a real SQLite catalog on the server. The reader
tests use an in-memory index for generated histories and Robolectric for the Android SQLite
index. The first run downloads an Android 14 test runtime. Tests interrupt transfers and index
writes, including recovery of an interrupted move. They check both sides of SQLite commits
and all 18 combinations of two rename targets (empty, matching or different) and an unrelated
download succeeding or failing.

The storage tests hide a destination during a write and exercise invalid paths. On Linux
with Bubblewrap, a system JDK and unprivileged user namespaces, enable the extra volume
checks with the command below. They fill a private 2 MiB tmpfs midway through a replacement,
try read-only staging and force an atomic rename across mounts. Each case checks the old
book, deferred deletion, reader notes and retry. No device or spare partition is needed.

```sh
SYNANC_STORAGE_TESTS=1 ./android/gradlew -p android testDebugUnitTest --tests '*.StorageFailureTest'
```

### Rehearse a sync on Android

Use a running ARM64 Android 11 or newer emulator, Python 3.9+ and `adb` on the laptop.
Run this command from the checkout with the emulator's serial.

```sh
just test-device --emulator emulator-5554
```

The script installs a separate test package, `dev.synanc.reader.probe`. It refuses to
replace an existing installation. It uses its own app-specific external storage and
SQLite database, with no all-files permission. It runs a temporary loopback server and
pairs through ADB reverse tunnels. Each phase opens a fresh process. The script removes
its tunnels, package and test data on exit. If the device disconnects during cleanup,
remove the test package before retrying. Leave the regular synanc app installed.

The test adopts synthetic books, checks a warm sync and adds a 1 MiB book with punctuation
that needs translation on Android. It then adds, moves, replaces and deletes files in
a batch. Finally it cancels a replacement after a partial download, checks that the old
book and a pending deletion survived, retries and checks another warm sync. Each phase
compares file names and contents, including reader notes, with the expected tree.
The independent audit reads the test files again outside the reported timings.
Add `--books 5000 --batch 1000` for a larger run.

For a reader already connected over wireless ADB, substitute its IPv4 address and ADB
port for the example below. Use `--removable` to require a mounted card. By default the
test uses primary storage. To measure Wi-Fi without the ADB tunnel, add
`--wifi-host 192.168.1.10` with the laptop's actual private LAN address. This exposes the
temporary test server and pairing listener on that interface during the run.

```sh
just test-device --wireless 192.168.1.20:37123 --removable
```

If Android reports that the probe process crashed immediately after installation, retry with
`--wait-after-install`. This adds a 12-second pause before pairing. It helped on a Boox Go 7.
The test still fails on any crash and never retries a sync automatically.

This exercises the Android sync engine, CPace pairing, HTTPS and SQLite. The regular app's
permission prompt, shared book folder, discovery and cancellation on leaving the screen
need a separate check. Run `python3 -B tests/test_device_sync.py` to check device selection
and cleanup without connecting to Android.

### Exercise more sync histories

The default tests generate 32 Rust catalog histories and 64 Kotlin histories per reader test.
The batch tests check files and transfers against an independent model after each update.
The recovery tests interrupt a rename, change the laptop and reader independently, then retry.
They also remove the remaining laptop files to check that reader-only copies survive cleanup.
The loopback suite runs four reader histories over HTTPS.

To run a longer sample from the repository root, choose a positive case count.

```sh
SYNANC_TEST_CASES=2000 cargo test --locked --test catalog_history
SYNANC_TEST_CASES=2000 ./android/gradlew -p android testDebugUnitTest \
    --tests '*.HistoryTest' --tests '*.RecoveryTest'
```

To replay a failure, use the same revision and set `SYNANC_TEST_SEED` to the reported number.
With no case count, this runs one history. The Rust and Kotlin generators use separate sequences.
The last command replays a reader history against the release server built above.

```sh
SYNANC_TEST_SEED=48 cargo test --locked --test catalog_history
SYNANC_TEST_SEED=25 ./android/gradlew -p android testDebugUnitTest \
    --tests '*.HistoryTest' --tests '*.RecoveryTest'
SYNANC_TEST_SEED=25 SYNANC_TEST_SERVER="$PWD/target/release/synanc" \
    ./android/gradlew -p android testDebugUnitTest --tests '*.ServerTest.generatedHistoriesOverHttps'
```

The seed reproduces the edits. Filesystem timing can still vary between runs. For a failed reader
assertion, `HistoryTest` also tries removing batches and reports a shorter history if the same
assertion fails with the same message.
