import cn.autoforged.star_sword_mod_1785589476.guard.FieldWriteGuard;
import cn.autoforged.star_sword_mod_1785589476.guard.GuardDecision;
import cn.autoforged.star_sword_mod_1785589476.guard.MixinHandlerEraser;
import cn.autoforged.star_sword_mod_1785589476.guard.Plan;
import cn.autoforged.star_sword_mod_1785589476.guard.ServiceTableGuard;
import cn.autoforged.star_sword_mod_1785589476.helper.selfexempt.SelfExempt;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * P4 三个独立变换器的离线回归（无 MC/Forge 运行期）。
 *
 * <p>覆盖：
 * <ul>
 *   <li>P4-F2 ServiceTableGuard：分类（E1–E7/FML/Mixin/AT）、report/enforce、
 *       remove + re-add-own、contested 5s→15s→60s、fail-open、状态计数；</li>
 *   <li>P4-F4 MixinHandlerEraser：只删 handler$/mixin$、无未授权时返回原数组、
 *       report/enforce、验证模式、平台方法逐字节不变、EMPTY 模式；</li>
 *   <li>P4-F6a FieldWriteGuard：IEventBus/RemovalReason 字段写清单、可配置 owner 前缀、
 *       自写放行、只改写未授权 writer、BytecodeSink 拒绝时 fail-open。</li>
 * </ul>
 *
 * <p>运行：见父任务给出的 javac/java 命令（ASM 9.x 需在 classpath）。
 */
public final class P4TransformTest {

    private static int checks;
    private static int failures;
    private static Path root;
    private static Path modsDir;
    private static Path evilJar;

    public static void main(String[] args) throws Exception {
        root = Files.createDirectories(Path.of("build", "p4-transform-test", "tmp-p4"))
                .toAbsolutePath().normalize();
        modsDir = Files.createDirectories(root.resolve("mods"));
        evilJar = modsDir.resolve("evil.jar");
        Files.write(evilJar, "evil-bytes".getBytes(StandardCharsets.UTF_8));

        // 隔离真实 trust.jsonl，避免本机信任表影响分类。
        Path trust = root.resolve("trust-empty.jsonl");
        Files.writeString(trust, "", StandardCharsets.UTF_8);
        SelfExempt.resetForTest();
        SelfExempt.setTrustPath(trust);

        serviceTableClassification();
        serviceTableReportEnforce();
        serviceTableBackoff();
        serviceTableFailOpen();
        serviceTableReflectiveView();

        mixinEraserNoUnauthorized();
        mixinEraserEnforce();
        mixinEraserReport();
        mixinEraserVerify();
        mixinEraserEmpty();
        mixinEraserSelfExempt();

        fieldWriteReport();
        fieldWriteSelfAllowed();
        fieldWriteEnforce();
        fieldWriteSinkRejected();
        fieldWriteConfigurablePrefix();
        fieldWriteFailOpen();

        SelfExempt.resetForTest();
        System.out.println("--- " + checks + " checks, " + failures + " failure(s) ---");
        if (failures > 0) {
            System.out.println("P4 TRANSFORM TEST FAILED");
            System.exit(1);
        }
        System.out.println("P4 TRANSFORM TEST OK (" + checks + " checks)");
    }

    // =====================================================================
    // P4-F2
    // =====================================================================

