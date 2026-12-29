import DiscountProof

def printDiscountCases : IO Unit := do
  IO.println "subtotalCents\tmember\tdiscountCents"
  for subtotalCents in [0, 4999, 5000, 5009, 14999, 15000, 15010, 2147483647] do
    for member in [false, true] do
      let memberCell := if member then "TRUE" else "FALSE"
      IO.println s!"{subtotalCents}\t{memberCell}\t{discountCents subtotalCents member}"

#eval printDiscountCases
