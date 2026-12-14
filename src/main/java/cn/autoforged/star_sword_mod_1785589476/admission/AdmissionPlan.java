package cn.autoforged.star_sword_mod_1785589476.admission;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * <b>一个未授权 jar 的向量计划</b>：类名清单 + 每个向量要碰的目标。
 *
 * <p>启发式只用于“把处置面缩小到最可能的入口”，不做归属判定——归属由
 * {@link AdmissionWhitelist} 负责。目标为空表示“该向量对这一 jar 没有点名目标”，
 * 执行器会按原子级/全局动作处理（例如 V2 attach 拒绝），<b>不伪造成功</b>。
 *
 * <p>V1 的目标是 jar 内全部类（含 {@code <clinit>}，是否保留由 {@code keepclinit} 决定）。
 * V11 的目标只允许是“引用了平台结构（事件总线/服务表/模块图）的第三方类”，
 * 章节说明见 {@link AdmissionVector#V11}：绝不改写平台原始方法体。
 *
 * <p>纯 JDK。
 */
public record AdmissionPlan(List<AdmissionVector> vectors,
                            Map<AdmissionVector, List<String>> targets,
                            List<String> services) {

    public AdmissionPlan {
        vectors = List.copyOf(vectors);
        services = List.copyOf(services);
        Map<AdmissionVector, List<String>> copy = new LinkedHashMap<>();
        for (Map.Entry<AdmissionVector, List<String>> entry : targets.entrySet()) {
            copy.put(entry.getKey(), List.copyOf(entry.getValue()));
        }
        targets = Collections.unmodifiableMap(copy);
    }

    /** 该向量的目标类/结构名；没有则返回空表（不是 null）。 */
    public List<String> targets(AdmissionVector vector) {
        return targets.getOrDefault(vector, List.of());
    }

    /** {@code V9,V8,V4,...}。 */
    public String vectorsText() {
        StringBuilder out = new StringBuilder();
        for (AdmissionVector vector : vectors) {
            if (out.length() > 0) {
                out.append(',');
            }
            out.append(vector.id());
        }
        return out.toString();
    }

    /** 有目标的向量数（诊断用）。 */
    public int targetedCount() {
        int count = 0;
        for (AdmissionVector vector : vectors) {
            if (!targets(vector).isEmpty()) {
                count++;
            }
        }
        return count;
    }

    /**
     * 构建计划。
     *
     * @param jar        jar 路径（只用于日志/诊断，不写盘）
     * @param sha256     完整 SHA-256
     * @param classes    jar 内类内部名（{@code a/b/C}）
     * @param services   {@code META-INF/services/*} 声明（服务接口名）
     * @param references 类 → 常量池引用（可为空；空时不臆造 V11 目标）
     */
    public static AdmissionPlan build(Path jar, String sha256, List<String> classes,
                                      List<String> services,
                                      Map<String, List<String>> references) {
        List<String> names = classes == null ? List.of() : List.copyOf(classes);
        List<String> serviceNames = services == null ? List.of() : List.copyOf(services);
        Map<String, List<String>> refs = references == null ? Map.of() : references;

        Map<AdmissionVector, List<String>> targets = new LinkedHashMap<>();
        for (AdmissionVector vector : AdmissionVector.executionOrder()) {
            targets.put(vector, switch (vector) {
                case V1 -> names;
                case V2, V10 -> List.of();
                case V4 -> serviceNames;
                case V3 -> match(names, refs, "transformer", "classfile", "instrument",
                        "agent", "classloader");
                case V5 -> match(names, refs, "listener", "handler", "subscriber",
                        "event", "bus");
                case V6 -> match(names, refs, "screen", "death", "trap", "keyboard",
                        "keymapping", "mouse");
                case V7 -> match(names, refs, "entity", "container", "inventory",
                        "itemstack", "block", "menutype", "tileentity");
                case V8 -> match(names, refs, "tick", "loop", "scheduler", "task",
                        "runnable", "thread");
                case V9 -> match(names, refs, "reflect", "unsafe", "methodhandle",
                        "lookup", "classloader", "agent");
                case V11 -> match(names, refs, "ieventbus", "eventbus", "serviceloader",
                        "modulelayer", "modulegraph", "imoduleservice", "fml/loading");
            });
        }
        return new AdmissionPlan(AdmissionVector.executionOrder(), targets, serviceNames);
    }

    private static List<String> match(List<String> classes, Map<String, List<String>> refs,
                                      String... tokens) {
        Set<String> matched = new LinkedHashSet<>();
        for (String className : classes) {
            List<String> classRefs = refs.getOrDefault(className, List.of());
            String haystack = (className + " " + String.join(" ", classRefs))
                    .toLowerCase(Locale.ROOT);
            for (String token : tokens) {
                if (haystack.contains(token)) {
                    matched.add(className);
                    break;
                }
            }
        }
        return new ArrayList<>(matched);
    }
}
