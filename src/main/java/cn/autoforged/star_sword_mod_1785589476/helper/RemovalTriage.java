package cn.autoforged.star_sword_mod_1785589476.helper;

/**
 * <b>移除完整性分型 + 恢复计划 + 恢复验证（E1/E2/E3 的纯逻辑核心，不含 Minecraft 类型）</b>。
 *
 * <p>设计稿（{@code _research/01-调研/05-攻击层级/防移除-玩家存在性防御设计.md}）的核心判断是：
 * 现在"零件散落"——入口门、{@code isRemoved} 压制、{@code removalReason} 还原、重挂看门狗、四态探针
 * 各自为战，缺一条<b>统一判据 → 分型 → 动作 → 验证</b>的链。本类把这条链的决策部分抽成纯逻辑：
 *
 * <ul>
 *   <li>{@link #classify}：输入一组结构读数，输出 {@link Verdict} 与 {@link Action}；</li>
 *   <li>{@link #verify}：恢复后按同一组读数（加 tick 推进）判"恢复是否真的成立"；</li>
 *   <li>两侧共用同一份"必查项"定义，避免恢复写一套、验证写另一套。</li>
 * </ul>
 *
 * <h2>读数语义（{@code Boolean} 三态）</h2>
 * <p>所有读数用包装类型：{@code null} = 读不到（反射漂移/结构不存在），{@code TRUE/FALSE} = 读到。
 * <b>"读不到"绝不能当成"读到了 false"</b>——那会把正常玩家误判成被移除，触发误恢复。
 */
public final class RemovalTriage {

    /** 分型结论（与 {@code EntityIntegrityProbe.Verdict} 同义，这里独立一份以保持纯逻辑可测）。 */
    public enum Verdict {
        /** 读数不可用 / 尚未采样。 */
        UNKNOWN,
        /** 结构完整、tick 推进：正常。 */
        CONSISTENT,
        /** 被移除（removalReason 已写 + 引擎结构里已没有它）。 */
        REMOVED,
        /** removalReason 已写，但引擎结构仍认它。 */
        REASON_ONLY,
        /** 结构摘了但 removalReason 没写。 */
        UNLINKED,
        /** 没被移除，但不在 tick 表 / tick 停滞（被跳过）。 */
        SKIPPED,
        /** 玩家列表（{@code ServerLevel.players} / {@code PlayerList}）身份不一致。 */
        PLAYER_LIST_LOST,
        /** 旧壳（同 UUID 的新实例已经顶上）：不恢复、不误报。 */
        SUPERSEDED,
        /** 合法离场（{@code expected=false}）：只清记录，绝不恢复。 */
        DEPARTED
    }

    /** 分型 → 动作（动作由 {@code ProtectedEntityWatchdog} 执行）。 */
    public enum Action {
        /** 不动作。 */
        NONE,
        /** 合法离场：丢掉权威记录，不恢复。 */
        DROP_EXPECTATION,
        /** 只还原 {@code removalReason=null}（轻动作）。 */
        RESTORE_REASON_ONLY,
        /** 只把实体加回 {@code EntityTickList}（被跳过）。 */
        ADD_TICK,
        /** 只补回玩家列表 / 区块票据。 */
        RESTORE_PLAYER_LIST,
        /** 全链重挂：清残留身份 → 原版挂回入口 → 加 tick 表 → 玩家列表 → tracking → 验证。 */
        FULL_REATTACH,
        /** 读数不可用/旧壳：本轮不动作，下一轮再看。 */
        RETRY_LATER
    }

    /**
     * 一次结构读数。
     *
     * @param expected       权威表认为"这个 UUID 应该存在"（合法离场后为 false）
     * @param superseded     是否是"被同 UUID 新实例顶替的旧壳"
     * @param reasonPresent  直读 {@code Entity.removalReason != null}
     * @param inLookup       {@code EntityLookup} 身份包含（{@code get(uuid) == 该实例}）
     * @param inTickList     {@code EntityTickList.contains(该实例)}
     * @param inSection      当前区块 {@code EntitySection.storage} 身份包含
     * @param inPlayers      {@code ServerLevel.players().contains(该实例)}
     * @param playerListSame {@code PlayerList.getPlayer(uuid) == 该实例}
     * @param tickAdvanced   相对上一次采样的 {@code tickCount} 是否推进
     */
    public record Inputs(boolean expected, boolean superseded,
                         Boolean reasonPresent, Boolean inLookup, Boolean inTickList,
                         Boolean inSection, Boolean inPlayers,
                         Boolean playerListSame, Boolean tickAdvanced) {

        /** 便捷构造：只给四项核心读数（其余为 null）。 */
        public static Inputs core(boolean expected, boolean superseded, Boolean reasonPresent,
                                  Boolean inLookup, Boolean inTickList) {
            return new Inputs(expected, superseded, reasonPresent, inLookup, inTickList,
                    null, null, null, null);
        }
    }

