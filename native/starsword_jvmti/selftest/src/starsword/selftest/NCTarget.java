package starsword.selftest;

/**
 * B-segment nativecmd self-test target.
 *
 * <p>{@code tick(int)} increments a static counter and returns {@code x + 100}.
 * After a successful {@code hollow} command the body must become a default-returning
 * no-op: the return value turns 0 and the counter stops moving. {@code restore}
 * must bring the original body back.
 */
public final class NCTarget {

    public static int counter;

    private NCTarget() {
    }

    public static int tick(int x) {
        counter++;
        return x + 100;
    }
}
