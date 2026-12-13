import cn.autoforged.star_sword_mod_1785589476.agent.ClassStructure;
import cn.autoforged.star_sword_mod_1785589476.agent.MetricsLog;
import cn.autoforged.star_sword_mod_1785589476.agent.S3Baseline;
import cn.autoforged.star_sword_mod_1785589476.agent.S3Quarantine;
import cn.autoforged.star_sword_mod_1785589476.agent.S3QuarantinePatch;
import cn.autoforged.star_sword_mod_1785589476.agent.S3QuarantinePolicy;
import cn.autoforged.star_sword_mod_1785589476.agent.S3QuarantinePolicy.Action;
import cn.autoforged.star_sword_mod_1785589476.agent.S3QuarantinePolicy.CandidateView;
import cn.autoforged.star_sword_mod_1785589476.agent.S3QuarantinePolicy.Trigger;
import cn.autoforged.star_sword_mod_1785589476.agent.TransformerInventory;

import java.io.InputStream;
import java.lang.instrument.ClassFileTransformer;
import java.lang.reflect.Method;
import java.net.URL;
import java.security.CodeSource;
import java.security.ProtectionDomain;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * S3′ 隔离规则/补丁的离线测试（纯 JDK，无 Instrumentation 实例）。
 *
 * <p>覆盖：四档解析、触发真值表、UNKNOWN/modifiable 门、dryrun 零补丁、限次、
 * 窗口、抖动/退避、panic、无基线不执行、ClassStructure 校验失败即放弃、
 * transform 补丁的语义（定义到隔离 loader 后真的 return null）、指标名。
 */
public final class S3QuarantineTest {

    private static int checks;
    private static int failures;

    public static void main(String[] args) throws Exception {
        modeParsing();
        escalateParsing();
        triggerTruthTable();
        candidateGates();
        dryrunNeverPatches();
        rateLimit();
        flappingBackoff();
        windowAndRestore();
        panic();
        patchSemantics();
        baselineGate();
        metricsNames();
        configParsing();

        System.out.println("--- " + checks + " checks, " + failures + " failure(s) ---");
        if (failures > 0) {
            System.out.println("S3 QUARANTINE TEST FAILED");
            System.exit(1);
        }
        System.out.println("S3 QUARANTINE TEST OK");
    }

    // ------------------------------------------------------------------ tests

    private static void modeParsing() {
        check("mode null=dryrun", S3QuarantinePolicy.parseMode(null)
                == S3QuarantinePolicy.Mode.DRYRUN);
        check("mode blank=dryrun", S3QuarantinePolicy.parseMode("  ")
                == S3QuarantinePolicy.Mode.DRYRUN);
        check("mode off", S3QuarantinePolicy.parseMode("off")
                == S3QuarantinePolicy.Mode.OFF);
        check("mode dryrun", S3QuarantinePolicy.parseMode("dryrun")
                == S3QuarantinePolicy.Mode.DRYRUN);
        check("mode audit", S3QuarantinePolicy.parseMode("audit")
                == S3QuarantinePolicy.Mode.AUDIT);
        check("mode enforce", S3QuarantinePolicy.parseMode("enforce")
                == S3QuarantinePolicy.Mode.ENFORCE);
        check("mode typo=dryrun (never enforce by accident)",
                S3QuarantinePolicy.parseMode("enforc")
                        == S3QuarantinePolicy.Mode.DRYRUN);
    }

    private static void escalateParsing() {
        check("escalate default off", S3QuarantinePolicy.parseEscalate(null)
                == S3QuarantinePolicy.Escalate.OFF);
        check("escalate alert", S3QuarantinePolicy.parseEscalate("alert")
                == S3QuarantinePolicy.Escalate.ALERT);
        check("escalate command", S3QuarantinePolicy.parseEscalate("command")
                == S3QuarantinePolicy.Escalate.COMMAND);
        check("escalate unknown=off", S3QuarantinePolicy.parseEscalate("stop")
                == S3QuarantinePolicy.Escalate.OFF);
    }

