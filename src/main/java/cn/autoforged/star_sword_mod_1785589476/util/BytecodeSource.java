package cn.autoforged.star_sword_mod_1785589476.util;

/**
 * 「这份类字节码是从哪来的」—— 字节码<b>来源</b>的一等公民表达。
 *
 * <h2>为什么来源要分级</h2>
 *
 * <p>{@link HealthFieldResolver} 的层 1 结论完全建立在「读到的那份 {@code .class} 字节」之上：
 * 它 ASM 解析 {@code getHealth()F} 方法体里的 GETFIELD 序列，据此认定"血量就是这个字段"。
 * 但同一份 {@code LivingEntity}，在不同来源下可能是<b>两种不同的东西</b>：</p>
 * <ul>
 *   <li>运行期 VM 里真正在执行的字节：已经过 Coremod / Mixin / transformer 改写，
 *       方法体可能被整体替换（例如血量改从一个同步数据键 / 自定义容器读）；</li>
 *   <li>磁盘 / jar 资源里的字节：<b>改写前</b>的版本，方法体还是原版那个样子。</li>
 * </ul>
 *
 * <p>两者都能解析出"一条 GETFIELD 序列"，都能给出一个像模像样的字段路径，而且<b>看上去一样可信</b>。
 * 一旦把来源丢掉，日志里就只剩「层1/字节码 命中字段 X」这句话，再也分不清
 * 「分析的是真世界」还是「分析的是盘上的一个旧世界」—— 误判就无法被发现，更无法被追责到具体来源。
 * 所以来源不是一个可以随手丢弃的返回值，而是结论的一部分，必须跟着结论一起记录、一起打日志。</p>
 *
 * <h2>为什么是枚举而不是 boolean</h2>
 *
 * <p>「不是运行期捕获」并不是一档，而是<b>三档</b>，可信度依次递减，且它们的失效场景各不相同：
 * 只有枚举能把这三档区分开，并让调用方（{@code HealthFieldResolver} 的来源策略）按档筛选。
 * 用一个 {@code boolean runtime} 把后三档压成同一个 {@code false}，等于把"可信度"从数据模型里抹掉。</p>
 *
 * <h2>本工程的现状</h2>
 *
 * <p>目前<b>只有资源级来源</b>：{@link #RESOURCE_ANCHOR} / {@link #RESOURCE_CONTEXT} /
 * {@link #RESOURCE_SYSTEM}，全部读的是「磁盘 / jar 上那份字节」，<b>看不到</b>任何加载期改写，
 * 也看不到 {@code RedefineClasses} 之后的结果。因此在这个工程里，<b>没有一档是真正反映运行期的</b>：
 * {@link #isReliable()} 只表示"这是资源里最可信的那一档（目标类自己的定义来源）"，
 * 不表示"等价于运行时字节"。</p>
 *
 * <p>TODO(将来)：由 agent 子项目的 {@code Instrumentation}（{@code -javaagent} / {@code -agentpath}）
 * 提供运行期捕获这一档 —— 调用 {@code Instrumentation#getObjectSize}/
 * {@code ClassFileTransformer} 的字节缓存或 JVMTI {@code GetClassBytes} 拿到 VM 当前字节，
 * 届时新增一个 {@code RUNTIME_CAPTURE}（rank 最高、{@link #isReliable()} 为真），
 * 本枚举的使用方不需要改结构，来源策略的阈值判断自然会把运行期捕获排在最前。</p>
 *
 * <p>排序约定：{@link #rank()} 越小越可信（{@link #RESOURCE_ANCHOR} 为 0），
 * 调用方判断"可信度"请用 {@link #rank()} / {@link #safest(BytecodeSource, BytecodeSource)}，
 * <b>不要</b>依赖 {@code ordinal()} 之外的隐式假设，也不要把 {@link #MISSING} 当成"类不存在"的永久结论。</p>
 */
public enum BytecodeSource {

