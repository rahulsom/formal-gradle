---- MODULE LeanImportOrder ----
EXTENDS Naturals, Sequences, FiniteSets

CONSTANT RespectImports
VARIABLES edges, selected, order, phase

vars == <<edges, selected, order, phase>>
Names == <<"A", "B.C", "D">>
Modules == 1..Len(Names)
Imports(m) == {n \in Modules : edges[(m - 1) * Len(Names) + n] = "yes"}
Expand(group) == group \cup UNION {Imports(m) : m \in group}
Reachable == Expand(Expand({selected}))
Emitted == {order[i] : i \in DOMAIN order}

Init == /\ edges \in [1..9 -> {"yes", "no"}]
        /\ selected \in Modules
        /\ order = <<>>
        /\ phase = "ordering"

Available == {m \in Reachable \ Emitted : Imports(m) \subseteq Emitted}
AppendModule ==
    /\ phase = "ordering"
    /\ \E module \in IF RespectImports THEN Available ELSE Reachable \ Emitted :
            order' = Append(order, module)
    /\ UNCHANGED <<edges, selected, phase>>

Finish == /\ phase = "ordering"
          /\ Available = {}
          /\ phase' = IF Emitted = Reachable THEN "ordered" ELSE "cycle"
          /\ UNCHANGED <<edges, selected, order>>

Next == AppendModule \/ Finish
Spec == Init /\ [][Next]_vars

NoDuplicates == Len(order) = Cardinality(Emitted)
ImportsComeFirst ==
    \A i \in DOMAIN order : Imports(order[i]) \subseteq {order[k] : k \in 1..(i - 1)}
CompleteOrderCoversClosure == phase = "ordered" => Emitted = Reachable
====
