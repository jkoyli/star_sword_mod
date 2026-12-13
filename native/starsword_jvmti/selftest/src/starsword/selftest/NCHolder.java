package starsword.selftest;

/**
 * Minimal holder matching {@code nativecmdspec=<class>:<listener>:<bus>:<expected>}.
 *
 * <p>Only used so the native rereg self-check thread has a real, harmless target
 * (bus count 0 >= expected 0 => {@code action=already}). {@code SERVER_LEVELS} is
 * an empty array so deepremove/swapcontainer fail cleanly with {@code no-levels}
 * without ever touching a Minecraft class.
 */
public final class NCHolder {

    public static final class Bus {
        private int count;

        public void register(Object listener) {
            count++;
        }

        public int getListenerCount() {
            return count;
        }
    }

    public static final Object REREG_LISTENER = new Object();
    public static final Bus EVENT_BUS = new Bus();
    public static final int EXPECTED_LISTENERS = 0;
    public static final Object[] SERVER_LEVELS = new Object[0];

    private NCHolder() {
    }
}
