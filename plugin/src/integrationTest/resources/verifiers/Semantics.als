abstract sig Flag {}
one sig On, Off extends Flag {}
abstract sig Mode {}
one sig Red, Blue, Green extends Mode {}
pred allowed[x, y: Flag, m: Mode] {
    (m = Red implies (x = On and y = On)) and
    (m = Blue implies (x = On or y = On)) and
    (m = Green implies (x = On implies y = On))
}
pred Export {}
run Export for 3 expect 1
