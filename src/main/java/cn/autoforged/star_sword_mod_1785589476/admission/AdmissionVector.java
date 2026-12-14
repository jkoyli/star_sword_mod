package cn.autoforged.star_sword_mod_1785589476.admission;

import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * <b>P3 第三档准入制的全向量表（唯一来源）</b>。
 *
 * <p>执行顺序固定为
 * {@code V9 -> V8 -> V4 -> V5 -> V1 -> V2 -> V3 -> V6 -> V7 -> V11 -> V10}，
 * 与 {@code docs/policy.md} 的第三档说明一致。顺序不是“优先级越高越先做”，
 * 而是“先断入口、再断循环、再断席位/监听，最后才做全类 hollow”——
 * 越靠后的向量影响面越大、越不可逆。
 *
 * <p><b>回滚语义</b>：{@link #reversible()} 说的是“准入层能不能当场撤销”，
 * 不是“字节能不能还原”。只有 V1 明确是进程内不可逆（{@link #irreversibleReason()}）；
 * 其它向量的回滚文本都写清楚“只撤销标记/停止新动作”，绝不假装字节已恢复。
 *
 * <p><b>V10 是预留位</b>：原生“仅记录”尚未实现，{@link #isRecordOnly()} 为真，
 * 执行器只会记 {@code v10=record-only}，不会伪造成功。
 *
 * <p><b>V11 的“影响可控”三条约束</b>（缺一不可）：
 * <ol>
 *   <li><b>只碰第三方注入段</b>：事件总线条目、服务表条目、模块图边必须能证明来自被拒 jar；</li>
 *   <li><b>平台原体只读</b>：绝不改写平台类/平台方法体，回滚也只回滚第三方条目；</li>
 *   <li><b>不写盘、失败即停</b>：只改进程内结构，单条目失败只记录，不扩散到平台结构。</li>
 * </ol>
 *
 * <p>纯 JDK；无 Minecraft/Forge import。
 */
public enum AdmissionVector {

    V9("V9", 1, "类加载/反射入口打空",
            "撤销反射入口标记并允许第三方类重新解析；已被 hollow 的第三方类字节只在重启后恢复。",
            null, false, false),
    V8("V8", 2, "调度循环体打空",
            "停止对第三方调度/循环类的打空标记并允许其任务重新排队；已写入的字节只在重启后恢复。",
            null, false, false),
    V4("V4", 3, "席位剔除",
            "把剔除的 service 名从准入席位表移除，并交给 seatguard.readd 重新加回；只影响本次进程。",
            null, false, false),
    V5("V5", 4, "事件监听类打空",
            "撤销监听器标记并允许其重新注册；平台原方法逐字节未动，已 hollow 的第三方类不可当场还原。",
            null, false, false),
    V1("V1", 5, "全类 hollow（含 <clinit>，keepclinit 可配）",
            "无法回滚：全类 hollow 只在本次进程内生效，重启进程即恢复原字节；"
                    + "进程内不要尝试还原（会和后续 transformer/redefine 打架）。",
            "已 hollow 的全类字节在本次进程内不可还原；admission.revoke 只能撤销准入标记，"
                    + "V1 仍保持 hollow 状态（v1=irreversible）。",
            false, false),
    V2("V2", 6, "attach 拒绝",
            "恢复 attach 守卫原档位并清除准入层的 denyAttach 标记；未改任何字节。",
            null, false, false),
    V3("V3", 7, "CFT 隔离",
            "丢弃 CFT 隔离名单并允许其 ClassFileTransformer 重新注册；不写盘。",
            null, false, false),
    V6("V6", 8, "trap 屏/按键钩子",
            "清除 trap 屏/按键标记，恢复 setScreen 与键盘入口；不写盘、不改平台原方法。",
            null, false, false),
    V7("V7", 9, "实体/容器入口打空",
            "撤销实体/容器入口标记并允许其重新注册；只影响第三方类，平台原方法未动。",
            null, false, false),
    V11("V11", 10, "平台结构改写（事件总线/服务表/模块图）",
            "只回滚第三方注入段（事件总线条目/服务表条目/模块图边）；平台原始方法体从未被改写，"
                    + "因此不需要也不允许做平台字节回滚。",
            null, false, true),
    V10("V10", 11, "原生仅记录（未做）",
            "无动作（RECORD_ONLY），无需回滚。",
            null, true, false);

    /** 执行顺序（按 {@link #order()} 升序，与枚举声明顺序一致）。 */
    private static final List<AdmissionVector> ORDER = Arrays.stream(values())
            .sorted(Comparator.comparingInt(AdmissionVector::order))
            .toList();

    static {
        int expected = 1;
        for (AdmissionVector vector : ORDER) {
            if (vector.order != expected) {
                throw new IllegalStateException("admission vector order broken at " + vector.id);
            }
            expected++;
        }
    }

    private final String id;
    private final int order;
    private final String title;
    private final String rollback;
    private final String irreversibleReason;
    private final boolean recordOnly;
    private final boolean thirdPartyOnly;

    AdmissionVector(String id, int order, String title, String rollback,
                    String irreversibleReason, boolean recordOnly, boolean thirdPartyOnly) {
        this.id = id;
        this.order = order;
        this.title = title;
        this.rollback = rollback;
        this.irreversibleReason = irreversibleReason;
        this.recordOnly = recordOnly;
        this.thirdPartyOnly = thirdPartyOnly;
    }

    /** 向量 id，例如 {@code V1}。 */
    public String id() {
        return id;
    }

    /** 执行顺序 1..11。 */
    public int order() {
        return order;
    }

    /** 中文标题（日志/状态直接使用）。 */
    public String title() {
        return title;
    }

    /** 准入层是否可以当场撤销本向量。 */
    public boolean reversible() {
        return !recordOnly && irreversibleReason == null;
    }

    /** 不可逆原因；可逆时返回空串（V10 返回 RECORD_ONLY 说明）。 */
    public String irreversibleReason() {
        if (recordOnly) {
            return "RECORD_ONLY：V10 原生仅记录尚未实现（不产生动作，无需回滚）";
        }
        return irreversibleReason == null ? "" : irreversibleReason;
    }

    /** 进程内不可逆标记；只有 V1 为真。 */
    public boolean irreversibleInProcess() {
        return irreversibleReason != null;
    }

    /** 回滚方法（人类可读；执行器只按向量分派，不解析这段文本）。 */
    public String rollback() {
        return rollback;
    }

    /** 是否只是记录、没有动作（V10）。 */
    public boolean isRecordOnly() {
        return recordOnly;
    }

    /** 是否只允许触碰第三方注入段（V11）。 */
    public boolean thirdPartyOnly() {
        return thirdPartyOnly;
    }

    /** 枚举名/id 解析；非法输入返回 null（调用方自己决定降级）。 */
    public static AdmissionVector byId(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String value = raw.trim().toUpperCase(Locale.ROOT);
        for (AdmissionVector vector : values()) {
            if (vector.id.equals(value) || vector.name().equals(value)) {
                return vector;
            }
        }
        return null;
    }

    /** 固定执行顺序（不可变）。 */
    public static List<AdmissionVector> executionOrder() {
        return ORDER;
    }

    /** 实际会做动作的向量数（不含 V10）。 */
    public static int actionCount() {
        int count = 0;
        for (AdmissionVector vector : ORDER) {
            if (!vector.recordOnly) {
                count++;
            }
        }
        return count;
    }

    /** {@code V9,V8,V4,...} 形式的计划文本（日志用）。 */
    public static String planIds() {
        StringBuilder out = new StringBuilder();
        for (AdmissionVector vector : ORDER) {
            if (out.length() > 0) {
                out.append(',');
            }
            out.append(vector.id);
        }
        return out.toString();
    }

    @Override
    public String toString() {
        return id + "(" + title + ")";
    }
}
