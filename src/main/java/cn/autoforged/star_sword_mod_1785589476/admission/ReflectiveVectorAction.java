package cn.autoforged.star_sword_mod_1785589476.admission;

import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

/**
 * <b>默认向量动作（反射调用既有 API）</b>。
 *
 * <p>为什么用反射而不是直接 import：
 * <ul>
 *   <li>{@code PluginGuardBatch} 依赖 ASM（只在主工程 classpath 上），
 *       admission 要能在纯 JDK 离线测试里编译/加载；</li>
 *   <li>{@code NativeCmdClient} 依赖日志层，离线测试不启动游戏时不应被牵连；</li>
 *   <li>拿不到类/方法时<b>如实失败</b>，不伪装成功。</li>
 * </ul>
 *
 * <p>各向量的“真实动作”边界：
 * <ul>
 *   <li>V1/V5/V7/V8/V9：原生 {@code hollow} 命令（按 50 类分批）+ 登记 {@link AdmissionHold}；</li>
 *   <li>V2：登记拒绝 attach（系统属性 + 持有表），由 attach 守卫读取；</li>
 *   <li>V3：登记 CFT 隔离名单；</li>
 *   <li>V4：登记要剔除的 service 名；</li>
 *   <li>V6：通过 {@link TrapScreenSink} 点名 trap 屏/按键类；</li>
 *   <li>V11：只登记“引用了平台结构（事件总线/服务表/模块图）的第三方类”，
 *       不触碰平台原始方法体。</li>
 * </ul>
 */
public final class ReflectiveVectorAction implements AdmissionExecutor.VectorAction {

    public static final String NATIVE_CMD_CLIENT =
            "cn.autoforged.star_sword_mod_1785589476.dispatch.NativeCmdClient";
    public static final String PLUGIN_BATCH =
            "cn.autoforged.star_sword_mod_1785589476.pluginguard.PluginGuardBatch";

    /** 与 NativeCmdClient.MAX_CLASSES 一致的兜底值。 */
    public static final int DEFAULT_MAX_CLASSES = 50;

    private static final String PROP_ATTACHGUARD = "star_sword.attachguard";

    private final Consumer<String> log;
    private final TrapScreenSink trapSink;
    private final boolean nativeHollow;

    public ReflectiveVectorAction(Consumer<String> log) {
        this(log, AdmissionHold::markTrapScreen, true);
    }

    public ReflectiveVectorAction(Consumer<String> log, TrapScreenSink trapSink,
                                  boolean nativeHollow) {
        this.log = log == null ? line -> { } : log;
        this.trapSink = trapSink == null ? AdmissionHold::markTrapScreen : trapSink;
        this.nativeHollow = nativeHollow;
    }

    @Override
    public AdmissionExecutor.ActionResult execute(AdmissionVector vector,
                                                  AdmissionExecutor.Request request) {
        if (vector == null || request == null) {
            return AdmissionExecutor.ActionResult.fail("null-request");
        }
        return switch (vector) {
            case V1 -> hollow(vector, request, true);
            case V8 -> {
                AdmissionExecutor.ActionResult result = hollow(vector, request, false);
                if (result.ok()) {
                    AdmissionHold.markScheduling(request.targets());
                }
                yield result;
            }
            case V9 -> {
                AdmissionExecutor.ActionResult result = hollow(vector, request, false);
                if (result.ok()) {
                    AdmissionHold.markReflectionEntries(request.targets());
                }
                yield result;
            }
            case V5 -> {
                AdmissionExecutor.ActionResult result = hollow(vector, request, false);
                if (result.ok()) {
                    AdmissionHold.markEventListeners(request.targets());
                }
                yield result;
            }
            case V7 -> {
                AdmissionExecutor.ActionResult result = hollow(vector, request, false);
                if (result.ok()) {
                    AdmissionHold.markEntityEntries(request.targets());
                }
                yield result;
            }
            case V4 -> {
                AdmissionHold.markServices(request.targets());
                yield request.targets().isEmpty()
                        ? AdmissionExecutor.ActionResult.noop("no-services")
                        : AdmissionExecutor.ActionResult.ok(
                        "services=" + request.targets().size(), request.targets().size());
            }
            case V2 -> {
                AdmissionHold.denyAttach(true);
                boolean property = true;
                try {
                    System.setProperty(PROP_ATTACHGUARD, "block");
                } catch (SecurityException ignored) {
                    property = false;
                }
                yield AdmissionExecutor.ActionResult.ok(
                        "attach=deny property=" + (property ? "star_sword.attachguard=block" : "unset"),
                        1);
            }
            case V3 -> {
                AdmissionHold.markCft(request.targets());
                yield request.targets().isEmpty()
                        ? AdmissionExecutor.ActionResult.noop("no-cft")
                        : AdmissionExecutor.ActionResult.ok(
                        "cft=" + request.targets().size(), request.targets().size());
            }
            case V6 -> {
                for (String target : request.targets()) {
                    trapSink.markTrapScreen(target, request.sha12());
                }
                AdmissionHold.markTrapScreens(request.targets());
                yield request.targets().isEmpty()
                        ? AdmissionExecutor.ActionResult.noop("no-trap-screens")
                        : AdmissionExecutor.ActionResult.ok(
                        "trapScreens=" + request.targets().size(), request.targets().size());
            }
            case V11 -> {
                AdmissionHold.markPlatformStructures(request.targets());
                yield request.targets().isEmpty()
                        ? AdmissionExecutor.ActionResult.noop("no-platform-structures")
                        : AdmissionExecutor.ActionResult.ok(
                        "structures=" + request.targets().size(), request.targets().size());
            }
            case V10 -> AdmissionExecutor.ActionResult.fail("record-only");
        };
    }