    private static void triggerTruthTable() {
        check("trigger none", Trigger.of(false, false) == Trigger.NONE);
        check("trigger l0", Trigger.of(true, false) == Trigger.L0_REPLACED);
        check("trigger tamper", Trigger.of(false, true) == Trigger.TAMPER);
        check("trigger both", Trigger.of(true, true) == Trigger.BOTH);
        check("trigger active none=false", !Trigger.NONE.active());
        check("trigger active both=true", Trigger.BOTH.active());
    }

    private static void candidateGates() {
        S3QuarantinePolicy policy = new S3QuarantinePolicy(
                S3QuarantinePolicy.Config.defaults()
                        .withMode(S3QuarantinePolicy.Mode.ENFORCE));
        CandidateView unknown = new CandidateView("s#a", "a", "s",
                TransformerInventory.Kind.UNKNOWN, true);
        Set<String> none = new LinkedHashSet<>();

        check("no trigger -> skip", policy.assess(unknown, Trigger.NONE, false, false,
                none, 1000L).action() == Action.SKIP);
        check("platform never touched", policy.assess(new CandidateView("s#p", "p", "s",
                        TransformerInventory.Kind.PLATFORM, true),
                Trigger.TAMPER, false, false, none, 1000L).action() == Action.SKIP);
        check("self never touched", policy.assess(new CandidateView("s#self", "self", "s",
                        TransformerInventory.Kind.SELF, true),
                Trigger.TAMPER, false, false, none, 1000L).action() == Action.SKIP);
        check("trusted never touched", policy.assess(new CandidateView("s#t", "t", "s",
                        TransformerInventory.Kind.TRUSTED, true),
                Trigger.TAMPER, false, false, none, 1000L).action() == Action.SKIP);
        check("unknown but not modifiable -> skip", policy.assess(new CandidateView("s#u", "u", "s",
                        TransformerInventory.Kind.UNKNOWN, false),
                Trigger.TAMPER, false, false, none, 1000L).reason().equals("not-modifiable"));
        check("unavailable -> skip", policy.assess(unknown, Trigger.TAMPER, true, false,
                none, 1000L).reason().equals("s3-unavailable"));
        check("in-window -> skip", policy.assess(unknown, Trigger.TAMPER, false, false,
                Set.of("s#a"), 1000L).reason().equals("in-window"));
        check("enforce unknown -> isolate", policy.assess(unknown, Trigger.TAMPER, false, false,
                none, 1000L).action() == Action.ISOLATE);
    }

    private static void dryrunNeverPatches() {
        S3QuarantinePolicy dry = new S3QuarantinePolicy(
                S3QuarantinePolicy.Config.defaults());
        CandidateView unknown = new CandidateView("s#a", "a", "s",
                TransformerInventory.Kind.UNKNOWN, true);
        S3QuarantinePolicy.Assessment assessment = dry.assess(unknown, Trigger.L0_REPLACED,
                false, false, Set.of(), 1000L);
        check("dryrun plans only", assessment.action() == Action.PLAN);
        check("dryrun never patches", !assessment.shouldPatch());
        check("dryrun reason", assessment.reason().equals("dryrun"));
    }

    private static void rateLimit() {
        S3QuarantinePolicy policy = new S3QuarantinePolicy(
                S3QuarantinePolicy.Config.defaults()
                        .withMode(S3QuarantinePolicy.Mode.ENFORCE));
        CandidateView unknown = new CandidateView("s#a", "a", "s",
                TransformerInventory.Kind.UNKNOWN, true);
        long now = 1_000L;
        check("rate 0 -> isolate", policy.assess(unknown, Trigger.TAMPER, false, false,
                Set.of(), now).action() == Action.ISOLATE);
        policy.noteIsolated("s", now);
        check("rate 1 -> isolate", policy.assess(unknown, Trigger.TAMPER, false, false,
                Set.of(), now + 10).action() == Action.ISOLATE);
        policy.noteIsolated("s", now + 10);
        S3QuarantinePolicy.Assessment third = policy.assess(unknown, Trigger.TAMPER, false, false,
                Set.of(), now + 20);
        check("rate 2 -> skip", third.action() == Action.SKIP);
        check("rate reason", third.reason().startsWith("rate-limited"));
        check("rate count is 2", policy.isolationsLastHour("s", now + 20) == 2);
        // 1h+ later the rolling window clears, but only when the pruning call happens.
        check("rate window rolls over", policy.assess(unknown, Trigger.TAMPER, false, false,
                Set.of(), now + 3_700_000L).action() == Action.ISOLATE);
        check("config window default 60", S3QuarantinePolicy.Config.defaults()
                .windowMillis() == 60_000L);
    }

