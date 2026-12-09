package starsword.selftest;

/**
 * Behavior runner for the generic offline-patch end-to-end fixture.
 *
 * <p>Prints one line describing the current behaviour of {@link Guard}. Run it once with the
 * unpatched class bytes and once with the patched class bytes; the output must flip from
 * {@code allow=false limit=1} to {@code allow=true limit=42} while {@code untouched} stays the same.
 */
public final class Runner {
    private Runner() {
    }

    public static void main(String[] args) {
        int untouched = Guard.untouched(2);
        System.out.println("GUARD allow=" + Guard.allow() + " limit=" + Guard.limit()
                + " untouched=" + untouched);
    }
}
