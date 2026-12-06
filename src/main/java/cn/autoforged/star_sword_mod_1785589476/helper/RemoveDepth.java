package cn.autoforged.star_sword_mod_1785589476.helper;

/**
 * 移除深度 —— 清场时"把实体从世界里拿掉"用哪一档手段。
 *
 * <h2>两档（2.3.25 起把原来的 HARD 合并进 LIST）</h2>
 * <table border="1">
 *   <caption>档位 → 实际动作 → 能突破到哪一层</caption>
 *   <tr><th>档位</th><th>动作</th><th>能突破的防御 / 风险</th></tr>
 *   <tr>
 *     <td>{@link #VANILLA}（普通 remove，默认）</td>
 *     <td>{@code entity.remove(RemovalReason.KILLED)}，走原版完整移除流程</td>
 *     <td>只突破"靠自己内部状态判定要不要移除"的实现。<br>
 *         被 {@code Entity.remove} / {@code setRemoved} / {@code onRemove} 的拦截挡下时<b>完全无效</b>；
 *         但它是唯一会触发 Forge {@code invalidateCaps}、区块实体计数回收等原版收尾动作的档位，
 *         因此副作用最小、最不容易留下幽灵或计数泄漏。</td>
 *   </tr>
 *   <tr>
 *     <td>{@link #LIST}（清列表，强制移除）</td>
 *     <td><b>不调任何 remove 方法</b>：{@code EntityRemover.removeCore} 按"引用身份"清扫实体存储的
 *         通用容器（{@code EntityLookup.byId/byUuid}、{@code EntitySection.allInstances/byClass}、
 *         {@code EntityTickList.active/passive}、{@code PESM.knownUuids/loadingInbox}），
 *         直写 {@code Entity.removalReason/levelCallback} 字段，再回读验证</td>
 *     <td>能突破"方法级"的一切防御（mixin 只能拦方法入口，拦不住 {@code Field.get/set} 与 JDK 容器改写）。
 *         清扫器对"被保护的 ArrayList"还会退化为写 {@code elementData/size}。<br>
 *         <b>剩余风险</b>：① 在服务端 tick 正在迭代这些集合时改动仍可能 {@code ConcurrentModificationException}；
 *         ② 跳过原版回调和 Forge 事件；③ 目标若每 tick 重建实体，需要断根（清静态根/落盘）或断根后清理窗口配合。</td>
 *   </tr>
 * </table>
 *
 * <h2>与其它开关的关系</h2>
 * <p>本档位只在"清场允许绕过 remove"时生效：
 * {@code clear_remove}（是否移除）为假、或玩家的「移除模式」未开，都会强制按 {@link #VANILLA} 走。
 * 这样档位只决定"绕到什么程度"，不改变"移不移"的既有语义。
 *
 * <h2>兼容性</h2>
 * <p>旧版本有三档（`VANILLA` / `HARD` / `LIST`）。2.3.25 起 {@code HARD} 的实现已合并进 {@code LIST}，
 * 因此：旧存档里的编码 1（HARD）与 2（LIST）都读成 {@link #LIST}；字符串 {@code hard/hardRemove}
 * 也解析为 {@link #LIST}。旧配置不会失效，只是"1"和"2"现在等价。
 */
public enum RemoveDepth {

    /** 普通 remove：走原版完整移除流程（默认；副作用最小）。 */
    VANILLA(0, "普通remove"),
    /** 清列表：唯一的"强制移除"实现（字段级身份清扫 + 直写 + 回读验证，不依赖任何 remove 方法）。 */
    LIST(1, "清列表");

    private final int code;
    private final String label;

    RemoveDepth(int code, String label) {
        this.code = code;
        this.label = label;
    }

    /** 面板/存档里用的数字编码：0 / 1。 */
    public int code() {
        return code;
    }

    /** 日志用短名。 */
    public String label() {
        return label;
    }

    /** 面板滑杆的最小/最大（0..1，步长 1）。 */
    public static int minCode() {
        return 0;
    }

    public static int maxCode() {
        return 1;
    }

    /**
     * 按编码还原；越界/非法一律回落到 {@link #LIST}（保持"强制移除"语义），绝不抛异常。
     *
     * <p>兼容旧存档：1=旧 HARD、2=旧 LIST，都映射到现在的 {@link #LIST}。
     */
    public static RemoveDepth fromCode(int value) {
        if (value <= 0) {
            return VANILLA;
        }
        return LIST;
    }

    /**
     * 解析配置值：接受 {@code vanilla/remove/list/清列表}（大小写不敏感）或 {@code 0/1/2}；
     * 旧字符串 {@code hard/hardRemove/1} 也解析为 {@link #LIST}；其余回落到 {@link #LIST}。
     */
    public static RemoveDepth parse(String raw) {
        if (raw == null) {
            return LIST;
        }
        String v = raw.trim();
        if (v.isEmpty()) {
            return LIST;
        }
        try {
            return fromCode(Integer.parseInt(v));
        } catch (NumberFormatException ignored) {
            // 落到下面的名字匹配
        }
        if ("vanilla".equalsIgnoreCase(v) || "remove".equalsIgnoreCase(v)) {
            return VANILLA;
        }
        if ("list".equalsIgnoreCase(v) || "清列表".equals(v)) {
            return LIST;
        }
        if ("hard".equalsIgnoreCase(v) || "hardremove".equalsIgnoreCase(v)
                || "hardRemove".equalsIgnoreCase(v)) {
            return LIST;
        }
        for (RemoveDepth depth : values()) {
            if (depth.name().equalsIgnoreCase(v) || depth.label.equalsIgnoreCase(v)) {
                return depth;
            }
        }
        return LIST;
    }
}
