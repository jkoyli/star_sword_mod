package cn.autoforged.star_sword_mod_1785589476.policyeditor;

import java.util.ArrayList;
import java.util.List;

/**
 * 第三档页的白名单/黑名单操作（纯 JDK，不初始化 Swing，供 UI 与离线自检共用）。
 *
 * <p>本系统没有独立的持久化黑名单：
 * <ul>
 *   <li><b>黑名单</b> = tier=3 下不在 W1 平台 / W2 本模组 / W3 trust 的未授权状态；</li>
 *   <li><b>取消黑名单（加入白名单）</b> = 往 {@code trust.jsonl} 写入完整 SHA-256 + 路径（W3）；</li>
 *   <li><b>加入黑名单（移出白名单）</b> = 从 {@code trust.jsonl} 删除该 jar 对应条目，回到未授权。</li>
 * </ul>
 *
 * <p>W1 平台 / W2 本模组受保护：不能加入黑名单（也没有可移除的 trust 条目）。
 * 未授权行已经在黑名单里；W3 行已经在白名单里；两者不能重复操作。
 */
public final class ThirdTierActions {

    /** 两种页面操作。 */
    public enum Action {
        WHITELIST("取消黑名单（加入白名单）"),
        BLACKLIST("加入黑名单（移出白名单）");

        private final String label;

        Action(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }
    }

    /** 单个 jar 的操作结果；{@code applied=false} 时 {@code detail} 是跳过/拒绝原因。 */
    public record EntryResult(ModsScanner.ModJar jar, boolean applied, String detail) {
    }

    /** 一批操作的结果（不写盘；调用方负责 {@link TrustFile#save()} 并读回校验）。 */
    public record Result(Action action, List<EntryResult> entries) {
        public Result {
            entries = List.copyOf(entries);
        }

        public int applied() {
            return (int) entries.stream().filter(EntryResult::applied).count();
        }

        public int skipped() {
            return entries.size() - applied();
        }

        public List<ModsScanner.ModJar> appliedJars() {
            List<ModsScanner.ModJar> out = new ArrayList<>();
            for (EntryResult entry : entries) {
                if (entry.applied() && entry.jar() != null) {
                    out.add(entry.jar());
                }
            }
            return out;
        }

        public List<ModsScanner.ModJar> skippedJars() {
            List<ModsScanner.ModJar> out = new ArrayList<>();
            for (EntryResult entry : entries) {
                if (!entry.applied() && entry.jar() != null) {
                    out.add(entry.jar());
                }
            }
            return out;
        }

        /** 首个拒绝/跳过原因；没有时返回空串。 */
        public String firstSkipReason() {
            for (EntryResult entry : entries) {
                if (!entry.applied() && entry.detail() != null && !entry.detail().isBlank()) {
                    return entry.detail();
                }
            }
            return "";
        }
    }

    private ThirdTierActions() {
    }

    /** 该行能否“取消黑名单（加入白名单）”：仅未授权行。 */
    public static boolean canCancelBlacklist(ModsScanner.ModJar jar) {
        return jar != null && jar.kind() == ModsScanner.Kind.UNAUTHORIZED;
    }

    /** 该行能否“加入黑名单（移出白名单）”：仅 W3 trust 行。 */
    public static boolean canAddBlacklist(ModsScanner.ModJar jar) {
        return jar != null && jar.kind() == ModsScanner.Kind.TRUST;
    }

    public static boolean canApply(ModsScanner.ModJar jar, Action action) {
        if (action == null) {
            return false;
        }
        return switch (action) {
            case WHITELIST -> canCancelBlacklist(jar);
            case BLACKLIST -> canAddBlacklist(jar);
        };
    }

