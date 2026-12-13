package cn.autoforged.star_sword_mod_1785589476.helper;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 假死亡屏反击的<b>硬预算</b>（纯 JDK，可离线验证）。
 *
 * <p>三条不可协商的护栏：
 * <ol>
 *   <li>目标必须归属第三方模组 jar（平台/我方一律拒绝）；</li>
 *   <li>类必须可 redefine（{@code modifiable}），否则拒绝；</li>
 *   <li>每会话最多 N 个类（默认 8），每个类最多 1 次。</li>
 * </ol>
 *
 * <p>本类只做“准不准、还有没有额度”的判定，不持有 {@link Class}、不写字节。
 */
public final class DeathTrapCounter {

    /** 反击档位。 */
    public enum Mode {
        /** 完全关闭。 */
        OFF,
        /** 默认：只归因、只上报，不打空。 */
        REPORT,
        /** 对归因到的单个类走 dispatch 本地入口。 */
        HOLLOW;

        public static Mode parse(String raw) {
            if (raw == null || raw.isBlank()) {
                return REPORT;
            }
            return switch (raw.trim().toLowerCase(Locale.ROOT)) {
                case "off", "0", "false", "none", "no" -> OFF;
                case "hollow", "counter", "on", "1", "true" -> HOLLOW;
                case "report", "log", "dryrun" -> REPORT;
                default -> REPORT;
            };
        }
    }

    /** 一次准入判定的结果。 */
    public enum Verdict {
        ACCEPT,
        REFUSE
    }

    public record Decision(Verdict verdict, String reason) {
        public boolean accepted() {
            return verdict == Verdict.ACCEPT;
        }

        static Decision refuse(String reason) {
            return new Decision(Verdict.REFUSE, reason);
        }

        static Decision accept() {
            return new Decision(Verdict.ACCEPT, "ok");
        }
    }

    /**
     * 会话级预算（线程安全）。只由客户端线程调用，但加锁成本可忽略。
     */
    public static final class Budget {

        private final int maxClasses;
        private final int perClass;
        private final Map<String, Integer> counts = new LinkedHashMap<>();
        private int total;

        public Budget() {
            this(DefaultLimits.maxClasses(), DefaultLimits.perClass());
        }

        public Budget(int maxClasses, int perClass) {
            this.maxClasses = Math.max(1, maxClasses);
            this.perClass = Math.max(1, perClass);
        }

        /**
         * 判定一个归因到的类能否反击。
         *
         * @param className   目标类（点号名）
         * @param source      CodeSource 归一化路径；空 = 无归属 ⇒ 拒绝
         * @param modifiable  运行期是否可 redefine
         * @param platform    是否平台类
         * @param self        是否我方类
         */
        public synchronized Decision admit(String className, String source,
                                           boolean modifiable, boolean platform, boolean self) {
            if (className == null || className.isBlank()) {
                return Decision.refuse("no-class");
            }
            if (platform) {
                return Decision.refuse("platform");
            }
            if (self) {
                return Decision.refuse("self");
            }
            if (source == null || source.isBlank()) {
                return Decision.refuse("unknown");
            }
            if (!modifiable) {
                return Decision.refuse("unmodifiable");
            }
            int used = counts.getOrDefault(className, 0);
            if (used >= perClass) {
                return Decision.refuse("budget-class");
            }
            if (total >= maxClasses) {
                return Decision.refuse("budget-classes");
            }
            counts.put(className, used + 1);
            total++;
            return Decision.accept();
        }

        public synchronized int total() {
            return total;
        }

        public synchronized int classes() {
            return counts.size();
        }

        public synchronized int usedFor(String className) {
            return counts.getOrDefault(className, 0);
        }

        public synchronized void reset() {
            counts.clear();
            total = 0;
        }

        public int maxClasses() {
            return maxClasses;
        }

        public int perClass() {
            return perClass;
        }

        public synchronized String describe() {
            return "countered=" + total + "/" + maxClasses + " perClass=" + perClass;
        }
    }

    /** 从系统属性读默认上限（纯读，便于运行期调参）。 */
    public static final class DefaultLimits {

        private DefaultLimits() {
        }

        public static int maxClasses() {
            return readPositive(DeathTrapPolicy.PROP_COUNTER_MAX_CLASSES, 8, 1, 64);
        }

        public static int perClass() {
            return 1;
        }

        private static int readPositive(String key, int fallback, int min, int max) {
            String raw = System.getProperty(key);
            if (raw == null || raw.isBlank()) {
                return fallback;
            }
            try {
                return Math.max(min, Math.min(max, Integer.parseInt(raw.trim())));
            } catch (NumberFormatException ignored) {
                return fallback;
            }
        }
    }

    private DeathTrapCounter() {
    }
}