    @Override
    public AdmissionExecutor.Verification verify(AdmissionVector vector,
                                                 AdmissionExecutor.Request request) {
        if (vector == null || request == null) {
            return AdmissionExecutor.Verification.none();
        }
        return switch (vector) {
            case V1, V5, V7, V8, V9 -> new AdmissionExecutor.Verification(
                    allHeld(request.targets()), false, false, false);
            case V2 -> new AdmissionExecutor.Verification(false,
                    AdmissionHold.attachDenied(), false, false);
            case V4 -> new AdmissionExecutor.Verification(false, false,
                    AdmissionHold.hasAllServices(request.targets()), false);
            case V6 -> new AdmissionExecutor.Verification(false, false, false,
                    AdmissionHold.hasAllTrapScreens(request.targets()));
            default -> AdmissionExecutor.Verification.none();
        };
    }

    @Override
    public AdmissionExecutor.ActionResult rollback(AdmissionVector vector,
                                                  AdmissionExecutor.Request request) {
        if (vector == null || request == null) {
            return AdmissionExecutor.ActionResult.fail("null-request");
        }
        AdmissionHold.release(request.sha12(), vector.id());
        switch (vector) {
            case V2 -> {
                AdmissionHold.denyAttach(false);
                try {
                    System.clearProperty(PROP_ATTACHGUARD);
                } catch (SecurityException ignored) {
                    // 属性清不掉不影响持有表撤销；如实记在详情里。
                }
            }
            case V3 -> AdmissionHold.clearCft(request.targets());
            case V4 -> AdmissionHold.clearServices(request.targets());
            case V5 -> AdmissionHold.clearEventListeners(request.targets());
            case V6 -> AdmissionHold.clearTrapScreens(request.targets());
            case V7 -> AdmissionHold.clearEntityEntries(request.targets());
            case V8 -> AdmissionHold.clearScheduling(request.targets());
            case V9 -> AdmissionHold.clearReflectionEntries(request.targets());
            case V11 -> AdmissionHold.clearPlatformStructures(request.targets());
            default -> {
                // V1/V10 不会走到这里：V1 由执行器跳过，V10 不执行。
            }
        }
        return AdmissionExecutor.ActionResult.ok(
                "revoked-marks vector=" + vector.id() + " bytes=not-restored", 0);
    }

    /** 统一 hollow：原生命令 + 持有登记；没有原生通道就失败，不写“已完成”。 */
    private AdmissionExecutor.ActionResult hollow(AdmissionVector vector,
                                                  AdmissionExecutor.Request request,
                                                  boolean preview) {
        List<String> targets = request.targets();
        if (targets.isEmpty()) {
            return AdmissionExecutor.ActionResult.noop("no-targets");
        }
        String previewDetail = preview ? previewBytes(request) : "skipped";
        if (!nativeHollow) {
            return AdmissionExecutor.ActionResult.fail(
                    "native-hollow-disabled preview=" + previewDetail);
        }
        long[] seqs = submitHollow(targets);
        if (seqs.length == 0) {
            return AdmissionExecutor.ActionResult.fail(
                    "native-cmd-unavailable preview=" + previewDetail);
        }
        for (String target : targets) {
            AdmissionHold.hold(target, request.sha12(), vector.id());
        }
        StringBuilder joined = new StringBuilder();
        for (long seq : seqs) {
            if (joined.length() > 0) {
                joined.append(',');
            }
            joined.append(seq);
        }
        log.accept("admission.nativehollow v=" + vector.id() + " seq=" + joined
                + " classes=" + targets.size() + " preview=" + previewDetail);
        return AdmissionExecutor.ActionResult.ok(
                "nativecmd.seq=" + joined + " classes=" + targets.size()
                        + " preview=" + previewDetail, targets.size());
    }