    /** 不能执行该操作时的中文原因（同时用于 tooltip / 状态行）。 */
    public static String rejectReason(ModsScanner.ModJar jar, Action action) {
        if (jar == null) {
            return "未选中 jar。";
        }
        ModsScanner.Kind kind = jar.kind();
        if (action == Action.BLACKLIST) {
            if (kind == ModsScanner.Kind.PLATFORM) {
                return "平台/本模组受保护：W1 平台 jar 不能加入黑名单。";
            }
            if (kind == ModsScanner.Kind.SELF) {
                return "平台/本模组受保护：W2 本模组 jar 不能加入黑名单。";
            }
            if (kind == ModsScanner.Kind.UNAUTHORIZED) {
                return "已在黑名单/未授权：该 jar 不在 W1/W2/W3，无需重复加入黑名单。";
            }
            return "";
        }
        // WHITELIST
        if (kind == ModsScanner.Kind.PLATFORM) {
            return "已在白名单（W1 平台），无需取消黑名单。";
        }
        if (kind == ModsScanner.Kind.SELF) {
            return "已在白名单（W2 本模组，受保护），无需取消黑名单。";
        }
        if (kind == ModsScanner.Kind.TRUST) {
            return "已在白名单（W3 trust），无需取消黑名单。";
        }
        return "";
    }

    /**
     * 页面按钮启用条件：选中的行里是否有该操作的合法目标。
     *
     * <p>tier 不是限制条件：tier=1/2 也允许编辑 trust.jsonl（只是不执行拦截），
     * tier=3 同样可操作。参数保留用于让调用方/测试显式表达 tier 关系，不做门禁。
     */
    public static boolean actionEnabled(List<ModsScanner.ModJar> selected,
                                        Action action,
                                        boolean thirdTierActive) {
        return !applicable(selected, action).isEmpty();
    }

    /** 可用于该操作的行下标（保持表格顺序）。 */
    public static List<Integer> rowsFor(List<ModsScanner.ModJar> jars, Action action) {
        List<Integer> rows = new ArrayList<>();
        if (jars == null) {
            return rows;
        }
        for (int i = 0; i < jars.size(); i++) {
            if (canApply(jars.get(i), action)) {
                rows.add(i);
            }
        }
        return rows;
    }

    /** 所有未授权（黑名单）行的下标；供“全选未授权”。 */
    public static List<Integer> unauthorizedRows(List<ModsScanner.ModJar> jars) {
        return rowsFor(jars, Action.WHITELIST);
    }

    /** 从选中的行里筛出该操作合法的 jar（顺序与表格一致）。 */
    public static List<ModsScanner.ModJar> applicable(List<ModsScanner.ModJar> selected, Action action) {
        List<ModsScanner.ModJar> out = new ArrayList<>();
        if (selected == null) {
            return out;
        }
        for (ModsScanner.ModJar jar : selected) {
            if (canApply(jar, action)) {
                out.add(jar);
            }
        }
        return out;
    }

    /**
     * 在内存的 {@link TrustFile} 上执行操作；不写盘。
     *
     * <p>取消黑名单：对未授权行写入 {@code path + 完整 SHA-256}（见 {@link TrustFile#add}）；
     * 加入黑名单：只移除与该 jar 的 SHA-256 或路径匹配的条目，不会误删其它条目。
     */
    public static Result apply(List<ModsScanner.ModJar> selected, Action action, TrustFile trust) {
        List<EntryResult> results = new ArrayList<>();
        if (selected != null) {
            for (ModsScanner.ModJar jar : selected) {
                if (jar == null) {
                    continue;
                }
                if (!canApply(jar, action)) {
                    results.add(new EntryResult(jar, false, rejectReason(jar, action)));
                    continue;
                }
                if (action == Action.WHITELIST) {
                    results.add(whitelist(jar, trust));
                } else {
                    results.add(blacklist(jar, trust));
                }
            }
        }
        return new Result(action, results);
    }

    private static EntryResult whitelist(ModsScanner.ModJar jar, TrustFile trust) {
        if (trust == null) {
            return new EntryResult(jar, false, "trust.jsonl 未加载，无法写入。");
        }
        if (jar.sha256() == null || jar.sha256().isBlank()) {
            return new EntryResult(jar, false, "SHA-256 不可读，拒绝写入 trust.jsonl。");
        }
        try {
            trust.add(jar.relativePath(), jar.sha256(), "第三档页取消黑名单（加入白名单）");
            return new EntryResult(jar, true, "已加入 trust.jsonl（W3）");
        } catch (IllegalArgumentException duplicate) {
            return new EntryResult(jar, false,
                    "已在 trust.jsonl（跳过）：" + duplicate.getMessage());
        }
    }

