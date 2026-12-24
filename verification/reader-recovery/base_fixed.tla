-------------------------------- MODULE base_fixed ---------------------------------
EXTENDS Naturals
\* Sync.kt after the recovery fixes. One journal operation, through the next
\* decision about the source. The two names are distinct, regular, never ignored.
VARIABLES kind, pc, pending, source, row, staged, target, held, recorded,
          redirected, reserved,
          restore, requested, extra, warned

disk == <<source, row, staged, target, held, recorded, redirected>>
snapshot == <<restore, requested, extra>>
vars == <<kind, pc, pending, disk, reserved, snapshot, warned>>
foreign == source \in {"note", "twin"}
occupied == target = "note"

\* Sync.kt:496-509,640-656. Reachable right after writing the intent.
\* A move's destination is already in creations (Sync.kt:254-268,608-615).
Init ==
    /\ kind \in {"move", "remove"}
    /\ pc = IF kind = "move" THEN "invalidate" ELSE "stage"
    /\ pending = TRUE /\ source = "book" /\ row = "trusted"
    /\ staged = FALSE /\ target = "empty" /\ held = FALSE
    /\ recorded = FALSE /\ redirected = FALSE /\ reserved = FALSE
    /\ restore = FALSE /\ requested = (kind = "move") /\ extra = TRUE /\ warned = FALSE

\* Sync.kt:650-655. Invalidating the source commits before staging.
Invalidate ==
    /\ pc = "invalidate"
    /\ row' = "invalid" /\ pc' = "stage"
    /\ UNCHANGED <<kind, pending, source, staged, target, held, recorded,
                  redirected, reserved, snapshot, warned>>

\* Sync.kt:505,654. Rename to moving or retired, before forgetting the source row.
Stage ==
    /\ pc = "stage"
    /\ source' = "empty" /\ staged' = TRUE /\ pc' = "reserveVacated"
    /\ UNCHANGED <<kind, pending, row, target, held, recorded, redirected,
                  reserved, snapshot, warned>>

\* Sync.kt:505-508,654-657. The reservation commits after the file rename
\* and before the journal can be cleared. Recovery handles a stop in between.
ReserveVacated ==
    /\ pc = "reserveVacated" /\ pc' = "forget" /\ reserved' = TRUE
    /\ UNCHANGED <<kind, pending, disk, snapshot, warned>>

\* Sync.kt:324-329,429-432. Forgetting neither publishes nor unlinks.
Forget ==
    /\ pc = "forget"
    /\ row' = "gone"
    /\ pc' = IF kind = "move" THEN "publish" ELSE "delete"
    /\ UNCHANGED <<kind, pending, source, staged, target, held, recorded,
                  redirected, reserved, snapshot, warned>>

\* Sync.kt:318-328,384-407. A redirected move publishes to a private name.
Publish ==
    /\ pc = "publish"
    /\ IF redirected
       THEN /\ pc' = "record" /\ held' = TRUE /\ staged' = FALSE
            /\ UNCHANGED target
       ELSE IF occupied
       THEN /\ pc' = "targetConflict" /\ UNCHANGED <<target, staged, held>>
       ELSE /\ pc' = "record" /\ target' = "book" /\ staged' = FALSE
            /\ UNCHANGED held
    /\ UNCHANGED <<kind, pending, source, row, recorded, redirected,
                  reserved, snapshot, warned>>

\* Sync.kt:328,430-432. Committed record or unlink precedes clearing intent.
Record ==
    /\ pc = "record" /\ pc' = "clear" /\ recorded' = TRUE
    /\ UNCHANGED <<kind, pending, source, row, staged, target, held, redirected,
                  reserved, snapshot, warned>>
Delete ==
    /\ pc = "delete" /\ pc' = "clear" /\ staged' = FALSE
    /\ UNCHANGED <<kind, pending, source, row, target, held, recorded, redirected,
                  reserved, snapshot, warned>>

\* Sync.kt:341,409,507,656. Other work can still fail after journal cleanup.
Clear ==
    /\ pc = "clear" /\ pc' = "handoff" /\ pending' = FALSE
    /\ UNCHANGED <<kind, disk, reserved, snapshot, warned>>

\* Sync.kt:346-359,394-427. A staged or published source has been vacated.
\* A changed or missing unstaged source cannot be verified either.
Published == kind = "move" /\ ~staged /\ row = "gone"
Intact == ~staged /\ row # "gone" /\ source \in {"book", "twin"}
CheckTarget == kind = "move" /\ ~staged /\ ~Published /\ requested /\ occupied

\* Sync.kt:285-303,354-357,398-422. Recovery reserves a relinquished name
\* until a completed sync, even when the latest manifest omits it.
Recover ==
    /\ pc = "recover"
    /\ IF CheckTarget
       THEN /\ pc' = "targetConflict" /\ UNCHANGED <<reserved, warned>>
       ELSE IF ~Intact /\ restore /\ foreign
       THEN /\ pc' = "sourceConflict" /\ warned' = TRUE /\ UNCHANGED reserved
       ELSE /\ reserved' = (reserved \/ ~Intact)
            /\ pc' = IF kind = "move" /\ staged /\ (redirected \/ ~requested)
                     THEN "redirect"
                     ELSE IF staged THEN "forget"
                     ELSE IF kind = "move" THEN "commit"
                     ELSE IF Intact THEN "clear" ELSE "abandon"
            /\ UNCHANGED warned
    /\ UNCHANGED <<kind, pending, disk, snapshot>>