    private static List<ServiceTableGuard.ServiceEntry> serviceFixture() throws Exception {
        Path platformJar = Path.of("C:/srv/libraries/cpw/mods/modlauncher-10.0.9.jar");
        Path mixinJar = touch(modsDir.resolve("mixin-extras.jar"));
        Path fmlJar = touch(modsDir.resolve("forge-extra.jar"));
        Path atJar = touch(modsDir.resolve("at-extra.jar"));
        Path markerJar = touch(modsDir.resolve("marker-mod.jar"));
        List<ServiceTableGuard.ServiceEntry> entries = new ArrayList<>();
        entries.add(new ServiceTableGuard.ServiceEntry(ServiceTableGuard.ITS,
                "cn.autoforged.star_sword_mod_1785589476.entry.EarlyEntryService",
                SelfExempt.selfJar(), "fml"));
        entries.add(new ServiceTableGuard.ServiceEntry(ServiceTableGuard.ITS,
                "cpw.mods.modlauncher.Launcher", platformJar));
        entries.add(new ServiceTableGuard.ServiceEntry(ServiceTableGuard.LPS,
                "org.spongepowered.asm.mixin.transformer.MixinLaunchPlugin", mixinJar));
        entries.add(new ServiceTableGuard.ServiceEntry(ServiceTableGuard.ITS,
                "net.minecraftforge.fml.loading.FMLLoader", fmlJar));
        entries.add(new ServiceTableGuard.ServiceEntry(ServiceTableGuard.ITS,
                "net.minecraftforge.accesstransformer.AccessTransformerService", atJar));
        entries.add(new ServiceTableGuard.ServiceEntry(ServiceTableGuard.ITS,
                "com.foo.MarkedProvider", markerJar, "mixin"));
        entries.add(new ServiceTableGuard.ServiceEntry(ServiceTableGuard.ITS,
                "com.evil.Provider", evilJar));
        entries.add(new ServiceTableGuard.ServiceEntry(ServiceTableGuard.ITS,
                "com.mystery.Provider", null));
        return entries;
    }

    private static void serviceTableClassification() throws Exception {
        List<ServiceTableGuard.ServiceEntry> entries = serviceFixture();
        ServiceTableGuard guard = new ServiceTableGuard(ServiceTableGuard.of(entries));
        Plan report = guard.scan(ServiceTableGuard.Mode.REPORT);

        check("F2 report entries count", report.entryCount() == entries.size());
        check("F2 report sees unauthorized", report.unauthorizedCount() == 1);
        check("F2 report keeps everything", report.removedCount() == 0);
        check("F2 report would remove one", report.wouldRemoveCount() == 1);
        check("F2 self = 1", report.selfCount() == 1);
        check("F2 platform = 1", report.platformCount() == 1);
        check("F2 protected FML/Mixin/AT = 4", report.protectedCount() == 4);
        check("F2 unknown = 1", report.unknownCount() == 1);

        GuardDecision evil = decisionFor(report, "com/evil/Provider");
        check("F2 evil classified unauthorized", evil != null
                && evil.classification() == ServiceTableGuard.Classification.UNAUTHORIZED);
        check("F2 evil carried E7", evil != null && evil.exemptCodes().contains("E7"));
        check("F2 evil reported wouldRemove", evil != null && evil.wouldRemove());

        GuardDecision fml = decisionFor(report, "net/minecraftforge/fml/loading/FMLLoader");
        check("F2 FML protected", fml != null
                && fml.classification() == ServiceTableGuard.Classification.PROTECTED_FML);
        GuardDecision mixin = decisionFor(report,
                "org/spongepowered/asm/mixin/transformer/MixinLaunchPlugin");
        check("F2 Mixin protected", mixin != null
                && mixin.classification() == ServiceTableGuard.Classification.PROTECTED_MIXIN);
        GuardDecision at = decisionFor(report,
                "net/minecraftforge/accesstransformer/AccessTransformerService");
        check("F2 AT protected", at != null
                && at.classification() == ServiceTableGuard.Classification.PROTECTED_AT);
        GuardDecision marked = decisionFor(report, "com/foo/MarkedProvider");
        check("F2 marker=FML/Mixin honored", marked != null
                && marked.classification() == ServiceTableGuard.Classification.PROTECTED_MIXIN);

        check("F2 status counts scans", guard.scans() == 1);
        check("F2 status line has mode", guard.statusLine().contains("mode=report"));
        check("F2 static status stable", ServiceTableGuard.status().contains("servicetable"));
    }

