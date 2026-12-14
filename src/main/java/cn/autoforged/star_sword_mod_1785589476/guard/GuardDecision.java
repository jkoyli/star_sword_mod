package cn.autoforged.star_sword_mod_1785589476.guard;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

/**
 * <b>P4-F2</b> 单条服务表条目的判定结果。
 *
 * <p>{@link Action#KEEP} 保留；{@link Action#REMOVE} 仅出现在 enforce 且不在
 * contested 退避窗口内；{@link Action#HOLD_BACKOFF} 表示“确认是未授权，但当前处于退避，
 * 先不动”。report 模式下不会产生 REMOVE，只会把 {@link #wouldRemove()} 置真。
 */
public final class GuardDecision {

    /** 执行动作。 */
    public enum Action {
        KEEP, REMOVE, HOLD_BACKOFF
    }

    private final ServiceTableGuard.ServiceEntry entry;
    private final ServiceTableGuard.Classification classification;
    private final Set<String> exemptCodes;
    private final Action action;
    private final boolean wouldRemove;
    private final String reason;
    private final long backoffUntilMillis;

    private GuardDecision(ServiceTableGuard.ServiceEntry entry,
                          ServiceTableGuard.Classification classification,
                          Set<String> exemptCodes, Action action, boolean wouldRemove,
                          String reason, long backoffUntilMillis) {
        this.entry = entry;
        this.classification = classification == null
                ? ServiceTableGuard.Classification.UNKNOWN : classification;
        this.exemptCodes = exemptCodes == null ? Set.of()
                : Collections.unmodifiableSet(new LinkedHashSet<>(exemptCodes));
        this.action = action == null ? Action.KEEP : action;
        this.wouldRemove = wouldRemove;
        this.reason = reason == null ? "" : reason;
        this.backoffUntilMillis = backoffUntilMillis;
    }

    static GuardDecision keep(ServiceTableGuard.ServiceEntry entry,
                              ServiceTableGuard.Classification classification,
                              Set<String> codes, String reason) {
        return new GuardDecision(entry, classification, codes, Action.KEEP, false, reason, 0L);
    }

    static GuardDecision wouldRemove(ServiceTableGuard.ServiceEntry entry,
                                     ServiceTableGuard.Classification classification,
                                     Set<String> codes, String reason) {
        return new GuardDecision(entry, classification, codes, Action.KEEP, true, reason, 0L);
    }

    static GuardDecision remove(ServiceTableGuard.ServiceEntry entry,
                                ServiceTableGuard.Classification classification,
                                Set<String> codes, String reason) {
        return new GuardDecision(entry, classification, codes, Action.REMOVE, true, reason, 0L);
    }

    static GuardDecision hold(ServiceTableGuard.ServiceEntry entry,
                              ServiceTableGuard.Classification classification,
                              Set<String> codes, String reason, long untilMillis) {
        return new GuardDecision(entry, classification, codes, Action.HOLD_BACKOFF,
                false, reason, untilMillis);
    }

    public ServiceTableGuard.ServiceEntry entry() {
        return entry;
    }

    public ServiceTableGuard.Classification classification() {
        return classification;
    }

    /** 命中的 E1–E7 / W3 / FML / MIXIN / AT 证据码。 */
    public Set<String> exemptCodes() {
        return exemptCodes;
    }

    public Action action() {
        return action;
    }

    /** report 模式下“如果 enforce 会摘掉”为 {@code true}。 */
    public boolean wouldRemove() {
        return wouldRemove;
    }

    public boolean remove() {
        return action == Action.REMOVE;
    }

    public String reason() {
        return reason;
    }

    public long backoffUntilMillis() {
        return backoffUntilMillis;
    }

    /** 策略日志/状态行用的一行摘要。 */
    public String logLine() {
        if (entry == null) {
            return "servicetable.decision entry=null";
        }
        return "servicetable.decision service=" + entry.service()
                + " provider=" + entry.providerClass()
                + " owner=" + entry.ownerName()
                + " class=" + classification.name().toLowerCase(Locale.ROOT)
                + " action=" + action.name().toLowerCase(Locale.ROOT)
                + " exempt=" + (exemptCodes.isEmpty() ? "none" : String.join(",", exemptCodes))
                + " reason=" + reason.replace(' ', '_');
    }

    @Override
    public String toString() {
        return logLine();
    }
}
