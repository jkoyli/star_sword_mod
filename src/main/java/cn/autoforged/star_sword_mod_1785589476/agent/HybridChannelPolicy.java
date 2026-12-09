package cn.autoforged.star_sword_mod_1785589476.agent;

import java.util.Locale;

/**
 * "native + java 钩子"混合通道的<b>纯决策逻辑</b>（纯 JDK，不依赖 Minecraft/Forge/日志实现）。
 *
 * <h2>背景</h2>
 * <p>native 通道（JVMTI 原生 agent）负责<b>反腐蚀</b>（早期改字节码、防止对抗实现摘事件/改判定），
 * 而本模组的<b>功能层</b>（断根、清场、血量过滤、攻击取消…）依赖 java agent 注入的
 * {@code AgentHooks} 钩子。两者不是替代关系，而是<b>叠加</b>关系：
 * native 先就绪之后，仍必须追加 java helper 来安装 Java 钩子。
 *
 * <p>从前 {@code PocAgentBootstrap.install()} 在 native 成功后直接 {@code return}，导致 Java 钩子
 * 从未安装、{@code AgentStatus} 又把通道固定成 {@code NATIVE_ACTIVE}（"Java 钩子计数不适用"），
 * 功能性防御静默失效。本类把这套"要不要追加 Java 钩子 / 状态要不要按 Java 钩子对账"的判断拆成
 * 无副作用纯函数，便于离线自测（见 {@link HybridChannelSelfTest}）。
 */
public final class HybridChannelPolicy {

    /**
     * 系统属性：native 成功后是否<b>追加</b> java 钩子通道（默认 {@code 1} 开）。
     *
     * <p>显式 {@code 0}/{@code false}/{@code no}/{@code off} 恢复旧行为（native-only，仅反腐蚀）。
     */
    public static final String PROP_HOOKS = "star_sword.poc.hooks";

    /** 混合通道下 Java 钩子附加成功的标准日志文案。 */
    public static final String HOOKS_ATTACHED_MESSAGE =
            "java 钩子通道已附加（hybrid：native 反腐蚀 + java 功能注入）";

    /** 混合通道下 Java 钩子附加失败的标准日志文案（native 通道仍在）。 */
    public static final String HOOKS_FAILED_MESSAGE =
            "java 钩子通道附加失败（功能降级，native 通道仍在）";

    /** 显式关闭追加 Java 钩子时的日志前缀（后面拼属性原始值）。 */
    public static final String HOOKS_DISABLED_MESSAGE_PREFIX =
            "Java 钩子通道未启用（native 仅反腐蚀）";

    private HybridChannelPolicy() {
    }

    /**
     * 解析 {@value #PROP_HOOKS}: 默认开启；只有明确的假值才关闭。
     *
     * @param raw 属性原始值（{@code null}/空白 = 默认开启）
     * @return {@code true} = 允许在 native 成功后追加 Java 钩子
     */
    public static boolean hooksEnabled(String raw) {
        if (raw == null) {
            return true;
        }
        String value = raw.trim().toLowerCase(Locale.ROOT);
        if (value.isEmpty()) {
            return true;
        }
        return !("0".equals(value) || "false".equals(value) || "no".equals(value) || "off".equals(value));
    }

    /**
     * native 通道就绪后是否应该追加 Java 钩子。
     *
     * @param nativeInstalled native 通道是否成功就绪
     * @param hooksProperty   {@value #PROP_HOOKS} 原始值
     */
    public static boolean shouldAppendHooks(boolean nativeInstalled, String hooksProperty) {
        return nativeInstalled && hooksEnabled(hooksProperty);
    }

    /**
     * 当前是否属于"native 单独工作"（仅反腐蚀、没有 Java 钩子）。
     *
     * <p>此时 Java 侧的钩子计数/停滞判定/覆盖对账都<b>不适用</b>，状态必须固定为
     * {@code NATIVE_ACTIVE}，不能把正常工作报成"未附加/降级"。
     */
    public static boolean nativeOnly(boolean channelIsNative, boolean hooksActive) {
        return channelIsNative && !hooksActive;
    }

    /**
     * Java 钩子相关对账（钩子覆盖率 / 停滞判定 / 方法层心跳）在当前通道下是否应该继续。
     *
     * <p>native-only 时跳过；native + Java 钩子（hybrid）或纯 java 通道时继续——这正是修复点：
     * 不能因为 {@code channel == NATIVE} 就一律跳过钩子对账。
     */
    public static boolean reconcilesJavaHooks(boolean channelIsNative, boolean hooksActive) {
        return !channelIsNative || hooksActive;
    }
}
