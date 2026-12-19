package sample;

public final class BinaryCounter {
    private BinaryCounter() {}

    public static int advance(int current) {
        if (current == 0) {
            return 1;
        }
        return 0;
    }
}
