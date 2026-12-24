# Reader recovery verification trial

## Scope and setup

The source baseline was commit 31c9883. The fixes are in commit f11653a.
I used Specular Lite 1.7.1 with TLC 1.8.0 and a local single-reader TLA+
model. The investigated code is Android Sync.kt and its SQLite index in
Index.kt. All reproductions used disposable files in Android host tests.
No reader, real book collection, or external verification service was used.

The question was whether a reader-only file remains safe when a move or
removal, a SQLite commit, another failure and a changed laptop manifest occur
in different attempts. I also checked progress when a staged move's obsolete
destination is occupied.

## Confirmed findings and repairs

1. A retry after interrupted journal recovery could clear the old ownership
   row while the laptop no longer requested that name. If a later transfer
   failed, a subsequent manifest restoring the name could treat a reader-only
   file there as first contact and overwrite it. The failing
   IndexTest.failedRecoveryKeepsTheVacatedNameProtectedUntilSyncCompletes
   reproduced the overwrite after reopening SQLite for moves and removals.
   InstallPlan.protectVacatedName now persists the reservation even when that
   manifest omits the name.
2. The same loss was possible after an ordinary move or removal completed
   before another operation failed. The failing
   IndexTest.aCompletedMoveKeepsItsOldNameProtectedUntilTheBatchCompletes and
   IndexTest.aCompletedRemovalKeepsItsOldNameProtectedUntilTheBatchCompletes
   reproduced it. The reader now reserves each old name immediately after
   staging the file, while the journal still permits recovery if that write
   fails. A successful sync clears the reservations.
3. A staged move could remain blocked by a reader file at its old target even
   after the laptop dropped that target. The failing
   IndexTest.aDroppedMoveTargetDoesNotBlockTheCurrentLibrary reproduced the
   stall. Recovery now redirects the staged copy into its private area, then
   reuses it for the current path. The both-names-reused test still requires
   a conflict when the laptop continues requesting the occupied target.

These findings affect the reader's local files and progress. They do not
provide a path for the server to modify the laptop library.

## Checks

The baseline MC_hunt_name.cfg, MC_hunt_retry.cfg, MC_hunt_target.cfg and
MC_normal.cfg all produced counterexamples. The corrected model exhausted
all 7,884 distinct states reachable with up to four interruptions in each
of its three safety hunts. Its normal-completion configuration exhausted
196 distinct states with up to two interruptions. The structural model also
exhausted 7,884 states. None of those corrected-model checks reported an
invariant failure. Three negative controls produced witnesses for
publication, restoration and conflict, so the checked properties were
exercised in reachable states.

The full just test suite passed after the final regression tests, covering
Rust, Python, Android SQLite and Android-to-server loopback. The optional
StorageFailureTest ran four cases with no skips or failures. The APK build
passed. Focused regressions were run before repair and failed at the
predicted assertions or conflict.

The trial used a 512 MiB Java heap, one TLC worker, a 256 MiB scratch
filesystem and a 75-second outer limit for each check. Tool installation,
models and logs occupied about 18 MiB. The VM had 161 GiB free throughout.
A 100 GiB allocation and VM memory change were unnecessary for Lite.

## Limits and model correction

This is finite exploration of an abstraction, not a proof about all device
behavior. It excludes actual power-loss durability, concurrent writer
races, folder and Unicode aliases, content transfer, and macOS or Boox
execution. Specular Lite did not run implementation trace validation.
The SQLite tests provide separate code-level reproduction of the findings.

An early invariant treated a byte-identical replacement of an unstaged
source as distinguishable. The implementation only compares size and
SHA-256 at that point, so this was a model/property error. The final model
treats that replacement as intact until the source has been staged or its
ownership row released. The project's documented contract has the same
limit. A replacement after staging remains protected even if its contents
match the original.

See modeling-brief.md, brief-coverage.md and the TLA+ files for the state
abstraction, action boundaries, configurations and exact properties.
The results folder retains the principal TLC logs and counterexamples.
This trial did not scan the rest of the codebase and does not certify
that other recovery paths are bug-free.

## Reproduce the model checks

Set LITE to the installed Specular Lite skill directory, then work from
this report's directory. Each command needs a fresh log path.

    python3 "$LITE/scripts/prepare.py"
    python3 "$LITE/scripts/tlc.py" check MC.tla --config MC_hunt_name.cfg --heap 512m --workers 1 --log /tmp/synanc-original-name.log
    python3 "$LITE/scripts/tlc.py" check MC_fixed.tla --config MC_hunt_name.cfg --heap 512m --workers 1 --log /tmp/synanc-fixed-name.log
    python3 "$LITE/scripts/tlc.py" check MC_normal.tla --config MC_normal.cfg --heap 512m --workers 1 --log /tmp/synanc-original-normal.log
    python3 "$LITE/scripts/tlc.py" check MC_fixed_normal.tla --config MC_normal.cfg --heap 512m --workers 1 --log /tmp/synanc-fixed-normal.log

An invariant failure from the original model is expected. Read its trace
with read_tlc.py, then compare it with the SQLite regression tests. The
fixed model commands should complete with no invariant failure. The other
hunt configurations can be substituted with MC_hunt_retry.cfg and
MC_hunt_target.cfg.
