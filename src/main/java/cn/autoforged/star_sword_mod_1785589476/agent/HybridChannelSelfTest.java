package cn.autoforged.star_sword_mod_1785589476.agent;

/**
 * 混合通道（native + java 钩子）决策逻辑的<b>离线自测</b>（纯 JDK，不启动游戏、不需要 MC/Forge）。
 *
 * <p>覆盖：{@code -Dstar_sword.poc.hooks} 开关解析、native 成功后是否追加 Java 钩子的判定、
 * native-only 与 hybrid 的状态语义（{@code NATIVE_ACTIVE} 固定 vs 继续按 Java 钩子对账）、
 * 以及三条标准日志文案（附加成功 / 附加失败 / 关闭）。
 *
 * <p>运行：
 * <pre>
 *   javac -encoding UTF-8 -d build/tools-test ^
 *     src/main/java/cn/autoforged/star_sword_mod_1785589476/agent/HybridChannelPolicy.java ^
 *     src/main/java/cn/autoforged/star_sword_mod_1785589476/agent/HybridChannelSelfTest.java
 *   java -cp build/tools-test cn.autoforged.star_sword_mod_1785589476.agent.HybridChannelSelfTest
 * </pre>
 */
public final class HybridChannelSelfTest {

    private static int checks;
    private static int failures;

    private HybridChannelSelfTest() {
    }

    public static void main(String[] args) {
        testHooksProperty();
        testAppendDecision();
        testNativeOnlySemantics();
        testReconcileSemantics();
        testMessages();
        testHybridSequence();

        System.out.println("--- " + checks + " checks, " + failures + " failure(s) ---");
        if (failures == 0) {
            System.out.println("HYBRID CHANNEL SELFTEST OK");
        } else {
            System.out.println("HYBRID CHANNEL SELFTEST FAILED");
            System.exit(1);
        }
    }

    // ------------------------------------------------------------------

    private static void testHooksProperty() {
        // 默认开启：未设置 / 空值
        check("hooks 属性未设置时默认开启", HybridChannelPolicy.hooksEnabled(null));
        check("hooks 属性空串时默认开启", HybridChannelPolicy.hooksEnabled(""));
        check("hooks 属性空白时默认开启", HybridChannelPolicy.hooksEnabled("   "));
        // 明确开启
        for (String open : new String[]{"1", "true", "TRUE", "yes", "on", " true "}) {
            check("hooks 属性 '" + open + "' 视为开启", HybridChannelPolicy.hooksEnabled(open));
        }
        // 明确关闭
        for (String off : new String[]{"0", "false", "FALSE", "no", "off", " off "}) {
            check("hooks 属性 '" + off + "' 视为关闭", !HybridChannelPolicy.hooksEnabled(off));
        }
        // 只有明确的假值才关闭；其它未知值保持默认开启（不能因拼写错误静默关掉功能层）
        check("hooks 属性未知值保持默认开启", HybridChannelPolicy.hooksEnabled("maybe"));
    }

    private static void testAppendDecision() {
        check("native 就绪 + 默认属性 -> 追加 java 钩子",
                HybridChannelPolicy.shouldAppendHooks(true, null));
        check("native 就绪 + 属性=1 -> 追加 java 钩子",
                HybridChannelPolicy.shouldAppendHooks(true, "1"));
        check("native 就绪 + 属性=0 -> 不追加（旧 native-only 行为）",
                !HybridChannelPolicy.shouldAppendHooks(true, "0"));
        check("native 未就绪 + 默认属性 -> 不追加（走原有 java fallback）",
                !HybridChannelPolicy.shouldAppendHooks(false, null));
        check("native 未就绪 + 属性=0 -> 不追加",
                !HybridChannelPolicy.shouldAppendHooks(false, "0"));
    }