\* Sync.kt:383-392,402-407. Change the journal's target to a private held
\* name before moving the only staged copy. A stop can re-enter this branch.
Redirect ==
    /\ pc = "redirect" /\ pc' = "forget" /\ redirected' = TRUE
    /\ UNCHANGED <<kind, pending, source, row, staged, target, held, recorded,
                  reserved, snapshot, warned>>

\* Sync.kt:356-357. Unstaged unverified removal has separate forget and clear.
Abandon ==
    /\ pc = "abandon" /\ row' = "gone" /\ pc' = "clear"
    /\ UNCHANGED <<kind, pending, source, staged, target, held, recorded,
                  redirected, reserved, snapshot, warned>>

\* Sync.kt:361-375,420-426; Index.kt:137-146. Reconcile published move or
\* abandon an unstaged one in the same transaction as clearing the intent.
Commit ==
    /\ pc = "commit" /\ pc' = "handoff" /\ pending' = FALSE
    /\ row' = IF Intact THEN "trusted" ELSE "gone"
    /\ recorded' = (target = "book" \/ held)
    /\ UNCHANGED <<kind, source, staged, target, held, redirected, reserved,
                  snapshot, warned>>

\* Sync.kt:275-282,534-542,582-604. Stop at the first authorization.
\* If the name is empty, prepare/authorize can reserve it and install.
Handoff ==
    /\ pc = "handoff"
    /\ IF ~restore
       THEN /\ pc' = (IF extra THEN "otherWork" ELSE "done") /\ UNCHANGED warned
       ELSE IF row # "gone"
       THEN /\ pc' = "managed" /\ UNCHANGED warned
       ELSE IF source = "empty"
       THEN /\ pc' = "create" /\ UNCHANGED warned
       ELSE IF reserved
       THEN /\ pc' = "sourceConflict" /\ warned' = TRUE
       ELSE /\ pc' = "firstContact" /\ UNCHANGED warned
    /\ UNCHANGED <<kind, pending, disk, reserved, snapshot>>

\* Stop between durable operations, after a conflict, or during another
\* transfer before plan.finish (Sync.kt:608-668). A new manifest arrives.
\* No arbitrary edits to an already settled, still-managed book.
End == pc \in {"managed", "create", "firstContact"}
Restart ==
    /\ ~End /\ pc # "handoff" /\ pc # "done"
    /\ restore' \in BOOLEAN
    /\ requested' \in (IF kind = "move" THEN BOOLEAN ELSE {FALSE})
    /\ extra' \in BOOLEAN
    /\ source' \in CASE source = "empty" /\ ~staged /\ row # "gone" -> {"empty", "note"}
                      [] source = "empty" -> {"empty", "note", "twin"}
                      [] source = "book" /\ pending -> {"book", "empty", "note"}
                      [] OTHER -> {source}
    /\ target' \in IF kind = "move" /\ target = "empty" THEN {"empty", "note"} ELSE {target}
    /\ pc' = IF pending THEN "recover" ELSE "handoff"
    /\ UNCHANGED <<kind, pending, row, staged, held, recorded, redirected,
                  reserved, warned>>

Step == Invalidate \/ Stage \/ ReserveVacated \/ Forget \/ Publish \/ Record \/ Delete \/ Clear
        \/ Recover \/ Redirect \/ Abandon \/ Commit \/ Handoff
Next == Step \/ Restart

Types ==
    /\ kind \in {"move", "remove"} /\ source \in {"book", "empty", "note", "twin"}
    /\ row \in {"trusted", "invalid", "gone"} /\ target \in {"book", "empty", "note"}
    /\ \A b \in {pending, staged, held, recorded, redirected, reserved,
                    restore, requested, extra, warned} : b \in BOOLEAN
    /\ pc \in {"invalidate","stage","reserveVacated","forget","publish","record","delete","clear","handoff",
               "recover","redirect","abandon","commit","targetConflict",
               "sourceConflict","otherWork",
               "managed","create","firstContact","done"}

\* README.md:299-313. No staging loss, title confusion or ownership of a note.
SoundJournal == /\ staged => pending /\ source # "book"
                /\ held => ~staged
                /\ recorded => (target = "book" \/ held)
                /\ (kind = "move" /\ ~pending /\ target = "book") => recorded
RestoreEmpty == (pc = "create") => (restore /\ source = "empty" /\ row = "gone")
ProtectedReader == source = "note" \/ (source = "twin" /\ (staged \/ row = "gone"))
PreserveReader == ProtectedReader => pc \notin {"firstContact", "managed"}
KeepConflict == warned => pc \notin {"firstContact", "managed"}
DroppedTarget == (pc = "targetConflict") => requested
=============================================================================
