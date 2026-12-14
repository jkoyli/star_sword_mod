package cn.autoforged.star_sword_mod_1785589476.admission;

import cn.autoforged.star_sword_mod_1785589476.policy.PolicyGates;

import java.util.Locale;
import java.util.function.Function;

/**
 * <b>P3 准入策略</b>：只回答“现在该不该动手”，不执行任何向量。
 *
 * <p>生效前提（需求固定）：{@code pluginguard.tier = 3} 且 {@code learn != off}。
 * {@code learn=auto/on} 都算激活；{@code off} 只停止“新的动作”，
 * 已在内存里 hollow 的类不会因此还原（见 {@code docs/policy.md}）。
 *
 * <p>读值走 {@link PolicyGates#value(String)}（P1–P5 共用薄入口），
 * 但本类构造器允许注入 {@link Function}，离线测试不需要真的跑策略运行时。
 *
 * <p><b>keepclinit</b>：优先读系统属性 {@value #PROP_KEEPCLINIT}，
 * 其次读预留开关 {@value #SWITCH_KEEPCLINIT}（总表当前没有该项时返回空串，即默认不保留）。
 * 这是“可配”的最小实现，不改共享的 {@code PolicyCatalog}。
 */
public final class AdmissionPolicy {

    /** 第三档是准入制的唯一档位。 */
    public static final int ADMISSION_TIER = 3;

    /** keepclinit 的系统属性（开发/排障直接覆盖）。 */
    public static final String PROP_KEEPCLINIT = "star_sword.admission.keepclinit";

    /**
     * keepclinit 的预留总表开关 id。
     *
     * <p>当前 {@code PolicyCatalog} 没有该项；读取时会得到空串并回落 {@code false}。
     * 若后续在总表里加入该项，本类无需改动即可生效。
     */
    public static final String SWITCH_KEEPCLINIT = "pluginguard.keepclinit";

    private static final String TIER_ID = "pluginguard.tier";
    private static final String LEARN_ID = "learn";

    private final Function<String, String> source;
    private final boolean fixed;

    private volatile int tier;
    private volatile String learn;
    private volatile boolean keepClinit;

    /** 从共享策略入口读取（运行时使用）。 */
    public AdmissionPolicy() {
        this(PolicyGates::value);
    }

    /** 注入读值函数；{@code null} 回落到共享策略入口。 */
    public AdmissionPolicy(Function<String, String> source) {
        this.source = source == null ? PolicyGates::value : source;
        this.fixed = false;
        refresh();
    }

    private AdmissionPolicy(Function<String, String> source, int tier, String learn, boolean keepClinit) {
        this.source = source;
        this.fixed = true;
        this.tier = tier;
        this.learn = normalizeLearn(learn);
        this.keepClinit = keepClinit;
    }

    /** 运行时入口。 */
    public static AdmissionPolicy current() {
        return new AdmissionPolicy();
    }

    /** 测试/离线入口：固定 tier/learn，keepclinit 走系统属性默认。 */
    public static AdmissionPolicy of(int tier, String learn) {
        return of(tier, learn, keepClinitFromProperty());
    }

    /** 测试/离线入口：三项全固定。 */
    public static AdmissionPolicy of(int tier, String learn, boolean keepClinit) {
        int normalizedTier = tier >= 1 && tier <= 3 ? tier : 1;
        return new AdmissionPolicy(id -> null, normalizedTier, learn, keepClinit);
    }

    /**
     * 重新读取热加载策略。
     *
     * <p>固定策略（{@link #of(int, String)}）是 no-op，避免测试被外部 policy.json 影响。
     */
    public void refresh() {
        if (fixed) {
            return;
        }
        tier = parseTier(read(TIER_ID), tier);
        String nextLearn = read(LEARN_ID);
        if (nextLearn != null && !nextLearn.isBlank()) {
            learn = normalizeLearn(nextLearn);
        }
        keepClinit = keepClinitFromProperty() || truthy(read(SWITCH_KEEPCLINIT));
    }

    /** 是否激活：tier=3 且 learn 不是 off。 */
    public boolean active() {
        return tier >= ADMISSION_TIER && !"off".equals(learn);
    }

    /** 当前四态。 */
    public AdmissionState state(boolean contested, boolean scanned) {
        return AdmissionState.compute(active(), contested, scanned);
    }

    public int tier() {
        return tier;
    }

    /** off / auto / on。 */
    public String learn() {
        return learn;
    }

    /** V1 是否保留 {@code <clinit>}。 */
    public boolean keepClinit() {
        return keepClinit;
    }

    /** 一行诊断（状态行用）。 */
    public String describe() {
        return "tier=" + tier + " learn=" + learn + " keepclinit=" + (keepClinit ? 1 : 0)
                + " active=" + (active() ? 1 : 0);
    }

    private String read(String id) {
        try {
            return source.apply(id);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static int parseTier(String raw, int fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            int value = Integer.parseInt(raw.trim());
            return value >= 1 && value <= 3 ? value : 1;
        } catch (RuntimeException ignored) {
            return 1;
        }
    }

    private static String normalizeLearn(String raw) {
        if (raw == null) {
            return "auto";
        }
        String value = raw.trim().toLowerCase(Locale.ROOT);
        return switch (value) {
            case "off", "auto", "on" -> value;
            default -> "auto";
        };
    }

    private static boolean keepClinitFromProperty() {
        try {
            String value = System.getProperty(PROP_KEEPCLINIT, "");
            return truthy(value);
        } catch (SecurityException ignored) {
            return false;
        }
    }

    private static boolean truthy(String raw) {
        if (raw == null) {
            return false;
        }
        String value = raw.trim().toLowerCase(Locale.ROOT);
        return "1".equals(value) || "true".equals(value) || "on".equals(value)
                || "yes".equals(value);
    }
}
