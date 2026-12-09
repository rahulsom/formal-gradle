one sig Item {}
run { some Item } for 2 expect 1
check { #Item = 1 } for 2 expect 0
