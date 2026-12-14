package cn.autoforged.star_sword_mod_1785589476.selfguard.identity;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 玩家“对象身份”守卫的纯策略层（不依赖 Minecraft / Forge，可离线测试）。
 *
 * <p>对抗背景：外部实现可以用 Unsafe 改写对象头 klass 指针，把 {@code ServerPlayer} 换成
 * {@code DeathServerPlayer}/{@code SafeServerPlayer} 等子类。子类覆写
 * {@code getHealth/isAlive/isDeadOrDying} 后，父类上的 agent/Mixin 钩子不再执行。
 * 本类只回答两个问题：
 * <ol>
 *   <li>当前对象的实际类是什么状态（exact / managed / foreign / unknown）；</li>
 *   <li>是否允许把它从任何偏离状态（exact 基类或 foreign 子类）恢复到“无实例字段的 managed 子类”。</li>
 * </ol>
 *
 * <p>硬约束（固定开启，无档位）：
 * <ul>
 *   <li>只在受保护玩家上给出动作；非受保护玩家不产生日志和动作；</li>
 *   <li>对任何偏离 managed 的受保护玩家（exact 基类或 foreign 子类）立即给出恢复动作，
 *       前提是目标 managed 是基类的直接子类且声明实例字段为 0；目标布局不匹配才拒绝；</li>
 *   <li>恢复不设次数预算：每个 tick 检测到偏离就再次执行，日志由适配层限频；</li>
 *   <li>没有 off/report/repair 档位，也没有可切换的系统属性；</li>
 *   <li>客户端 {@code LocalPlayer} 不走这套服务器换类路径（{@code localPlayer=true} 只返回
 *       {@code local-player-separate}，单独设计）。</li>
 * </ul>
 */
public final class IdentityGuardPolicy {

    /** 对象实际类相对基类/managed 类的状态。 */
    public enum State {
        EXACT_BASE, MANAGED, FOREIGN_SUBCLASS, UNKNOWN, LOCAL_PLAYER
    }

    /** 允许的动作；当前原型只有“恢复到 managed 子类”一种（来源可以是 exact 基类或 foreign 子类）。 */
    public enum Action {
        NONE, SWAP_TO_MANAGED
    }

    private IdentityGuardPolicy() {
    }

    /** 布局判定结果。 */
    public static final class LayoutCheck {
        private final boolean eligible;
        private final String reason;
        private final int targetInstanceFields;

        private LayoutCheck(boolean eligible, String reason, int targetInstanceFields) {
            this.eligible = eligible;
            this.reason = reason;
            this.targetInstanceFields = targetInstanceFields;
        }

        public boolean eligible() {
            return eligible;
        }

        public String reason() {
            return reason;
        }

        /** managed 目标类自身声明的非静态字段数（必须为 0）。 */
        public int targetInstanceFields() {
            return targetInstanceFields;
        }
    }

    /** 一次观察的结论；{@link #logLine()} 为 null 表示“不记录”。 */
    public static final class Decision {
        private final boolean skipped;
        private final State state;
        private final Action action;
        private final String reason;
        private final boolean entityDataForeign;
        private final String logLine;

        private Decision(boolean skipped, State state, Action action, String reason,
                         boolean entityDataForeign, String logLine) {
            this.skipped = skipped;
            this.state = state;
            this.action = action;
            this.reason = reason;
            this.entityDataForeign = entityDataForeign;
            this.logLine = logLine;
        }

        /** true = 本次观察被跳过（非受保护玩家），没有任何动作或日志。 */
        public boolean skipped() {
            return skipped;
        }

        public State state() {
            return state;
        }

        public Action action() {
            return action;
        }

        public String reason() {
            return reason;
        }

        /** SynchedEntityData 实际类不是基类（只记录，不改对象）。 */
        public boolean entityDataForeign() {
            return entityDataForeign;
        }

        public String logLine() {
            return logLine;
        }
    }

