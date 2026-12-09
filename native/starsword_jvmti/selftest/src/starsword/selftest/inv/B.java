package starsword.selftest.inv;

/**
 * M-E-b invariant selftest synthetic type B.
 *
 * <p>The invariant tamper replaces Holder.marker (declared type {@code Object}) with a B instance;
 * the declared invariant "runtime class == A" must then flip to drift, and flip back to recovered
 * after the tamper is reverted.
 */
public final class B {
    @Override
    public String toString() {
        return "B";
    }
}