    /**
     * 锚点资源：目标类<b>自己的</b> {@code ClassLoader} 给出的资源
     * （{@code type.getClassLoader().getResourceAsStream("<类名>.class")}）。
     *
     * <p>资源里最可信的一档 —— 这个加载器就是目标类真正的定义来源，读到的同名资源几乎不会张冠李戴。
     * 但它仍然是「磁盘 / jar 上那份」，运行期被改写的类，这一档给出的是<b>改写前</b>的字节。</p>
     *
     * <p>失效场景：目标是 bootstrap 类（{@code getClassLoader() == null}，如 {@code java.lang.*}）时
     * 这一档<b>不适用</b>，只能降级；运行期生成的类（Lambda、代理、ASM 现场生成）在资源里根本不存在。</p>
     */
    RESOURCE_ANCHOR("锚点加载器资源（改写前字节）"),

    /**
     * 上下文资源：退回 {@code ClassLoader.getSystemResourceAsStream(...)} 这类"按类名碰运气"的来源。
     *
     * <p>它读的加载器与目标类的定义来源<b>没有必然关系</b>（多加载器环境、影子 jar、
     * 另一个模组打包的同名类都可能命中），所以可信度低于锚点，只作兜底。
     * 主要服务 bootstrap 类（它们没有自己的 ClassLoader）。</p>
     */
    RESOURCE_CONTEXT("系统/上下文加载器资源（按类名碰运气，可信度低）"),

    /**
     * 系统资源兜底：{@code type.getResourceAsStream("/<类名>.class")}。
     *
     * <p>最后一道兜底。它按"类所在位置"解析资源，通常与锚点一致，
     * 但在自定义加载器 / 转换加载器下也可能是另一个同名类的字节。</p>
     */
    RESOURCE_SYSTEM("Class#getResourceAsStream 兜底资源"),

    /**
     * 未找到：所有来源都没读到字节。
     *
     * <p>这是<b>当次尝试</b>的结论，不是类的属性：类加载之后、或将来有运行期捕获之后，
     * 同一个类就可能命中，所以这一档<b>不得</b>写入任何长期缓存（{@code HealthFieldResolver}
     * 的来源缓存明确跳过它）。</p>
     */
    MISSING("未找到字节码");

    /** 中文可读名（日志与诊断文本直接显示，不做本地化）。 */
    private final String label;

    BytecodeSource(String label) {
        this.label = label;
    }

    /**
     * 中文可读名，用于日志（例如
     * {@code HealthFieldResolver[层1/字节码] 来源=RESOURCE_ANCHOR(锚点加载器资源（改写前字节）) 类=...}）。
     * 返回值恒定非 {@code null}。
     */
    public String label() {
        return label;
    }

    /**
     * 可信度序位：{@code 0} 最可信，数值越大越不可信，{@link #MISSING} 为最大。
     *
     * <p>来源策略（系统属性 {@code star_sword.attack.bytecodeSource}）与
     * {@link #safest(BytecodeSource, BytecodeSource)} 都以它为唯一判据：
     * 「接受第 N 档及以上」= {@code rank() <= N}。</p>
     */
    public int rank() {
        return ordinal();
    }

    /**
     * 这份字节码是否来自「目标类自己的定义来源」这一档 —— 即资源来源里最可信的一档。
     *
     * <p>注意措辞：本工程还没有运行期捕获，所以这只表示"资源可信度最高"，
     * <b>不</b>表示"等于运行期真实执行体"。只有将来新增
     * {@code RUNTIME_CAPTURE} 才可能为真正的"可信"。</p>
     */
    public boolean isReliable() {
        return this == RESOURCE_ANCHOR;
    }

    /**
     * 是否真的拿到了字节：{@link #MISSING} 之外都为 {@code true}。
     *
     * <p>与 {@link #isReliable()} 的区别：拿到字节（可用性）与字节可信（可信度）是两件事 ——
     * 来源策略放宽时 {@code RESOURCE_SYSTEM} 的字节也能用，但它不 {@code isReliable()}。</p>
     */
    public boolean hasBytes() {
        return this != MISSING;
    }

    /**
     * 两档里取<b>更可信</b>的那一档（rank 更小者）；{@code null} 视为 {@link #MISSING}。
     *
     * <p>用于"同一份字节被多个来源读到"或"缓存里已有来源、本次又探到一个"的合并场景：
     * 永远保留更强的证据，而不是最后写入者覆盖。</p>
     */
    public static BytecodeSource safest(BytecodeSource a, BytecodeSource b) {
        BytecodeSource left = a == null ? MISSING : a;
        BytecodeSource right = b == null ? MISSING : b;
        return left.rank() <= right.rank() ? left : right;
    }
}
