package cn.autoforged.star_sword_mod_1785589476.guard;

import cn.autoforged.star_sword_mod_1785589476.helper.selfexempt.SelfExempt;
import cn.autoforged.star_sword_mod_1785589476.policy.PolicyGates;
import cn.autoforged.star_sword_mod_1785589476.helper.ModLog;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * <b>P4-F1 JVMTI 全锁判定层</b>（47 槽语义）。
 *
 * <p>本类保留纯 Java 判定语义（离线测试可复刻 47 槽行为，而不会在测试 JVM 里破坏
 * {@code jvmtiEnv}）。真实 native 锁由 {@code native/starsword_jvmti/src/ss_guardhooks.c}
 * 安装（47 槽函数表替换），native 状态由 {@code NativeGuardStatus} 读取；
 * {@link #describe()} 在 native 已安装时显示 native 的真实计数与 {@code native=installed}，
 * 否则显示 {@code native=not-installed}。
 *
 * <p>豁免只有 E1–E7：本模组/agent/DLL/线程/平台/未知 fail-open。未豁免调用按
 * {@code jvmtilock.mode=report|silent|error} 记录/拒绝；report 只记录。第三档白名单不参与本判定。
 */
public final class JvmtiLock {

    /** 会改变“类→字节”语义或回调/能力语义的 47 个槽（顺序固定）。 */
    public static final List<String> SENSITIVE_SLOTS = List.of(
            "SetEventNotificationMode", "SetEventCallbacks", "AddCapabilities",
            "RelinquishCapabilities", "GetPotentialCapabilities",
            "RetransformClasses", "RedefineClasses", "GetBytecodes", "GetConstantPool",
            "GetClassSignature", "GetClassMethods", "GetClassFields",
            "GetImplementedInterfaces", "GetClassLoaderClasses", "GetLoadedClasses",
            "IsModifiableClass", "GetClassVersionNumbers", "GetSourceDebugExtension",
            "GetClassStatus", "GetClassModifiers", "IsInterface", "IsArrayClass",
            "GetMethodName", "GetMethodDeclaringClass", "GetMethodModifiers",
            "GetLineNumberTable", "GetLocalVariableTable", "GetMaxLocals",
            "GetArgumentsSize", "IsMethodNative", "IsMethodSynthetic",
            "GetFieldName", "GetFieldDeclaringClass", "GetFieldModifiers",
            "IsFieldSynthetic", "SetNativeMethodPrefix", "SetNativeMethodPrefixes",
            "GenerateEvents", "SetExtensionEventCallback", "GetExtensionEvents",
            "GetExtensionFunctions", "SetJNIFunctionTable", "GetJNIFunctionTable",
            "AddToBootstrapClassLoaderSearch", "AddToSystemClassLoaderSearch",
            "GetAllStackTraces", "GetThreadListStackTraces");

    /** 判定结果。 */
    public enum Action {
        ALLOW,
        RECORD,
        DENY
    }

    public record Decision(Action action, String slot, String caller, String reason) {
        public boolean denied() {
            return action == Action.DENY;
        }
    }

    private static final Map<String, Long> DENIED = new LinkedHashMap<>();
    private static final Map<String, Long> RECORDED = new LinkedHashMap<>();
    private static long calls;
    private static long denied;
    private static long recorded;

    private JvmtiLock() {
    }

    /**
     * 判定一次槽调用。
     *
     * @param slot         槽名（必须在 {@link #SENSITIVE_SLOTS} 内，否则 fail-open）
     * @param callerClass  调用方类名（可从 StackWalker 取）
     * @param mode         当前策略值
     */
    public static Decision check(String slot, String callerClass, String mode) {
        calls++;
        if (slot == null || !SENSITIVE_SLOTS.contains(slot)) {
            return new Decision(Action.ALLOW, String.valueOf(slot), String.valueOf(callerClass),
                    "non-sensitive");
        }
        if (isExempt(callerClass)) {
            return new Decision(Action.ALLOW, slot, String.valueOf(callerClass), "self-exempt");
        }
        String normalized = mode == null ? "report" : mode.trim().toLowerCase(Locale.ROOT);
        if ("off".equals(normalized)) {
            return new Decision(Action.ALLOW, slot, String.valueOf(callerClass), "mode-off");
        }
        if ("report".equals(normalized)) {
            recorded++;
            RECORDED.merge(slot, 1L, Long::sum);
            log("jvmtilock.deny slot=" + slot + " caller=" + callerClass
                    + " action=report target=" + slot);
            return new Decision(Action.RECORD, slot, String.valueOf(callerClass), "report");
        }
        denied++;
        DENIED.merge(slot, 1L, Long::sum);
        if (!"silent".equals(normalized)) {
            log("jvmtilock.deny slot=" + slot + " caller=" + callerClass
                    + " action=error target=" + slot);
        }
        return new Decision(Action.DENY, slot, String.valueOf(callerClass), "mode=" + normalized);
    }

    /** 当前策略值的便捷入口。 */
    public static Decision check(String slot, String callerClass) {
        return check(slot, callerClass, PolicyGates.value("jvmtilock.mode"));
    }

    /** E1–E7：调用方是否豁免。 */
    public static boolean isExempt(String callerClass) {
        if (callerClass == null || callerClass.isBlank()) {
            return false; // 空调用方不是“自己人”（echoes 的 bug 不许学）
        }
        if (SelfExempt.isSelfClass(callerClass)) {
            return true;
        }
        if (SelfExempt.isPlatformClass(callerClass)) {
            return true;
        }
        // 平台/agent 的常见入口类：只认精确前缀，不按“像不像”放行。
        return callerClass.startsWith("java.lang.instrument.")
                || callerClass.startsWith("jdk.internal.instrumentation.")
                || callerClass.equals("com.sun.tools.attach.VirtualMachine");
    }

    public static synchronized String describe() {
        boolean nativeInstalled = "installed".equals(
                NativeGuardStatus.value("jvmtilock", "native", "not-installed"));
        long shownCalls = nativeInstalled
                ? NativeGuardStatus.number("jvmtilock", "calls") : calls;
        long shownRecorded = nativeInstalled
                ? NativeGuardStatus.number("jvmtilock", "recorded") : recorded;
        long shownDenied = nativeInstalled
                ? NativeGuardStatus.number("jvmtilock", "denied") : denied;
        return "jvmtilock: slots=" + SENSITIVE_SLOTS.size() + " calls=" + shownCalls
                + " recorded=" + shownRecorded + " denied=" + shownDenied
                + " mode=" + PolicyGates.value("jvmtilock.mode")
                + " native=" + (nativeInstalled ? "installed" : "not-installed");
    }

    /** 47 槽清单（文档/自检用）。 */
    public static List<String> slots() {
        return new ArrayList<>(SENSITIVE_SLOTS);
    }

    public static synchronized void resetForTest() {
        DENIED.clear();
        RECORDED.clear();
        calls = 0;
        denied = 0;
        recorded = 0;
    }

    private static void log(String line) {
        try {
            ModLog.log(ModLog.AGENT, line);
        } catch (Throwable ignored) {
            // 离线测试没有日志后端
        }
    }
}
