---- MODULE BatchOutcome ----
EXTENDS Integers, Sequences, FiniteSets

CONSTANT KeepEarlierFailures
VARIABLES outcomes, processed, failures, phase, accepted
vars == <<outcomes, processed, failures, phase, accepted>>

\* Two ordered specifications cover failure followed by success and the reverse.
\* A missing TLC module is a failure without starting a process.
Outcomes == {"pass", "fail", "missing"}
FailedPrefix == {i \in 1..processed : outcomes[i] # "pass"}

Init == /\ outcomes \in [1..2 -> Outcomes]
        /\ processed = 0
        /\ failures = 0
        /\ phase = "running"
        /\ accepted = FALSE

Process == /\ phase = "running"
           /\ processed < 2
           /\ processed' = processed + 1
           /\ failures' = (IF KeepEarlierFailures THEN failures ELSE 0)
                          + (IF outcomes[processed + 1] = "pass" THEN 0 ELSE 1)
           /\ UNCHANGED <<outcomes, phase, accepted>>
Finish == /\ phase = "running"
          /\ processed = 2
          /\ phase' = "finished"
          /\ accepted' = (failures = 0)
          /\ UNCHANGED <<outcomes, processed, failures>>

Next == Process \/ Finish
Spec == Init /\ [][Next]_vars

TypeOK == /\ outcomes \in [1..2 -> Outcomes]
          /\ processed \in 0..2
          /\ failures \in 0..2
          /\ phase \in {"running", "finished"}
          /\ accepted \in BOOLEAN
FailuresAccumulate == failures = Cardinality(FailedPrefix)
BatchRequiresEverySuccess ==
    phase = "finished" => (accepted = (\A i \in 1..2 : outcomes[i] = "pass"))
====
