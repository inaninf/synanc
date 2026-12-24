--------------------------------- MODULE MC_fixed_normal ----------------------------------
EXTENDS base_fixed
CONSTANT MaxStops
VARIABLE stops

MCInit == Init /\ stops = 0
Waiting == pc \in {"targetConflict", "sourceConflict", "otherWork", "done"}
MCNext == \/ Step /\ UNCHANGED stops
          \/ stops < MaxStops /\ ~pending /\ Restart /\ stops' = stops + 1
          \/ (End \/ Waiting) /\ UNCHANGED <<vars, stops>>

\* Negative controls. These should each fail, independently.
NeverPublish == ~(stops >= 1 /\ pc = "handoff" /\ recorded)
NeverRestore == ~(stops >= 2 /\ pc = "create")
NeverConflict == ~(stops >= 2 /\ warned /\ pc = "sourceConflict")
=============================================================================
