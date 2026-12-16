---- MODULE Provisioning ----
EXTENDS TLC

CONSTANTS CheckDigest, AtomicPublication, RespectOffline, CleanStaging
VARIABLES cacheHit, offline, localMirror, checksumMatches, layout, interrupted,
          phase, staged, complete, cacheReady, cacheValidated, network, result
vars == <<cacheHit, offline, localMirror, checksumMatches, layout, interrupted,
          phase, staged, complete, cacheReady, cacheValidated, network, result>>

\* Archives and previously published cache entries are immutable during an attempt.
\* cacheHit means the launcher's bytes match its checksum receipt and it is executable or repairable.
\* Missing or damaged receipts/launchers take the cache-miss path; recovery is also tested on disk.
\* A verified cache entry must have come from an archive containing exactly one launcher.
\* interrupted denotes a thrown extraction exception, not a bare thread interrupt flag.
Init == /\ cacheHit \in BOOLEAN
        /\ offline \in BOOLEAN
        /\ localMirror \in BOOLEAN
        /\ checksumMatches \in BOOLEAN
        /\ layout \in {"one", "missing", "multiple", "corrupt"}
        /\ interrupted \in BOOLEAN
        /\ (cacheHit => layout = "one")
        /\ phase = "lookup"
        /\ staged = FALSE
        /\ complete = FALSE
        /\ cacheReady = cacheHit
        /\ cacheValidated = cacheHit
        /\ network = FALSE
        /\ result = "pending"

inputs == <<cacheHit, offline, localMirror, checksumMatches, layout, interrupted>>

Lookup == /\ phase = "lookup"
          /\ IF cacheHit
                THEN /\ phase' = "returned"
                     /\ result' = "success"
                ELSE IF RespectOffline /\ offline /\ ~localMirror
                        THEN /\ phase' = "failed"
                             /\ result' = "offline"
                        ELSE /\ phase' = "checksum"
                             /\ result' = "pending"
          /\ UNCHANGED <<inputs, staged, complete, cacheReady, cacheValidated, network>>

Verify == /\ phase = "checksum"
          /\ network' = ~localMirror
          /\ IF CheckDigest /\ ~checksumMatches
                THEN /\ phase' = "failed"
                     /\ result' = "checksum"
                ELSE /\ phase' = "stage"
                     /\ result' = "pending"
          /\ UNCHANGED <<inputs, staged, complete, cacheReady, cacheValidated>>

Stage == /\ phase = "stage"
         /\ phase' = "extract"
         /\ staged' = TRUE
         /\ cacheReady' = IF AtomicPublication THEN cacheReady ELSE TRUE
         /\ UNCHANGED <<inputs, complete, cacheValidated, network, result>>

Extract == /\ phase = "extract"
           /\ IF interrupted \/ layout # "one"
                 THEN /\ phase' = "failed"
                      /\ result' = IF interrupted THEN "interrupted" ELSE "archive"
                      /\ staged' = ~CleanStaging
                      /\ complete' = FALSE
                 ELSE /\ phase' = "publish"
                      /\ result' = "pending"
                      /\ staged' = TRUE
                      /\ complete' = TRUE
           /\ UNCHANGED <<inputs, cacheReady, cacheValidated, network>>

Publish == /\ phase = "publish"
           /\ phase' = "returned"
           /\ staged' = FALSE
           /\ cacheReady' = TRUE
           /\ cacheValidated' = checksumMatches
           /\ result' = "success"
           /\ UNCHANGED <<inputs, complete, network>>

Next == Lookup \/ Verify \/ Stage \/ Extract \/ Publish
Spec == Init /\ [][Next]_vars
Terminal == phase \in {"returned", "failed"}
ExpectedSuccess == cacheHit \/
    ((~offline \/ localMirror) /\ checksumMatches /\ layout = "one" /\ ~interrupted)

NoPartialLauncher == cacheReady => (cacheHit \/ complete)
OnlyValidatedCache == cacheReady => cacheValidated
NoOfflineNetwork == offline => ~network
FailedAttemptsCleanStaging == phase = "failed" => ~staged
CorrectOutcome == Terminal => ((result = "success") = ExpectedSuccess)
====
