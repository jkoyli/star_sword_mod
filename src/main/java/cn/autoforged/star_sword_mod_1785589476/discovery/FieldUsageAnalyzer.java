package cn.autoforged.star_sword_mod_1785589476.discovery;

import cn.autoforged.star_sword_mod_1785589476.helper.ModLog;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * <b>只读</b>的字节码字段用法分析器：回答"这个 float/double 字段在本类体系里被谁读、被谁写、
 * 和哪些常量比较过、哪些方法在比较之后进了死亡流程"。
 *
 * <h2>它做什么、不做什么</h2>
 * <ul>
 *   <li><b>做</b>：用 ASM 读目标类字节码，产出 {@link Facts}（读点 / 写点 / 常量比较 / 死亡流程调用）；</li>
 *   <li><b>不做</b>：不写任何字段、不改任何类、不调用任何模组写入路径，也不做"差分定位"。
 *       它只是给 {@link PolarityClassifier} 提供事实，由后者翻译成 {@link HealthCandidate}。</li>
 * </ul>
 *
 * <h2>分析范围</h2>
 * <p>从句柄持有者的<b>运行时类</b>出发，沿 {@code getSuperclass()} 向上走到该字段的
 * <b>声明类</b>（含两端），逐类读字节码。只扫这一段继承链，是因为字段访问点最可能落在
 * "持有者的真实类型 ~ 字段声明类"之间：子类可能重写 {@code tick()} 做同步，父类可能定义
 * {@code getHealth()}/{@code hurt()}。
 *
 * <h2>取类字节的方式</h2>
 * <p>照抄 {@code HealthFieldResolver.locateClassBytes} 的三段式思路（但不调用它、也不引用它的私有成员）：
 * <ol>
 *   <li>目标类自己的 {@code ClassLoader#getResourceAsStream}；</li>
 *   <li>{@code ClassLoader.getSystemResourceAsStream}；</li>
 *   <li>{@code Class#getResourceAsStream("/xx/yy.class")} 兜底。</li>
 * </ol>
 * 三档都拿不到时返回"空事实"并在 {@link Facts#note} 里写明原因，绝不抛异常。
 *
 * <h2>比较识别的原理与局限</h2>
 * <p>javac 编译 {@code if (x <= 0) { 死亡 } } 的典型字节码是
 * {@code getfield; fconst_0; fcmpg; ifgt 跳过} —— 比较结果本身只是一条跳转，方向语义靠
 * "指令 + 跳转"组合还原：
 * <ul>
 *   <li>{@code fcmpg/fcmpl}（double 是 {@code dcmpg/dcmpl}）把两个值压成一个 int；</li>
 *   <li>紧随其后的 {@code iflt/ifle/ifgt/ifge/ifeq/ifne} 表达"跳过关系"；</li>
 *   <li>常见代码形态 {@code if (条件) { 死亡/返回 }} 里，条件成立走的是<b>不跳转</b>分支，
 *       所以"代码测试的条件" = 跳转关系的<b>取反</b>。本类记录的是后者
 *       （{@link Comparison#operator}），并把原始跳转关系留在 {@link Comparison#rawBranch} 便于排查。</li>
 * </ul>
 * 局限（知道会漏，所以只用于"能判就判"）：
 * <ul>
 *   <li>只识别"一个目标字段 + 一个常量"紧邻比较；字段与字段、字段与 getter 返回值的比较不识别；</li>
 *   <li>字段值先存局部变量再比较、或比较结果先存 boolean 的情况，因"最近两次入栈"追踪被打断而漏掉；</li>
 *   <li>常量来自另一个静态字段（非常量池字面量）不识别。</li>
 * </ul>
 *
 * <p>本类全程 try/catch，分析失败返回空事实；结果按"持有者类 + 声明类 + 字段名 + 描述符"缓存。
 */
public final class FieldUsageAnalyzer {

    private FieldUsageAnalyzer() {
    }

    /** 死亡流程方法名关键词：方法名（小写、含匹配）命中任一即视为"会进入死亡/移除流程"。 */
    private static final Set<String> DEATH_CALL_KEYWORDS =
            Set.of("remove", "die", "discard", "addfreshentity", "kill");

    /** 继承链扫描上限（防止异常深的类层次把分析拖爆）。 */
    private static final int MAX_SCANNED_CLASSES = 8;

    /** 分析结果缓存：不可变事实可以安全共享；键含持有者类，因为扫描范围取决于持有者真实类型。 */
    private static final Map<String, Facts> CACHE = new ConcurrentHashMap<>();

    /**
     * 缓存条目上限：事实对象很小，但键的空间取决于"持有者类 × 声明类 × 字段"，
     * 长时间开着发现器时理论上可以无限增长。超限直接整表清空（与
     * {@code ObjectGraphWalker} 的策略一致：重建成本远低于维护 LRU）。
     */
    private static final int CACHE_MAX_ENTRIES = 256;

    // ===================== 事实对象 =====================

    /** 比较操作符（字段视角）。 */
    public enum CmpOperator {
        GT(">"), GE(">="), LT("<"), LE("<="), EQ("=="), NE("!=");

        private final String symbol;

        CmpOperator(String symbol) {
            this.symbol = symbol;
        }

        public String symbol() {
            return symbol;
        }

        /** 取反：{@code >} ↔ {@code <=}，{@code >=} ↔ {@code <}，{@code ==} ↔ {@code !=}。 */
        public CmpOperator negate() {
            switch (this) {
                case GT:
                    return LE;
                case GE:
                    return LT;
                case LT:
                    return GE;
                case LE:
                    return GT;
                case EQ:
                    return NE;
                case NE:
                default:
                    return EQ;
            }
        }

        /** 左右交换：{@code >} ↔ {@code <}，{@code >=} ↔ {@code <=}，等号类不变。 */
        public CmpOperator swap() {
            switch (this) {
                case GT:
                    return LT;
                case GE:
                    return LE;
                case LT:
                    return GT;
                case LE:
                    return GE;
                default:
                    return this;
            }
        }
    }

    /** 一个读写点：方法名 + 方法描述符。 */
    public static class Site {
        public final String method;
        public final String descriptor;

        public Site(String method, String descriptor) {
            this.method = method;
            this.descriptor = descriptor;
        }

        public String display() {
            return method + descriptor;
        }

        @Override
        public String toString() {
            return display();
        }
    }

    /** 一个写入点：额外记录"写入的值是否直接来自另一个 GETFIELD"（派生型的证据）。 */
    public static final class WriteSite extends Site {
        /** 写入值来自"另一个字段的读取"（{@code this.hp = controller.rawHp} 形态）。 */
        public final boolean valueFromOtherField;

        public WriteSite(String method, String descriptor, boolean valueFromOtherField) {
            super(method, descriptor);
            this.valueFromOtherField = valueFromOtherField;
        }
    }

    /** 一次"目标字段 与 常量"的比较。 */
    public static final class Comparison {
        /** 所在方法名。 */
        public final String method;
        /** 所在方法描述符。 */
        public final String methodDescriptor;
        /** GETFIELD 指令里的 owner（内部名）。 */
        public final String fieldOwner;
        /** 目标字段名。 */
        public final String fieldName;
        /** 目标字段描述符（{@code F} / {@code D}）。 */
        public final String fieldDescriptor;
        /**
         * 字段视角、且按"代码测试的条件"（跳转关系取反）还原出来的关系。
         * 例如 {@code if (health <= 0) { ... }} 得到 {@link CmpOperator#LE}。
         */
        public final CmpOperator operator;
        /** 常量是否在字段左边（{@code 0 >= health} 这种写法，分析时会正确换向）。 */
        public final boolean constantOnLeft;
        /** 参与比较的常量值。 */
        public final double constant;
        /** 原始跳转关系（调试用，例如 {@code fcmpg;ifgt}）。 */
        public final String rawBranch;

        public Comparison(String method, String methodDescriptor, String fieldOwner, String fieldName,
                          String fieldDescriptor, CmpOperator operator, boolean constantOnLeft,
                          double constant, String rawBranch) {
            this.method = method;
            this.methodDescriptor = methodDescriptor;
            this.fieldOwner = fieldOwner;
            this.fieldName = fieldName;
            this.fieldDescriptor = fieldDescriptor;
            this.operator = operator;
            this.constantOnLeft = constantOnLeft;
            this.constant = constant;
            this.rawBranch = rawBranch;
        }

        /** 人话版本，供 evidence 使用。 */
        public String describe() {
            return "比较 " + operator.symbol() + constant + "@" + method;
        }

        @Override
        public String toString() {
            return describe() + "(" + rawBranch + ")";
        }
    }

    /** 一个"方法里调用了死亡流程方法"的记录。 */
    public static final class DeathFlowSite {
        public final String method;
        public final String methodDescriptor;
        /** 命中的被调方法名（remove/die/discard/addFreshEntity/kill 之一或其变体）。 */
        public final String callName;

        public DeathFlowSite(String method, String methodDescriptor, String callName) {
            this.method = method;
            this.methodDescriptor = methodDescriptor;
            this.callName = callName;
        }

        @Override
        public String toString() {
            return method + "->" + callName;
        }
    }

    /**
     * 分析事实（不可变）：全部为"字节码里看到了什么"，不含任何推断结论。
     *
     * <p>推断（极性 / 语义类型）一律在 {@link PolarityClassifier} 里做，这样事实可复用、可缓存、
     * 也便于日志里直接打印"看到了什么"而不是"猜到了什么"。
     */
    public static final class Facts {
        /** 句柄持有者的运行时类名（决定扫描起点）。 */
        public final String ownerClass;
        /** 目标字段的声明类名（扫描终点）。 */
        public final String declaringClass;
        /** 实际扫过的类名（沿继承链，子类在前）。 */
        public final List<String> scannedClasses;
        /** GETFIELD 目标字段的方法（去重）。 */
        public final List<Site> readSites;
        /** PUTFIELD 目标字段的方法（去重）。 */
        public final List<WriteSite> writeSites;
        /** 与常量比较的读点（去重：同方法 + 同操作符 + 同常量只留一条）。 */
        public final List<Comparison> comparisons;
        /** 方法名包含死亡关键词的调用（去重）。 */
        public final List<DeathFlowSite> deathFlowSites;
        /** 是否至少读到了本类体系里一份字节码。 */
        public final boolean bytesLocated;
        /** 字节码来源描述（三段式里实际命中的那一档）。 */
        public final String bytecodeSource;
        /** 失败 / 降级原因（空串表示没有）。 */
        public final String note;

        Facts(String ownerClass, String declaringClass, List<String> scannedClasses, List<Site> readSites,
              List<WriteSite> writeSites, List<Comparison> comparisons, List<DeathFlowSite> deathFlowSites,
              boolean bytesLocated, String bytecodeSource, String note) {
            this.ownerClass = ownerClass == null ? "?" : ownerClass;
            this.declaringClass = declaringClass == null ? "?" : declaringClass;
            this.scannedClasses = List.copyOf(scannedClasses);
            this.readSites = List.copyOf(readSites);
            this.writeSites = List.copyOf(writeSites);
            this.comparisons = List.copyOf(comparisons);
            this.deathFlowSites = List.copyOf(deathFlowSites);
            this.bytesLocated = bytesLocated;
            this.bytecodeSource = bytecodeSource == null ? "未知" : bytecodeSource;
            this.note = note == null ? "" : note;
        }

        /** 目标字段是否在 {@code names}（方法名精确匹配）里的某个方法中被读取。 */
        public boolean hasReadIn(Collection<String> names) {
            if (names == null || names.isEmpty()) {
                return false;
            }
            for (Site site : readSites) {
                if (names.contains(site.method)) {
                    return true;
                }
            }
            return false;
        }

        /** 目标字段是否在 {@code names}（方法名精确匹配）里的某个方法中被写入。 */
        public boolean hasWriteIn(Collection<String> names) {
            if (names == null || names.isEmpty()) {
                return false;
            }
            for (WriteSite site : writeSites) {
                if (names.contains(site.method)) {
                    return true;
                }
            }
            return false;
        }

        /** 目标字段是否被"方法名包含 tick"的方法写入。 */
        public boolean hasTickLikeWrite() {
            for (WriteSite site : writeSites) {
                if (site.method.toLowerCase(Locale.ROOT).contains("tick")) {
                    return true;
                }
            }
            return false;
        }

        /** 目标字段是否<b>只</b>被 tick 类方法写入（至少有一个写点）。 */
        public boolean writtenOnlyByTickLike() {
            if (writeSites.isEmpty()) {
                return false;
            }
            for (WriteSite site : writeSites) {
                if (!site.method.toLowerCase(Locale.ROOT).contains("tick")) {
                    return false;
                }
            }
            return true;
        }

        /** tick 类写点里是否有一条"值来自另一个 GETFIELD"（派生型的典型形态）。 */
        public boolean hasTickLikeWriteFromOtherField() {
            for (WriteSite site : writeSites) {
                if (site.valueFromOtherField
                        && site.method.toLowerCase(Locale.ROOT).contains("tick")) {
                    return true;
                }
            }
            return false;
        }

        /** 某方法是否被记录为"进入死亡/移除流程"（方法名精确匹配）。 */
        public boolean isDeathFlowMethod(String methodName) {
            if (methodName == null) {
                return false;
            }
            for (DeathFlowSite site : deathFlowSites) {
                if (methodName.equals(site.method)) {
                    return true;
                }
            }
            return false;
        }

        /** 该类字节码事实的一行摘要，供日志用。 */
        public String summarize() {
            return "类=" + declaringClass + " 读点=" + readSites.size() + " 写点=" + writeSites.size()
                    + " 比较=" + comparisons.size() + " 死亡流程=" + deathFlowSites.size()
                    + " 字节码=" + (bytesLocated ? bytecodeSource : "缺失")
                    + (note.isEmpty() ? "" : " 备注=" + note);
        }
    }

    // ===================== 对外入口 =====================

    /**
     * 分析句柄目标字段在其类体系里的字节码用法。绝不抛异常：任何失败都返回"空事实"。
     *
     * @param handle 值句柄（{@code owner()} 是持有者，{@code field()} 是目标 float/double 字段）
     * @return 不可变事实；失败时 {@code bytesLocated=false} 且 {@code note} 写明原因
     */
    public static Facts analyze(ValueHandle handle) {
        try {
            return analyzeInternal(handle);
        } catch (Throwable t) {
            Facts failed = emptyFacts(null, null, "分析入口异常: " + t);
            if (ModLog.isEnabled()) {
                ModLog.log(ModLog.PARSE, "FieldUsageAnalyzer 分析入口异常，返回空事实 | 句柄=" + handle + " 异常=" + t);
            }
            return failed;
        }
    }

    private static Facts analyzeInternal(ValueHandle handle) {
        if (handle == null) {
            return emptyFacts(null, null, "句柄为 null");
        }
        Field field = handle.field();
        if (field == null) {
            return emptyFacts(null, null, "句柄的 field() 为 null");
        }
        Class<?> declaring;
        try {
            declaring = field.getDeclaringClass();
        } catch (Throwable t) {
            return emptyFacts(null, null, "取字段声明类失败: " + t);
        }
        if (declaring == null) {
            return emptyFacts(null, null, "字段声明类为 null");
        }
        Class<?> fieldType = field.getType();
        if (fieldType != float.class && fieldType != double.class) {
            return emptyFacts(null, declaring.getName(),
                    "字段类型 " + fieldType.getName() + " 不是 float/double，跳过字节码分析");
        }
        Object owner = handle.owner();
        Class<?> ownerClass = owner == null ? declaring : owner.getClass();
        String fieldName = field.getName();
        String fieldDescriptor = Type.getDescriptor(fieldType);

        String cacheKey = ownerClass.getName() + "#" + declaring.getName() + "#" + fieldName + "#" + fieldDescriptor;
        Facts cached = CACHE.get(cacheKey);
        if (cached != null) {
            return cached;
        }
        Facts built = scan(ownerClass, declaring, fieldName, fieldDescriptor);
        if (CACHE.size() >= CACHE_MAX_ENTRIES) {
            CACHE.clear();
        }
        CACHE.put(cacheKey, built);
        if (ModLog.isEnabled()) {
            ModLog.logThrottled(cacheKey + ".facts", ModLog.TICK_INTERVAL, ModLog.PARSE,
                    "FieldUsageAnalyzer " + built.summarize() + " | 持有者=" + ownerClass.getName());
        }
        return built;
    }

    // ===================== 扫描主体 =====================

    /** 逐类取字节码、逐方法扫描，最后汇总成不可变事实。 */
    private static Facts scan(Class<?> ownerClass, Class<?> declaring, String fieldName, String fieldDescriptor) {
        List<Class<?>> chain = hierarchy(ownerClass, declaring);
        Set<String> targetOwners = new LinkedHashSet<>();
        targetOwners.add(internalName(declaring));
        for (Class<?> type : chain) {
            targetOwners.add(internalName(type));
        }
        Scan scan = new Scan(fieldName, fieldDescriptor, targetOwners);

        boolean bytesLocated = false;
        StringBuilder source = new StringBuilder();
        StringBuilder notes = new StringBuilder();
        for (Class<?> type : chain) {
            scan.scannedClasses.add(type.getName());
            Located located = locateClassBytes(type);
            if (located.bytes == null) {
                notes.append(" 类=").append(type.getName()).append(" 字节码缺失(").append(located.source).append(")");
                continue;
            }
            bytesLocated = true;
            if (source.length() > 0) {
                source.append(" + ");
            }
            source.append(located.source);
            try {
                scanClass(located.bytes, scan);
            } catch (Throwable t) {
                notes.append(" 类=").append(type.getName()).append(" 字节码解析失败: ").append(t);
            }
        }
        if (!bytesLocated) {
            notes.append(" 未读到任何类字节码，事实为空");
        }
        return scan.toFacts(ownerClass.getName(), declaring.getName(), bytesLocated,
                source.length() == 0 ? "缺失" : source.toString(), notes.toString().trim());
    }

    /** 从句柄持有者类沿父类链走到声明类（含声明类）；声明类不在链上时补在末尾。 */
    private static List<Class<?>> hierarchy(Class<?> ownerClass, Class<?> declaring) {
        List<Class<?>> chain = new ArrayList<>();
        Class<?> current = ownerClass;
        for (int i = 0; i < MAX_SCANNED_CLASSES && current != null && current != Object.class; i++) {
            chain.add(current);
            if (current == declaring) {
                break;
            }
            current = current.getSuperclass();
        }
        if (!chain.contains(declaring)) {
            chain.add(declaring);
        }
        return chain;
    }

    private static String internalName(Class<?> type) {
        return type.getName().replace('.', '/');
    }

    /** 一段类字节的 ASM 访问入口：只关心方法体里的字段访问、常量比较与死亡调用。 */
    private static void scanClass(byte[] bytes, Scan scan) {
        ClassReader reader = new ClassReader(bytes);
        reader.accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor,
                                             String signature, String[] exceptions) {
                return new UsageMethodVisitor(scan, name, descriptor);
            }
        }, ClassReader.SKIP_FRAMES);
    }

    // ===================== 取类字节（照抄 HealthFieldResolver 的三段式思路） =====================

    /** 「字节 + 来源」绑定。 */
    private record Located(byte[] bytes, String source) {
    }

    /**
     * 三段式取类字节：类自身 ClassLoader → 系统 ClassLoader → {@code Class#getResourceAsStream}。
     * 全部失败返回 {@code bytes == null}。绝不抛异常。
     */
    private static Located locateClassBytes(Class<?> type) {
        if (type == null) {
            return new Located(null, "类型为空");
        }
        String resource = internalName(type) + ".class";
        try {
            ClassLoader loader = type.getClassLoader();
            if (loader != null) {
                try (InputStream in = loader.getResourceAsStream(resource)) {
                    if (in != null) {
                        return new Located(in.readAllBytes(), "类自身 ClassLoader 资源");
                    }
                }
            }
        } catch (IOException | RuntimeException ignored) {
            // 该档读不到，继续下一档
        }
        try (InputStream in = ClassLoader.getSystemResourceAsStream(resource)) {
            if (in != null) {
                return new Located(in.readAllBytes(), "系统 ClassLoader 资源");
            }
        } catch (IOException | RuntimeException ignored) {
            // 继续下一档
        }
        try (InputStream in = type.getResourceAsStream("/" + resource)) {
            if (in != null) {
                return new Located(in.readAllBytes(), "Class.getResourceAsStream 兜底");
            }
        } catch (IOException | RuntimeException ignored) {
            // 全失败
        }
        return new Located(null, "缺失");
    }

    // ===================== 方法体扫描状态 =====================

    /** 扫描累加器：按方法/比较/调用去重后交给 {@link Facts}。 */
    private static final class Scan {
        private final String targetName;
        private final String targetDescriptor;
        private final Set<String> targetOwners;
        private final Set<String> scannedClasses = new LinkedHashSet<>();
        private final Map<String, Site> readSites = new LinkedHashMap<>();
        private final Map<String, WriteSite> writeSites = new LinkedHashMap<>();
        private final Map<String, Comparison> comparisons = new LinkedHashMap<>();
        private final Map<String, DeathFlowSite> deathFlowSites = new LinkedHashMap<>();

        private Scan(String targetName, String targetDescriptor, Set<String> targetOwners) {
            this.targetName = targetName;
            this.targetDescriptor = targetDescriptor;
            this.targetOwners = targetOwners;
        }

        private boolean isTargetField(String owner, String name, String descriptor) {
            return name != null && name.equals(targetName)
                    && descriptor != null && descriptor.equals(targetDescriptor)
                    && owner != null && targetOwners.contains(owner);
        }

        private void addReadSite(String method, String descriptor) {
            readSites.putIfAbsent(method + descriptor, new Site(method, descriptor));
        }

        private void addWriteSite(String method, String descriptor, boolean valueFromOtherField) {
            writeSites.putIfAbsent(method + descriptor,
                    new WriteSite(method, descriptor, valueFromOtherField));
        }

        private void addComparison(Comparison comparison) {
            String key = comparison.method + comparison.methodDescriptor + "|" + comparison.operator
                    + "|" + comparison.constant + "|" + comparison.constantOnLeft;
            comparisons.putIfAbsent(key, comparison);
        }

        private void addDeathFlowSite(String method, String descriptor, String callName) {
            String key = method + descriptor + "|" + callName;
            deathFlowSites.putIfAbsent(key, new DeathFlowSite(method, descriptor, callName));
        }

        private Facts toFacts(String ownerClass, String declaringClass, boolean bytesLocated,
                              String bytecodeSource, String note) {
            return new Facts(ownerClass, declaringClass, new ArrayList<>(scannedClasses),
                    new ArrayList<>(readSites.values()), new ArrayList<>(writeSites.values()),
                    new ArrayList<>(comparisons.values()), new ArrayList<>(deathFlowSites.values()),
                    bytesLocated, bytecodeSource, note);
        }
    }

    /**
     * 单个方法的扫描器。
     *
     * <p>用一个极简的"最近两次入栈"追踪来识别 {@code 字段 cmp 常量}：不建完整操作数栈，
     * 只记最近两次可能影响比较的入栈（常量 / 目标字段），遇到其它会搅乱栈的指令就清空。
     * 这对 javac 生成的"紧邻比较"足够，且不会被远处的无关指令误关联。
     */
    private static final class UsageMethodVisitor extends MethodVisitor {
        private static final int TAG_NONE = 0;
        private static final int TAG_CONST = 1;
        private static final int TAG_FIELD = 2;

        private final Scan scan;
        private final String methodName;
        private final String methodDescriptor;

        /** 最近两次入栈的类型（prev 是较早的，last 是最新的）。 */
        private int prevTag = TAG_NONE;
        private int lastTag = TAG_NONE;
        private double prevConst;
        private double lastConst;
        private int prevSerial = -1;
        private int lastSerial = -1;
        private int serial;

        /** 刚看到 fcmp/dcmp、还没看到跳转时为 true。 */
        private boolean pendingComparison;
        private boolean pendingFieldLeft;
        private double pendingConstant;

        /** 最近一次目标字段 GETFIELD 的 owner（内部名），仅供 Comparison 记录排查用。 */
        private String lastTargetOwner = "";

        /** 最近是否读过一个"非目标字段"的 GETFIELD（派生型写入的证据）。 */
        private boolean lastOtherGetField;

        private UsageMethodVisitor(Scan scan, String methodName, String methodDescriptor) {
            super(Opcodes.ASM9);
            this.scan = scan;
            this.methodName = methodName;
            this.methodDescriptor = methodDescriptor;
        }

        private void shiftPush(int tag, double constant) {
            prevTag = lastTag;
            prevConst = lastConst;
            prevSerial = lastSerial;
            lastTag = tag;
            lastConst = constant;
            lastSerial = ++serial;
        }

        private void clearPushTracking() {
            prevTag = TAG_NONE;
            lastTag = TAG_NONE;
            prevSerial = -1;
            lastSerial = -1;
            serial++;
        }

        private void clearComparison() {
            pendingComparison = false;
            clearPushTracking();
        }

        @Override
        public void visitFieldInsn(int opcode, String owner, String name, String descriptor) {
            boolean target = scan.isTargetField(owner, name, descriptor);
            if (opcode == Opcodes.GETFIELD) {
                if (target) {
                    scan.addReadSite(methodName, methodDescriptor);
                    lastTargetOwner = owner == null ? "" : owner;
                    shiftPush(TAG_FIELD, 0.0);
                } else {
                    // 非目标实例字段：可能是派生型写入的数据来源
                    lastOtherGetField = true;
                    clearPushTracking();
                }
                return;
            }
            if (opcode == Opcodes.PUTFIELD) {
                if (target) {
                    scan.addWriteSite(methodName, methodDescriptor, lastOtherGetField);
                    lastOtherGetField = false;
                }
                clearComparison();
                return;
            }
            // GETSTATIC / PUTSTATIC：不是本分析关注的实例字段访问，只清空追踪
            clearComparison();
            if (opcode == Opcodes.PUTSTATIC) {
                lastOtherGetField = false;
            }
        }

        @Override
        public void visitIntInsn(int opcode, int operand) {
            if (opcode == Opcodes.BIPUSH || opcode == Opcodes.SIPUSH) {
                shiftPush(TAG_CONST, operand);
            } else {
                clearComparison();
            }
        }

        @Override
        public void visitLdcInsn(Object value) {
            if (value instanceof Number number) {
                shiftPush(TAG_CONST, number.doubleValue());
            } else {
                clearComparison();
            }
        }

        @Override
        public void visitInsn(int opcode) {
            switch (opcode) {
                case Opcodes.FCONST_0:
                case Opcodes.DCONST_0:
                case Opcodes.ICONST_0:
                    shiftPush(TAG_CONST, 0.0);
                    return;
                case Opcodes.FCONST_1:
                case Opcodes.DCONST_1:
                case Opcodes.ICONST_1:
                    shiftPush(TAG_CONST, 1.0);
                    return;
                case Opcodes.FCONST_2:
                case Opcodes.ICONST_2:
                    shiftPush(TAG_CONST, 2.0);
                    return;
                case Opcodes.ICONST_3:
                    shiftPush(TAG_CONST, 3.0);
                    return;
                case Opcodes.ICONST_4:
                    shiftPush(TAG_CONST, 4.0);
                    return;
                case Opcodes.ICONST_5:
                    shiftPush(TAG_CONST, 5.0);
                    return;
                case Opcodes.ICONST_M1:
                    shiftPush(TAG_CONST, -1.0);
                    return;
                case Opcodes.I2F:
                case Opcodes.I2D:
                case Opcodes.L2F:
                case Opcodes.L2D:
                case Opcodes.F2D:
                case Opcodes.D2F:
                    // 类型转换不改变紧邻常量值；栈顶不是常量时清空，避免把旧值当常量
                    if (lastTag != TAG_CONST) {
                        clearComparison();
                    }
                    return;
                case Opcodes.FCMPL:
                case Opcodes.FCMPG:
                case Opcodes.DCMPL:
                case Opcodes.DCMPG:
                    handleCompare();
                    return;
                default:
                    // 算术 / 存储 / 返回等：最近两次入栈的追踪不再可靠
                    clearComparison();
            }
        }

        /** fcmp/dcmp 之后：从“最近两次入栈”里析出"目标字段 + 常量"，等后面的条件跳转来定方向。 */
        private void handleCompare() {
            boolean fieldLeft;
            double constant;
            if (prevTag == TAG_CONST && lastTag == TAG_FIELD) {
                // 常量先入栈、字段后入栈：操作数是 (常量, 字段)
                fieldLeft = false;
                constant = prevConst;
            } else if (prevTag == TAG_FIELD && lastTag == TAG_CONST) {
                // 字段先入栈、常量后入栈：操作数是 (字段, 常量)
                fieldLeft = true;
                constant = lastConst;
            } else {
                pendingComparison = false;
                clearPushTracking();
                return;
            }
            if (!Double.isFinite(constant)) {
                pendingComparison = false;
                clearPushTracking();
                return;
            }
            pendingComparison = true;
            pendingFieldLeft = fieldLeft;
            pendingConstant = constant;
            clearPushTracking();
        }

        @Override
        public void visitJumpInsn(int opcode, Label label) {
            CmpOperator jumpRelation = jumpRelationOf(opcode);
            if (pendingComparison && jumpRelation != null) {
                // 常见形态 if (条件) { 死亡 }：条件成立走“不跳转”分支，
                // 所以代码测试的条件 = 跳转关系取反；常量在左时再左右交换回字段视角。
                CmpOperator tested = jumpRelation.negate();
                if (!pendingFieldLeft) {
                    tested = tested.swap();
                }
                scan.addComparison(new Comparison(methodName, methodDescriptor, lastTargetOwner, scan.targetName,
                        scan.targetDescriptor, tested, !pendingFieldLeft, pendingConstant,
                        opcodeName(opcode) + "(" + jumpRelation.symbol() + ")"));
            }
            clearComparison();
        }

        @Override
        public void visitVarInsn(int opcode, int varIndex) {
            // 引用入栈（aload 系列）本身不改变"比较的两个数值操作数"，且常出现在
            // `fconst_0; aload_0; getfield; fcmpl` 这类"常量在左"的形态里，必须放过；
            // 其余局部变量读写会把最近的入栈追踪搅乱，保守清空。
            if (isReferenceLoad(opcode)) {
                return;
            }
            clearComparison();
        }

        private static boolean isReferenceLoad(int opcode) {
            // ASM 会把 aload_0..3 归一化成 (ALOAD, 下标) 回调，所以这里只有 ALOAD
            return opcode == Opcodes.ALOAD;
        }

        @Override
        public void visitMethodInsn(int opcode, String owner, String name, String descriptor,
                                    boolean isInterface) {
            if (isDeathFlowCall(name)) {
                scan.addDeathFlowSite(methodName, methodDescriptor, name);
            }
            clearComparison();
            // 值来自方法返回值时，不再算“来自另一个 GETFIELD”
            lastOtherGetField = false;
        }

        @Override
        public void visitInvokeDynamicInsn(String name, String descriptor,
                                           org.objectweb.asm.Handle bootstrapMethodHandle,
                                           Object... bootstrapMethodArguments) {
            clearComparison();
            lastOtherGetField = false;
        }

        @Override
        public void visitTypeInsn(int opcode, String type) {
            clearComparison();
        }

        @Override
        public void visitTableSwitchInsn(int min, int max, Label dflt, Label... labels) {
            clearComparison();
        }

        @Override
        public void visitLookupSwitchInsn(Label dflt, int[] keys, Label[] labels) {
            clearComparison();
        }

        /** 跳转指令本身表达的“跳过”关系（比较结果与 0 的关系）。非条件跳转返回 null。 */
        private static CmpOperator jumpRelationOf(int opcode) {
            switch (opcode) {
                case Opcodes.IFEQ:
                    return CmpOperator.EQ;
                case Opcodes.IFNE:
                    return CmpOperator.NE;
                case Opcodes.IFLT:
                    return CmpOperator.LT;
                case Opcodes.IFLE:
                    return CmpOperator.LE;
                case Opcodes.IFGT:
                    return CmpOperator.GT;
                case Opcodes.IFGE:
                    return CmpOperator.GE;
                default:
                    return null;
            }
        }

        private static String opcodeName(int opcode) {
            switch (opcode) {
                case Opcodes.IFEQ:
                    return "ifeq";
                case Opcodes.IFNE:
                    return "ifne";
                case Opcodes.IFLT:
                    return "iflt";
                case Opcodes.IFLE:
                    return "ifle";
                case Opcodes.IFGT:
                    return "ifgt";
                case Opcodes.IFGE:
                    return "ifge";
                default:
                    return "if?";
            }
        }
    }

    // ===================== 小工具 =====================

    /** 被调方法名是否命中死亡流程关键词（小写、包含匹配）。 */
    public static boolean isDeathFlowCall(String callName) {
        if (callName == null || callName.isEmpty()) {
            return false;
        }
        String lower = callName.toLowerCase(Locale.ROOT);
        for (String keyword : DEATH_CALL_KEYWORDS) {
            if (lower.contains(keyword)) {
                return true;
            }
        }
        return false;
    }

    /** 构造"空事实"（失败 / 降级路径统一走这里，保证不抛异常）。 */
    private static Facts emptyFacts(String ownerClass, String declaringClass, String note) {
        return new Facts(ownerClass, declaringClass, List.of(), List.of(), List.of(), List.of(),
                List.of(), false, "缺失", note);
    }
}