    /** 反射 {@code PluginGuardBatch.run} 做内存字节预览（不写盘）。 */
    private String previewBytes(AdmissionExecutor.Request request) {
        if (request.jar() == null || request.sha256().isBlank()) {
            return "unavailable:no-sha";
        }
        try {
            Class<?> batch = Class.forName(PLUGIN_BATCH);
            Class<?> modeType = Class.forName(PLUGIN_BATCH + "$Mode");
            Object mode = enumValue(modeType, "NEUTRALIZE");
            if (mode == null) {
                return "unavailable:no-mode";
            }
            Method run = batch.getMethod("run", Path.class, List.class, boolean.class, modeType);
            Object result = run.invoke(null, request.jar(), List.of(request.sha256()),
                    request.keepClinit(), mode);
            if (result == null) {
                return "unavailable:null-result";
            }
            Method count = result.getClass().getMethod("count", String.class);
            int planned = number(count.invoke(result, "planned"));
            int patched = number(count.invoke(result, "patched"));
            int failed = number(count.invoke(result, "failed"));
            return "planned=" + planned + " patched=" + patched + " failed=" + failed;
        } catch (ClassNotFoundException | NoClassDefFoundError missing) {
            return "unavailable:asm-offline";
        } catch (Throwable error) {
            return "unavailable:" + error.getClass().getSimpleName();
        }
    }

    /** 反射 {@code NativeCmdClient} 分批下发 hollow；返回成功序号（空 = 通道不可用）。 */
    private long[] submitHollow(List<String> internalNames) {
        try {
            Class<?> client = Class.forName(NATIVE_CMD_CLIENT);
            Method enabled = client.getMethod("enabled");
            if (!Boolean.TRUE.equals(enabled.invoke(null))) {
                return new long[0];
            }
            Method submit = client.getMethod("submit", String.class, String[].class);
            int max = DEFAULT_MAX_CLASSES;
            try {
                max = client.getField("MAX_CLASSES").getInt(null);
            } catch (ReflectiveOperationException ignored) {
                // 旧版本没有常量时用兜底值。
            }
            List<String> dotted = new ArrayList<>();
            for (String name : internalNames) {
                String value = AdmissionHold.dottedName(name);
                if (!value.isBlank() && !value.contains(" ")) {
                    dotted.add(value);
                }
            }
            List<Long> seqs = new ArrayList<>();
            for (int start = 0; start < dotted.size(); start += max) {
                List<String> chunk = dotted.subList(start, Math.min(start + max, dotted.size()));
                Object seq = submit.invoke(null,
                        new Object[]{"hollow", new String[]{String.join(",", chunk)}});
                if (seq instanceof Number number && number.longValue() > 0L) {
                    seqs.add(number.longValue());
                }
            }
            long[] out = new long[seqs.size()];
            for (int i = 0; i < seqs.size(); i++) {
                out[i] = seqs.get(i);
            }
            return out;
        } catch (ClassNotFoundException | NoClassDefFoundError missing) {
            return new long[0];
        } catch (Throwable error) {
            log.accept("admission.nativehollow.fail reason="
                    + error.getClass().getSimpleName());
            return new long[0];
        }
    }

    private static boolean allHeld(List<String> targets) {
        if (targets == null || targets.isEmpty()) {
            return false;
        }
        for (String target : targets) {
            if (!AdmissionHold.isHeld(target)) {
                return false;
            }
        }
        return true;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Object enumValue(Class<?> type, String name) {
        try {
            return Enum.valueOf((Class<? extends Enum>) type, name);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private static int number(Object value) {
        return value instanceof Number number ? number.intValue() : 0;
    }

    /** 测试辅助：内部名 → 点分名过滤。 */
    public static List<String> dotted(List<String> names) {
        List<String> out = new ArrayList<>();
        if (names != null) {
            for (String name : names) {
                String value = AdmissionHold.dottedName(name);
                if (!value.isBlank()) {
                    out.add(value.toLowerCase(Locale.ROOT));
                }
            }
        }
        return out;
    }
}
