# Sync correctness trials

These are historical results. The executable regression tests live with the Rust
catalog and Kotlin reader. Run them with `just test`. To inspect the first trial's
TLA+ files and traces, start with `git ls-tree -r 2f95223 verification/reader-recovery`.
Later experiments kept their working files outside Git.

## Reader recovery at 31c9883

An interrupted move or removal could give up its old name too early. Another
failure followed by a laptop rollback could then overwrite a new reader file.
A staged move could also stall at a destination the laptop no longer wanted.
Commit `f11653a` fixed both problems and added SQLite regressions in `IndexTest`.
The corrected safety checks each explored 7,884 distinct states with up to four
interruptions. The completion check explored 196 states. An unstaged replacement
with identical size and digest was indistinguishable from the original book,
so the trial discarded a counterexample that assumed otherwise.

## Catalog and reader ownership at 2f95223

- Moving a book between directories during a walk could make it disappear
  from the manifest. Two edits could mix editions, and ignoring a book just
  before removing it could omit its protection. Commit `884bd00` added a final
  metadata check and Rust tests that inject edits throughout a real scan.
  The corrected two-name check explored 23,507 states with up to three edits.
- After a file/folder change or a missing book, a failed sync could forget
  that a name was vacant. A retry could then replace a new reader file.
  Commit `942280b` protects these names through repair, moves and cleanup.
- Two distinct names can have the same Unicode case mapping. A reservation
  could block an unrelated adoption or a move could stall at an obsolete
  spelling. Commit `194d481` distinguishes new reservations while retaining
  the protection of older plans. See `IndexTest`, `SyncTest` and `SpellingTest`.
  The corrected ownership check explored 2,504 states with up to three stops.

## Limits

Specular Lite 1.7.1 and TLC 1.8.0 explored bounded abstractions. The corrected
checks found no further violations within those bounds. Lite skipped automated
trace validation. Reproductions used temporary files and host tests. The catalog
check assumes relevant changes leave distinguishable metadata. The reader check
assumes one writer during each operation and atomic database commits. Host tests
separately exercised SQLite upgrades and simulated card naming behavior. These
trials did not test sudden power loss, macOS or a physical reader.
