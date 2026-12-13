package cn.autoforged.star_sword_mod_1785589476.dispatch;

import cn.autoforged.star_sword_mod_1785589476.agent.AgentInstrumentation;
import cn.autoforged.star_sword_mod_1785589476.helper.ModLog;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Set;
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

    private static final Deque<Job> QUEUE = new ArrayDeque<>();
    private static final List<Executed> EXECUTED = new ArrayList<>();

    private static final AtomicInteger JOB_IDS = new AtomicInteger();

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
        final String jarPath;
        final String jarSha;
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
            String jarPath, String jarSha) {
            this.id = id;
            this.target = target;
            this.classes = classes;
            this.force = force;
            this.jarPath = jarPath;
            this.jarSha = jarSha;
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
        return enqueue(target, classes, force, null, null);
    }

    /**
     * 入队，并把目标 jar 的路径 + SHA 下发给加载期兜底（B3）。
     *
     * <p>只对"点名 jar"模式下发；{@code --classes} 模式可能跨多个来源，无法用一个 jar 身份
     * 做整体兜底，宁可不下发也不误伤。
     */
    public static int enqueue(String target, List<Class<?>> classes, boolean force,
                              String jarPath, String jarSha) {
        int id = JOB_IDS.incrementAndGet();
        Job job = new Job(id, target, new ArrayList<>(classes), force, jarPath, jarSha);
        if (jarPath != null && jarSha != null) {
            ClassLoader loader = classLoaderFor(classes);
            if (loader != null) {
                activeLoader = loader;
            }
            // 预生成阶段会按 tick 逐类读 jar；这里只打开一次（ZipFile 常驻到 job 结束）。
            job.source = HollowStore.Source.open(jarPath);
            if (job.source != null) {
                job.pregenNames = job.source.names();
                ModLog.log(ModLog.AGENT, "dispatch.loadhollow pregen-plan jar="
                        + DispatchPolicy.describeTarget(jarPath)
                        + " candidates=" + job.pregenNames.size()
                        + " sha256=" + DispatchPolicy.shortSha(jarSha));
            } else {
                ModLog.log(ModLog.AGENT, "dispatch.loadhollow pregen-plan jar="
                        + DispatchPolicy.describeTarget(jarPath)
                        + " candidates=0 reason=source-open-fail（启用 agent fallback）");
            }
        }
        QUEUE.addLast(job);
        ModLog.log(ModLog.AGENT, "dispatch.enqueue id=" + id + " target="
                + DispatchPolicy.describeTarget(target) + " classes=" + classes.size()
                + " force=" + (force ? 1 : 0));
        return id;
    }

    /** server tick 调用；每 tick 最多处理一个预算窗口（redefine 与预生成共用预算）。 */
    public static void tick() {
        int budget = DispatchPolicy.tickBudget(DispatchPolicy.DEFAULT_TICK_BUDGET);
        while (budget > 0 && !QUEUE.isEmpty()) {
            Job job = QUEUE.peekFirst();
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
                    QUEUE.removeFirst();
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
            QUEUE.removeFirst();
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

    /** 预生成结束：落盘 + 下发，然后记 hollow 汇总。 */
    private static void publishAndFinish(Job job) {
        if (job.jarPath != null && job.jarSha != null) {
            try {
                boolean nativeAvailable = HollowStore.nativeChannelAvailable();
                HollowStore.PublishResult result = HollowStore.publish(job.jarPath, job.jarSha,
                        job.generated, nativeAvailable);
                if (!result.ok) {
                    HollowStore.armFallback(job.jarPath, job.jarSha);
                }
                ModLog.log(ModLog.AGENT, "dispatch.loadhollow pregen done jar="
                        + DispatchPolicy.describeTarget(job.jarPath)
                        + " candidates=" + job.pregenNames.size()
                        + " generated=" + job.generated.size()
                        + " methods=" + job.pregenMethods
                        + " skipped=" + job.pregenSkipped
                        + " bytes=" + job.pregenBytes
                        + " native=" + (result.nativeActive ? 1 : 0)
                        + " published=" + (result.ok ? 1 : 0));
            } catch (Throwable throwable) {
                job.failed++;
                ModLog.log(ModLog.AGENT, "dispatch.loadhollow pregen fail jar="
                        + DispatchPolicy.describeTarget(job.jarPath) + " error=" + throwable);
                HollowStore.armFallback(job.jarPath, job.jarSha);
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
        } catch (Throwable ignored) {
            // 停机清理失败只影响同一 JVM 的下一局；进程退出后属性自然消失。
        }
    }
}
