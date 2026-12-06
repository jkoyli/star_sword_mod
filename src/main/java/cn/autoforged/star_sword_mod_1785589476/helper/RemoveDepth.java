package cn.autoforged.star_sword_mod_1785589476.helper;

/**
 * 移除深度 —— 清场时"把实体从世界里拿掉"用哪一档手段。
 *
 * <h2>三档（2026-12-06 起 HARD 与 LIST 合并为同一实现）</h2>
 * <table border="1">
 *   <caption>档位 → 实际动作 → 能突破到哪一层</caption>
 *   <tr><th>档位</th><th>动作</th><th>能突破的防御 / 风险</th></tr>
 *   <tr>
 *     <td>{@link #VANILLA}（普通 remove）</td>
 *     <td>{@code entity.remove(RemovalReason.KILLED)}，走原版完整移除流程</td>
 *     <td>只突破"靠自己内部状态判定要不要移除"的实现。<br>
 *         被 {@code Entity.remove} / {@code setRemoved} / {@code onRemove} 的拦截挡下时<b>完全无效</b>；
 *         但它是唯一会触发 Forge {@code invalidateCaps}、区块实体计数回收等原版收尾动作的档位，
 *         因此副作用最小、最不容易留下幽灵或计数泄漏。</td>
 *   </tr>
 *   <tr>
 *     <td>{@link #HARD}</td>
 *     <td>与 {@link #LIST} 共用 {@code EntityRemover.removeCore}：字段级身份清扫 + 直写
 *         {@code removalReason/levelCallback} + 回读验证（只是旧配置/旧调用点的兼容别名）</td>
 *     <td>不再单独维护"调存储对象方法"的实现，避免"方法被 mixin cancel 却静默当成功"。
 *         行为与 {@link #LIST} 一致。</td>
 *   </tr>
 *   <tr>
 *     <td>{@link #LIST}（直接清列表）</td>
 *     <td><b>不调任何 remove 方法</b>，直接按"引用身份"清扫实体存储的通用容器：
 *         {@code EntityLookup.byId/byUuid}、section 内 {@code ClassInstanceMultiMap.all/byClass}、
 *         {@code EntityTickList.active/passive}、{@code PESM.knownUuids/loadingInbox}；
 *         再直写 {@code Entity.removalReason} 与 {@code Entity.levelCallback}，最后回读验证</td>
 *     <td>能突破"方法级"的一切防御（mixin 只能拦方法入口，拦不住 {@code Field.get/set} 与 JDK 容器改写）。
 *         清扫器对"被保护的 ArrayList"还会退化为写 {@code elementData/size}。<br>
 *         <b>剩余风险</b>：① 在服务端 tick 正在迭代这些集合时改动仍可能 {@code ConcurrentModificationException}；
 *         ② 跳过原版回调和 Forge 事件（与旧 HARD 档相同）；③ 目标若每 tick 重建实体，
 *         需要断根（清静态根/落盘）或断根后清理窗口配合，单次移除不够。</td>
 *   </tr>
 * </table>
 *
 * <h2>与其它开关的关系</h2>
 * <p>本档位只在"清场允许绕过 remove"时生效：
 * {@code clear_remove}（是否移除）与 {@code clear_hard_remove}（是否允许绕过）任一为假、
 * 或玩家的「移除模式」未开，都会强制按 {@link #VANILLA} 走。这样档位只决定"绕到什么程度"，
 * 不改变"移不移"的既有语义。
 *
 * <p>默认值：{@code -Dstar_sword.attack.removeDepth} 默认 {@code vanilla}（{@link AttackOptions}）；
 * 面板/存档里的 {@code attack_remove_depth} 0/1/2 继续兼容，1 与 2 现在是同一实现。
 */
public enum RemoveDepth {

    /** 普通 remove：走原版完整移除流程（副作用最小）。 */
    VANILLA(0, "普通remove"),
    /** hardRemove：旧档位名；与 LIST 共用同一套字段清扫实现（兼容别名）。 */
    HARD(1, "hardRemove"),
    /** 直接清列表：唯一"强制移除"实现，字段级身份清扫 + 直写 + 回读验证。 */
    LIST(2, "清列表");

    private final int code;
    private final String label;

    RemoveDepth(int code, String label) {
        this.code = code;
        this.label = label;
    }

    /** 面板/存档里用的数字编码：0 / 1 / 2。 */
    public int code() {
        return code;
    }

    /** 日志用短名。 */
    public String label() {
        return label;
    }

    /** 面板滑杆的最小/最大（0..2，步长 1）。 */
    public static int minCode() {
        return 0;
    }

    public static int maxCode() {
        return 2;
    }

    /** 按编码还原；越界/非法一律回落到 {@link #HARD}（保持默认行为），绝不抛异常。 */
    public static RemoveDepth fromCode(int value) {
        for (RemoveDepth depth : values()) {
            if (depth.code == value) {
                return depth;
            }
        }
        return HARD;
    }

    /**
     * 解析配置值：接受 {@code vanilla/remove/hard/list}（大小写不敏感）或 {@code 0/1/2}，
     * 其余回落到 {@link #HARD}。
     */
    public static RemoveDepth parse(String raw) {
        if (raw == null) {
            return HARD;
        }
        String v = raw.trim();
        if (v.isEmpty()) {
            return HARD;
        }
        try {
            return fromCode(Integer.parseInt(v));
        } catch (NumberFormatException ignored) {
            // 落到下面的名字匹配
        }
        if ("vanilla".equalsIgnoreCase(v) || "remove".equalsIgnoreCase(v)) {
            return VANILLA;
        }
        for (RemoveDepth depth : values()) {
            if (depth.name().equalsIgnoreCase(v) || depth.label.equalsIgnoreCase(v)) {
                return depth;
            }
        }
        return HARD;
    }
}
