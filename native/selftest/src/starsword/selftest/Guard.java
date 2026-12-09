package starsword.selftest;

/**
 * Synthetic guard class used by the generic offline-patch end-to-end fixture.
 *
 * <p>Neutral on purpose: this is not a real product class, it only exists so that the
 * ClassFileLoadHook / patchDir machinery can be exercised end-to-end.
 */
public final class Guard {
    private Guard() {
    }

    /** Default behaviour: deny. The fixture patch forces this method to return {@code true}. */
    public static boolean allow() {
        return false;
    }

    /** Default limit: 1. The fixture patch forces this method to return {@code 42}. */
    public static int limit() {
        return 1;
    }

    /** Not a patch target: behaviour and bytecode must stay exactly the same after patching. */
    public static int untouched(int value) {
        return value * 2 + 1;
    }
}
