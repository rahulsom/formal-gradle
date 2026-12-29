---- MODULE VerifierVerdicts ----
EXTENDS Naturals

CONSTANT CheckEvidence
VARIABLES expected, sat, exportLabel, plan, goodSibling, summary, proof, summaryExit, proofExit,
          phase, alloyAccepts, alloyExports, tlapsAccepts

vars == <<expected, sat, exportLabel, plan, goodSibling, summary, proof, summaryExit, proofExit,
          phase, alloyAccepts, alloyExports, tlapsAccepts>>

AlloyVerdict == expected \in {"sat", "unsat"} /\ expected = sat /\ goodSibling
TlapsVerdict == summary = "target" /\ proof = "target" /\ summaryExit = 0 /\ proofExit = 0

Init == /\ expected \in {"sat", "unsat", "missing"}
        /\ sat \in {"sat", "unsat"}
        /\ exportLabel \in BOOLEAN
        /\ plan \in BOOLEAN
        /\ goodSibling \in BOOLEAN
        /\ summary \in {"target", "import", "incomplete", "missing"}
        /\ proof \in {"target", "import", "missing"}
        /\ summaryExit \in {0, 1}
        /\ proofExit \in {0, 1}
        /\ phase = "input"
        /\ alloyAccepts = FALSE
        /\ alloyExports = FALSE
        /\ tlapsAccepts = FALSE

Decide == /\ phase = "input"
          /\ phase' = "decided"
          /\ alloyAccepts' = IF CheckEvidence THEN AlloyVerdict ELSE goodSibling
          /\ alloyExports' = (alloyAccepts' /\ exportLabel /\ plan /\ sat = "sat")
          /\ tlapsAccepts' = IF CheckEvidence THEN TlapsVerdict ELSE summaryExit = 0 /\ proofExit = 0
          /\ UNCHANGED <<expected, sat, exportLabel, plan, goodSibling, summary, proof, summaryExit, proofExit>>

Spec == Init /\ [][Decide]_vars
EveryInputCanBeDecided == phase = "input" => ENABLED Decide
AlloyRequiresMatchingExpectations == phase = "decided" => alloyAccepts = AlloyVerdict
AlloyExportsOnlyAcceptedSolutions ==
    phase = "decided" => (alloyExports = (AlloyVerdict /\ exportLabel /\ plan /\ sat = "sat"))
TlapsRequiresCompleteTargetProof == phase = "decided" => tlapsAccepts = TlapsVerdict
====
