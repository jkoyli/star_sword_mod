package starsword.selftest.inv;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * M-E-b invariant selftest holder: the state that the runner-declared invariants observe.
 *
 * <p>All members are synthetic and neutral. The invariants TSV (written by the selftest script)
 * expresses structural checks such as:
 * <ul>
 *   <li>{@code getstaticfield Holder.marker} -&gt; runtime class must be {@code A};</li>
 *   <li>{@code Holder.map.size()} -&gt; must stay 2;</li>
 *   <li>{@code Holder.counter} -&gt; must stay 7;</li>
 *   <li>{@code System.identityHashCode(Holder.marker)} -&gt; must keep matching a numeric pattern.</li>
 * </ul>
 */
public final class Holder {

    /** Structural identity target: declared type Object so the runtime class is observable. */
    public static Object marker = new A();

    /** Map whose runtime class and size are used as structural invariants.
     *  Declared as the Map interface and initialized to a LinkedHashMap so an "whole
     *  collection reference replaced by a different implementation" tamper is observable
     *  through the {@code object:<runtime class>} value encoding. */
    public static Map<String, Object> map = new LinkedHashMap<String, Object>();

    /** Scalar counter invariant. */
    public static int counter = 7;

    static {
        map.put("k1", new A());
        map.put("k2", new B());
    }

    private Holder() {
    }

    /** Small helper used by the target main to print a stable one-line state summary. */
    public static String state() {
        Map<String, Object> m = map;
        return "marker=" + marker.getClass().getName()
                + " mapSize=" + m.size()
                + " counter=" + counter;
    }
}
