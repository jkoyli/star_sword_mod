package starsword.selftest.inv;

/**
 * M-E-b invariant selftest synthetic type A (one of the two "structural identity" targets).
 *
 * <p>Fully neutral synthetic fixture: no third-party code, no game/mod classes. The invariant
 * selftest declares "the runtime class of Holder.marker must be A" as a structural identity
 * invariant via the runner-provided invariants TSV file.
 */
public final class A {
    @Override
    public String toString() {
        return "A";
    }
}
