import Discount

theorem discount_le_subtotal (subtotalCents : Nat) (member : Bool) :
    discountCents subtotalCents member ≤ subtotalCents := by
  unfold discountCents
  split
  · exact Nat.le_trans (Nat.min_le_left _ _) (Nat.div_le_self _ _)
  · exact Nat.zero_le _

theorem discount_le_cap (subtotalCents : Nat) (member : Bool) :
    discountCents subtotalCents member ≤ 1500 := by
  unfold discountCents
  split
  · exact Nat.min_le_right _ _
  · decide

theorem discount_zero_below_minimum (subtotalCents : Nat) (member : Bool)
    (belowMinimum : subtotalCents < 5000) : discountCents subtotalCents member = 0 := by
  simp [discountCents, Nat.not_le.mpr belowMinimum]

theorem discount_zero_for_nonmembers (subtotalCents : Nat) :
    discountCents subtotalCents false = 0 := by
  simp [discountCents]