    private static void flappingBackoff() {
        S3QuarantinePolicy policy = new S3QuarantinePolicy(
                S3QuarantinePolicy.Config.defaults()
                        .withMode(S3QuarantinePolicy.Mode.ENFORCE)
                        .withMaxPerSourcePerHour(10)
                        .withFlapping(3, 600_000L, new long[]{60, 300, 900}));
        CandidateView unknown = new CandidateView("s#a", "a", "s",
                TransformerInventory.Kind.UNKNOWN, true);
        long now = 5_000L;
        S3QuarantinePolicy.Flap first = policy.noteIsolated("s", now);
        check("flap 1 not flapping", !first.flapping());
        S3QuarantinePolicy.Flap second = policy.noteIsolated("s", now + 1_000);
        check("flap 2 not flapping", !second.flapping());
        S3QuarantinePolicy.Flap third = policy.noteIsolated("s", now + 2_000);
        check("flap 3 flapping", third.flapping());
        check("flap backoff 60s", third.backoffSeconds() == 60L);
        check("flap level 1", third.level() == 1);
        check("during backoff -> skip", policy.assess(unknown, Trigger.TAMPER, false, false,
                Set.of(), now + 3_000).reason().startsWith("backoff:"));
        check("backoff remaining seconds", policy.backoffRemainingSeconds("s", now + 3_000) > 0);
        // second flap cycle -> 300s
        S3QuarantinePolicy.Flap secondCycle = null;
        for (int i = 0; i < 3; i++) {
            secondCycle = policy.noteIsolated("s", now + 100_000 + i * 1_000L);
        }
        check("second flap uses 300s", secondCycle != null
                && secondCycle.backoffSeconds() == 300L);
        check("second flap level 2", secondCycle != null && secondCycle.level() == 2);
        // third cycle -> 900s
        S3QuarantinePolicy.Flap thirdCycle = null;
        for (int i = 0; i < 3; i++) {
            thirdCycle = policy.noteIsolated("s", now + 400_000 + i * 1_000L);
        }
        check("third flap uses 900s", thirdCycle != null
                && thirdCycle.backoffSeconds() == 900L);
        check("backoff capped at 3 levels", thirdCycle != null && thirdCycle.level() == 3);
        // failure also backs off (no repeated retry loop)
        S3QuarantinePolicy failure = new S3QuarantinePolicy(
                S3QuarantinePolicy.Config.defaults()
                        .withMode(S3QuarantinePolicy.Mode.ENFORCE));
        long backoff = failure.noteFailure("s", 1_000L);
        check("restore failure backs off 60s", backoff == 60L);
        check("restore failure blocks isolation", failure.assess(unknown, Trigger.TAMPER,
                false, false, Set.of(), 2_000L).reason().startsWith("backoff:"));
    }

    private static void windowAndRestore() {
        S3QuarantinePolicy policy = new S3QuarantinePolicy(
                S3QuarantinePolicy.Config.defaults().withWindowSeconds(60));
        S3QuarantinePolicy.Window window = new S3QuarantinePolicy.Window(
                "s#a", "s", 1_000L);
        check("window not expired at 59s", !policy.windowExpired(window, 60_000L));
        check("window expired at 60s", policy.windowExpired(window, 61_000L));
        check("window expired at 61s", policy.shouldRestore(window, 61_000L, false));
        check("attack stopped restores early", policy.shouldRestore(window, 5_000L, true));
        check("attack continuing keeps window", !policy.shouldRestore(window, 5_000L, false));
        check("config window override", new S3QuarantinePolicy.Config(
                S3QuarantinePolicy.Mode.ENFORCE, S3QuarantinePolicy.Escalate.OFF,
                30, 2, 3, 600_000L, new long[]{60}).windowMillis() == 30_000L);
    }

