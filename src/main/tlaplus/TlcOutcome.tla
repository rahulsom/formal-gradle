---- MODULE TlcOutcome ----
EXTENDS Integers

CONSTANTS RequireExitCode, RequireCompletion, RequireNamedViolation
VARIABLES expectation, exitCode, report, phase, accepted
vars == <<expectation, exitCode, report, phase, accepted>>

\* This finite abstraction assumes the built-in TLC launcher, not a custom command.
\* Reports distinguish the two supported violation messages and an invariant-name prefix collision.
Expectations == {"ordinary", "counterexample"}
ExitCodes == {0, 1, 12, 255}
Reports == {"empty", "complete", "expected", "initial", "other", "similar"}
NamedViolation == report \in {"expected", "initial"}

Init ==
    /\ expectation \in Expectations
    /\ exitCode \in ExitCodes
    /\ report \in Reports
    /\ phase = "observed"
    /\ accepted = FALSE

Decide ==
    /\ phase = "observed"
    /\ phase' = "decided"
    /\ accepted' = IF expectation = "ordinary"
                     THEN (RequireExitCode => exitCode = 0)
                          /\ (RequireCompletion => report = "complete")
                     ELSE (RequireExitCode => exitCode = 12)
                          /\ (RequireNamedViolation => NamedViolation)
    /\ UNCHANGED <<expectation, exitCode, report>>

Next == Decide
Spec == Init /\ [][Next]_vars

TypeOK == /\ expectation \in Expectations
          /\ exitCode \in ExitCodes
          /\ report \in Reports
          /\ phase \in {"observed", "decided"}
          /\ accepted \in BOOLEAN
OrdinaryRequiresSuccess ==
    (phase = "decided" /\ expectation = "ordinary" /\ accepted)
        => (exitCode = 0 /\ report = "complete")
CounterexampleRequiresNamedViolation ==
    (phase = "decided" /\ expectation = "counterexample" /\ accepted)
        => (exitCode = 12 /\ NamedViolation)
ValidEvidenceIsAccepted ==
    (phase = "decided" /\
        IF expectation = "ordinary"
        THEN exitCode = 0 /\ report = "complete"
        ELSE exitCode = 12 /\ NamedViolation) => accepted
====
