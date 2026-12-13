package starsword.selftest;

/**
 * Observer that is intentionally NOT hollowed.
 *
 * <p>Every method of {@link NCTarget} is replaced by hollow, including any getter,
 * so the fixture reads the counter through this untouched class.
 */
public final class NCObserver {

    private NCObserver() {
    }

    public static int callTick(int x) {
        return NCTarget.tick(x);
    }

    public static int counter() {
        return NCTarget.counter;
    }
}
