public class Counter {
    /*@ requires n >= 0 && n < Integer.MAX_VALUE;
    @ ensures \result == n + 1;
    @*/
    public static int increment(int n) {
        return n + 1;
    }
}
