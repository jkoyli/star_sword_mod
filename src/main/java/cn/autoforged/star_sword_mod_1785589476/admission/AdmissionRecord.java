package cn.autoforged.star_sword_mod_1785589476.admission;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * <b>一个 jar 的准入档案</b>：扫描事实 + 计划 + 已执行的向量。
 *
 * <p>档案只在内存；进程退出即消失。{@code executedVectors} 是执行器写入的事实，
 * 用于 trust 变化时只撤销“确实动过的向量”，避免假回滚。
 *
 * <p>纯 JDK。
 */
public final class AdmissionRecord {

    private final Path jar;
    private final long size;
    private final long modified;
    private final String sha256;
    private final String sha12;
    private final String loaderName;
    private final AdmissionWhitelist.Decision whitelist;
    private final List<String> classes;
    private final AdmissionPlan plan;
    private final long scannedAt;

    private final Set<AdmissionVector> executedVectors = ConcurrentHashMap.newKeySet();

    private volatile boolean enforced;
    private volatile boolean revoked;
    private volatile long enforcedAt;
    private volatile String enforcementDetail = "";

    public AdmissionRecord(Path jar, long size, long modified, String sha256, String loaderName,
                           AdmissionWhitelist.Decision whitelist, List<String> classes,
                           AdmissionPlan plan, long scannedAt) {
        this.jar = jar;
        this.size = size;
        this.modified = modified;
        this.sha256 = sha256 == null ? "" : sha256;
        this.sha12 = this.sha256.length() >= 12 ? this.sha256.substring(0, 12) : this.sha256;
        this.loaderName = loaderName == null ? "" : loaderName;
        this.whitelist = whitelist == null
                ? new AdmissionWhitelist.Decision(false, false,
                AdmissionWhitelist.NOT_WHITELISTED, "no-decision")
                : whitelist;
        this.classes = classes == null ? List.of() : List.copyOf(classes);
        this.plan = plan == null
                ? AdmissionPlan.build(jar, this.sha256, this.classes, List.of(), java.util.Map.of())
                : plan;
        this.scannedAt = scannedAt;
    }

    public Path jar() {
        return jar;
    }

    public long size() {
        return size;
    }

    public long modified() {
        return modified;
    }

    public String sha256() {
        return sha256;
    }

    /** 12 位短哈希（日志稳定字段）。 */
    public String sha12() {
        return sha12;
    }

    public String loaderName() {
        return loaderName;
    }

    public AdmissionWhitelist.Decision whitelist() {
        return whitelist;
    }

    /** 准入制是否适用（E7）。 */
    public boolean applies() {
        return whitelist.applies();
    }

    /** 是否未授权（适用 + 不在 W1/W2/W3）。 */
    public boolean denied() {
        return whitelist.denied();
    }

    public List<String> classes() {
        return classes;
    }

    public AdmissionPlan plan() {
        return plan;
    }

    public long scannedAt() {
        return scannedAt;
    }

    public boolean enforced() {
        return enforced;
    }

    public boolean revoked() {
        return revoked;
    }

    public long enforcedAt() {
        return enforcedAt;
    }

    public String enforcementDetail() {
        return enforcementDetail;
    }

    public void markEnforced(String detail, long at) {
        this.enforced = true;
        this.enforcementDetail = detail == null ? "" : detail;
        this.enforcedAt = at;
    }

    public void markRevoked() {
        this.revoked = true;
    }

    /** 执行器成功后写入；只有这些向量会被 trust 变化撤销。 */
    public void markExecuted(AdmissionVector vector) {
        if (vector != null) {
            executedVectors.add(vector);
        }
    }

    public Set<AdmissionVector> executedVectors() {
        return Set.copyOf(executedVectors);
    }

    public boolean executed(AdmissionVector vector) {
        return executedVectors.contains(vector);
    }

    /** 一行诊断。 */
    public String describe() {
        return "jar=" + (jar == null ? "?" : jar.getFileName())
                + " sha12=" + sha12
                + " reason=" + whitelist.reason()
                + " classes=" + classes.size()
                + " vectors=" + plan.vectorsText()
                + " enforced=" + (enforced ? 1 : 0)
                + " revoked=" + (revoked ? 1 : 0);
    }
}
