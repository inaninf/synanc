# Model coverage

The model includes one root, one managed source, one planned move target, a
single journal operation and one optional later transfer. The laptop can
restore or drop the source on each retry. The reader can replace the old name
or target while sync is stopped. Data values are empty, original book,
different reader note and byte-identical replacement.

- Types, SoundJournal and RestoreEmpty are enabled in MC.cfg and every hunt.
- PreserveReader is enabled in MC_hunt_name.cfg and MC_normal.cfg. It excludes
  an unstaged byte-identical replacement because the hash check cannot tell it
  from the original source.
- KeepConflict is enabled in MC_hunt_retry.cfg. It covers a later manifest
  after a conflict, a dropped request and another incomplete batch.
- DroppedTarget is enabled in MC_hunt_target.cfg. It checks that a move stops
  on a target conflict only while the laptop still requests that name.
- NeverPublish, NeverRestore and NeverConflict are negative controls. Each
  configuration produced a witness for its corresponding reachable state.
- MC_normal.tla and MC_fixed_normal.tla allow stops only after the current
  journal operation finishes. They distinguish ordinary completion from
  journal recovery.

The safety checks explore up to four interruptions in the main configurations
and two in MC_normal.cfg. A stop can occur at each modeled file rename and
index write boundary. The model excludes raw power-loss durability, concurrent
writes during sync, Unicode and case aliases, folder conflicts, network
transfer, server catalog changes and the reader UI. The redirect journal may
be interrupted before its private file move, while the model abstracts the
private path to a held flag. Android tests cover redirect recovery, SQLite
reopening and file/folder layouts separately.
