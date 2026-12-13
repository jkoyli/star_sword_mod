package cn.autoforged.star_sword_mod_1785589476.hijack.authority;

/**
 * 数据项 null 防御的<b>纯策略</b>：安装前判据、安装后断言、巡逻修复默认值、预算。
 *
 * <p>为什么要单独抽出来：2026-12-12 的崩溃是
 * {@code Player.getAbsorptionAmount() → SynchedEntityData.get(absorption) → DataItem.getValue()}
 * 返回 {@code null} 后自动拆箱 NPE。真正触发写入的可能是任意反射/Unsafe/第三方实现，
 * 我们只能在"项还在不在、值是不是 Float、坏了修成什么"这三个纯判断上做收敛。
 * 把这三件事放在无 Minecraft 依赖的类里，离线测试才能覆盖 null / 非 Float / 预算耗尽 /
 * 并发修复这些分支，而不是只靠真机复现。
 *
 * <p><b>修复值不是 0 一刀切</b>：吸收量的合法默认值是 {@code 0.0F}；血量若被写成 null
 * 不能修成 0（在原版语义里 0 就是死亡），这里用 {@code 1.0F} 作为"活着的合法最小值"，
 * 具体的权威值仍由 {@link HealthAuthority} 下一 tick 覆盖。
 */
public final class DataItemNullGuard {

    /** 吸收量数据项被写坏时的合法默认值。 */
    public static final float ABSORPTION_DEFAULT = 0.0F;

    /** 血量数据项被写坏时的兜底值；不能是 0（0 在原版就是死亡）。 */
    public static final float HEALTH_DEFAULT = 1.0F;

    /** 单次巡逻最多修几个槽位，避免异常状态下遍历/写回拖长主线程 tick。 */
    public static final int DEFAULT_PATROL_BUDGET = 4;

    /** 每会话最多修几个槽位；超过后只记一次 {@code dataprobe.repair.budget}。 */
    public static final int DEFAULT_SESSION_BUDGET = 256;

    /** 打点开关：默认开，显式 {@code -Dstar_sword.health.dataprobe.debug=false} 时零日志。 */
    public static final String PROP_DEBUG = "star_sword.health.dataprobe.debug";

    private static final boolean DEBUG = truthy(System.getProperty(PROP_DEBUG, "true"));

    private DataItemNullGuard() {
    }

    /** 打点是否启用（静态读取一次，热路径不做 getProperty）。 */
    public static boolean debugEnabled() {
        return DEBUG;
    }

    /** 系统属性布尔解析：true/1/yes/on 为真；其它为假。 */
    public static boolean truthy(String value) {
        return value != null && ("1".equals(value) || "true".equalsIgnoreCase(value)
                || "yes".equalsIgnoreCase(value) || "on".equalsIgnoreCase(value));
    }

    /** 代理能否包装该槽位：只接受非 null 的 {@link Float}。 */
    public static boolean wrappable(Object value) {
        return value instanceof Float;
    }

    /**
     * 代理能否包装该槽位：项、accessor、值三项都必须合法。
     *
     * <p>生产安装器在 new 代理之前调用；代理构造器内部还会再校验一次，防止未来新增调用点绕过。
     */
    public static boolean wrappable(Object item, Object accessor, Object value) {
        return skipReason(item, accessor, value) == null;
    }

    /**
     * 安装前拒绝原因；{@code null} 表示可以安装。
     *
     * <p>返回值直接进 {@code proxy.skip reason=...}，所以只使用稳定的英文短标签。
     */
    public static String skipReason(Object item, Object accessor, Object value) {
        if (item == null) {
            return "missing-item";
        }
        if (accessor == null) {
            return "missing-accessor";
        }
        if (!(value instanceof Float)) {
            return "non-float";
        }
        return null;
    }

    /**
     * 槽位是否已经坏了。
     *
     * <p>判据刻意只看"项不存在"与"读出来的值是 null"：这两条正是崩溃栈能成立的最小条件。
     * 非 Float 的值不会直接造成 {@code getAbsorptionAmount} 拆箱 NPE，但代理不能包装它，
     * 由安装路径记 {@code proxy.skip reason=non-float}。
     */
    public static boolean broken(Object item, Object value) {
        return item == null || value == null;
    }

    /** 槽位修复后的默认值：吸收量 0，其它（血量）用 1，避免把"活人"修成 0 血。 */
    public static float repairDefault(int id, int absorptionId) {
        return id == absorptionId ? ABSORPTION_DEFAULT : HEALTH_DEFAULT;
    }

    /** 安装后断言：项还在、且读出来的值非 null 且是 Float。 */
    public static boolean postInstallOk(Object item, Object value) {
        return item != null && value instanceof Float;
    }

    /**
     * 当前线程最近 {@code maxFrames} 个栈帧（诊断"谁写了 null"用）。
     *
     * <p>只在 debug 打开、且确认收到 null 时才调用；正常写入路径不付出这个代价。
     */
    public static String stack(int maxFrames) {
        try {
            StackTraceElement[] trace = Thread.currentThread().getStackTrace();
            StringBuilder sb = new StringBuilder();
            int found = 0;
            for (StackTraceElement element : trace) {
                if (element == null) {
                    continue;
                }
                String className = element.getClassName();
                if (className.equals(DataItemNullGuard.class.getName())
                        || className.equals(Thread.class.getName())) {
                    continue;
                }
                if (found > 0) {
                    sb.append(" <- ");
                }
                sb.append(className).append('.').append(element.getMethodName())
                        .append(':').append(element.getLineNumber());
                if (++found >= Math.max(1, maxFrames)) {
                    break;
                }
            }
            return sb.toString();
        } catch (Throwable ignored) {
            return "";
        }
    }

    /** 一次性巡逻预算；{@link #take()} 返回 false 表示预算已耗尽。 */
    public static final class Budget {
        private int remaining;

        public Budget(int limit) {
            this.remaining = Math.max(0, limit);
        }

        public boolean take() {
            if (remaining <= 0) {
                return false;
            }
            remaining--;
            return true;
        }

        public int remaining() {
            return remaining;
        }
    }

    /**
     * 每会话修复上限。
     *
     * <p>与"每轮"预算分开：每轮 4 个防止单 tick 拖长；256 个/会话防止异常状态下无限修复。
     * 计数只由调用方在真正尝试修复前 {@link #tryTake()}，修失败也计入（尝试次数上限）。
     */
    public static final class SessionBudget {
        private final int limit;
        private int used;

        public SessionBudget(int limit) {
            this.limit = Math.max(0, limit);
        }

        public boolean tryTake() {
            if (used >= limit) {
                return false;
            }
            used++;
            return true;
        }

        public boolean exhausted() {
            return used >= limit;
        }

        public int used() {
            return used;
        }

        public int limit() {
            return limit;
        }

        public void reset() {
            used = 0;
        }
    }
}