    private static void testNativeOnlySemantics() {
        check("native + 无 Java 钩子 -> native-only（固定 NATIVE_ACTIVE 语义）",
                HybridChannelPolicy.nativeOnly(true, false));
        check("native + Java 钩子 -> 不是 native-only（按 Java 钩子对账）",
                !HybridChannelPolicy.nativeOnly(true, true));
        check("纯 java 通道 -> 不是 native-only", !HybridChannelPolicy.nativeOnly(false, false));
        check("纯 java 通道 + 钩子 -> 不是 native-only", !HybridChannelPolicy.nativeOnly(false, true));
    }

    private static void testReconcileSemantics() {
        check("native-only 跳过 Java 钩子对账", !HybridChannelPolicy.reconcilesJavaHooks(true, false));
        check("hybrid 继续 Java 钩子对账", HybridChannelPolicy.reconcilesJavaHooks(true, true));
        check("纯 java 未附加仍按 Java 语义（由 agentAttached 决定，不由本开关跳过）",
                HybridChannelPolicy.reconcilesJavaHooks(false, false));
        check("纯 java + 钩子继续 Java 钩子对账", HybridChannelPolicy.reconcilesJavaHooks(false, true));
    }

    private static void testMessages() {
        check("附加成功文案含 hybrid 语义",
                HybridChannelPolicy.HOOKS_ATTACHED_MESSAGE.contains("hybrid")
                        && HybridChannelPolicy.HOOKS_ATTACHED_MESSAGE.contains("java 钩子通道已附加")
                        && HybridChannelPolicy.HOOKS_ATTACHED_MESSAGE.contains("native 反腐蚀"));
        check("附加失败文案说明功能降级且 native 仍在",
                HybridChannelPolicy.HOOKS_FAILED_MESSAGE.contains("java 钩子通道附加失败")
                        && HybridChannelPolicy.HOOKS_FAILED_MESSAGE.contains("功能降级")
                        && HybridChannelPolicy.HOOKS_FAILED_MESSAGE.contains("native 通道仍在"));
        check("关闭文案说明 native 仅反腐蚀",
                HybridChannelPolicy.HOOKS_DISABLED_MESSAGE_PREFIX.contains("native 仅反腐蚀"));
        check("属性名与文档一致", HybridChannelPolicy.PROP_HOOKS.equals("star_sword.poc.hooks"));
    }

    /**
     * 模拟真实安装序列（纯状态断言，不触碰 AgentStatus 的 MC 依赖）：
     * <pre>
     *   1. native 就绪、Java 钩子未装 -> nativeOnly=true（状态=NATIVE_ACTIVE）
     *   2. reportHooks(true)          -> nativeOnly=false 且 reconciles=true（状态按 Java 钩子对账）
     *   3. 若报告钩子附加失败          -> nativeOnly 仍=true（保持仅反腐蚀，不误报未附加）
     * </pre>
     */
    private static void testHybridSequence() {
        boolean channelIsNative = true;

        boolean hooksActive = false;
        check("序列1：native 刚就绪 -> NATIVE_ACTIVE 语义",
                HybridChannelPolicy.nativeOnly(channelIsNative, hooksActive)
                        && !HybridChannelPolicy.reconcilesJavaHooks(channelIsNative, hooksActive));

        hooksActive = true; // reportHooks(true)
        check("序列2：追加 java 钩子成功 -> 混合通道，继续按 Java 钩子对账",
                !HybridChannelPolicy.nativeOnly(channelIsNative, hooksActive)
                        && HybridChannelPolicy.reconcilesJavaHooks(channelIsNative, hooksActive));

        hooksActive = false; // reportHooks(false)：追加失败
        check("序列3：追加失败 -> 退回 native-only（仅反腐蚀），不误报未附加/降级",
                HybridChannelPolicy.nativeOnly(channelIsNative, hooksActive)
                        && !HybridChannelPolicy.reconcilesJavaHooks(channelIsNative, hooksActive));
    }

    // ------------------------------------------------------------------

    private static void check(String name, boolean ok) {
        checks++;
        if (!ok) {
            failures++;
        }
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + name);
    }
}
