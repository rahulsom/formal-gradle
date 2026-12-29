---- MODULE RacEvidence ----
EXTENDS Naturals

CONSTANTS RequireCompleteCompile, RequireInstrumentedMain
VARIABLES outcome, mode, phase, classes, receipt, executed

vars == <<outcome, mode, phase, classes, receipt, executed>>
Init == /\ outcome \in {"succeeded", "failed", "interrupted", "missingMain"}
        /\ mode \in {"classpath", "module"}
        /\ phase = "previous"
        /\ classes = 1
        /\ receipt = 1
        /\ executed = 0

Begin == /\ phase = "previous"
         /\ phase' = "compiling"
         /\ classes' = 0
         /\ receipt' = 0
         /\ UNCHANGED <<outcome, mode, executed>>

WriteClasses == /\ phase = "compiling"
                /\ phase' = "partial"
                /\ classes' = 2
                /\ UNCHANGED <<outcome, mode, receipt, executed>>

Finish == /\ phase = "partial"
          /\ IF outcome \in {"succeeded", "missingMain"}
             THEN /\ phase' = "ready"
                  /\ receipt' = 2
                  /\ UNCHANGED classes
             ELSE /\ phase' = "failed"
                  /\ classes' = 0
                  /\ receipt' = 0
          /\ UNCHANGED <<outcome, mode, executed>>

Run == /\ IF RequireCompleteCompile THEN phase = "ready" ELSE phase \in {"ready", "partial"}
       /\ (outcome # "missingMain" \/ ~RequireInstrumentedMain)
       /\ phase' = "ran"
       /\ executed' = IF outcome = "missingMain" THEN 1 ELSE classes
       /\ UNCHANGED <<outcome, mode, classes, receipt>>

RejectMain == /\ phase = "ready"
              /\ outcome = "missingMain"
              /\ RequireInstrumentedMain
              /\ phase' = "rejected"
              /\ UNCHANGED <<outcome, mode, classes, receipt, executed>>

Next == Begin \/ WriteClasses \/ Finish \/ Run \/ RejectMain
Spec == Init /\ [][Next]_vars
RunRequiresCurrentInstrumentedClasses == executed # 0 => executed = 2 /\ receipt = 2 /\ outcome = "succeeded"
FailedCompileDiscardsPartialClasses == phase = "failed" => classes = 0 /\ receipt = 0
====
