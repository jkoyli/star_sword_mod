package cn.autoforged.star_sword_mod_1785589476.admission;

import cn.autoforged.star_sword_mod_1785589476.helper.selfexempt.SelfExempt;

import java.nio.file.Path;
import java.util.Locale;

/**
 * <b>P3 准入白名单（W1/W2/W3 + E7 边界）</b>。
 *
 * <p>判定顺序是固定的，且 <b>E1–E7 永远优先于“未授权”结论</b>：
 * <ol>
 *   <li><b>W2</b> 我方 jar（{@link SelfExempt#isSelfJar(Path)}，E1/E2）；</li>
 *   <li><b>W1</b> 平台 loader / 平台路径（E6 的准入侧投影）；</li>
 *   <li><b>E7</b> 不在 {@code mods/} 下 ⇒ 准入制不适用（{@code applies=false}）；</li>
 *   <li><b>W3</b> {@code trust.jsonl} 命中（{@link SelfExempt#isTrusted(Path)}）；</li>
 *   <li>其余才是 {@code not-whitelisted}。</li>
 * </ol>
 *
 * <p>本类<b>不产生动作</b>，只回答“这个 jar 归谁”。测试通过 {@link Probe} 注入
 * “假平台/假自己/假信任”，不需要真的启动游戏。
 *
 * <p>纯 JDK；不引用 Minecraft/Forge。
 */
public final class AdmissionWhitelist {

    /** 未授权日志里的稳定原因。 */
    public static final String NOT_WHITELISTED = "not-whitelisted";

    /** 白名单/边界原因码。 */
    public enum Reason {
        /** W1：平台 loader 或平台路径。 */
        W1_PLATFORM("W1"),
        /** W2：本模组/agent 自己。 */
        W2_SELF("W2"),
        /** W3：trust.jsonl 命中。 */
        W3_TRUST("W3"),
        /** E7：不在 mods/ 下，准入制不适用。 */
        E7_NOT_IN_MODS("E7"),
        /** 准入制适用但不在 W1/W2/W3。 */
        DENIED(NOT_WHITELISTED);

        private final String code;

        Reason(String code) {
            this.code = code;
        }

        public String code() {
            return code;
        }
    }

    /**
     * 一个 jar 的判定结果。
     *
     * @param allowed 是否白名单命中（W1/W2/W3）
     * @param applies 准入制是否适用（E7：只有 mods/ 下 jar 才适用）
     * @param reason  原因码（W1/W2/W3/E7/not-whitelisted）
     * @param detail  证据（loader 名/路径），日志排障用
     */
    public record Decision(boolean allowed, boolean applies, String reason, String detail) {

        /** 只有“适用且不在白名单”才算未授权。 */
        public boolean denied() {
            return applies && !allowed;
        }

        /** 拒绝日志用的 reason：未授权统一写 {@code not-whitelisted}。 */
        public String logReason() {
            return denied() ? NOT_WHITELISTED : reason;
        }

        public String describe() {
            return "allowed=" + (allowed ? 1 : 0) + " applies=" + (applies ? 1 : 0)
                    + " reason=" + reason;
        }

        static Decision allow(Reason reason, String detail) {
            return new Decision(true, true, reason.code(), detail);
        }

        static Decision notApplicable(String detail) {
            return new Decision(false, false, Reason.E7_NOT_IN_MODS.code(), detail);
        }

        static Decision deny(String detail) {
            return new Decision(false, true, NOT_WHITELISTED, detail);
        }
    }

    /**
     * 可注入的判定探针。
     *
     * <p>默认实现委托 {@link SelfExempt}；测试可只覆盖关心的方法。
     */
    public interface Probe {
        boolean isSelfJar(Path jar);

        boolean isTrusted(Path jar);

        boolean isPlatformLoader(String loaderName);

        /** 平台路径（libraries/ 等）；默认只看 {@link #isPlatformLoader(String)}。 */
        default boolean isPlatformPath(Path jar) {
            return false;
        }

        default boolean inMods(Path jar) {
            return AdmissionWhitelist.inMods(jar);
        }
    }

    /** 运行时默认探针：E1–E7 唯一来源是 {@link SelfExempt}。 */
    public static final Probe DEFAULT = new Probe() {
        @Override
        public boolean isSelfJar(Path jar) {
            return SelfExempt.isSelfJar(jar);
        }

        @Override
        public boolean isTrusted(Path jar) {
            return SelfExempt.isTrusted(jar);
        }

        @Override
        public boolean isPlatformLoader(String loaderName) {
            return isPlatformLoaderName(loaderName);
        }

        @Override
        public boolean isPlatformPath(Path jar) {
            String path = normalized(jar);
            return path.contains("/libraries/") || path.contains("\\libraries\\");
        }

        @Override
        public boolean inMods(Path jar) {
            return AdmissionWhitelist.inMods(jar);
        }
    };

    private AdmissionWhitelist() {
    }

    /** 默认探针判定。 */
    public static Decision classify(Path jar, String loaderName) {
        return classify(jar, loaderName, DEFAULT);
    }

    /**
     * 核心判定（顺序见类注释）。
     *
     * @param jar        目标 jar；null 视为不适用
     * @param loaderName 实际加载它的 loader 类名（可为空）
     * @param probe      可注入判据
     */
    public static Decision classify(Path jar, String loaderName, Probe probe) {
        if (jar == null) {
            return Decision.notApplicable("jar=null");
        }
        Probe actual = probe == null ? DEFAULT : probe;
        boolean inMods = actual.inMods(jar);
        // W2 永远先判：E1/E2 是“打到自己”的硬边界，不能因为路径在别处就漏掉。
        if (actual.isSelfJar(jar)) {
            return new Decision(true, inMods, Reason.W2_SELF.code(), "self-jar");
        }
        String loader = loaderName == null ? "" : loaderName;
        if (actual.isPlatformLoader(loader) || actual.isPlatformPath(jar)) {
            return new Decision(true, inMods, Reason.W1_PLATFORM.code(),
                    "loader=" + (loader.isBlank() ? "unknown" : loader));
        }
        if (!inMods) {
            return Decision.notApplicable("outside-mods:" + jar.getFileName());
        }
        if (actual.isTrusted(jar)) {
            return new Decision(true, true, Reason.W3_TRUST.code(), "trust.jsonl");
        }
        return Decision.deny("jar=" + jar.getFileName());
    }

    /** E7：路径是否位于 {@code mods/} 下（大小写不敏感，兼容 Windows 分隔符）。 */
    public static boolean inMods(Path jar) {
        if (jar == null) {
            return false;
        }
        String path = normalized(jar);
        return path.contains("/mods/") || path.contains("\\mods\\")
                || path.endsWith("/mods") || path.endsWith("\\mods");
    }

    /** 平台 loader 判据：与 {@link SelfExempt#isWhitelisted(Path, ClassLoader)} 的 loader 部分一致。 */
    public static boolean isPlatformLoaderName(String loaderName) {
        if (loaderName == null || loaderName.isBlank()) {
            return false;
        }
        String name = loaderName.toLowerCase(Locale.ROOT);
        return name.contains("launcher") || name.contains("bootstrap")
                || name.contains("transform") || name.contains("mixin");
    }

    private static String normalized(Path jar) {
        try {
            return jar.toAbsolutePath().normalize().toString().toLowerCase(Locale.ROOT);
        } catch (RuntimeException ignored) {
            return jar.toString().toLowerCase(Locale.ROOT);
        }
    }
}