    /**
     * 只读观察：判断实际类状态、是否允许换到 managed 子类。
     *
     * <p>本方法不写任何对象、不加载任何类，只使用传入的 {@link Class} 引用。
     *
     * @param actual         玩家对象实际类（{@code player.getClass()}）
     * @param base           权威基类（服务端为 {@code ServerPlayer.class}）
     * @param managed        受管子类（服务端为 {@code ManagedServerPlayer.class}，必须无实例字段）
     * @param entityData     SynchedEntityData 实际类，可为 null（读取失败）
     * @param entityDataBase SynchedEntityData 基类，可为 null
     * @param protectedPlayer 是否受保护玩家
     * @param localPlayer    是否客户端 LocalPlayer（单独设计，不走服务器修复）
     */
    public static Decision evaluate(Class<?> actual, Class<?> base, Class<?> managed,
                                    Class<?> entityData, Class<?> entityDataBase,
                                    boolean protectedPlayer, boolean localPlayer) {
        if (!protectedPlayer) {
            return new Decision(true, State.UNKNOWN, Action.NONE, "skipped", false, null);
        }

        boolean entityDataForeign = entityData != null && entityDataBase != null
                && entityData != entityDataBase;

        if (localPlayer) {
            String line = "identity.observe localPlayer=true actual=" + className(actual)
                    + " base=" + className(base) + " managed=" + className(managed)
                    + " state=local_player entityData=" + className(entityData)
                    + " entityDataState=" + (entityDataForeign ? "foreign" : "exact")
                    + " action=none reason=local-player-separate";
            return new Decision(false, State.LOCAL_PLAYER, Action.NONE,
                    "local-player-separate", entityDataForeign, line);
        }

        State state;
        Action action = Action.NONE;
        String reason;

        if (actual == null || base == null) {
            state = State.UNKNOWN;
            reason = "missing-class";
        } else if (actual == managed) {
            state = State.MANAGED;
            reason = "managed";
        } else if (base.isAssignableFrom(actual)) {
            state = actual == base ? State.EXACT_BASE : State.FOREIGN_SUBCLASS;
            LayoutCheck layout = checkLayout(actual, managed, base);
            if (layout.eligible()) {
                action = Action.SWAP_TO_MANAGED;
                reason = actual == base ? "layout-ok" : "foreign-layout-ok";
            } else {
                reason = layout.reason();
            }
        } else {
            state = State.UNKNOWN;
            reason = "unexpected-class";
        }

        String line = "identity.observe actual=" + className(actual)
                + " base=" + className(base) + " managed=" + className(managed)
                + " state=" + state.name().toLowerCase(Locale.ROOT)
                + " entityData=" + className(entityData)
                + " entityDataState=" + (entityData == null || entityDataBase == null
                        ? "unknown" : (entityDataForeign ? "foreign" : "exact"))
                + " action=" + action.name().toLowerCase(Locale.ROOT)
                + " reason=" + reason;
        return new Decision(false, state, action, reason, entityDataForeign, line);
    }

    /**
     * 恢复/换类前的布局检查。
     *
     * <p>通过条件：source 是 base 本身或其子类（当前玩家对象仍属于 ServerPlayer 层级）、
     * target 是 base 的直接子类、且 target 自己声明的非静态字段数为 0。
     * 允许从 foreign 子类恢复到 managed：外部换类只改对象头 klass，基类字段偏移没有变化。
     */
    public static LayoutCheck checkLayout(Class<?> source, Class<?> target, Class<?> base) {
        if (source == null || target == null || base == null) {
            return new LayoutCheck(false, "missing-class", 0);
        }
        if (base.isInterface() || base.isArray() || base.isPrimitive()) {
            return new LayoutCheck(false, "base-not-class", 0);
        }
        if (!base.isAssignableFrom(source)) {
            return new LayoutCheck(false, "source-not-base-subclass", 0);
        }
        if (target == base) {
            return new LayoutCheck(false, "target-is-base", 0);
        }
        if (target.getSuperclass() != base) {
            return new LayoutCheck(false, "target-not-direct-subclass", 0);
        }
        List<Field> fields = declaredInstanceFields(target);
        if (!fields.isEmpty()) {
            return new LayoutCheck(false, "target-has-instance-fields", fields.size());
        }
        return new LayoutCheck(true, "layout-ok", 0);
    }

    /** target 自己声明的所有非静态字段（不含继承字段）。 */
    public static List<Field> declaredInstanceFields(Class<?> type) {
        List<Field> fields = new ArrayList<>();
        if (type == null) {
            return fields;
        }
        for (Field field : type.getDeclaredFields()) {
            if (!Modifier.isStatic(field.getModifiers())) {
                fields.add(field);
            }
        }
        return fields;
    }

    private static String className(Class<?> type) {
        return type == null ? "unavailable" : type.getName();
    }
}
