package cn.autoforged.star_sword_mod_1785589476.util;

import cn.autoforged.star_sword_mod_1785589476.helper.ModLog;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.Level;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 血量字段解析器：给定一个 {@link LivingEntity}，找到它“真正被 {@code getHealth()} 读取”的那个
 * float/double 字段，并给出从实体到该字段的路径（{@link FieldPath}）。
 *
 * <p>解析分两步：
 * <ol>
 *   <li><b>字节码分析</b>：沿继承链向上找第一个真正声明 {@code getHealth()} 的类，读出该类字节码，
 *       收集 {@code getHealth()} 方法体内的 GETFIELD 指令序列。若最后一条 GETFIELD 的类型是
 *       F/D，说明方法直接返回某个 float/double 字段（可能经过 {@code obj.field} 这类嵌套路径），
 *       这一串 GETFIELD 就是字段路径。</li>
 *   <li><b>对象图扫描（兜底）</b>：字节码无法定位（动态生成类 / lambda / shaded 类）时，从实体出发
 *       做深度受限的 DFS，在每个对象里找值等于 {@code entity.getHealth()} 的 float/double 字段。</li>
 * </ol>
 *
 * <p>结果按 {@link Class} 缓存，但缓存命中后会先用 {@link FieldPath#isValid(LivingEntity)} 校验
 * （同一类的不同实例可能因阶段切换/复活换了血量来源），校验不过就重新解析。
 *
 * <p><b>字节码来源</b>：层 1 的结论强依赖"读到的这份 {@code .class} 来自哪里"。同一次分析可能读到
 * 目标类自己加载器的资源（{@link BytecodeSource#RESOURCE_ANCHOR}），也可能是按类名碰运气的兜底资源；
 * 前者对"被 Coremod / Mixin 改写过的类"只是<b>改写前</b>的字节，后者甚至可能是另一个同名类。
 * 所以来源由 {@link BytecodeSource} 分级记录（{@link #SOURCE_CACHE}），并可按系统属性
 * {@code star_sword.attack.bytecodeSource}（{@code anchor}/{@code context}/{@code system}/{@code any}，
 * 默认 {@code any}）收紧到只接受可信的那一档——详见 {@link #SOURCE_POLICY_RANK}。
 */
public final class HealthFieldResolver {

    /** {@code LivingEntity.getHealth ()F} 的运行时名候选：开发域 Mojmap / 生产域 SRG。 */
    private static final Set<String> GET_HEALTH_NAMES = Set.of("getHealth", "m_21223_");
    private static final String GET_HEALTH_DESC = "()F";

    /** 对象图递归深度上限：太深会扫到大量无关对象，太浅会漏掉 entity.combatProgress.progress 这类两层路径。 */
    private static final int MAX_DEPTH = 4;

    /** 按实体类缓存已解析出的字段路径（只缓存有效结果）。 */
    private static final Map<Class<?>, FieldPath> CACHE = new ConcurrentHashMap<>();

    /**
     * 失败负缓存，分两类（性质完全不同，TTL 不能共用一个值）：
     * <ul>
     *   <li><b>结构性失败</b>（{@link #MISS_STRUCTURAL}）：字节码判定 {@code getHealth()} 读的不是直接字段。
     *       结论由类的字节码决定，永远不会变 → TTL 很长（10 分钟，仅作兜底重试）；</li>
     *   <li><b>运行值失败</b>（{@link #MISS_RUNTIME}）：对象图扫描要求"字段值恰好等于 getHealth()"，
     *       实体刚生成/血量还没同步时会临时失败，之后可能成功 → TTL 很短（5 秒）。</li>
     * </ul>
     */
    private static final Map<Class<?>, Long> MISS_STRUCTURAL = new ConcurrentHashMap<>();
    private static final Map<Class<?>, Long> MISS_RUNTIME = new ConcurrentHashMap<>();
    private static final long MISS_STRUCTURAL_NANOS = 600_000_000_000L;
    private static final long MISS_RUNTIME_NANOS = 5_000_000_000L;

    /**
     * 候选列表缓存：一个实体类可能同时有多个"看着像血量"的字段。
     *
     * <p>只返回第一个是这套解析器最大的隐患——一旦第一个是误判（例如某个镜像字段恰好等于血量），
     * 真正的血量字段排在后面就永远轮不到。这里缓存<b>全部候选</b>，由写入方逐个试。
     */
    private static final Map<Class<?>, List<FieldPath>> CANDIDATES = new ConcurrentHashMap<>();

    /**
     * 声明者级缓存：{@code getHealth()} 的声明类 → 它读血的字段路径。
     *
     * <p>同一份声明类会被多个子类共用（所有没重写 getHealth 的模组生物都落在 {@code LivingEntity}），
     * 没有这层缓存时，每个子类都要重新 {@code locateClassBytes} + ASM 解析一遍同一段字节码。
     * 缓存值允许为 {@code null}（表示"该类字节码判定为不读字段"），用 {@link #DECLARER_MISS}
     * 占位区分"没算过"与"算过但没有"。
     */
    private static final Map<Class<?>, FieldPath> DECLARER_CACHE = new ConcurrentHashMap<>();
    /** 声明者缓存的"算过但没有"占位（{@code ConcurrentHashMap} 不允许 null 值）。 */
    private static final FieldPath DECLARER_MISS = new FieldPath(new Field[0]);

    /**
     * 来源缓存：{@code getHealth()} 的声明类 → 本次分析所用的字节码来源（见 {@link BytecodeSource}）。
     *
     * <p>为什么要单独缓存来源而不是塞进 {@link #DECLARER_CACHE}：{@code DECLARER_CACHE} 缓的是
     * "读血字段是哪一条路径"（可能为 null，用 {@link #DECLARER_MISS} 占位），而来源是这次结论的
     * <b>证据等级</b>，即使结论为 null（判定"不读直接字段"）也需要记录它是<b>基于哪一档字节</b>
     * 判的——否则日志里永远看不出"这条否定结论来自改写前的旧字节"。
     *
     * <p>键是声明类（不是实体类）：同一段 {@code LivingEntity.getHealth()} 字节会被所有子类共用。
     * <b>{@link BytecodeSource#MISSING} 绝不写入</b>：它只是"当次没读到"，不是类的属性，
     * 永久缓存会让一次瞬时的资源读取失败变成终身降级。
     */
    private static final Map<Class<?>, BytecodeSource> SOURCE_CACHE = new ConcurrentHashMap<>();

    /** 系统属性：字节码来源策略，取值 {@code anchor} / {@code context} / {@code system} / {@code any}。 */
    private static final String PROP_SOURCE = "star_sword.attack.bytecodeSource";

    /**
     * 当前生效的来源策略门槛：{@code 0}=anchor，{@code 1}=context，{@code 2}=system，
     * {@link #POLICY_ANY}=any（不筛选）。
     *
     * <p>语义是「接受 rank 不大于门槛的来源」，与 {@link BytecodeSource#rank()} 配合：
     * <ul>
     *   <li>{@code anchor}（0）：只接受 {@link BytecodeSource#RESOURCE_ANCHOR}。最保守——宁可
     *       放弃字节码层、退回对象图/同步数据，也不拿"可能是另一个同名类"的字节下结论；</li>
     *   <li>{@code context}（1）：放宽到锚点 + 上下文档。放弃的是 {@code Class#getResourceAsStream}
     *       兜底（那一档连"哪个加载器给的"都说不清）；</li>
     *   <li>{@code system}（2）：放宽到除 {@link BytecodeSource#MISSING} 外的全部资源档。
     *       与 {@code any} 在"是否能用这份字节"上等价，区别只在于它明确表达了
     *       "我知道兜底档不可信、但我接受它"；</li>
     *   <li>{@code any}（{@link #POLICY_ANY}，<b>默认</b>）：不做来源筛选，行为与改造前完全一致。</li>
     * </ul>
     *
     * <p>为什么默认是 {@code any}：改造前没有任何来源概念，任何"更严格"的默认值都会改变现网行为
     * （某些环境下 {@code RESOURCE_ANCHOR} 读不到、只有兜底档能读，收紧后字节码层会直接失效，
     * 表面症状是"血量写不进去了"）。要收紧必须显式开属性。
     *
     * <p>为什么在类初始化时读一次：这是排查用的开关，运行期改变没有意义（{@code DECLARER_CACHE}
     * 里已经存了用旧策略算出的结论，中途换策略会得到新旧混杂的缓存）。非法值按默认 {@code any} 处理，
     * 不抛异常（保持本类"绝不抛异常"的契约）。
     */
    private static final int SOURCE_POLICY_RANK = resolveSourcePolicyRank();

    /** {@code any} 策略的门槛：取最大整数，等价于"除了 {@link BytecodeSource#MISSING} 全接受"。 */
    private static final int POLICY_ANY = Integer.MAX_VALUE;

    private HealthFieldResolver() {
    }

    /** 解析 {@value #PROP_SOURCE}；任何异常 / 空值 / 非法值都退回默认 {@code any}。 */
    private static int resolveSourcePolicyRank() {
        try {
            String raw = System.getProperty(PROP_SOURCE);
            if (raw == null || raw.isBlank()) {
                return POLICY_ANY;
            }
            switch (raw.trim().toLowerCase(java.util.Locale.ROOT)) {
                case "anchor":
                    return BytecodeSource.RESOURCE_ANCHOR.rank();
                case "context":
                    return BytecodeSource.RESOURCE_CONTEXT.rank();
                case "system":
                    return BytecodeSource.RESOURCE_SYSTEM.rank();
                case "any":
                default:
                    return POLICY_ANY;
            }
        } catch (Throwable ignored) {
            return POLICY_ANY;
        }
    }

    /** 该来源在当前策略下是否"算拿到了可用的字节"。{@link BytecodeSource#MISSING} 永远不算。 */
    private static boolean acceptsSource(BytecodeSource source) {
        return source != null && source.hasBytes() && source.rank() <= SOURCE_POLICY_RANK;
    }

    /**
     * 解析实体“真实血量字段”路径；解析不出时返回 {@code null}（调用方应回退到同步数据键 / setHealth）。
     * 本方法绝不抛异常。
     */
    public static FieldPath resolve(LivingEntity entity) {
        if (entity == null) {
            return null;
        }
        Class<?> type = entity.getClass();
        FieldPath cached = CACHE.get(type);
        // 缓存不能无条件信任：先验证当前实例该字段的值是否仍等于 getHealth()。
        if (cached != null && cached.isValid(entity)) {
            return cached;
        }
        // 负缓存：近期判定失败的类直接返回 null，不再重跑字节码/对象图（分结构性/运行值两档）。
        if (isStillFailed(MISS_STRUCTURAL, type) || isStillFailed(MISS_RUNTIME, type)) {
            return null;
        }
        List<FieldPath> candidates = candidates(entity);
        for (FieldPath candidate : candidates) {
            if (candidate != null && candidate.isValid(entity)) {
                CACHE.put(type, candidate);
                promoteCandidate(type, candidate);
                MISS_STRUCTURAL.remove(type);
                MISS_RUNTIME.remove(type);
                return candidate;
            }
        }
        // 全失败：按失败性质落不同负缓存（结构性 10 分钟 / 运行值 5 秒）。
        if (isStructuralMiss(type)) {
            MISS_STRUCTURAL.put(type, System.nanoTime() + MISS_STRUCTURAL_NANOS);
        } else {
            MISS_RUNTIME.put(type, System.nanoTime() + MISS_RUNTIME_NANOS);
        }
        return null;
    }

    /** 负缓存是否仍在有效期内；过期则清掉并返回 false（允许重试）。 */
    private static boolean isStillFailed(Map<Class<?>, Long> cache, Class<?> type) {
        Long retryAt = cache.get(type);
        if (retryAt == null) {
            return false;
        }
        if (System.nanoTime() - retryAt < 0) {
            return true;
        }
        cache.remove(type);
        return false;
    }

    /** 该类的失败是不是"字节码判定不读字段"这类结构性结论。 */
    private static boolean isStructuralMiss(Class<?> type) {
        try {
            Class<?> declarer = findGetHealthDeclarer(type);
            return declarer != null && DECLARER_CACHE.get(declarer) == DECLARER_MISS;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * 某实体类的<b>全部</b>候选血量字段，按可信度排序：字节码结论在最前，其后是对象图扫描出的匹配字段。
     *
     * <p>为什么要有"全部"：原先只返回第一个命中，一旦第一个是误判（镜像字段恰好等于当前血量），
     * 真正的血量排在其后也永远不会被尝试——写血量看起来"成功"，实际 getHealth 一点没变。
     * 现在由 {@code ReflectionHelper} 逐个写入并校验（写完读回 {@code getHealth()} 确认生效），
     * 命中的候选会被提升到列表首位，下次直接命中。
     */
    public static List<FieldPath> candidates(LivingEntity entity) {
        if (entity == null) {
            return List.of();
        }
        Class<?> type = entity.getClass();
        List<FieldPath> cached = CANDIDATES.get(type);
        if (cached != null) {
            return cached;
        }
        String typeKey = "HealthFieldResolver." + type.getName();
        List<FieldPath> built = new ArrayList<>();
        FieldPath bytecode = bytecodePath(type, typeKey);
        if (bytecode != null) {
            built.add(bytecode);
        }
        try {
            for (FieldPath graphPath : graphCandidates(entity)) {
                if (bytecode == null || !sameTarget(bytecode, graphPath)) {
                    built.add(graphPath);
                }
            }
        } catch (Throwable t) {
            ModLog.logThrottled(typeKey + ".graphThrow", ModLog.TICK_INTERVAL, ModLog.PARSE,
                    "HealthFieldResolver[层2/对象图] 扫描抛异常 | 类=" + type.getName() + " 异常=" + t);
        }
        List<FieldPath> result = built.isEmpty() ? List.of() : List.copyOf(built);
        if (!result.isEmpty()) {
            CANDIDATES.put(type, result);
        } else {
            ModLog.logThrottled(typeKey + ".graphMiss", ModLog.TICK_INTERVAL, ModLog.PARSE,
                    "HealthFieldResolver 无任何候选血量字段 | 类=" + type.getName());
        }
        return result;
    }

    private static boolean sameTarget(FieldPath a, FieldPath b) {
        return a != null && b != null && a.targetField() != null && a.targetField().equals(b.targetField());
    }

    /**
     * 记录某类"已经验证过有效"的字段路径：写进正缓存，并提升到候选首位。
     *
     * <p>由写入方（{@code ReflectionHelper.writeFirstEffective}）在"写完 getHealth 确实变了"之后调用，
     * 这样下一次写血不必再从可能误判的候选开始试。
     */
    public static void remember(Class<?> type, FieldPath winner) {
        if (type == null || winner == null) {
            return;
        }
        CACHE.put(type, winner);
        promoteCandidate(type, winner);
    }

    /** 把命中的候选提升到首位（下次直接命中，避免每次从误判字段开始试）。 */
    private static void promoteCandidate(Class<?> type, FieldPath winner) {        List<FieldPath> list = CANDIDATES.get(type);
        if (list == null || list.isEmpty() || list.get(0) == winner) {
            return;
        }
        List<FieldPath> reordered = new ArrayList<>(list.size());
        reordered.add(winner);
        for (FieldPath path : list) {
            if (path != winner) {
                reordered.add(path);
            }
        }
        CANDIDATES.put(type, List.copyOf(reordered));
    }

    /** 字节码路径（含声明者级缓存）：拿不到类字节码或无声明者时返回 {@code null}。 */
    private static FieldPath bytecodePath(Class<?> type, String typeKey) {
        Class<?> declarer;
        try {
            declarer = findGetHealthDeclarer(type);
        } catch (Throwable ignored) {
            return null;
        }
        if (declarer == null) {
            ModLog.logThrottled(typeKey + ".noDeclarer", ModLog.TICK_INTERVAL, ModLog.PARSE,
                    "HealthFieldResolver[层1/字节码] 找不到 getHealth 声明者，退化到对象图扫描 | 类=" + type.getName());
            return null;
        }
        FieldPath declarerCached = DECLARER_CACHE.get(declarer);
        if (declarerCached != null) {
            return declarerCached == DECLARER_MISS ? null : declarerCached;
        }
        try {
            // 已知来源且当前策略不接受：连字节都不必读，直接当"没有字节码"走兜底。
            BytecodeSource known = SOURCE_CACHE.get(declarer);
            if (known != null && !acceptsSource(known)) {
                ModLog.logThrottled(typeKey + ".sourceRejected", ModLog.TICK_INTERVAL, ModLog.PARSE,
                        "HealthFieldResolver[层1/字节码] 来源被策略拒绝，视为没有字节码，退化到对象图扫描 | 来源="
                                + known + "(" + known.label() + ") 类=" + type.getName());
                return null;
            }
            Located located = locateClassBytes(declarer);
            BytecodeSource source = located.source();
            rememberSource(declarer, source);
            if (!acceptsSource(source)) {
                ModLog.logThrottled(typeKey + ".noBytes", ModLog.TICK_INTERVAL, ModLog.PARSE,
                        "HealthFieldResolver[层1/字节码] 定位不到可用类字节码，退化到对象图扫描 | 来源="
                                + source + "(" + source.label() + ") 类=" + type.getName());
                return null;
            }
            List<FieldRef> refs = readGetFieldSequence(located.bytes());
            if (refs == null) {
                ModLog.logThrottled(typeKey + ".noBytes", ModLog.TICK_INTERVAL, ModLog.PARSE,
                        "HealthFieldResolver[层1/字节码] 定位不到类字节码，退化到对象图扫描 | 来源="
                                + source + "(" + source.label() + ") 类=" + type.getName());
                return null;
            }
            FieldPath path = buildBytecodePath(declarer, refs);
            if (path == null) {
                ModLog.logThrottled(typeKey + ".nonField", ModLog.TICK_INTERVAL, ModLog.PARSE,
                        "HealthFieldResolver[层1/字节码] getHealth 读的不是直接 F/D 字段，交给同步数据/setHealth 兜底 | 来源="
                                + source + "(" + source.label() + ") 类=" + type.getName());
                DECLARER_CACHE.put(declarer, DECLARER_MISS);
            } else {
                ModLog.logThrottled(typeKey + ".bytecodeHit", ModLog.TICK_INTERVAL, ModLog.PARSE,
                        "HealthFieldResolver[层1/字节码] 来源=" + source + "(" + source.label() + ") 类="
                                + type.getName() + " 声明者=" + declarer.getName() + " 字段="
                                + (path.targetField() == null ? "<null>" : path.targetField().getName()));
                DECLARER_CACHE.put(declarer, path);
            }
            return path;
        } catch (Throwable t) {
            ModLog.logThrottled(typeKey + ".bytecodeThrow", ModLog.TICK_INTERVAL, ModLog.PARSE,
                    "HealthFieldResolver[层1/字节码] 分析抛异常，退化到对象图扫描 | 类=" + type.getName() + " 异常=" + t);
            return null;
        }
    }

    /**
     * 记录某声明类这份分析所用的来源（只保留<b>更可信</b>的一档，且永不缓存 {@link BytecodeSource#MISSING}）。
     *
     * <p>用 {@link BytecodeSource#safest} 合并而不是直接覆盖：同一份字节若先后被锚点档和兜底档读到，
     * 缓存里应当留下更强的那个证据，而不是"最后写入者赢"。
     */
    private static void rememberSource(Class<?> declarer, BytecodeSource source) {
        if (declarer == null || source == null || source == BytecodeSource.MISSING) {
            // MISSING 只是当次结论：永久缓存会让一次瞬时的资源读取失败变成终身降级。
            return;
        }
        try {
            SOURCE_CACHE.merge(declarer, source, BytecodeSource::safest);
        } catch (Throwable ignored) {
            // 缓存异常不影响解析结论。
        }
    }

    // ================= 字节码分析 =================

    /** 沿继承链向上找第一个真正声明 {@code getHealth ()F} 的类（实体可能没重写，实际生效的是父类实现）。 */
    private static Class<?> findGetHealthDeclarer(Class<?> type) {
        Class<?> current = type;
        while (current != null && current != Object.class) {
            for (Method method : current.getDeclaredMethods()) {
                if (method.getParameterCount() == 0
                        && method.getReturnType() == float.class
                        && GET_HEALTH_NAMES.contains(method.getName())) {
                    return current;
                }
            }
            current = current.getSuperclass();
        }
        return null;
    }

    /**
     * 读出声明者类里 {@code getHealth()} 方法体的 GETFIELD 序列。
     *
     * @return GETFIELD 列表；方法体里没有 GETFIELD 时返回空列表（不是 {@code null}）。
     *         字节无法定位的判断在 {@link #bytecodePath} 里已经做完，所以这里传入的
     *         {@code bytes} 一定非空；为防误用仍对 {@code null} 返回 {@code null}。
     */
    private static List<FieldRef> readGetFieldSequence(byte[] bytes) {
        if (bytes == null) {
            return null;
        }
        List<FieldRef> sequence = new ArrayList<>();
        boolean[] found = { false };
        ClassReader reader = new ClassReader(bytes);
        reader.accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor,
                                             String signature, String[] exceptions) {
                if (found[0] || !GET_HEALTH_NAMES.contains(name) || !GET_HEALTH_DESC.equals(descriptor)) {
                    return null;
                }
                found[0] = true;
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitFieldInsn(int opcode, String owner, String name, String descriptor) {
                        if (opcode == Opcodes.GETFIELD) {
                            sequence.add(new FieldRef(owner, name, descriptor));
                        }
                    }
                };
            }
        }, ClassReader.SKIP_FRAMES);
        return sequence;
    }

    /**
     * 定位类文件字节码，并<b>同时</b>给出这份字节的来源（{@link BytecodeSource}）。
     *
     * <p>查找顺序与改造前完全一致（保证默认行为不变），只是每一步都记下"这是哪一档来源"：
     * <ol>
     *   <li>目标类自己的 {@code ClassLoader} → {@link BytecodeSource#RESOURCE_ANCHOR}（仅当加载器非 null）；</li>
     *   <li>bootstrap 类（加载器为 null）走 {@code ClassLoader.getSystemResourceAsStream} →
     *       {@link BytecodeSource#RESOURCE_CONTEXT}（"按类名碰运气"那一档）；</li>
     *   <li>{@code type.getResourceAsStream("/<类名>.class")} 兜底 →
     *       {@link BytecodeSource#RESOURCE_SYSTEM}；</li>
     *   <li>全部失败 → {@link BytecodeSource#MISSING}。</li>
     * </ol>
     *
     * <p>为什么不在"锚点读不到"时额外补一次上下文档：那会改变默认行为（可能读到另一个同名类的字节），
     * 而来源分级的意义正是"能读到"与"该不该用"分开判断 —— 补充来源属于策略变更，不属于本次改造。
     *
     * <p>原实现用 ByteBuddy 的 {@code ClassFileLocator}；移除 ByteBuddy 后改用 JDK 自带的
     * 资源加载，语义等价（都读当前已加载类的 class 字节码，即磁盘 / jar 上那份，不含运行期改写）。
     * 本方法绝不抛异常。
     */
    private static Located locateClassBytes(Class<?> type) {
        if (type == null) {
            return Located.MISSING;
        }
        String resource = type.getName().replace('.', '/') + ".class";
        try {
            ClassLoader loader = type.getClassLoader();
            if (loader != null) {
                try (InputStream in = loader.getResourceAsStream(resource)) {
                    if (in != null) {
                        return new Located(in.readAllBytes(), BytecodeSource.RESOURCE_ANCHOR);
                    }
                }
            } else {
                try (InputStream in = ClassLoader.getSystemResourceAsStream(resource)) {
                    if (in != null) {
                        return new Located(in.readAllBytes(), BytecodeSource.RESOURCE_CONTEXT);
                    }
                }
            }
        } catch (IOException | RuntimeException ignored) {
        }
        try (InputStream in = type.getResourceAsStream("/" + resource)) {
            if (in != null) {
                return new Located(in.readAllBytes(), BytecodeSource.RESOURCE_SYSTEM);
            }
        } catch (IOException | RuntimeException ignored) {
        }
        return Located.MISSING;
    }

    /**
     * 「字节 + 来源」的绑定结果：两者的生命周期必须一致，所以绑在一个不可变值里，
     * 而不是让调用方自己用两个局部变量对齐（改造前正是只返回 {@code byte[]}，来源信息无处安放）。
     *
     * @param bytes  类文件字节；{@code null} 当且仅当 {@code source == MISSING}
     * @param source 这份字节的来源，恒非 {@code null}
     */
    private record Located(byte[] bytes, BytecodeSource source) {

        /** 全都没读到：字节为 null、来源为 {@link BytecodeSource#MISSING}。 */
        private static final Located MISSING = new Located(null, BytecodeSource.MISSING);
    }

    /**
     * 把 GETFIELD 序列翻译成 Field 链：最后一条必须是 F/D，否则放弃字节码路径（返回 null）。
     * 每一跳都在“上一跳字段的类型”上沿继承链找同名字段。
     */
    private static FieldPath buildBytecodePath(Class<?> declarer, List<FieldRef> refs) {
        if (refs == null || refs.isEmpty()) {
            return null;
        }
        FieldRef last = refs.get(refs.size() - 1);
        int sort = Type.getType(last.descriptor()).getSort();
        if (sort != Type.FLOAT && sort != Type.DOUBLE) {
            return null;
        }
        Field[] chain = new Field[refs.size()];
        Class<?> searchFrom = declarer;
        for (int i = 0; i < refs.size(); i++) {
            Field field = findFieldInHierarchy(searchFrom, refs.get(i).name());
            if (field == null) {
                return null;
            }
            try {
                field.setAccessible(true);
            } catch (Throwable ignored) {
                return null;
            }
            chain[i] = field;
            searchFrom = field.getType();
        }
        return new FieldPath(chain);
    }

    private static Field findFieldInHierarchy(Class<?> type, String name) {
        Class<?> current = type;
        while (current != null && current != Object.class) {
            try {
                return current.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {
            }
            current = current.getSuperclass();
        }
        return null;
    }

    // ================= 对象图递归扫描 =================

    /**
     * 收集<b>全部</b>"值等于当前血量"的 float/double 字段路径（不再只返回第一个）。
     *
     * <p>为什么要全部：字段值等于 {@code getHealth()} 只是"像一个血量字段"，不等于"就是它"——
     * 镜像字段、渲染插值、缓存副本都可能撞上同一个值。只取第一个并在误判时返回它，
     * 结果是写入"成功"但 {@code getHealth()} 毫无变化。现在全部收上来，由写入方逐个试并校验。
     *
     * <p>数量上限 {@link #MAX_GRAPH_CANDIDATES}：防止把整棵对象图里所有撞值的浮点都收进来。
     */
    private static List<FieldPath> graphCandidates(LivingEntity entity) {
        float health = entity.getHealth();
        List<List<Field>> found = new ArrayList<>();
        Set<Object> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        collectHealthFields(entity, health, new ArrayList<>(), 0, visited, found);
        List<FieldPath> result = new ArrayList<>(found.size());
        for (List<Field> path : found) {
            if (!path.isEmpty()) {
                result.add(new FieldPath(path.toArray(new Field[0])));
            }
        }
        return result;
    }

    /** 对象图候选数量上限。 */
    private static final int MAX_GRAPH_CANDIDATES = 8;

    /**
     * DFS 收集：先记同对象里值等于 health 的 float/double 字段（越浅越靠前），再递归进入"可能是状态容器"
     * 的引用字段。只接受非原版声明的字段——原版类里的 absorptionAmount / 坐标等浮点与血量无关。
     *
     * <p>与旧实现的唯一差别是：命中后<b>继续找</b>（不再 return），直到收满上限。
     */
    private static void collectHealthFields(Object obj, float health, List<Field> path, int depth,
                                            Set<Object> visited, List<List<Field>> out) {
        if (obj == null || depth > MAX_DEPTH || !visited.add(obj) || out.size() >= MAX_GRAPH_CANDIDATES) {
            return;
        }
        List<Field> fields = instanceFields(obj.getClass());
        for (Field field : fields) {
            if (out.size() >= MAX_GRAPH_CANDIDATES) {
                return;
            }
            if (isVanillaDeclared(field)) {
                continue;
            }
            Class<?> type = field.getType();
            try {
                boolean match = (type == float.class && field.getFloat(obj) == health)
                        || (type == double.class && (float) field.getDouble(obj) == health);
                if (match) {
                    List<Field> candidate = new ArrayList<>(path);
                    candidate.add(field);
                    out.add(candidate);
                }
            } catch (Throwable ignored) {
            }
        }
        if (depth >= MAX_DEPTH) {
            return;
        }
        for (Field field : fields) {
            if (out.size() >= MAX_GRAPH_CANDIDATES) {
                return;
            }
            Class<?> declared = field.getType();
            if (declared.isPrimitive() || declared.isArray()) {
                continue;
            }
            Object nested;
            try {
                nested = field.get(obj);
            } catch (Throwable ignored) {
                continue;
            }
            // 按运行期真实类型判断能否进入：字段声明为 Object 时也不会误入 Level/实体等重对象。
            if (nested == null || !isStateContainer(nested.getClass())) {
                continue;
            }
            path.add(field);
            collectHealthFields(nested, health, path, depth + 1, visited, out);
            path.remove(path.size() - 1);
        }
    }

    // ================= 公共递归规则 =================

    /**
     * 一个类型是否“可能是状态容器”、值得递归进入。
     *
     * <p>跳过：数组、集合、Map、{@link Entity}（跟随实体引用会走出当前实体）、
     * {@link Level} 等世界基础设施、以及 java/net.minecraft/com.mojang 等原版/平台类——
     * 遍历它们代价大且容易误伤。只进入模组自定义的普通对象。
     */
    public static boolean isStateContainer(Class<?> type) {
        if (type == null || type.isPrimitive() || type.isArray()) {
            return false;
        }
        if (type == String.class || type == Class.class || type.isEnum()) {
            return false;
        }
        if (Entity.class.isAssignableFrom(type)) {
            return false;
        }
        if (Collection.class.isAssignableFrom(type) || Map.class.isAssignableFrom(type)) {
            return false;
        }
        if (Level.class.isAssignableFrom(type)
                || Thread.class.isAssignableFrom(type)
                || ClassLoader.class.isAssignableFrom(type)) {
            return false;
        }
        String name = type.getName();
        return !name.startsWith("net.minecraft.")
                && !name.startsWith("java.")
                && !name.startsWith("javax.")
                && !name.startsWith("sun.")
                && !name.startsWith("com.mojang.")
                && !name.startsWith("it.unimi.")
                && !name.startsWith("org.apache.");
    }

    /** 收集一个类及其父类（到 Object 之前）声明的全部非静态、非 synthetic 字段，并尝试 setAccessible。 */
    public static List<Field> instanceFields(Class<?> type) {
        List<Field> result = new ArrayList<>();
        Class<?> current = type;
        while (current != null && current != Object.class) {
            for (Field field : current.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers()) || field.isSynthetic()) {
                    continue;
                }
                try {
                    field.setAccessible(true);
                } catch (Throwable ignored) {
                }
                result.add(field);
            }
            current = current.getSuperclass();
        }
        return result;
    }

    private static boolean isVanillaDeclared(Field field) {
        String name = field.getDeclaringClass().getName();
        return name.startsWith("net.minecraft.") || name.startsWith("java.") || name.startsWith("com.mojang.");
    }

    /** 一条 GETFIELD 指令：字段名 + 描述符（描述符用来判断终点类型 F/D）。 */
    private record FieldRef(String owner, String name, String descriptor) {
    }

    /**
     * 从实体到目标血量字段的路径。封装三件事：走到目标对象、校验、直接写字段（不经过任何方法）。
     */
    public static final class FieldPath {

        private final Field[] chain;

        FieldPath(Field[] chain) {
            this.chain = chain;
        }

        /**
         * 路径末端的血量字段本身（{@code null} 表示路径为空）。
         *
         * <p>供 {@code ReflectionHelper.zeroStateFields} 排除血量字段使用：字段扫描必须跳过它，
         * 否则"只清状态字段、不写血量"无法成立（血量在多数实体上就是一个普通 float 字段）。
         */
        public Field targetField() {
            return chain == null || chain.length == 0 ? null : chain[chain.length - 1];
        }

        /** 沿中间字段链走到最终持有血量字段的对象；任一中间对象为 null 时返回 null（整条路径作废）。 */
        public Object resolveOwner(LivingEntity entity) {
            Object current = entity;
            for (int i = 0; i < chain.length - 1; i++) {
                if (current == null) {
                    return null;
                }
                try {
                    current = chain[i].get(current);
                } catch (Throwable ignored) {
                    return null;
                }
            }
            return current;
        }

        /** 读目标字段并与 {@code entity.getHealth()} 比对；相等才认为路径仍有效。 */
        public boolean isValid(LivingEntity entity) {
            if (entity == null || chain.length == 0) {
                return false;
            }
            Object owner = resolveOwner(entity);
            if (owner == null) {
                return false;
            }
            Field target = chain[chain.length - 1];
            try {
                Class<?> type = target.getType();
                if (type == float.class) {
                    return target.getFloat(owner) == entity.getHealth();
                }
                if (type == double.class) {
                    return (float) target.getDouble(owner) == entity.getHealth();
                }
            } catch (Throwable ignored) {
            }
            return false;
        }

        /** 直接写目标字段（同时支持 float.class 与 double.class）。 */
        public boolean write(LivingEntity entity, float value) {
            if (entity == null || chain.length == 0) {
                return false;
            }
            Object owner = resolveOwner(entity);
            if (owner == null) {
                return false;
            }
            Field target = chain[chain.length - 1];
            try {
                Class<?> type = target.getType();
                if (type == float.class) {
                    target.setFloat(owner, value);
                    return true;
                }
                if (type == double.class) {
                    target.setDouble(owner, value);
                    return true;
                }
            } catch (Throwable ignored) {
            }
            return false;
        }

        /**
         * 读回末端字段的当前值（{@code float.class} 与 {@code double.class} 都支持）。
         *
         * <p>写入方用它做"写完是否真的写进去了"的校验：误判字段的症状是"字段被改了、
         * {@code getHealth()} 没变"，两步都要看。
         *
         * @return 字段值；路径失效 / 类型不支持 / 反射失败时返回 {@link Float#NaN}
         */
        public float read(LivingEntity entity) {
            if (entity == null || chain.length == 0) {
                return Float.NaN;
            }
            Object owner = resolveOwner(entity);
            if (owner == null) {
                return Float.NaN;
            }
            Field target = chain[chain.length - 1];
            try {
                Class<?> type = target.getType();
                if (type == float.class) {
                    return target.getFloat(owner);
                }
                if (type == double.class) {
                    return (float) target.getDouble(owner);
                }
            } catch (Throwable ignored) {
            }
            return Float.NaN;
        }
    }
}