    /** 分型结果。 */
    public record Decision(Verdict verdict, Action action, String reason) {
    }

    /** 恢复验证结果。 */
    public record VerifyResult(boolean ok, String detail) {
    }

    private RemovalTriage() {
    }

    /**
     * 统一判据：一个玩家当前处于哪种状态、该执行哪个动作。
     *
     * <p>判定顺序（不可乱）：合法离场 → 旧壳 → 读数可用性 → 移除理由/结构 → 跳过 → 玩家列表。
     * 先处理"能力边界"（expected/superseded/unknown），再处理"异常"，避免对不该恢复的对象误恢复。
     */
    public static Decision classify(Inputs in) {
        if (in == null || !in.expected()) {
            return new Decision(Verdict.DEPARTED, Action.DROP_EXPECTATION, "expected=false（合法离场）");
        }
        if (in.superseded()) {
            return new Decision(Verdict.SUPERSEDED, Action.RETRY_LATER, "旧壳（同 UUID 新实例已顶替）");
        }
        if (in.reasonPresent() == null || in.inLookup() == null) {
            return new Decision(Verdict.UNKNOWN, Action.RETRY_LATER, "removalReason/EntityLookup 读不到");
        }
        boolean reason = in.reasonPresent();
        boolean lookup = in.inLookup();
        if (reason) {
            if (!lookup) {
                return new Decision(Verdict.REMOVED, Action.FULL_REATTACH, "理由已写 + 结构已摘");
            }
            return new Decision(Verdict.REASON_ONLY, Action.RESTORE_REASON_ONLY, "理由已写但结构仍在");
        }
        if (!lookup) {
            return new Decision(Verdict.UNLINKED, Action.FULL_REATTACH, "结构已摘但理由为空");
        }
        if (in.inTickList() == null) {
            return new Decision(Verdict.UNKNOWN, Action.RETRY_LATER, "EntityTickList 读不到");
        }
        if (!in.inTickList()) {
            return new Decision(Verdict.SKIPPED, Action.ADD_TICK, "不在 tick 表");
        }
        if (Boolean.FALSE.equals(in.tickAdvanced())) {
            return new Decision(Verdict.SKIPPED, Action.ADD_TICK, "tickCount 停滞");
        }
        if (Boolean.FALSE.equals(in.inPlayers())) {
            return new Decision(Verdict.PLAYER_LIST_LOST, Action.RESTORE_PLAYER_LIST, "不在 ServerLevel.players");
        }
        if (Boolean.FALSE.equals(in.playerListSame())) {
            return new Decision(Verdict.PLAYER_LIST_LOST, Action.RESTORE_PLAYER_LIST,
                    "PlayerList 里不是当前实例");
        }
        return new Decision(Verdict.CONSISTENT, Action.NONE, "结构完整");
    }

    /**
     * 恢复验证：恢复动作之后，用同一组读数（+ tick 推进）证明"真的恢复了"。
     *
     * <p>必查项（缺一不可）：{@code removalReason == null}、{@code inLookup == true}、
     * {@code inTickList == true}、{@code tickAdvanced != false}。
     * 其余项（section / players / PlayerList）读到 {@code false} 也算失败，读不到（null）不算失败
     * （反射缺失时不把"证明不了"扩大成"恢复失败"）。
     */
    public static VerifyResult verify(Inputs after) {
        if (after == null) {
            return new VerifyResult(false, "无读数");
        }
        StringBuilder missing = new StringBuilder();
        if (after.reasonPresent() == null) {
            missing.append("removalReason读不到;");
        } else if (after.reasonPresent()) {
            missing.append("removalReason仍非null;");
        }
        if (!Boolean.TRUE.equals(after.inLookup())) {
            missing.append("EntityLookup未含该实例;");
        }
        if (!Boolean.TRUE.equals(after.inTickList())) {
            missing.append("不在tick表;");
        }
        if (Boolean.FALSE.equals(after.inSection())) {
            missing.append("不在区块section;");
        }
        if (Boolean.FALSE.equals(after.inPlayers())) {
            missing.append("不在ServerLevel.players;");
        }
        if (Boolean.FALSE.equals(after.playerListSame())) {
            missing.append("PlayerList身份不一致;");
        }
        if (Boolean.FALSE.equals(after.tickAdvanced())) {
            missing.append("tick未推进;");
        }
        boolean ok = missing.length() == 0;
        return new VerifyResult(ok, ok ? "7 结构 + tick 推进均成立" : missing.toString());
    }
}
