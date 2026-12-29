---- MODULE EvidencePublication ----
EXTENDS Naturals, FiniteSets

CONSTANTS RequireWholeBatch, ValidateRestoredInputs
VARIABLES scenario, phase, completed, published, consumed

vars == <<scenario, phase, completed, published, consumed>>
Jobs == {1, 2}
Scenarios == {"unchanged", "changed", "lateFailure", "cancelled", "publishFailure", "disabled"}
Current == IF scenario = "unchanged" THEN 1 ELSE 2

Init == /\ scenario \in Scenarios
        /\ phase = "previous"
        /\ completed = {}
        /\ published = 1
        /\ consumed = 0

Start == /\ phase = "previous"
         /\ LET restore == scenario = "unchanged" \/ (scenario = "changed" /\ ~ValidateRestoredInputs)
            IN /\ phase' = IF restore THEN "ready" ELSE "running"
               /\ published' = IF restore THEN published ELSE 0
               /\ completed' = IF restore THEN Jobs ELSE {}
         /\ UNCHANGED <<scenario, consumed>>

FinishJob(job) ==
    /\ phase = "running"
    /\ job \in Jobs \ completed
    /\ IF scenario = "lateFailure" /\ completed # {}
       THEN /\ phase' = "failed"
            /\ UNCHANGED completed
       ELSE /\ phase' = "running"
            /\ completed' = completed \cup {job}
    /\ UNCHANGED <<scenario, published, consumed>>

FinishBatch ==
    /\ phase = "running"
    /\ scenario # "cancelled"
    /\ IF RequireWholeBatch THEN completed = Jobs ELSE completed # {}
    /\ phase' = IF scenario = "publishFailure" THEN "failed" ELSE "ready"
    /\ published' = IF scenario \in {"disabled", "publishFailure"} THEN 0 ELSE Current
    /\ UNCHANGED <<scenario, completed, consumed>>

Cancel ==
    /\ phase = "running"
    /\ scenario = "cancelled"
    /\ phase' = "failed"
    /\ UNCHANGED <<scenario, completed, published, consumed>>

Consume ==
    /\ phase = "ready"
    /\ phase' = "finished"
    /\ consumed' = published
    /\ UNCHANGED <<scenario, completed, published>>

Next == Start \/ (\E job \in Jobs : FinishJob(job)) \/ FinishBatch \/ Cancel \/ Consume
Spec == Init /\ [][Next]_vars

PublishedEvidenceIsCurrent ==
    phase # "previous" /\ published # 0 => published = Current /\ completed = Jobs
FailedAttemptsWithdrawEvidence == phase = "failed" => published = 0 /\ consumed = 0
ConsumersSeeCompleteEvidence ==
    phase = "finished" => consumed = IF scenario = "disabled" THEN 0 ELSE Current
====