    private static void serviceTableReportEnforce() throws Exception {
        List<ServiceTableGuard.ServiceEntry> entries = serviceFixture();
        ServiceTableGuard guard = new ServiceTableGuard(ServiceTableGuard.of(entries));
        Plan enforced = guard.scan(ServiceTableGuard.Mode.ENFORCE);

        check("F2 enforce removes only evil", enforced.removedCount() == 1
                && enforced.entriesToRemove().get(0).providerClass().equals("com/evil/Provider"));
        check("F2 enforce keeps protected", enforced.protectedCount() == 4);
        check("F2 enforce keeps self", enforced.selfCount() == 1);
        check("F2 enforce re-adds own", enforced.reAddOwn()
                && enforced.ownEntriesToReAdd().size() == 1
                && enforced.ownEntriesToReAdd().get(0).providerClass()
                .startsWith("cn/autoforged/star_sword_mod_1785589476/"));
        check("F2 enforce summary", enforced.summary().contains("readdOwn=1")
                && enforced.summary().contains("remove=1"));
        check("F2 status counter remove", guard.removedTotal() == 1);
        check("F2 readd planned counter", guard.readdPlannedTotal() == 1);
    }

    private static void serviceTableBackoff() throws Exception {
        ServiceTableGuard.ServiceEntry self = new ServiceTableGuard.ServiceEntry(
                ServiceTableGuard.ITS,
                "cn.autoforged.star_sword_mod_1785589476.entry.EarlyEntryService",
                SelfExempt.selfJar());
        ServiceTableGuard.ServiceEntry evil = new ServiceTableGuard.ServiceEntry(
                ServiceTableGuard.ITS, "com/evil/Provider", evilJar);
        List<ServiceTableGuard.ServiceEntry> live = new ArrayList<>(List.of(self, evil));
        AtomicLong clock = new AtomicLong(1_000L);
        ServiceTableGuard guard = new ServiceTableGuard(() -> new ArrayList<>(live), clock::get);

        Plan first = guard.scan(ServiceTableGuard.Mode.ENFORCE);
        check("F2 backoff initial removal", first.removedCount() == 1);

        clock.set(2_000L);
        Plan reappear = guard.scan(ServiceTableGuard.Mode.ENFORCE);
        check("F2 contested detected", reappear.contestedEvents() == 1);
        check("F2 first backoff = 5s", reappear.backoffMillis() == 5_000L);
        check("F2 backoff holds removal", reappear.removedCount() == 0
                && reappear.backoffActive());
        GuardDecision held = decisionFor(reappear, "com/evil/Provider");
        check("F2 held action", held != null
                && held.action() == GuardDecision.Action.HOLD_BACKOFF);

        clock.set(7_001L);
        Plan second = guard.scan(ServiceTableGuard.Mode.ENFORCE);
        check("F2 enforce after 5s window", second.removedCount() == 1);

        clock.set(8_000L);
        Plan secondContest = guard.scan(ServiceTableGuard.Mode.ENFORCE);
        check("F2 second contested", secondContest.contestedEvents() == 1);
        check("F2 second backoff = 15s", secondContest.backoffMillis() == 15_000L);

        clock.set(23_001L);
        Plan third = guard.scan(ServiceTableGuard.Mode.ENFORCE);
        check("F2 enforce after 15s window", third.removedCount() == 1);

        clock.set(24_000L);
        Plan thirdContest = guard.scan(ServiceTableGuard.Mode.ENFORCE);
        check("F2 third contested", thirdContest.contestedEvents() == 1);
        check("F2 third backoff = 60s", thirdContest.backoffMillis() == 60_000L);
        check("F2 backoff static sequence",
                ServiceTableGuard.backoffMillis(1) == 5_000L
                        && ServiceTableGuard.backoffMillis(2) == 15_000L
                        && ServiceTableGuard.backoffMillis(3) == 60_000L
                        && ServiceTableGuard.backoffMillis(9) == 60_000L);
        check("F2 contest level capped", guard.contestLevel(evil) == 3);
        check("F2 contested status counter", guard.contestedTotal() == 3);
    }

