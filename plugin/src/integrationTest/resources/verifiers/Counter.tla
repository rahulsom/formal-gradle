---- MODULE Counter ----
EXTENDS Naturals
VARIABLE n
Init == n = 0
Next == n' = (n + 1) % 2
Bounded == n <= 1
AlwaysZero == n = 0
====