    private static EntryResult blacklist(ModsScanner.ModJar jar, TrustFile trust) {
        if (trust == null) {
            return new EntryResult(jar, false, "trust.jsonl 未加载，无法移除。");
        }
        int removed = removeTrustEntries(jar, trust);
        if (removed <= 0) {
            return new EntryResult(jar, false, "trust.jsonl 中未找到该 jar 的条目。");
        }
        return new EntryResult(jar, true, "已移除 trust.jsonl 条目 " + removed + " 条");
    }

    /**
     * 移除与该 jar 匹配的 trust 条目（SHA-256 命中，或路径按 {@link ModsScanner#trustEntryMatchesJar}
     * 命中）；其它条目原样保留。返回移除条数。
     */
    public static int removeTrustEntries(ModsScanner.ModJar jar, TrustFile trust) {
        if (jar == null || trust == null) {
            return 0;
        }
        String sha = jar.sha256() == null ? "" : jar.sha256().toLowerCase(java.util.Locale.ROOT);
        List<TrustFile.Entry> matched = new ArrayList<>();
        for (TrustFile.Entry entry : trust.validEntries()) {
            boolean shaMatch = !sha.isEmpty() && entry.sha256() != null
                    && entry.sha256().equalsIgnoreCase(sha);
            boolean pathMatch = ModsScanner.trustEntryMatchesJar(
                    entry.path(), jar.relativePath(), jar.path());
            if (shaMatch || pathMatch) {
                matched.add(entry);
            }
        }
        int removed = 0;
        for (TrustFile.Entry entry : matched) {
            if (trust.remove(entry)) {
                removed++;
            }
        }
        return removed;
    }

    /** tier 提示：只有 tier=3 才执行拦截。 */
    public static String tierNote(boolean thirdTierActive) {
        return thirdTierActive
                ? "当前 pluginguard.tier=3：未授权 jar 会被准入制拦截。"
                : "当前 tier 不执行拦截，只有 tier=3 才会拦。";
    }

    /**
     * 写盘前确认框文案：jar 名、SHA-12、数量、操作后状态与运行中代价。
     */
    public static String confirmMessage(Action action,
                                        List<ModsScanner.ModJar> selected,
                                        boolean thirdTierActive) {
        StringBuilder body = new StringBuilder();
        body.append("即将执行：").append(action.label()).append("\n\n");
        body.append("将处理的 jar（").append(selected == null ? 0 : selected.size())
                .append(" 个）：\n");
        if (selected != null) {
            for (ModsScanner.ModJar jar : selected) {
                body.append("  - ").append(jar.fileName()).append("  ").append(jar.sha12())
                        .append("  [").append(jar.relativePath()).append("]\n");
            }
        }
        body.append('\n');
        if (action == Action.WHITELIST) {
            body.append("操作后状态：这些 jar 写入 trust.jsonl（完整 SHA-256 + 路径）后属于 W3 白名单，")
                    .append("tier=3 下不再被准入拦截。\n");
            body.append("写盘方式：原子写 + 读回校验；只写 config/star_sword/trust.jsonl，不修改任何 jar。\n");
            body.append("运行中代价：运行中的游戏在下一轮准入扫描会撤销该 jar 已执行的 V2–V9/V11；")
                    .append("V1（已 hollow 的类）不可逆。\n");
        } else {
            body.append("操作后状态：从 trust.jsonl 删除这些 jar 的条目后它们变回未授权；")
                    .append("tier=3 下会被准入拦截。\n");
            body.append("写盘方式：原子写 + 读回校验；只删对应条目，不改动其它 trust 条目，不修改任何 jar。\n");
            body.append("运行中代价：tier=3 下已加载类可能开始被处置，V1 不可逆，重启进程才能完全恢复。\n");
        }
        body.append(tierNote(thirdTierActive)).append("\n\n确认写入 trust.jsonl？");
        return body.toString();
    }
}
