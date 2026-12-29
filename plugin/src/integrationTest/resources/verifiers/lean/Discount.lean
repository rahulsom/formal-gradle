/- A member earns 10% off a subtotal of at least $50, capped at $15.
   All amounts are nonnegative integer cents, with fractional cents rounded down. -/
def discountCents (subtotalCents : Nat) (member : Bool) : Nat :=
  if member = true ∧ 5000 ≤ subtotalCents then
    min (subtotalCents / 10) 1500
  else
    0
