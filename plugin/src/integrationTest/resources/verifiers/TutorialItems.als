one sig Item {}

pred HasItem { some Item }
assert ExactlyOneItem { #Item = 1 }

run HasItem for 2 expect 1
check ExactlyOneItem for 2 expect 0