    private static void panic() {
        S3QuarantinePolicy off = new S3QuarantinePolicy(
                S3QuarantinePolicy.Config.defaults().withMode(S3QuarantinePolicy.Mode.OFF));
        CandidateView unknown = new CandidateView("s#a", "a", "s",
                TransformerInventory.Kind.UNKNOWN, true);
        check("off mode skips", off.assess(unknown, Trigger.TAMPER, false, false,
                Set.of(), 1_000L).reason().equals("s3-off"));
        check("off panic flag skips", off.assess(unknown, Trigger.TAMPER, false, true,
                Set.of(), 1_000L).action() == Action.SKIP);
        String previous = System.getProperty("star_sword.s3");
        try {
            System.setProperty("star_sword.s3", "off");
            check("panicFromProperty true for off", S3QuarantinePolicy.panicFromProperty());
            System.setProperty("star_sword.s3", "enforce");
            check("panicFromProperty false for enforce",
                    !S3QuarantinePolicy.panicFromProperty());
        } finally {
            if (previous == null) {
                System.clearProperty("star_sword.s3");
            } else {
                System.setProperty("star_sword.s3", previous);
            }
        }
    }

    private static void patchSemantics() throws Exception {
        byte[] original = classBytes(FixtureTransformer.class);
        check("fixture is a transformer", ClassFileTransformer.class
                .isAssignableFrom(FixtureTransformer.class));
        check("baseline has legacy transform descriptor",
                S3QuarantinePatch.transformDescriptors(original)
                        .contains(S3QuarantinePatch.DESC_LEGACY));
        S3QuarantinePatch.Result patched =
                S3QuarantinePatch.patchTransformReturnNull(original);
        check("patch ok", patched.ok());
        check("patch keeps structure", ClassStructure.sameStructure(original, patched.patched()));
        check("patch only legacy descriptor", patched.descriptors().size() == 1
                && patched.descriptors().get(0).equals(S3QuarantinePatch.DESC_LEGACY));
        byte[] before = S3QuarantinePatch.methodCode(original, "transform",
                S3QuarantinePatch.DESC_LEGACY);
        byte[] after = S3QuarantinePatch.methodCode(patched.patched(), "transform",
                S3QuarantinePatch.DESC_LEGACY);
        check("code changed", before != null && after != null
                && !java.util.Arrays.equals(before, after));
        check("patched code is aconst_null+areturn", after != null && after.length == 2
                && (after[0] & 0xff) == 0x01 && (after[1] & 0xff) == 0xb0);

        Class<?> defined = new ByteLoader().define(patched.patched());
        Object instance = defined.getDeclaredConstructor().newInstance();
        Method transform = defined.getMethod("transform", ClassLoader.class, String.class,
                Class.class, ProtectionDomain.class, byte[].class);
        Object result = transform.invoke(instance, null, "x/Y", null, null, new byte[0]);
        check("patched transform returns null", result == null);

        check("class without transform rejected", !S3QuarantinePatch
                .patchTransformReturnNull(classBytes(NoTransform.class)).ok());
        check("no-transform reason", S3QuarantinePatch
                .patchTransformReturnNull(classBytes(NoTransform.class))
                .reason().equals("no-transform-method"));
        check("garbage rejected", !S3QuarantinePatch.patchTransformReturnNull(
                new byte[]{1, 2, 3}).ok());
        check("null rejected", !S3QuarantinePatch.patchTransformReturnNull(null).ok());
        check("methodCode null for missing method", S3QuarantinePatch.methodCode(original,
                "nope", "()V") == null);
    }

