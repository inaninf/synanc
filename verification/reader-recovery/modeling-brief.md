# Reader journal investigation

Baseline 31c9883dc6ca80d256aa9c603aefdff81be645b3, clean tree, git archive.
Specular Lite 1.7.1. Category A, one authoritative laptop and one reader.
The trial used synthetic books and did not access ADB, real files or services.

## Contract and scope

README.md 294-318 and PROTOCOL.md 71-89 distinguish first contact from a
vacant name reused during interrupted sync. The reader should stop on a
conflict if the laptop restores the old name during recovery. A different
reader file should survive. After the original has been staged, an identical
replacement must not silently become managed. A completed sync ends temporary
protection. The laptop may supply a different manifest on each new attempt.
A fresh binding may replace existing files. Each managed path can be retired
independently.

## Scenarios

* Move a verified file to a planned vacant destination, or remove it. Interrupt
  before or after the filesystem rename, index writes or clearing the journal.
* While stopped, allow the laptop to restore or drop the source path and allow
  the user to put different or identical bytes at a vacated name. Permit more
  interruptions, including after recovery commits but before the batch succeeds.
* Let another reader file take a move target. Compare a still-requested target
  with a dropped target. Check whether a conflict there is intentional.

## Mechanisms and failure boundaries

Paths below refer to android/app/src/main/java/dev/synanc/reader/.
Sync.kt 246-317 prepares vacant names and authorizes first contact. Lines
318-434 implement publication, recovery, redirection and retirement. Lines
496-510 and 640-668 split journaling, staging, forgetting, publication,
recording and clearing. Lines 534-608 recover before planning and consulting
the index. Index.kt 137-239 persists each row separately except transaction
blocks. RecoveryTest.kt 177-387 and IndexTest.kt 288-502 cover previous
retries. Relevant history includes b241546, 3510b76 and 9a20c62.

## Assumptions

Model the current journal, a single root, distinct regular paths and stable
storage between commits. Atomic file operations, durable SQLite commits, no
writes by other apps during sync. Failures can stop a step before its effects
or after them. No raw device write reordering or media loss. The critical
prefix ends at the next authorization at the old name, a conflict or handoff
to the rest of sync. No claim about later independent batches, content
hashing, bytes in transit, Unicode aliases, layout changes, ignored paths,
older schema migrations, Android scheduling or server correctness.

## Properties and questions

Check types, conservation of the moving book and lack of unrelated target
overwrite. Check that recovery does not grant first-contact authority over
a reader replacement. Check that the old path can be restored if empty.
Separately investigate a possible unnecessary stop at a dropped target.
No unconditional liveness claim. Repeated interruption and an unresolved
conflict can legitimately prevent success. Inspect reachability witnesses.
Confirm each proposed defect by replaying with the shipping Kotlin and
reopening SQLite. The target is useful mistakes, not a correctness proof.

Model refinement: an unstaged byte-identical replacement cannot be distinguished
from the original by the implementation's hash check. The invariant only protects
a distinct new reader file before staging, and either kind of replacement after
staging or relinquishing the old index row. The failed attempt to demand more
was a model/property mismatch, not an implementation defect.
