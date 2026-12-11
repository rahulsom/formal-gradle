---- MODULE ConcurrentProvisioning ----
EXTENDS Sequences

CONSTANTS SeparateStaging, IsolateArchives, ReusePublished
VARIABLES sameArchive, phase1, phase2, temp1, temp2, cacheA, cacheB, schedule
vars == <<sameArchive, phase1, phase2, temp1, temp2, cacheA, cacheB, schedule>>

\* Both archives have a valid checksum and one complete launcher.
\* Different archive identities stand for different SHA-256 digests; published files are immutable.
\* Commit abstracts a private copy followed by the filesystem's atomic rename.
\* A process crash leaves an orphan; interruption unwinds through finally.
Init == /\ sameArchive \in BOOLEAN
        /\ phase1 = "new"
        /\ phase2 = "new"
        /\ temp1 = FALSE
        /\ temp2 = FALSE
        /\ cacheA = FALSE
        /\ cacheB = FALSE
        /\ schedule = <<>>

Phase(i) == IF i = 1 THEN phase1 ELSE phase2
Key(i) == IF i = 1 \/ sameArchive THEN "A" ELSE "B"
Cached(i) == IF ~IsolateArchives THEN cacheA \/ cacheB
             ELSE IF Key(i) = "A" THEN cacheA ELSE cacheB

Update(i, phase, temporary, nextA, nextB, token) ==
    /\ phase1' = IF i = 1 THEN phase ELSE phase1
    /\ phase2' = IF i = 2 THEN phase ELSE phase2
    /\ temp1' = IF i = 1 THEN temporary ELSE temp1
    /\ temp2' = IF i = 2 THEN temporary ELSE
                   IF ~SeparateStaging /\ sameArchive THEN temporary ELSE temp2
    /\ cacheA' = nextA
    /\ cacheB' = nextB
    /\ schedule' = Append(schedule, token)
    /\ UNCHANGED sameArchive

Start(i, token) == /\ Phase(i) = "new"
                   /\ IF Cached(i)
                         THEN Update(i, "returned", FALSE, cacheA, cacheB, token)
                         ELSE Update(i, "staging", TRUE, cacheA, cacheB, token)

Commit(i, token) == /\ Phase(i) = "staging"
                    \* A racing Windows rename can fail after another caller publishes; reuse its valid entry.
                    /\ IF Cached(i) /\ ~ReusePublished
                          THEN Update(i, "failed", FALSE, cacheA, cacheB, token)
                          ELSE Update(i, "returned", FALSE,
                                      cacheA \/ Key(i) = "A", cacheB \/ Key(i) = "B", token)
Interrupt(i, token) == /\ Phase(i) = "staging"
                       /\ Update(i, "interrupted", FALSE, cacheA, cacheB, token)
Crash(i, token) == /\ Phase(i) = "staging"
                   /\ Update(i, "crashed", TRUE, cacheA, cacheB, token)

Next == Start(1, "start1") \/ Start(2, "start2")
     \/ Commit(1, "commit1") \/ Commit(2, "commit2")
     \/ Interrupt(1, "interrupt1") \/ Interrupt(2, "interrupt2")
     \/ Crash(1, "crash1") \/ Crash(2, "crash2")
Spec == Init /\ [][Next]_vars

ReturnedLaunchersArePublished ==
    (phase1 = "returned" => cacheA) /\
    (phase2 = "returned" => (IF sameArchive THEN cacheA ELSE cacheB))
StagingBelongsToItsAttempt ==
    (temp1 = (phase1 \in {"staging", "crashed"})) /\
    (temp2 = (phase2 \in {"staging", "crashed"}))
NoCrossArchiveReuse ==
    (cacheA => phase1 = "returned" \/ (sameArchive /\ phase2 = "returned")) /\
    (cacheB => ~sameArchive /\ phase2 = "returned")
PublishedWinnersRemainUsable == phase1 # "failed" /\ phase2 # "failed"
====