    private static void baselineGate() throws Exception {
        // build/tools-test is a directory CodeSource with no applydump configured: the rule is
        // "no baseline -> no patch", never "guess from disk".
        CodeSource source = S3QuarantineTest.class.getProtectionDomain().getCodeSource();
        S3Baseline.Result result = S3Baseline.acquire(FixtureTransformer.class.getName(), source);
        check("no applydump -> no baseline", !result.ok());
        check("no applydump reason", result.reason().equals("applydump-not-configured"));
        S3Baseline.Result nullSource = S3Baseline.acquire(
                FixtureTransformer.class.getName(), null);
        check("null CodeSource -> no baseline", !nullSource.ok());
        check("null CodeSource reason", nullSource.reason().equals("no-class-bytes"));
        check("appliedConfigured false without native", !S3Baseline.appliedConfigured());
    }

    private static void metricsNames() {
        String[] names = MetricsLog.names();
        Set<String> set = new java.util.LinkedHashSet<>(java.util.Arrays.asList(names));
        check("metric s3.isolation", set.contains("s3.isolation"));
        check("metric s3.restore", set.contains("s3.restore"));
        check("metric s3.flapping", set.contains("s3.flapping"));
        check("metric s3.effective", set.contains("s3.effective"));
        check("metric l2 kept", set.contains("l2.rollback"));
    }

    private static void configParsing() {
        S3QuarantinePolicy.Config defaults = S3Quarantine.parseConfig(Map.of());
        check("default mode dryrun", defaults.mode() == S3QuarantinePolicy.Mode.DRYRUN);
        check("default window 60", defaults.windowSeconds() == 60);
        check("default maxperhour 2", defaults.maxPerSourcePerHour() == 2);
        check("default escalate off", defaults.escalate() == S3QuarantinePolicy.Escalate.OFF);
        check("default backoff 60/300/900", defaults.backoffSeconds().length == 3
                && defaults.backoffSeconds()[0] == 60
                && defaults.backoffSeconds()[2] == 900);
        S3QuarantinePolicy.Config custom = S3Quarantine.parseConfig(Map.of(
                "s3", "enforce", "s3.window", "30", "s3.maxperhour", "5",
                "s3.escalate", "alert", "s3.backoff", "10,20,30"));
        check("custom mode", custom.mode() == S3QuarantinePolicy.Mode.ENFORCE);
        check("custom window", custom.windowSeconds() == 30);
        check("custom max", custom.maxPerSourcePerHour() == 5);
        check("custom escalate", custom.escalate() == S3QuarantinePolicy.Escalate.ALERT);
        check("custom backoff", custom.backoffSeconds()[2] == 30L);
        check("escalate command parsed", S3Quarantine.parseEscalateCommand(
                Map.of("s3.escalate.command", "ops.bat {source}")).contains("{source}"));
    }

    // ---------------------------------------------------------------- fixture

    /** 一个最小的 ClassFileTransformer 实现（补丁目标）。 */
    public static class FixtureTransformer implements ClassFileTransformer {
        @Override
        public byte[] transform(ClassLoader loader, String className, Class<?> beingRedefined,
                                ProtectionDomain protectionDomain, byte[] classfileBuffer) {
            return classfileBuffer;
        }
    }

    public static class NoTransform {
        public int value() {
            return 1;
        }
    }

    private static final class ByteLoader extends ClassLoader {
        Class<?> define(byte[] bytes) {
            return defineClass("S3QuarantineTest$FixtureTransformer", bytes, 0, bytes.length);
        }
    }

    private static byte[] classBytes(Class<?> type) throws Exception {
        String resource = type.getSimpleName() + ".class";
        if (type.getEnclosingClass() != null) {
            resource = type.getEnclosingClass().getSimpleName()
                    + "$" + type.getSimpleName() + ".class";
        }
        try (InputStream in = type.getResourceAsStream(resource)) {
            if (in == null) {
                throw new IllegalStateException("no class resource for " + type.getName());
            }
            return in.readAllBytes();
        }
    }

    private static void check(String name, boolean okay) {
        checks++;
        if (!okay) {
            failures++;
            System.out.println("FAIL: " + name);
        }
    }
}