    private static void serviceTableFailOpen() {
        ServiceTableGuard guard = new ServiceTableGuard(() -> {
            throw new IllegalStateException("view-boom");
        });
        Plan plan = guard.scan(ServiceTableGuard.Mode.ENFORCE);
        check("F2 view failure fail-open", plan.failOpen());
        check("F2 fail-open removes nothing", plan.removedCount() == 0
                && plan.entryCount() == 0);
        check("F2 failure counted", guard.failures() == 1);
        check("F2 fail-open note", plan.note().contains("view-boom"));
        check("F2 fail-open summary", plan.summary().contains("failOpen=true"));
    }

    private static void serviceTableReflectiveView() {
        try {
            List<ServiceTableGuard.ServiceEntry> entries =
                    ServiceTableGuard.reflective().entries();
            check("F2 reflective view is fail-open", entries != null);
        } catch (Throwable failure) {
            check("F2 reflective view is fail-open", false);
        }
    }

    // =====================================================================
    // P4-F4
    // =====================================================================

    private static byte[] platformishClass() {
        return buildClass("test/Platformish", cw -> {
            addConstructor(cw);
            MethodVisitor platform = cw.visitMethod(Opcodes.ACC_PUBLIC, "platformMethod",
                    "()I", null, null);
            platform.visitCode();
            platform.visitInsn(Opcodes.ICONST_1);
            platform.visitIntInsn(Opcodes.BIPUSH, 10);
            platform.visitInsn(Opcodes.IADD);
            platform.visitInsn(Opcodes.IRETURN);
            platform.visitMaxs(0, 0);
            platform.visitEnd();

            MethodVisitor statics = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC,
                    "platformStatic", "(Ljava/lang/String;)Ljava/lang/String;", null, null);
            statics.visitCode();
            statics.visitVarInsn(Opcodes.ALOAD, 0);
            statics.visitInsn(Opcodes.ARETURN);
            statics.visitMaxs(0, 0);
            statics.visitEnd();

            MethodVisitor handler = cw.visitMethod(Opcodes.ACC_PRIVATE, "handler$abc$onFoo",
                    "()V", null, null);
            handler.visitCode();
            handler.visitInsn(Opcodes.ICONST_0);
            handler.visitInsn(Opcodes.POP);
            handler.visitInsn(Opcodes.RETURN);
            handler.visitMaxs(0, 0);
            handler.visitEnd();

            MethodVisitor mixin = cw.visitMethod(Opcodes.ACC_PRIVATE, "mixin$bar",
                    "(I)I", null, null);
            mixin.visitCode();
            mixin.visitVarInsn(Opcodes.ILOAD, 1);
            mixin.visitInsn(Opcodes.IRETURN);
            mixin.visitMaxs(0, 0);
            mixin.visitEnd();

            MethodVisitor innocent = cw.visitMethod(Opcodes.ACC_PUBLIC, "notAHandler$xyz",
                    "()V", null, null);
            innocent.visitCode();
            innocent.visitInsn(Opcodes.RETURN);
            innocent.visitMaxs(0, 0);
            innocent.visitEnd();
        });
    }

    private static void mixinEraserNoUnauthorized() {
        byte[] bytes = platformishClass();
        MixinHandlerEraser eraser = new MixinHandlerEraser("enforce");
        byte[] trusted = eraser.transform(bytes, "trusted-platform.jar", Set.of("evil.jar"));
        check("F4 trusted owner returns original array", trusted == bytes);
        byte[] noTokens = eraser.transform(bytes, "evil.jar", Set.of());
        check("F4 empty owner set returns original array", noTokens == bytes);
        check("F4 no change counter", eraser.changedCount() == 0);
        check("F4 no handler => skipped", eraser.skippedCount() >= 1);

        MixinHandlerEraser resolved = new MixinHandlerEraser("enforce",
                (internalName, ignored) -> evilJar.toString());
        byte[] viaResolver = resolved.transform(bytes, Set.of("evil.jar"));
        check("F4 owner resolver feeds 2-arg transform", viaResolver != null
                && viaResolver != bytes);
    }

    private static void mixinEraserEnforce() {
        byte[] bytes = platformishClass();
        MixinHandlerEraser eraser = new MixinHandlerEraser("enforce");
        byte[] patched = eraser.transform(bytes, evilJar.toString(), Set.of("evil.jar"));
        check("F4 enforce changed bytes", patched != null && patched != bytes);
        List<String> names = MixinHandlerEraser.methodNames(patched);
        check("F4 handler$ removed", names.stream().noneMatch(n -> n.startsWith("handler$")));
        check("F4 mixin$ removed", names.stream().noneMatch(n -> n.startsWith("mixin$")));
        check("F4 platform methods kept", names.contains("platformMethod()I")
                && names.contains("platformStatic(Ljava/lang/String;)Ljava/lang/String;")
                && names.contains("<init>()V"));
        check("F4 non-prefixed method kept", names.contains("notAHandler$xyz()V"));
        check("F4 removed count = 2", eraser.removedMethodTotal() == 2);
        byte[] beforeCode = MixinHandlerEraser.methodCode(bytes, "platformMethod", "()I");
        byte[] afterCode = MixinHandlerEraser.methodCode(patched, "platformMethod", "()I");
        check("F4 platform method byte-for-byte", Arrays.equals(beforeCode, afterCode));
        byte[] beforeCtor = MixinHandlerEraser.methodCode(bytes, "<init>", "()V");
        byte[] afterCtor = MixinHandlerEraser.methodCode(patched, "<init>", "()V");
        check("F4 constructor byte-for-byte", Arrays.equals(beforeCtor, afterCtor));
        check("F4 platform preserved util",
                MixinHandlerEraser.platformMethodsPreserved(bytes, patched));
        check("F4 enforce status", eraser.statusLine().contains("removed=2"));
        check("F4 static status stable", MixinHandlerEraser.status().contains("mixineraser"));
    }

    private static void mixinEraserReport() {
        byte[] bytes = platformishClass();
        MixinHandlerEraser report = new MixinHandlerEraser("report");
        byte[] out = report.transform(bytes, evilJar.toString(), Set.of("evil.jar"));
        check("F4 report returns original array", out == bytes);
        check("F4 report counts would-remove", report.reportedMethodTotal() == 2);
        check("F4 report changes nothing", report.changedCount() == 0);
        check("F4 report method still present", MixinHandlerEraser.methodNames(bytes)
                .contains("handler$abc$onFoo()V"));
    }

    private static void mixinEraserVerify() {
        byte[] bytes = platformishClass();
        MixinHandlerEraser verifier = new MixinHandlerEraser("enforce");
        MixinHandlerEraser.Verification verification = verifier.verify(
                bytes, evilJar.toString(), Set.of("evil.jar"));
        check("F4 verify count = 2", verification.removedMethods() == 2);
        check("F4 verify changed", verification.changed()
                && verification.changedBytes() != bytes);
        check("F4 verify platform preserved", verification.platformPreserved());
        check("F4 verify is read-only", verifier.changedCount() == 0
                && verifier.removedMethodTotal() == 0);
        MixinHandlerEraser.Verification clean = verifier.verify(
                bytes, "trusted.jar", Set.of("evil.jar"));
        check("F4 verify clean count 0", clean.removedMethods() == 0
                && clean.changedBytes() == bytes && clean.platformPreserved());
    }

    private static void mixinEraserEmpty() {
        byte[] bytes = platformishClass();
        MixinHandlerEraser eraser = new MixinHandlerEraser("enforce",
                MixinHandlerEraser.EmptyMode.EMPTY);
        byte[] emptied = eraser.transform(bytes, evilJar.toString(), Set.of("evil.jar"));
        check("F4 empty changed bytes", emptied != null && emptied != bytes);
        List<String> names = MixinHandlerEraser.methodNames(emptied);
        check("F4 empty keeps handler declaration", names.contains("handler$abc$onFoo()V")
                && names.contains("mixin$bar(I)I"));
        byte[] oldCode = MixinHandlerEraser.methodCode(bytes, "handler$abc$onFoo", "()V");
        byte[] newCode = MixinHandlerEraser.methodCode(emptied, "handler$abc$onFoo", "()V");
        check("F4 empty replaces code", newCode != null && !Arrays.equals(oldCode, newCode));
        byte[] mixinCode = MixinHandlerEraser.methodCode(emptied, "mixin$bar", "(I)I");
        check("F4 empty default return", mixinCode != null && defaultReturnIsInt(mixinCode));
        check("F4 empty preserves platform", MixinHandlerEraser.platformMethodsPreserved(
                bytes, emptied));
        check("F4 empty counter", eraser.removedMethodTotal() == 2);
    }

    private static void mixinEraserSelfExempt() {
        byte[] selfBytes = buildClass(
                "cn/autoforged/star_sword_mod_1785589476/guard/SelfHandler", cw -> {
                    addConstructor(cw);
                    MethodVisitor handler = cw.visitMethod(Opcodes.ACC_PRIVATE,
                            "handler$self$tick", "()V", null, null);
                    handler.visitCode();
                    handler.visitInsn(Opcodes.RETURN);
                    handler.visitMaxs(0, 0);
                    handler.visitEnd();
                });
        MixinHandlerEraser eraser = new MixinHandlerEraser("enforce");
        byte[] out = eraser.transform(selfBytes, evilJar.toString(), Set.of("*"));
        check("F4 self class never erased", out == selfBytes);
    }

    // =====================================================================
    // P4-F6a
    // =====================================================================

    private static byte[] writerClass() {
        return buildClass("evil/Writer", cw -> {
            addConstructor(cw);
            MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC,
                    "write", "(Ljava/lang/Object;)V", null, null);
            mv.visitCode();
            mv.visitVarInsn(Opcodes.ALOAD, 0);
            mv.visitVarInsn(Opcodes.ALOAD, 0);
            mv.visitFieldInsn(Opcodes.PUTFIELD, "com/example/Holder", "bus",
                    "Lnet/minecraftforge/eventbus/api/IEventBus;");

            mv.visitVarInsn(Opcodes.ALOAD, 0);
            mv.visitVarInsn(Opcodes.ALOAD, 0);
            mv.visitFieldInsn(Opcodes.PUTFIELD, "com/example/Holder", "reason",
                    "Lnet/minecraft/world/entity/Entity$RemovalReason;");

            mv.visitVarInsn(Opcodes.ALOAD, 0);
            mv.visitInsn(Opcodes.ICONST_0);
            mv.visitFieldInsn(Opcodes.PUTFIELD, "com/example/Holder", "count", "I");

            mv.visitVarInsn(Opcodes.ALOAD, 0);
            mv.visitInsn(Opcodes.ICONST_0);
            mv.visitFieldInsn(Opcodes.PUTFIELD, "com/example/Other", "hp", "I");

            mv.visitInsn(Opcodes.RETURN);
            mv.visitMaxs(0, 0);
            mv.visitEnd();
        });
    }

    private static byte[] selfWriterClass() {
        return buildClass("cn/autoforged/star_sword_mod_1785589476/guard/SelfWriter", cw -> {
            addConstructor(cw);
            MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC,
                    "write", "(Ljava/lang/Object;)V", null, null);
            mv.visitCode();
            mv.visitVarInsn(Opcodes.ALOAD, 0);
            mv.visitVarInsn(Opcodes.ALOAD, 0);
            mv.visitFieldInsn(Opcodes.PUTFIELD, "com/example/Holder", "bus",
                    "Lnet/minecraftforge/eventbus/api/IEventBus;");
            mv.visitInsn(Opcodes.RETURN);
            mv.visitMaxs(0, 0);
            mv.visitEnd();
        });
    }

    private static void fieldWriteReport() {
        FieldWriteGuard guard = new FieldWriteGuard("report");
        FieldWriteGuard.Analysis analysis = guard.analyze(
                writerClass(), evilJar.toString(), Set.of("evil.jar"));
        check("F6 analyzed class", analysis.className().equals("evil/Writer"));
        check("F6 writes listed with owner/method", analysis.writes().size() == 4
                && analysis.writes().get(0).writerClass().equals("evil/Writer")
                && analysis.writes().get(0).writerMethod().equals("write")
                && analysis.writes().get(0).fieldOwner().equals("com/example/Holder"));
        check("F6 target writes = 2", analysis.targetWrites() == 2);
        check("F6 unauthorized target writes = 2", analysis.unauthorizedWrites() == 2);
        check("F6 non-target writes not flagged", analysis.writes().stream()
                .filter(w -> !w.target()).count() == 2);
        check("F6 report log lines", analysis.logLines().size() == 4
                && analysis.logLines().get(0).contains("field="));
        check("F6 report summary", analysis.summary().contains("target=2"));
        check("F6 report status", guard.statusLine().contains("mode=report"));
    }

    private static void fieldWriteSelfAllowed() {
        FieldWriteGuard guard = new FieldWriteGuard("enforce");
        FieldWriteGuard.Analysis self = guard.analyze(
                selfWriterClass(), evilJar.toString(), Set.of("*"));
        check("F6 self writes allowed", self.targetWrites() == 1
                && self.unauthorizedWrites() == 0 && self.allowedWrites() == 1);
        check("F6 self reason", self.writes().get(0).reason().contains("self"));
        List<FieldWriteGuard.BytecodePatch> patches = new ArrayList<>();
        byte[] out = guard.process(selfWriterClass(), evilJar.toString(), Set.of("*"),
                patch -> {
                    patches.add(patch);
                    return true;
                });
        check("F6 self never patched", patches.isEmpty() && out != null);
    }

    private static void fieldWriteEnforce() {
        FieldWriteGuard guard = new FieldWriteGuard("enforce");
        byte[] bytes = writerClass();
        List<FieldWriteGuard.BytecodePatch> patches = new ArrayList<>();
        byte[] patched = guard.process(bytes, evilJar.toString(), Set.of("evil.jar"), patch -> {
            patches.add(patch);
            return true;
        });
        check("F6 enforce patched", patched != null && patched != bytes);
        check("F6 sink got one patch", patches.size() == 1);
        check("F6 patch stripped 2", patches.get(0).strippedCount() == 2);
        check("F6 target bus gone", countPutfields(patched, "IEventBus") == 0);
        check("F6 target reason gone", countPutfields(patched, "RemovalReason") == 0);
        check("F6 non-target count kept", countPutfields(patched, "com/example/Holder") == 1);
        check("F6 non-target hp kept", countPutfields(patched, "com/example/Other") == 1);
        check("F6 sink counters", guard.sinkAcceptedCount() == 1
                && guard.sinkRejectedCount() == 0
                && guard.strippedWriteTotal() == 2);
        check("F6 enforce status", guard.statusLine().contains("stripped=2"));
        check("F6 static status stable", FieldWriteGuard.status().contains("fieldwrite"));
    }

    private static void fieldWriteSinkRejected() {
        FieldWriteGuard guard = new FieldWriteGuard("enforce");
        byte[] bytes = writerClass();
        byte[] out = guard.process(bytes, evilJar.toString(), Set.of("evil.jar"),
                patch -> false);
        check("F6 sink reject returns original", out == bytes);
        check("F6 sink reject counter", guard.sinkRejectedCount() == 1
                && guard.sinkAcceptedCount() == 0);
    }

    private static void fieldWriteConfigurablePrefix() {
        FieldWriteGuard.Config config = new FieldWriteGuard.Config();
        config.fieldOwnerPrefixes.add("com/example/Other");
        FieldWriteGuard guard = new FieldWriteGuard(config, "enforce");
        byte[] bytes = writerClass();
        FieldWriteGuard.Analysis analysis = guard.analyze(
                bytes, evilJar.toString(), Set.of("evil.jar"));
        check("F6 configurable owner prefix targets hp", analysis.targetWrites() == 3);
        List<FieldWriteGuard.BytecodePatch> patches = new ArrayList<>();
        byte[] patched = guard.process(bytes, evilJar.toString(), Set.of("evil.jar"), patch -> {
            patches.add(patch);
            return true;
        });
        check("F6 configurable prefix strips 3", patches.size() == 1
                && patches.get(0).strippedCount() == 3);
        check("F6 configurable hp gone", countPutfields(patched, "com/example/Other") == 0);
    }

    private static void fieldWriteFailOpen() {
        FieldWriteGuard guard = new FieldWriteGuard("enforce");
        byte[] garbage = {0x01, 0x02, 0x03};
        FieldWriteGuard.Analysis analysis = guard.analyze(
                garbage, evilJar.toString(), Set.of("evil.jar"));
        check("F6 garbage analyze fail-open", analysis.failOpen()
                && analysis.writes().isEmpty());
        byte[] out = guard.process(garbage, evilJar.toString(), Set.of("evil.jar"), p -> true);
        check("F6 garbage process returns original", out == garbage);
        check("F6 garbage failure counted", guard.failureCount() >= 1);
        FieldWriteGuard.Analysis authorized = new FieldWriteGuard("report").analyze(
                writerClass(), evilJar.toString(), Set.of("someone-else.jar"));
        check("F6 authorized writer not stripped", authorized.unauthorizedWrites() == 0
                && authorized.targetWrites() == 2);
    }

    // =====================================================================
    // ASM 测试夹具
    // =====================================================================

    private static byte[] buildClass(String internalName, Consumer<ClassWriter> body) {
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        writer.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, internalName, null,
                "java/lang/Object", null);
        body.accept(writer);
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static void addConstructor(ClassWriter writer) {
        MethodVisitor mv = writer.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        mv.visitCode();
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        mv.visitInsn(Opcodes.RETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
    }

    private static int countPutfields(byte[] bytes, String token) {
        int[] count = {0};
        new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor,
                                             String signature, String[] exceptions) {
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitFieldInsn(int opcode, String owner, String fieldName,
                                               String fieldDescriptor) {
                        if (opcode == Opcodes.PUTFIELD
                                && (owner.contains(token) || fieldDescriptor.contains(token))) {
                            count[0]++;
                        }
                    }
                };
            }
        }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        return count[0];
    }

    /** Code payload: max_stack u2, max_locals u2, code_length u4, code... */
    private static boolean defaultReturnIsInt(byte[] codePayload) {
        if (codePayload.length < 10) {
            return false;
        }
        long codeLength = ((long) (codePayload[4] & 0xFF) << 24)
                | ((long) (codePayload[5] & 0xFF) << 16)
                | ((long) (codePayload[6] & 0xFF) << 8)
                | (codePayload[7] & 0xFF);
        return codeLength == 2L
                && (codePayload[8] & 0xFF) == Opcodes.ICONST_0
                && (codePayload[9] & 0xFF) == Opcodes.IRETURN;
    }

    private static GuardDecision decisionFor(Plan plan, String provider) {        for (GuardDecision decision : plan.decisions()) {
            if (decision.entry() != null && decision.entry().providerClass().equals(provider)) {
                return decision;
            }
        }
        return null;
    }

    private static Path touch(Path path) throws Exception {
        Files.createDirectories(path.getParent());
        if (!Files.exists(path)) {
            Files.write(path, ("jar:" + path.getFileName()).getBytes(StandardCharsets.UTF_8));
        }
        return path;
    }

    private static void check(String label, boolean condition) {
        checks++;
        if (!condition) {
            failures++;
            System.out.println("FAIL: " + label);
        }
    }
}
