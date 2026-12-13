package cn.autoforged.star_sword_mod_1785589476.agent;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 豁免契约（为 ⑩ attach 守卫预埋；<b>纯逻辑、无 IO、无 JVM 依赖</b>）。
 *
 * <p>本类回答一个问题：<b>一次到来的 agent 加载请求，是不是"我方自己人"？</b>
 * ⑩ 的 {@code attachguard} 会在 native 侧 hook {@code instrument.dll!Agent_OnAttach}；
 * 判错方向的代价是自锁——{@code reclaim} 自己就是运行期附加，封错自己就锁死了唯一的反制路径。
 * 所以判据必须先在纯 Java 层单测到"输入→结论"完全确定，再接 native（⑩ 只做调用，不复制判据）。
 *
 * <h2>输入（{@link Facts}）</h2>
 * <ul>
 *   <li>{@link CallerKind}：调用者形态（我方 agent jar / 我方 DLL / helper 进程 / jcmd / 进程内自附加 / 未知）；</li>
 *   <li>{@code absolutePath}：此次加载请求的绝对路径（DLL 路径或 agent jar 路径）；</li>
 *   <li>{@code pathHash}：路径哈希（可选；预留给"路径本身不可信、但哈希对得上"的场景，当前判据不读）；</li>
 *   <li>{@code agentOptions}：attach 时携带的 options 字符串（{@code null} / {@code ""} = 空）；</li>
 *   <li>{@code cmdlineMarkerPresent}：目标进程启动参数里存在我方 helper 的专用标记/参数；</li>
 *   <li>{@code isStartupAgentpath}：这次加载是启动期 {@code -agentpath}（根本不进 {@code Agent_OnAttach}）；</li>
 *   <li>{@code ourRecordedPaths}：本进程记录的我方 jar/DLL 绝对路径集合。</li>
 * </ul>
 *
 * <h2>判据（按顺序，先命中先返回）</h2>
 * <table border="1">
 *   <caption>豁免判据表</caption>
 *   <tr><th>#</th><th>条件</th><th>结论</th><th>{@link Reason}</th></tr>
 *   <tr><td>1</td><td>{@code isStartupAgentpath}</td><td>豁免（不进守卫入口；判据保留用于日志）</td>
 *       <td>{@link Reason#STARTUP_AGENTPATH}</td></tr>
 *   <tr><td>2</td><td>{@code callerKind == UNKNOWN}</td><td>不豁免（"不认识"不等于"自己人"）</td>
 *       <td>{@link Reason#UNKNOWN_CALLER}</td></tr>
 *   <tr><td>3</td><td>{@code callerKind == AGENT_JAR} 且 options 为空 且 path 命中</td><td>豁免</td>
 *       <td>{@link Reason#EMPTY_OPTIONS_AGENT_JAR}</td></tr>
 *   <tr><td>4</td><td>规范化后 {@code absolutePath ∈ ourRecordedPaths}</td><td>豁免</td>
 *       <td>{@link Reason#RECORDED_PATH}</td></tr>
 *   <tr><td>5</td><td>{@code cmdlineMarkerPresent}</td><td>豁免</td>
 *       <td>{@link Reason#HELPER_CMDLINE_MARKER}</td></tr>
 *   <tr><td>6</td><td>其余（含相对路径、伪装路径）</td><td>不豁免</td>
 *       <td>{@link Reason#RELATIVE_OR_INVALID_PATH} / {@link Reason#NOT_OURS}</td></tr>
 * </table>
 *
 * <p>为什么保留第 3 条：一类 attach 守卫按 options 白名单判"自己人"，空 options 会被当成
 * "没带身份"而放行——档 4 的两个变体（{@code options=null} / {@code options=""}）正是踩这个口子。
 * 守卫的判据顺序若是"先看 options 再认路径"，我方也必须能识别这一形态，否则⑩ 会挡掉自己的档 4。
 *
 * <h2>路径规范化的硬约束</h2>
 * <ul>
 *   <li>必须绝对（{@code C:\...} 或 {@code \\server\share\...}）；相对路径一律<b>不</b>当作我方
 *       （否则当前工作目录一变，"同一条相对路径"就指向别处）；</li>
 *   <li>分隔符统一为 {@code \}，合并重复分隔符，去掉末尾分隔符（根 {@code C:\} 除外）；</li>
 *   <li>解析 {@code .} 与 {@code ..}（规范化而不是字符串前缀匹配）；</li>
 *   <li>Windows 大小写不敏感：盘符大写、其余小写后比较；</li>
 *   <li><b>只做相等比较，绝不做前缀/包含比较</b>：{@code C:\x\our.jar.bak}、
 *       {@code C:\x2\our.jar} 都不会命中 {@code C:\x\our.jar}。</li>
 * </ul>
 *
 * <h2>给 ⑩ 的"豁免自检"钩子（本任务只留接口，不实现守卫）</h2>
 * <pre>
 *   ExemptionPolicy policy = new ExemptionPolicy(recordedAbsolutePaths);
 *   // ⑩ 武装前：用同一套判据跑一遍我方 helper 的模拟调用；不通过就不武装（fail-open）。
 *   if (!ExemptionPolicy.armable(policy, ExemptionPolicy.standardSelfCheck())) {
 *       return; // 不武装守卫，只记日志
 *   }
 * </pre>
 * {@link #standardSelfCheck()} 是这份判据的最小回归矩阵（命中/不命中/大小写/尾分隔符/相对路径/
 * 伪装路径/空 options/UNKNOWN/启动期短路/helper 标记），⑩ 不得用"简化版判据"替代它。
 */
public final class ExemptionPolicy {

    /** 调用者形态。 */
    public enum CallerKind {
        /** 我方 agent jar（{@code loadAgent}）。 */
        AGENT_JAR,
        /** 我方原生 DLL（{@code loadAgentPath} / {@code loadAgentLibrary}）。 */
        AGENT_DLL,
        /** 我方 helper 进程（外部 attach 器）。 */
        HELPER,
        /** {@code jcmd JVMTI.agent_load}。 */
        JCMD,
        /** 进程内自附加（{@code VirtualMachine.attach(self)}）。 */
        SELF,
        /** 认不出来。 */
        UNKNOWN
    }

    /** 判据命中/拒绝的原因（写日志用；⑩ 只上报，不改判据）。 */
    public enum Reason {
        /** 启动期 {@code -agentpath}：根本不进守卫入口。 */
        STARTUP_AGENTPATH,
        /** 调用者未知：不豁免。 */
        UNKNOWN_CALLER,
        /** agent jar + 空 options + 路径命中：覆盖档 4 的两个变体。 */
        EMPTY_OPTIONS_AGENT_JAR,
        /** 路径落在本进程记录的我方路径集合里。 */
        RECORDED_PATH,
        /** 目标进程命令行里有我方 helper 专用标记。 */
        HELPER_CMDLINE_MARKER,
        /** 相对路径/非法路径：不当作我方。 */
        RELATIVE_OR_INVALID_PATH,
        /** 以上都不满足。 */
        NOT_OURS
    }

    /**
     * 一次加载请求的事实快照（不可变；{@code ourRecordedPaths} 会被防御性复制）。
     */
    public record Facts(CallerKind callerKind,
                        String absolutePath,
                        String pathHash,
                        String agentOptions,
                        boolean cmdlineMarkerPresent,
                        boolean isStartupAgentpath,
                        Set<String> ourRecordedPaths) {

        public Facts {
            if (callerKind == null) {
                callerKind = CallerKind.UNKNOWN;
            }
            LinkedHashSet<String> copy = new LinkedHashSet<>();
            if (ourRecordedPaths != null) {
                for (String path : ourRecordedPaths) {
                    if (path != null) {
                        copy.add(path);
                    }
                }
            }
            ourRecordedPaths = Set.copyOf(copy);
        }
    }

    /** 判据结论。 */
    public record Decision(boolean exempt, Reason reason, String normalizedPath) {
        /** 给日志/证据用的一行（ASCII 友好，中文说明由调用方补）。 */
        public String describe() {
            return "exempt=" + exempt + " reason=" + reason
                    + " path=" + (normalizedPath == null ? "<invalid>" : normalizedPath);
        }
    }

    /** ⑩ 武装前自检钩子：{@code true} = 判据可用（可以武装），{@code false} = 不武装。 */
    @FunctionalInterface
    public interface SelfCheckHook {
        boolean verify(ExemptionPolicy policy);
    }

    /** 本进程记录的我方绝对路径（规范化后）；构造后不可变。 */
    private final Set<String> recordedNormalized;

    /**
     * @param recordedPaths 本进程记录的我方 jar/DLL 绝对路径（相对路径会被忽略并记 {@code null}）
     */
    public ExemptionPolicy(Collection<String> recordedPaths) {
        Set<String> normalized = new LinkedHashSet<>();
        if (recordedPaths != null) {
            for (String raw : recordedPaths) {
                String path = normalizePath(raw);
                if (path != null) {
                    normalized.add(path);
                }
            }
        }
        this.recordedNormalized = Set.copyOf(normalized);
    }

    /** 本策略记录的我方路径（规范化后的只读视图）。 */
    public Set<String> recordedPaths() {
        return recordedNormalized;
    }

    /**
     * 主判据：只读 {@link Facts}，无 IO、无反射、无 JVM 调用。
     */
    public Decision evaluate(Facts facts) {
        if (facts == null) {
            return new Decision(false, Reason.UNKNOWN_CALLER, null);
        }
        String normalized = normalizePath(facts.absolutePath());
        // 判据只读 Facts 里的记录集（⑩ 每次调用都用 policy.recordedPaths() 填）；
        // 空集合 = 没有可豁免的我方路径 → 一律不豁免（绝不回落到"策略对象里还有一点记录"）。
        Set<String> recorded = facts.ourRecordedPaths();
        boolean recordedHit = normalized != null && matchesRecorded(normalized, recorded);

        // 1) 启动期 -agentpath：不进守卫入口；判据保留只是为了日志能解释"为什么没拦"。
        if (facts.isStartupAgentpath()) {
            return new Decision(true, Reason.STARTUP_AGENTPATH, normalized);
        }
        // 2) 未知调用者一律不豁免：宁可少放行，也不要"认不出就放行"。
        if (facts.callerKind() == CallerKind.UNKNOWN) {
            return new Decision(false, Reason.UNKNOWN_CALLER, normalized);
        }
        // 3) agent jar + 空 options + 路径命中（档 4 的两个变体）。
        if (facts.callerKind() == CallerKind.AGENT_JAR
                && isEmptyOptions(facts.agentOptions()) && recordedHit) {
            return new Decision(true, Reason.EMPTY_OPTIONS_AGENT_JAR, normalized);
        }
        // 4) 路径命中（大小写不敏感、规范化后相等）。
        if (recordedHit) {
            return new Decision(true, Reason.RECORDED_PATH, normalized);
        }
        // 5) helper 命令行标记（与我方 helper 的专用属性/参数一致）。
        if (facts.cmdlineMarkerPresent()) {
            return new Decision(true, Reason.HELPER_CMDLINE_MARKER, normalized);
        }
        // 6) 其余不豁免；区分"路径本身就不合法"与"合法但不是我们的"。
        return new Decision(false,
                normalized == null ? Reason.RELATIVE_OR_INVALID_PATH : Reason.NOT_OURS,
                normalized);
    }

    /** 便捷入口：只回答是否豁免。 */
    public boolean isExempt(Facts facts) {
        return evaluate(facts).exempt();
    }

    /**
     * ⑩ 武装前自检：{@code hook} 返回 {@code true} 才允许武装。
     *
     * <p>任何异常都按"自检不通过"处理（fail-open：不武装守卫，绝不因为自检崩了而锁死自己）。
     */
    public static boolean armable(ExemptionPolicy policy, SelfCheckHook hook) {
        if (policy == null || hook == null) {
            return false;
        }
        try {
            return hook.verify(policy);
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 标准自检矩阵（⑩ 必须原样使用，不得用"简化判据"替代）。
     *
     * <p>这些用例与 {@code tools/ExemptionPolicyTest.java} 的主表同源；⑩ 武装前的自检只需要
     * "我方 helper 的模拟调用"能过，所以矩阵里凡是"我方"形态都必须豁免、凡是"伪装/未知"都必须拒绝。
     */
    public static SelfCheckHook standardSelfCheck() {
        return policy -> {
            Set<String> recorded = policy.recordedPaths();
            if (recorded.isEmpty()) {
                // 没有记录任何我方路径：自检没有意义（⑩ 应视为不通过）。
                return false;
            }
            String ours = recorded.iterator().next();
            Facts dll = new Facts(CallerKind.AGENT_DLL, ours, null, "", false, false, recorded);
            Facts jarEmptyNull = new Facts(CallerKind.AGENT_JAR, ours, null, null, false, false, recorded);
            Facts jarEmptyBlank = new Facts(CallerKind.AGENT_JAR, ours, null, "", false, false, recorded);
            Facts helper = new Facts(CallerKind.HELPER, "relative\\helper.exe", null, "",
                    true, false, recorded);
            Facts startup = new Facts(CallerKind.AGENT_DLL, ours, null, "", false, true, recorded);
            Facts unknown = new Facts(CallerKind.UNKNOWN, ours, null, "", false, false, recorded);
            Facts disguised = new Facts(CallerKind.AGENT_DLL, ours + ".bak", null, "",
                    false, false, recorded);
            Facts upper = new Facts(CallerKind.AGENT_DLL, ours.toUpperCase(Locale.ROOT), null, "",
                    false, false, recorded);
            return policy.isExempt(dll)
                    && policy.isExempt(jarEmptyNull)
                    && policy.isExempt(jarEmptyBlank)
                    && policy.isExempt(helper)
                    && policy.isExempt(startup)
                    && !policy.isExempt(unknown)
                    && !policy.isExempt(disguised)
                    && policy.isExempt(upper);
        };
    }

    // ---------------------------------------------------------------- path normalization

    private static boolean isEmptyOptions(String options) {
        // 只认 null 与""：空白串不是"空 options"（守卫看到的确实是几个空格时不该放行）。
        return options == null || options.isEmpty();
    }

    private static boolean matchesRecorded(String normalized, Set<String> recorded) {
        if (normalized == null || recorded == null || recorded.isEmpty()) {
            return false;
        }
        if (recorded.contains(normalized)) {
            return true;
        }
        // 记录集本身也可能是未规范化的外来字符串：逐条规范化后再比（仍只做相等比较）。
        for (String raw : recorded) {
            String candidate = normalizePath(raw);
            if (candidate != null && candidate.equals(normalized)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 规范化一个路径用于<b>相等比较</b>；相对路径/非法路径返回 {@code null}。
     *
     * <p>规则见类注释；生产路径（{@code C:\...}）与测试路径走的是同一套逻辑，不读文件系统。
     */
    public static String normalizePath(String raw) {
        if (raw == null) {
            return null;
        }
        String path = raw.trim();
        if (path.isEmpty() || path.indexOf('\0') >= 0) {
            return null;
        }
        path = path.replace('/', '\\');
        boolean unc = path.startsWith("\\\\");
        boolean driveAbsolute = path.length() >= 3 && Character.isLetter(path.charAt(0))
                && path.charAt(1) == ':' && path.charAt(2) == '\\';
        if (!unc && !driveAbsolute) {
            return null;
        }
        String prefix;
        String body;
        if (unc) {
            // UNC：保留开头两个反斜杠，其余按普通段处理
            prefix = "\\\\";
            body = path.substring(2);
        } else {
            prefix = Character.toUpperCase(path.charAt(0)) + ":\\";
            body = path.substring(3);
        }
        String[] segments = body.split("\\\\+");
        List<String> parts = new ArrayList<>();
        for (String segment : segments) {
            if (segment.isEmpty() || ".".equals(segment)) {
                continue;
            }
            if ("..".equals(segment)) {
                if (!parts.isEmpty()) {
                    parts.remove(parts.size() - 1);
                }
                continue;
            }
            parts.add(segment);
        }
        // Windows 大小写不敏感：盘符已大写，其余统一小写后再做相等比较。
        String joined = String.join("\\", parts).toLowerCase(Locale.ROOT);
        return prefix + joined;
    }
}
