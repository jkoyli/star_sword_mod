package cn.autoforged.star_sword_mod_1785589476.guard;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * <b>P4-F2</b> 一次服务表扫描的完整计划（只读快照）。
 *
 * <p>enforce 下 {@link #entriesToRemove()} 是交给上层去重注册/屏蔽的条目；
 * {@link #ownEntriesToReAdd()} 是同一个 service 下我方 provider 的“补回”计划
 * （{@link #reAddOwn()}）。report 下两个列表都为空，但 {@link #wouldRemoveCount()}
 * 会给出“如果 enforce 会摘几条”。本类<b>不</b>直接修改 ModLauncher 服务表。
 */
public final class Plan {

    private final ServiceTableGuard.Mode mode;
    private final long generatedAtMillis;

    private final List<ServiceTableGuard.ServiceEntry> entries = new ArrayList<>();
    private final List<GuardDecision> decisions = new ArrayList<>();
    private final List<ServiceTableGuard.ServiceEntry> entriesToRemove = new ArrayList<>();
    private final List<ServiceTableGuard.ServiceEntry> ownEntriesToReAdd = new ArrayList<>();
    private final EnumMap<ServiceTableGuard.Classification, Integer> counts =
            new EnumMap<>(ServiceTableGuard.Classification.class);
    private final Map<String, Integer> serviceCounts = new LinkedHashMap<>();

    private int wouldRemoveCount;
    private int contestedEvents;
    private int contestedLevel;
    private long backoffMillis;
    private long backoffUntilMillis;
    private boolean backoffActive;
    private boolean failOpen;
    private String note = "";

    Plan(ServiceTableGuard.Mode mode, long generatedAtMillis) {
        this.mode = mode == null ? ServiceTableGuard.Mode.REPORT : mode;
        this.generatedAtMillis = generatedAtMillis;
        for (ServiceTableGuard.Classification classification
                : ServiceTableGuard.Classification.values()) {
            counts.put(classification, 0);
        }
    }

    // ===================== 采集（包内可见） =====================

    void addEntry(ServiceTableGuard.ServiceEntry entry) {
        if (entry == null) {
            return;
        }
        entries.add(entry);
        serviceCounts.merge(entry.service(), 1, Integer::sum);
    }

    void addDecision(GuardDecision decision) {
        if (decision == null) {
            return;
        }
        decisions.add(decision);
        counts.merge(decision.classification(), 1, Integer::sum);
        if (decision.action() == GuardDecision.Action.REMOVE) {
            entriesToRemove.add(decision.entry());
        }
        if (decision.wouldRemove() && decision.action() != GuardDecision.Action.REMOVE) {
            wouldRemoveCount++;
        }
    }

    void addReAdd(ServiceTableGuard.ServiceEntry entry) {
        if (entry != null && !ownEntriesToReAdd.contains(entry)) {
            ownEntriesToReAdd.add(entry);
        }
    }

    void contested(int level, long millis, long untilMillis) {
        contestedEvents++;
        contestedLevel = Math.max(contestedLevel, level);
        backoffMillis = Math.max(backoffMillis, millis);
        backoffUntilMillis = Math.max(backoffUntilMillis, untilMillis);
    }

    void backoff(long millis) {
        backoffMillis = Math.max(backoffMillis, millis);
    }

    void backoffActive(boolean active) {
        backoffActive = backoffActive || active;
    }

    void failOpen(String reason) {
        failOpen = true;
        note = reason == null ? "fail-open" : reason;
    }

    // ===================== 只读视图 =====================

    public ServiceTableGuard.Mode mode() {
        return mode;
    }

    public long generatedAtMillis() {
        return generatedAtMillis;
    }

    public List<ServiceTableGuard.ServiceEntry> entries() {
        return Collections.unmodifiableList(entries);
    }

    public List<GuardDecision> decisions() {
        return Collections.unmodifiableList(decisions);
    }

    /** enforce 下要摘掉的外来 service 条目；report 下恒空。 */
    public List<ServiceTableGuard.ServiceEntry> entriesToRemove() {
        return Collections.unmodifiableList(entriesToRemove);
    }

    /** 摘除后要重新补回的我方条目（同一个 service）。 */
    public List<ServiceTableGuard.ServiceEntry> ownEntriesToReAdd() {
        return Collections.unmodifiableList(ownEntriesToReAdd);
    }

    public boolean reAddOwn() {
        return !ownEntriesToReAdd.isEmpty();
    }

    public int removedCount() {
        return entriesToRemove.size();
    }

    /** report 下“如果 enforce 会摘几条”。 */
    public int wouldRemoveCount() {
        return wouldRemoveCount;
    }

    public int keptCount() {
        return decisions.size() - removedCount();
    }

    public int entryCount() {
        return entries.size();
    }

    public int counts(ServiceTableGuard.Classification classification) {
        return counts.getOrDefault(classification, 0);
    }

    public Map<ServiceTableGuard.Classification, Integer> classificationCounts() {
        return Collections.unmodifiableMap(new EnumMap<>(counts));
    }

    public Map<String, Integer> serviceCounts() {
        return Collections.unmodifiableMap(serviceCounts);
    }

    public int selfCount() {
        return counts(ServiceTableGuard.Classification.SELF);
    }

    public int platformCount() {
        return counts(ServiceTableGuard.Classification.PLATFORM);
    }

    public int trustedCount() {
        return counts(ServiceTableGuard.Classification.TRUSTED);
    }

    public int unauthorizedCount() {
        return counts(ServiceTableGuard.Classification.UNAUTHORIZED);
    }

    public int protectedCount() {
        return counts(ServiceTableGuard.Classification.PROTECTED_FML)
                + counts(ServiceTableGuard.Classification.PROTECTED_MIXIN)
                + counts(ServiceTableGuard.Classification.PROTECTED_AT);
    }

    public int unknownCount() {
        return counts(ServiceTableGuard.Classification.UNKNOWN);
    }

    public int contestedEvents() {
        return contestedEvents;
    }

    public int contestedLevel() {
        return contestedLevel;
    }

    public long backoffMillis() {
        return backoffMillis;
    }

    public long backoffUntilMillis() {
        return backoffUntilMillis;
    }

    public boolean backoffActive() {
        return backoffActive;
    }

    public boolean failOpen() {
        return failOpen;
    }

    public String note() {
        return note;
    }

    /** 一条可粘进策略日志的汇总行。 */
    public String summary() {
        return "servicetable.mode=" + mode.name().toLowerCase(Locale.ROOT)
                + " services=" + serviceCounts.size()
                + " entries=" + entries.size()
                + " keep=" + keptCount()
                + " remove=" + removedCount()
                + " wouldRemove=" + wouldRemoveCount
                + " self=" + selfCount()
                + " trusted=" + trustedCount()
                + " platform=" + platformCount()
                + " protected=" + protectedCount()
                + " unauthorized=" + unauthorizedCount()
                + " unknown=" + unknownCount()
                + " readdOwn=" + ownEntriesToReAdd.size()
                + " contested=" + contestedEvents
                + (backoffMillis > 0 ? " backoffMs=" + backoffMillis : "")
                + (failOpen ? " failOpen=true" : "");
    }

    /** 每个 service 一行的诊断文本（按首次出现顺序）。 */
    public List<String> serviceLines() {
        List<String> lines = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (ServiceTableGuard.ServiceEntry entry : entries) {
            if (seen.add(entry.service())) {
                lines.add("servicetable.service " + entry.service()
                        + " count=" + serviceCounts.getOrDefault(entry.service(), 0));
            }
        }
        return lines;
    }

    @Override
    public String toString() {
        return summary();
    }
}
