package cn.autoforged.star_sword_mod_1785589476.dispatch;

import cn.autoforged.star_sword_mod_1785589476.agent.AgentInstrumentation;
import cn.autoforged.star_sword_mod_1785589476.helper.ModLog;
import net.minecraft.world.entity.Entity;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * dispatch 执行队列：只在 server 主线程推进，每 tick 有类预算。
 *
 * <p>为什么必须排队而不是命令回调里一口气打空：一条命令可能命中几十/上百个类，
 * 每次 {@code redefineClasses} 都要走 JVM 的类重定义；同步跑完会把服务器 tick 卡到超时。
 * 队列把"计划"与"执行"分开：命令只打印计划/入队，真正的写字节在下一 tick 开始，
 * 每 tick 最多 {@link DispatchPolicy#DEFAULT_TICK_BUDGET} 类，逐类 try/catch。
 *
 * <p><b>默认关</b>：没有 {@code --confirm} 的命令根本不会创建 Job。
 */
public final class DispatchEngine {

    /**
     * 待执行队列。用并发队列而不是 ArrayDeque：假死亡屏反击的入口在客户端渲染线程，
     * 而 {@link #tick()} 在服务端主线程；两个线程同时读写必须无锁安全。
     * Job 内部字段仍只由 tick 线程推进。
     */
    private static final ConcurrentLinkedQueue<Job> QUEUE = new ConcurrentLinkedQueue<>();
    private static final List<Executed> EXECUTED = new ArrayList<>();

    private static final AtomicInteger JOB_IDS = new AtomicInteger();
    private static int nativePollTicks;

    /** 最近一次点名的目标 jar 的类加载器；{@code dispatch loadclass} 用它加载"后加载类"。 */
    private static volatile ClassLoader activeLoader;

    private DispatchEngine() {
    }

    /** 一次处置的运行期记录。 */
    public static final class Executed {
        public final String target;
        public final int classes;
        public final int methods;
        public final int failed;
        public final long finishedAtMillis;

        Executed(String target, int classes, int methods, int failed) {
            this.target = target;
            this.classes = classes;
            this.methods = methods;
            this.failed = failed;
            this.finishedAtMillis = System.currentTimeMillis();
        }
    }

    private static final class Job {
        final int id;
        final String target;
        final List<Class<?>> classes;
        final boolean force;
        final HollowTargets.JarGroup group;
        final boolean persist;
        int index;
        int classesDone;
        int methodsDone;
        int failed;

        /** 0 = redefine 已加载类；1 = 预生成 jar 内未加载类（B3）。 */
        int phase;
        HollowStore.Source source;
        List<String> pregenNames = List.of();
        int pregenIndex;
        final List<HollowStore.Generated> generated = new ArrayList<>();
        int pregenMethods;
        int pregenSkipped;
        long pregenBytes;

        Job(int id, String target, List<Class<?>> classes, boolean force,
            HollowTargets.JarGroup group, boolean persist) {
            this.id = id;
            this.target = target;
            this.classes = classes;
            this.force = force;
            this.group = group;
            this.persist = persist;
        }

        String jarPath() {
            return group == null ? null : group.path;
        }

        String jarSha() {
            return group == null ? null : group.sha256;
        }
    }

    /** 计划摘要（dryrun / 命令回显）。 */
    public static final class Plan {
        public final List<Class<?>> accepted = new ArrayList<>();
        public final List<String> rejected = new ArrayList<>();
        public int methods;

        public int classes() {
            return accepted.size();
        }
    }

    /**
     * 生成计划：不写字节。launch 服务未加 {@code --force} 时计入 rejected。
     */
    public static Plan plan(List<Class<?>> candidates, String prefix, boolean force) {
        Plan plan = new Plan();
        for (Class<?> type : candidates) {
            try {
                if (type == null) {
                    continue;
                }
                String name = type.getName();
                if (DispatchPolicy.isRefused(name)) {
                    plan.rejected.add(name + "(platform-or-self)");
                    continue;
                }
                if (prefix != null && !prefix.isBlank() && !name.startsWith(prefix)) {
                    continue;
                }
                if (DispatchPolicy.isLaunchService(TargetPicker.hierarchyNames(type)) && !force) {
                    plan.rejected.add(name + "(launch-service-needs-force)");
                    continue;
                }
                byte[] bytes = TargetPicker.classBytes(type);
                int methods = HollowPatcher.countMethods(bytes);
                if (methods == 0) {
                    plan.rejected.add(name + "(no-hollowable-methods-or-no-bytes)");
                    continue;
                }
                plan.accepted.add(type);
                plan.methods += methods;
            } catch (Throwable throwable) {
                plan.rejected.add((type == null ? "null" : type.getName()) + "(" + throwable + ")");
            }
        }
        return plan;
    }

    /** 入队；返回 job id。调用方必须已经过 {@code --confirm}。 */
    public static int enqueue(String target, List<Class<?>> classes, boolean force) {
        return enqueue(target, classes, force, (TargetPicker.TargetSelection) null, false);
    }

    /**
     * 入队，并把目标 jar 的路径 + SHA 下发给加载期兜底（B3）。
     *
     * <p>兼容旧调用：只拿到 jar 路径/SHA 时先扫描成 jar 组（外层 + 内嵌）。
     */
    public static int enqueue(String target, List<Class<?>> classes, boolean force,
                              String jarPath, String jarSha) {
        TargetPicker.TargetSelection selection = null;
        HollowTargets.JarGroup group = HollowStore.scanGroup(jarPath);
        if (group != null && jarSha != null) {
            group = new HollowTargets.JarGroup(group.path, jarSha, group.members);
        }
        if (group != null) {
            selection = new TargetPicker.TargetSelection(group, classes, List.of());
        }
        return enqueue(target, classes, force, selection, false);
    }

    /**
     * 入队（P1/P2）：{@code selection} 携带外层 + 内嵌 jar 组；{@code persist} 表示执行完成后
     * 原子写 persist.tsv（调用方必须已经过 {@code --confirm}）。
     */
    public static int enqueue(String target, List<Class<?>> classes, boolean force,
                              TargetPicker.TargetSelection selection, boolean persist) {
        int id = JOB_IDS.incrementAndGet();
        HollowTargets.JarGroup group = selection == null ? null : selection.group;
        Job job = new Job(id, target, new ArrayList<>(classes), force, group, persist);
        if (group != null) {
            ClassLoader loader = classLoaderFor(classes);
            if (loader != null) {
                activeLoader = loader;
            }
            // 预生成阶段会按 tick 逐类读 jar/内嵌 jar；这里只打开一次。
            job.source = HollowStore.Source.open(group.path);
            if (job.source != null) {
                job.pregenNames = job.source.names();
                ModLog.log(ModLog.AGENT, "dispatch.loadhollow pregen-plan jar="
                        + DispatchPolicy.describeTarget(group.path)
                        + " candidates=" + job.pregenNames.size()
                        + " jars=" + group.jarCount()
                        + " nested=" + group.nestedCount()
                        + " persist=" + (persist ? 1 : 0)
                        + " sha256=" + DispatchPolicy.shortSha(group.sha256));
            } else {
                ModLog.log(ModLog.AGENT, "dispatch.loadhollow pregen-plan jar="
                        + DispatchPolicy.describeTarget(group.path)
                        + " candidates=0 reason=source-open-fail（启用 agent fallback）");
            }
        }
        QUEUE.add(job);
        ModLog.log(ModLog.AGENT, "dispatch.enqueue id=" + id + " target="
                + DispatchPolicy.describeTarget(target) + " classes=" + classes.size()
                + " force=" + (force ? 1 : 0) + " persist=" + (persist ? 1 : 0));
        return id;
    }

    /**
     * <b>按实体目标</b>的处置入口：面板「危险区」开关触发的路径（等价于命令行加了 {@code --confirm}）。
     *
     * <p>为什么必须复用这里：危险能力只允许<b>一条执行路径</b>——都必须经过
     * {@link #plan}（平台/我方拒绝、launch 服务、结构校验）与 {@link #tick}（server 主线程、每 tick 20 类预算）。
     * 新开一条"攻击时直接 redefine"的路径会绕开预算与拒绝面，正是这类能力最容易出事的地方。
     *
     * <p>目标 = 调用方刚命中的实体：默认只处置它的<b>运行时类</b>（{@link DispatchPolicy.Danger#scope()}，
     * 可配 {@code jar} 处置整个来源）。被拒绝/计划为空时记 {@code dispatch.auto.skip}，返回 0。
     *
     * @param trigger 触发来源（日志用，例如 {@code attack-sneak}）
     * @param target  命中的实体（只取 {@code getClass()}，不读它的血量/状态）
     * @param force   是否允许处置 launch 服务实现（面板路径恒为 false）
     * @return 入队后的 job id；跳过时返回 0
     */
    public static int enqueueForEntity(String trigger, Entity target, boolean force) {
        if (target == null) {
            ModLog.log(ModLog.AGENT, "dispatch.auto.skip trigger=" + trigger + " reason=no-target");
            return 0;
        }
        Class<?> type = target.getClass();
        String className = type.getName();
        List<Class<?>> candidates;
        String targetDesc;
        String jarPath = null;
        String jarSha = null;
        if (DispatchPolicy.Danger.SCOPE_JAR.equals(DispatchPolicy.Danger.scope())) {
            TargetPicker.JarGroup group = TargetPicker.pickJar(TargetPicker.sourcePath(type));
            if (group == null || group.classes.isEmpty()) {
                ModLog.log(ModLog.AGENT, "dispatch.auto.skip trigger=" + trigger
                        + " reason=jar-not-found class=" + className);
                return 0;
            }
            candidates = group.classes;
            targetDesc = group.displayPath();
            jarPath = group.path;
            jarSha = group.sha256;
        } else {
            if (DispatchPolicy.isRefused(className)) {
                ModLog.log(ModLog.AGENT, "dispatch.auto.skip trigger=" + trigger
                        + " reason=platform-or-self class=" + className);
                return 0;
            }
            candidates = List.of(type);
            targetDesc = "entity:" + className;
        }
        Plan plan = plan(candidates, null, force);
        if (plan.classes() == 0) {
            ModLog.log(ModLog.AGENT, "dispatch.auto.skip trigger=" + trigger
                    + " reason=plan-empty class=" + className + " skipped=" + plan.rejected.size());
            return 0;
        }
        int job = enqueue(targetDesc, plan.accepted, force, jarPath, jarSha);
        ModLog.log(ModLog.AGENT, "dispatch.auto.plan trigger=" + trigger
                + " target=" + DispatchPolicy.describeTarget(targetDesc)
                + " classes=" + plan.classes() + " methods=" + plan.methods
                + " scope=" + DispatchPolicy.Danger.scope() + " job=" + job
                + " 提示：本次处置只对当前进程生效；如需恢复请重启服务器。");
        return job;
    }

    /**
     * <b>按类</b>的本地入口（假死亡屏反击用）：等价于 {@code plan + enqueue}，但不经过命令解析、
     * 不需要玩家输入。目标只有调用方给的那一个类（{@code classes} 通常 size=1）。
     *
     * <p>硬护栏仍在 {@link #plan}：平台/我方拒绝、launch 服务、结构校验、每 tick 预算。
     * 调用方必须先做归因与预算（{@code DeathTrapCounter}），这里不替它判断“该不该打”。
     *
     * @param trigger 触发来源（日志用，例如 {@code deathtrap}）
     * @param classes 目标类（单类；多类只用于后续手工扩展）
     * @param force   是否允许处置 launch 服务实现（自动路径恒为 false）
     * @return 入队后的 job id；跳过时返回 0
     */
    public static int enqueueForClasses(String trigger, List<Class<?>> classes, boolean force) {
        if (classes == null || classes.isEmpty()) {
            ModLog.log(ModLog.AGENT, "dispatch.auto.skip trigger=" + trigger + " reason=no-class");
            return 0;
        }
        Plan plan = plan(classes, null, force);
        if (plan.classes() == 0) {
            ModLog.log(ModLog.AGENT, "dispatch.auto.skip trigger=" + trigger
                    + " reason=plan-empty rejected=" + plan.rejected.size());
            return 0;
        }
        String targetDesc = "classes:" + plan.accepted.size() + ":"
                + plan.accepted.get(0).getName();
        int job = enqueue(targetDesc, plan.accepted, force);
        ModLog.log(ModLog.AGENT, "dispatch.auto.plan trigger=" + trigger
                + " target=" + DispatchPolicy.describeTarget(targetDesc)
                + " classes=" + plan.classes() + " methods=" + plan.methods + " job=" + job
                + " 提示：本次处置只对当前进程生效；如需恢复请重启进程。");
        return job;
    }

    /** server tick 调用；每 tick 最多处理一个预算窗口（redefine 与预生成共用预算）。 */
    public static void tick() {
        // native 命令通道结果回收：每 20 tick（约 1s）扫一次目录；没有文件时零动作。
        if (++nativePollTicks >= 20) {
            nativePollTicks = 0;
            try {
                NativeCmdClient.poll();
            } catch (Throwable throwable) {
                ModLog.log(ModLog.AGENT, "nativecmd.poll.fail error=" + throwable);
            }
        }
        int budget = DispatchPolicy.tickBudget(DispatchPolicy.DEFAULT_TICK_BUDGET);
        while (budget > 0 && !QUEUE.isEmpty()) {
            Job job = QUEUE.peek();
            if (job == null) {
                return;
            }
            if (job.phase == 0) {
                if (job.index >= job.classes.size()) {
                    job.phase = 1;
                    continue;
                }
                Class<?> type = job.classes.get(job.index++);
                budget--;
                try {
                    processOne(job, type);
                } catch (Throwable throwable) {
                    job.failed++;
                    ModLog.log(ModLog.AGENT, "dispatch.hollow fail class="
                            + (type == null ? "null" : type.getName()) + " error=" + throwable);
                }
                continue;
            }
            if (job.phase == 1) {
                if (job.pregenNames.isEmpty()
                        || job.pregenIndex >= job.pregenNames.size()
                        || job.pregenBytes >= HollowStore.MAX_TOTAL_BYTES) {
                    publishAndFinish(job);
                    QUEUE.poll();
                    continue;
                }
                String internalName = job.pregenNames.get(job.pregenIndex++);
                budget--;
                try {
                    HollowStore.Generated value = HollowStore.generate(job.source, internalName,
                            job.source == null ? null
                                    : classLoaderFor(job.classes));
                    if (value == null) {
                        job.pregenSkipped++;
                    } else if (job.pregenBytes + value.bytes.length > HollowStore.MAX_TOTAL_BYTES) {
                        job.pregenSkipped++;
                    } else {
                        job.generated.add(value);
                        job.pregenBytes += value.bytes.length;
                        job.pregenMethods += value.methods;
                    }
                } catch (Throwable throwable) {
                    job.pregenSkipped++;
                    ModLog.log(ModLog.AGENT, "dispatch.loadhollow pregen-fail class="
                            + internalName + " error=" + throwable);
                }
                continue;
            }
            finish(job);
            QUEUE.poll();
        }
    }

    /** 预生成阶段使用的类加载器：优先目标 jar 里已加载的类，拿不到就用 null（bootstrap 兜底）。 */
    private static ClassLoader classLoaderFor(List<Class<?>> classes) {        for (Class<?> type : classes) {
            if (type != null && type.getClassLoader() != null) {
                return type.getClassLoader();
            }
        }
        return null;
    }

    /** 最近一次点名 jar 的类加载器；没有时返回本类加载器（只用于诊断命令）。 */
    public static ClassLoader activeLoader() {
        ClassLoader loader = activeLoader;
        return loader != null ? loader : DispatchEngine.class.getClassLoader();
    }

    /** 预生成结束：落盘 + 下发（含 persist），然后记 hollow 汇总。 */
    private static void publishAndFinish(Job job) {
        if (job.group != null) {
            try {
                boolean nativeAvailable = HollowStore.nativeChannelAvailable();
                HollowStore.PublishResult result = HollowStore.publish(job.group, job.generated,
                        nativeAvailable, job.persist, job.classes);
                if (!result.ok && !result.persisted) {
                    HollowStore.armFallback(job.group.path, job.group.sha256);
                }
                ModLog.log(ModLog.AGENT, "dispatch.loadhollow pregen done jar="
                        + DispatchPolicy.describeTarget(job.group.path)
                        + " candidates=" + job.pregenNames.size()
                        + " generated=" + job.generated.size()
                        + " methods=" + job.pregenMethods
                        + " skipped=" + job.pregenSkipped
                        + " bytes=" + job.pregenBytes
                        + " jars=" + job.group.jarCount()
                        + " native=" + (result.nativeActive ? 1 : 0)
                        + " persisted=" + (result.persisted ? 1 : 0)
                        + " published=" + (result.ok ? 1 : 0));
            } catch (Throwable throwable) {
                job.failed++;
                ModLog.log(ModLog.AGENT, "dispatch.loadhollow pregen fail jar="
                        + DispatchPolicy.describeTarget(job.group.path) + " error=" + throwable);
                HollowStore.armFallback(job.group.path, job.group.sha256);
            }
        }
        finish(job);
    }

    private static void processOne(Job job, Class<?> type) {
        if (type == null) {
            job.failed++;
            return;
        }
        String name = type.getName();
        if (DispatchPolicy.isRefused(name)) {
            job.failed++;
            ModLog.log(ModLog.AGENT, "dispatch.hollow reject class=" + name
                    + " reason=platform-or-self");
            return;
        }
        Set<String> hierarchy = TargetPicker.hierarchyNames(type);
        if (DispatchPolicy.isLaunchService(hierarchy) && !job.force) {
            job.failed++;
            ModLog.log(ModLog.AGENT, "dispatch.hollow reject class=" + name
                    + " reason=launch-service-needs-force");
            return;
        }
        if (DispatchPolicy.isLaunchService(hierarchy) && job.force) {
            ModLog.log(ModLog.AGENT, "dispatch.hollow warn class=" + name
                    + " reason=force-launch-service 可能破坏启动管线");
        }
        if (!AgentInstrumentation.isModifiable(type)) {
            job.failed++;
            ModLog.log(ModLog.AGENT, "dispatch.hollow reject class=" + name
                    + " reason=unmodifiable");
            return;
        }
        byte[] original = TargetPicker.classBytes(type);
        HollowPatcher.PatchResult result = HollowPatcher.patch(type, original);
        if (!result.ok) {
            job.failed++;
            ModLog.log(ModLog.AGENT, "dispatch.hollow reject class=" + name
                    + " reason=" + result.reason);
            return;
        }
        String error = AgentInstrumentation.redefine(type, result.bytes);
        if (error != null) {
            job.failed++;
            ModLog.log(ModLog.AGENT, "dispatch.hollow fail class=" + name + " error=" + error);
            return;
        }
        job.classesDone++;
        job.methodsDone += result.methods;
        ModLog.log(ModLog.AGENT, "dispatch.hollow class=" + name
                + " methods=" + result.methods + " ok=1");
    }

    private static void finish(Job job) {
        if (job.source != null) {
            job.source.close();
            job.source = null;
        }
        EXECUTED.add(new Executed(job.target, job.classesDone, job.methodsDone, job.failed));
        ModLog.log(ModLog.AGENT, "dispatch.hollow done classes=" + job.classesDone
                + " methods=" + job.methodsDone + " failed=" + job.failed
                + " target=" + DispatchPolicy.describeTarget(job.target));
        ModLog.log(ModLog.AGENT, "dispatch.hollow 提示：本次处置只对当前进程生效；如需恢复请重启服务器。");
    }

    /** status 命令的多行输出。 */
    public static List<String> statusLines() {
        List<String> lines = new ArrayList<>();
        lines.add("dispatch: 默认关；无 --confirm 只出计划；只对本次进程生效，重启即撤销");
        lines.add("排队中 job=" + QUEUE.size());
        lines.add(HollowStore.statusLine());
        lines.add(HollowStore.persistStatusLine());
        lines.addAll(NativeCmdClient.statusLines());
        if (EXECUTED.isEmpty()) {
            lines.add("本次进程尚未执行过处置");
        } else {
            for (Executed executed : EXECUTED) {
                lines.add("已处置 jar=" + DispatchPolicy.describeTarget(executed.target)
                        + " classes=" + executed.classes + " methods=" + executed.methods
                        + " failed=" + executed.failed + " at=" + executed.finishedAtMillis);
            }
        }
        return lines;
    }

    /** 清空（停机用；已经 redefine 的字节不会回滚，重启才恢复）。 */
    public static void clear() {
        for (Job job : QUEUE) {
            if (job.source != null) {
                job.source.close();
            }
        }
        QUEUE.clear();
        EXECUTED.clear();
        HollowStore.clear();
        try {
            System.clearProperty("star_sword.dispatch.loadhollow.enabled");
            System.clearProperty("star_sword.dispatch.loadhollow.path");
            System.clearProperty("star_sword.dispatch.loadhollow.sha");
            System.clearProperty(HollowStore.PROP_NATIVE_ACTIVE);
            System.clearProperty("star_sword.dispatch.persist.enabled");
        } catch (Throwable ignored) {
            // 停机清理失败只影响同一 JVM 的下一局；进程退出后属性自然消失。
        }
    }
}
