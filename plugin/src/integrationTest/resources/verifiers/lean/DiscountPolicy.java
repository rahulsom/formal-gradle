package sample;

public final class DiscountPolicy {
    private DiscountPolicy() {}

    public static int discountCents(int subtotalCents, boolean member) {
        if (subtotalCents < 0) {
            throw new IllegalArgumentException("Subtotal must be nonnegative");
        }
        if (!member || subtotalCents < 5_000) {
            return 0;
        }
        return Math.min(subtotalCents / 10, 1_500);
    }
}
