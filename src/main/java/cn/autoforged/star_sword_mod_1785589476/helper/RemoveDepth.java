package cn.autoforged.star_sword_mod_1785589476.helper;

/**
 * 移除深度 —— 清场时"把实体从世界里拿掉"用哪一档手段。
 *
 * <h2>三档</h2>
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
 *     <td>{@link #HARD}（hardRemove，默认）</td>
 *     <td>绕开 {@code remove()}：直写 {@code removalReason}、调 {@code EntityLookup.remove} /
 *         {@code EntitySection.remove} / {@code EntityTickList.remove}、断 {@code levelCallback}，
 *         再补发移除包</td>
 *     <td>能突破"只拦 {@code Entity.remove}/{@code setRemoved}"的防御。<br>
 *         但对方若连"存储对象自己的方法"也防（例如 omni 那套），这些调用会被静默吞掉 →
 *         服务端仍在 {@code byId/byUuid/active} 里 tick，客户端却收到移除包 = <b>幽灵实体</b>。
 *         另：跳过 {@code remove()} 意味着 {@code invalidateCaps} 等收尾不执行。</td>
 *   </tr>
 *   <tr>
 *     <td>{@link #LIST}（直接清列表）</td>
 *     <td><b>不调任何方法</b>，直接操作内部通用集合：{@code EntityLookup.byId/byUuid}、
 *         section 内 {@code ClassInstanceMultiMap.all/byClass}、{@code EntityTickList.active/passive}</td>
 *     <td>能突破"方法级"的一切防御：这些是通用 Map/List/Set，没有"这是实体表"的结构特征，
 *         对方无法按结构识别，只能靠每 tick 校验一致性发现。<br>
 *         <b>风险最高</b>：① 主线程 tick 正在迭代这些集合时改动可能抛
 *         {@code ConcurrentModificationException}（会被网络层吞掉，表现为数据静默丢失）；
 *         ② 漏清一处索引就等于没清干净；③ 同样跳过全部原版收尾回调。</td>
 *   </tr>
 * </table>
 *
 * <h2>与其它开关的关系</h2>
 * <p>本档位只在"清场允许绕过 remove"时生效：
 * {@code clear_remove}（是否移除）与 {@code clear_hard_remove}（是否允许绕过）任一为假、
 * 或玩家的「移除模式」未开，都会强制按 {@link #VANILLA} 走。这样档位只决定"绕到什么程度"，
 * 不改变"移不移"的既有语义。
 *
 * <p>默认 {@link #HARD}（= 改动前的 hardRemove 行为）。
 */
public enum RemoveDepth {

    /** 普通 remove：走原版完整移除流程（副作用最小）。 */
    VANILLA(0, "普通remove"),
    /** hardRemove：绕开 remove()，调存储对象的方法（默认；能突破只拦 remove 的防御）。 */
    HARD(1, "hardRemove"),
    /** 直接清列表：不调任何方法，直接清内部通用集合（能突破存储对象方法级防御）。 */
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
