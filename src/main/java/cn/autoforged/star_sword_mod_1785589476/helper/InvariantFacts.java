package cn.autoforged.star_sword_mod_1785589476.helper;

import cn.autoforged.star_sword_mod_1785589476.agent.AgentHooks;

/**
 * 供 native {@code invariants} TSV 与我方状态机读取的<b>只读事实</b>。
 *
 * <p>每个方法都返回 {@link String}，形如 {@code "24"} / {@code "rawState=true;..."}：native 侧的
 * {@code callstatic} 探针把字符串按 {@code string:<内容>} 编码，再与 TSV 里的 {@code expected}
 * 比较（PROTOCOL §4.9）。方法体<b>只读</b>：不写字段、不触发重放、不安装任何东西；内部
 * {@code try/catch Throwable} 全部包住，失败返回字面量 {@code "na"}，绝不抛异常、绝不改状态。
 *
 * <p><b>类加载约束。</b>本类与 {@link AgentHooks} 必须能被 MC-BOOTSTRAP 层加载，因此这里只引用
 * 同包 helper 与 agent 桥接类，不出现任何 {@code net.minecraft*} / Forge 类型。{@link RawState}
 * 自身在类初始化时才会解析原版字段；如果那一刻原版类还不可用，异常会被本类捕获并返回
 * {@code "na"}，不会把失败抛给调用方。
 *
 * <p><b>检测边界</b>：这里只做"我方通道是否还活着"的事实采集，不监控服务表条目、别人的
 * transformer、别人的线程或全局 JVMTI 表。我们没有 ITS，服务表不是我们的通道；监控它等同于
 * 替全局做警察。
 */
public final class InvariantFacts {

    private InvariantFacts() {
    }

    /** agent 声明的注入条数；还没上报时 AgentHooks 返回 {@code -1}（此方法原样转成字符串）。 */
    public static String declaredInjections() {
        try {
            return Integer.toString(AgentHooks.declaredInjectionCount());
        } catch (Throwable ignored) {
            return "na";
        }
    }

    /**
     * agent 真正应用成功的注入条数；还没上报时 AgentHooks 返回 {@code -1}（转成字符串）。
     *
     * <p>它和 {@link #declaredInjections()} 是<b>两个不同的信号</b>：declared 抓"规则表变了 / 整类被掏空"，
     * applied 抓"单类降级 / 注入失败"（某个类 retransform 失败后，该类整批规则不进 applied，而 declared
     * 不变）。语义与 {@link AgentHooks#appliedInjectionCount()} 同源，这里只做字符串转换。
     */
    public static String appliedInjections() {
        try {
            return Integer.toString(AgentHooks.appliedInjectionCount());
        } catch (Throwable ignored) {
            return "na";
        }
    }

    /** 注入的 {@code getHealth} 钩子调用总数；单调递增。 */
    public static String hookCalls() {
        try {
            return Long.toString(AgentHooks.hookCallCount());
        } catch (Throwable ignored) {
            return "na";
        }
    }

    /** 模组侧 server tick 心跳总数；单调递增。 */
    public static String serverTicks() {
        try {
            return Long.toString(AgentHooks.serverTickCount());
        } catch (Throwable ignored) {
            return "na";
        }
    }

    /**
     * 我方关键方法体指纹：{@link RawState#available()} + {@link AgentHooks#keyMethodBodyStamp()}。
     *
     * <p>选的都是无副作用、无原版参数的纯函数：正常运行时分别返回 {@code true} 与非空固定串；
     * 被"软空壳"整类掏空（方法体换成默认返回）后，前者变 {@code false}、后者变 {@code null}，
     * 指纹随之变化。任一步异常都返回 {@code "na"}（而不是拼出半截值），避免把加载失败误报成
     * 指纹漂移。
     *
     * <p>{@link RawState#available()} 本身依赖其类初始化时的反射字段解析；若它抛
     * {@link LinkageError}，整次采样记 {@code "na"}，由状态机决定"未知"而不是"被掏空"。
     */
    public static String keyMethodBody() {
        try {
            boolean rawStateAvailable = RawState.available();
            String agentHooksStamp = AgentHooks.keyMethodBodyStamp();
            return "rawState=" + rawStateAvailable + ";agentHooks=" + agentHooksStamp;
        } catch (Throwable ignored) {
            return "na";
        }
    }
}
