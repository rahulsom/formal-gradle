package sample;

public final class DecisionPolicy {
    private DecisionPolicy() {}

    public static boolean allowed(boolean x, boolean y, String mode) {
        return switch (mode) {
            case "red" -> x && y;
            case "blue" -> x || y;
            case "green" -> !x || y;
            default -> throw new IllegalArgumentException("Unknown mode: " + mode);
        };
    }
}
