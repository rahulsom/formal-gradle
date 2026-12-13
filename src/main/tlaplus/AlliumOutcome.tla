---- MODULE AlliumOutcome ----
EXTENDS Integers

CONSTANTS RequireExitCode, RequireSchema, RequireDiagnostics, RequireNoFindings
VARIABLES exitCode, schema, diagnostics, findings, phase, accepted
vars == <<exitCode, schema, diagnostics, findings, phase, accepted>>

\* This abstracts readReport, after command execution has produced a UTF-8 file.
\* JSON syntax and diagnostic arrays have finite representatives, not a complete grammar.
\* Warnings are allowed; errors are case-insensitive and may follow a warning.
ExitCodes == {0, 1, 12, 255}
Schemas == {"object", "malformed", "array", "trailing", "duplicate",
            "invalidDiagnostics", "invalidFindings", "invalidDiagnostic"}
Diagnostics == {"none", "warning", "error", "mixedCase", "mixed"}
HasError == diagnostics \in {"error", "mixedCase", "mixed"}
ValidEvidence == exitCode = 0 /\ schema = "object" /\ ~HasError /\ ~findings

Init == /\ exitCode \in ExitCodes
        /\ schema \in Schemas
        /\ diagnostics \in Diagnostics
        /\ findings \in BOOLEAN
        /\ phase = "observed"
        /\ accepted = FALSE

Decide == /\ phase = "observed"
          /\ phase' = "decided"
          /\ accepted' = ((RequireExitCode => exitCode = 0)
                          /\ (RequireSchema => schema = "object")
                          /\ (RequireDiagnostics => ~HasError)
                          /\ (RequireNoFindings => ~findings))
          /\ UNCHANGED <<exitCode, schema, diagnostics, findings>>

Next == Decide
Spec == Init /\ [][Next]_vars

TypeOK == /\ exitCode \in ExitCodes
          /\ schema \in Schemas
          /\ diagnostics \in Diagnostics
          /\ findings \in BOOLEAN
          /\ phase \in {"observed", "decided"}
          /\ accepted \in BOOLEAN
SuccessRequiresZeroExit == phase = "decided" /\ accepted => exitCode = 0
SuccessRequiresValidSchema == phase = "decided" /\ accepted => schema = "object"
SuccessRequiresNoErrors == phase = "decided" /\ accepted => ~HasError
SuccessRequiresNoFindings == phase = "decided" /\ accepted => ~findings
ValidEvidenceIsAccepted == phase = "decided" /\ ValidEvidence => accepted
EveryObservationCanBeDecided == phase = "observed" => ENABLED Decide
====
