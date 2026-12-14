import cn.autoforged.star_sword_mod_1785589476.dispatch.NativeCmdClient;
import cn.autoforged.star_sword_mod_1785589476.helper.CtrlPlane;
import cn.autoforged.star_sword_mod_1785589476.helper.MechanicRegistry;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * D 段 Java 侧（{@link CtrlPlane} 控制面薄视图）的离线回归。
 *
 * <pre>
 * javac -encoding UTF-8 -cp "build/classes/java/main;&lt;gradle compileClasspath&gt;" \
 *       -d build/tools-test tools/CtrlPlaneTest.java
 * java -cp "build/tools-test;build/classes/java/main;&lt;gradle compileClasspath&gt;" CtrlPlaneTest
 * </pre>
 *
 * <p>覆盖：默认表与 native 头文件一致、ctrl.set 文件格式、ctrl.dump 快照解析、
 * 超时降级、{@code -Dstar_sword.ctrl=off} 的 java-fallback、危险区开关值不阻断编辑。
 */
public final class CtrlPlaneTest {

    /** native 头文件里的 D 段默认表项：{@code {"<id>", SS_CTRL_BOOL|SS_CTRL_NUM, <double>},}。 */
    private static final Pattern NATIVE_DEFAULT = Pattern.compile(
            "\\{\\s*\"([^\"]+)\"\\s*,\\s*SS_CTRL_(BOOL|NUM)\\s*,\\s*"
                    + "([-+]?[0-9]+(?:\\.[0-9]+)?(?:[eE][-+]?[0-9]+)?)\\s*\\}\\s*,?\\s*");

    private static int checks;
    private static int failures;

    public static void main(String[] args) throws Exception {
        String oldCmdDir = System.getProperty(NativeCmdClient.PROP_DIR);
        String oldCmdEnabled = System.getProperty(NativeCmdClient.PROP_ENABLED);
        String oldCtrlEnabled = System.getProperty(CtrlPlane.PROP_ENABLED);
        String oldCtrlState = System.getProperty(CtrlPlane.PROP_STATE);
        String oldCtrlTimeout = System.getProperty(CtrlPlane.PROP_TIMEOUT_MS);
        try {
            System.setProperty(NativeCmdClient.PROP_ENABLED, "true");
            System.setProperty(CtrlPlane.PROP_ENABLED, "true");
            testDefaultTableMatchesNative();
            testSetWritesCommandFile();
            testDumpSnapshotParsing();
            testTimeoutDegrades();
            testJavaFallback();
            testDangerousGate();
        } finally {
            restore(NativeCmdClient.PROP_DIR, oldCmdDir);
            restore(NativeCmdClient.PROP_ENABLED, oldCmdEnabled);
            restore(CtrlPlane.PROP_ENABLED, oldCtrlEnabled);
            restore(CtrlPlane.PROP_STATE, oldCtrlState);
            restore(CtrlPlane.PROP_TIMEOUT_MS, oldCtrlTimeout);
            CtrlPlane.resetForTest();
            NativeCmdClient.reset();
        }
        finish();
    }

    // ===================== 1. 默认表一致性（重点） =====================

    private static void testDefaultTableMatchesNative() throws Exception {
        // 默认读 native 仓库文件；可用 -Dstar_sword.ctrl.nativeTable=<path> 指向一份对照副本，
        // 便于在 native 文件尚未落地时先验证解析/比较逻辑（不修改 native/）。
        String override = System.getProperty("star_sword.ctrl.nativeTable");
        Path source = override != null && !override.isBlank()
                ? Path.of(override)
                : Path.of("native", "starsword_jvmti", "src", "ss_ctrl.c");
        if (!Files.isRegularFile(source)) {
            System.out.println("SKIP native table missing (" + source + ")");
            return;
        }
        Map<String, NativeDefault> nativeDefaults = new LinkedHashMap<>();
        for (String line : Files.readAllLines(source, StandardCharsets.UTF_8)) {
            String trimmedLine = line.trim();
            if (trimmedLine.startsWith("//") || trimmedLine.startsWith("*")
                    || trimmedLine.startsWith("/*")) {
                continue;
            }
            Matcher matcher = NATIVE_DEFAULT.matcher(line);
            if (!matcher.find()) {
                continue;
            }
            String id = matcher.group(1);
            boolean numeric = "NUM".equals(matcher.group(2));
            double value = Double.parseDouble(matcher.group(3));
            nativeDefaults.put(id, new NativeDefault(numeric, value));
        }
        check("能解析 native D 段默认表", !nativeDefaults.isEmpty());
        check("native 默认表数量 = 38", nativeDefaults.size() == 38);
        List<MechanicRegistry.Def> javaDefs = MechanicRegistry.all();
        check("Java 注册表数量 = native 默认表数量 (38)",
                javaDefs.size() == nativeDefaults.size());

        Set<String> missingInNative = new LinkedHashSet<>();
        Set<String> unknownInNative = new LinkedHashSet<>(nativeDefaults.keySet());
        boolean allMatch = true;
        for (MechanicRegistry.Def def : javaDefs) {
            NativeDefault nativeDef = nativeDefaults.get(def.id);
            if (nativeDef == null) {
                missingInNative.add(def.id);
                allMatch = false;
                continue;
            }
            unknownInNative.remove(def.id);
            if (nativeDef.numeric != def.isNumeric()) {
                allMatch = false;
                System.out.println("    type mismatch " + def.id + ": java="
                        + (def.isNumeric() ? "num" : "bool") + " native="
                        + (nativeDef.numeric ? "num" : "bool"));
                continue;
            }
            if (def.isNumeric()) {
                if (Math.abs(nativeDef.value - def.defaultNumber) > 1.0E-9) {
                    allMatch = false;
                    System.out.println("    default mismatch " + def.id + ": java="
                            + def.defaultNumber + " native=" + nativeDef.value);
                }
            } else {
                boolean nativeBool = nativeDef.value != 0.0D;
                if (nativeBool != def.defaultValue) {
                    allMatch = false;
                    System.out.println("    default mismatch " + def.id + ": java="
                            + def.defaultValue + " native=" + nativeBool);
                }
            }
        }
        check("逐项比较 id/类型/默认值全部一致", allMatch);
        check("Java 有而 native 缺的 id 为空" + (missingInNative.isEmpty() ? "" : " " + missingInNative),
                missingInNative.isEmpty());
        check("native 有而 Java 未知的 id 为空" + (unknownInNative.isEmpty() ? "" : " " + unknownInNative),
                unknownInNative.isEmpty());
    }

    private record NativeDefault(boolean numeric, double value) {
    }

    // ===================== 2. ctrl.set 文件格式 =====================

    private static void testSetWritesCommandFile() throws Exception {
        Path dir = Files.createTempDirectory("ss-ctrl-set-");
        Path state = dir.resolve("mechanic.state.tsv");
        System.setProperty(NativeCmdClient.PROP_DIR, dir.toString());
        System.setProperty(CtrlPlane.PROP_STATE, state.toString());
        System.setProperty(CtrlPlane.PROP_TIMEOUT_MS, "80");
        NativeCmdClient.reset();
        CtrlPlane.resetForTest();

        boolean ok = CtrlPlane.setBool("attack_dispatch_hollow", true);
        check("没有 native 应答时 setBool 超时返回 false", !ok);

        List<Path> commands = new ArrayList<>();
        try (Stream<Path> stream = Files.list(dir)) {
            stream.filter(path -> path.getFileName().toString().endsWith(".cmd.tsv"))
                    .forEach(commands::add);
        }
        check("setBool 落下一个 .cmd.tsv", commands.size() == 1);
        if (commands.size() == 1) {
            String[] lines = Files.readString(commands.get(0), StandardCharsets.UTF_8)
                    .split("\\R");
            check("首行 pid = 当前进程",
                    lines.length > 0 && lines[0].equals("pid=" + NativeCmdClient.currentPid()));
            check("第二行是 ctrl.set <id> <1>",
                    lines.length > 1
                            && lines[1].equals("ctrl.set\tattack_dispatch_hollow\t1"));
        }
    }

    // ===================== 3. ctrl.dump 快照解析 =====================

    private static void testDumpSnapshotParsing() throws Exception {
        Path dir = Files.createTempDirectory("ss-ctrl-dump-");
        System.setProperty(NativeCmdClient.PROP_DIR, dir.toString());
        System.setProperty(CtrlPlane.PROP_STATE, dir.resolve("mechanic.state.tsv").toString());
        System.setProperty(CtrlPlane.PROP_TIMEOUT_MS, "150");
        NativeCmdClient.reset();
        CtrlPlane.resetForTest();

        long seq = 4242L;
        String text = "pid=1\n"
                + "seq=" + seq + "\n"
                + "cmd=ctrl.dump\n"
                + "ok=1\n"
                + "count=0\n"
                + "snapshot\t1\t4242\t3\t1700000000000\n"
                + "ctrl\tanti_disarm\tbool\t1\t1700000000000\tnative\n"
                + "ctrl\tattack_dispatch_hollow\tbool\t0\t1700000000001\tnative\n"
                + "ctrl\tattack_area_radius\tnum\t128.0\t1700000000002\tnative\n";
        Files.writeString(dir.resolve(seq + ".res.tsv"), text, StandardCharsets.UTF_8);

        NativeCmdClient.Result result = NativeCmdClient.readResult(seq);
        check("readResult 能读到 res.tsv", result != null);
        check("Result.rows 保留 4 条原始行", result != null && result.rows().size() == 4);
        check("ok=1 被解析", result != null && result.ok());

        CtrlPlane.applySnapshotForTest(result);
        check("应用快照后 mode()==NATIVE", CtrlPlane.mode() == CtrlPlane.Mode.NATIVE);
        check("bool 快照值为 0/false",
                Boolean.FALSE.equals(CtrlPlane.snapshotBool("attack_dispatch_hollow")));
        check("bool 快照值为 1/true",
                Boolean.TRUE.equals(CtrlPlane.snapshotBool("anti_disarm")));
        check("num 快照值为 128.0",
                Double.valueOf(128.0D).equals(CtrlPlane.snapshotNumber("attack_area_radius")));
        String control = CtrlPlane.describeControl();
        check("describeControl 含 pid/at: " + control,
                control.contains("native") && control.contains("pid=4242")
                        && control.contains("at=1700000000000"));
        check("origin 标记为 native", "native".equals(CtrlPlane.origin()));
    }

    // ===================== 4. 超时 → degraded =====================

    private static void testTimeoutDegrades() throws Exception {
        Path dir = Files.createTempDirectory("ss-ctrl-timeout-");
        System.setProperty(NativeCmdClient.PROP_DIR, dir.toString());
        System.setProperty(CtrlPlane.PROP_STATE, dir.resolve("mechanic.state.tsv").toString());
        System.setProperty(CtrlPlane.PROP_TIMEOUT_MS, "150");
        NativeCmdClient.reset();
        CtrlPlane.resetForTest();

        // 没有状态文件 = java-fallback：refresh 不应主动 dump（否则会把自己误标成 degraded）。
        CtrlPlane.refresh();
        Thread.sleep(30L);
        long cmdFiles;
        try (Stream<Path> stream = Files.list(dir)) {
            cmdFiles = stream.filter(path -> path.getFileName().toString().endsWith(".cmd.tsv"))
                    .count();
        }
        check("无 native 状态文件时 refresh 不主动 dump、mode 仍为 JAVA_FALLBACK",
                cmdFiles == 0L && CtrlPlane.mode() == CtrlPlane.Mode.JAVA_FALLBACK);

        long startedAt = System.nanoTime();
        boolean ok = CtrlPlane.setBool("anti_disarm", true);
        long elapsedMs = (System.nanoTime() - startedAt) / 1_000_000L;
        check("空目录下 setBool 返回 false", !ok);
        check("setBool 至少等满超时（>=120ms，实测 " + elapsedMs + "ms）", elapsedMs >= 120L);
        check("setBool 在合理时间内返回（<2000ms）", elapsedMs < 2000L);
        check("超时后 mode()==DEGRADED", CtrlPlane.mode() == CtrlPlane.Mode.DEGRADED);
        check("超时后 describeControl()==degraded",
                "degraded".equals(CtrlPlane.describeControl()));
        check("超时后 origin 回落为 java-fallback",
                "java-fallback".equals(CtrlPlane.origin()));
    }

    // ===================== 5. java-fallback =====================

    private static void testJavaFallback() {
        CtrlPlane.resetForTest();
        System.setProperty(CtrlPlane.PROP_ENABLED, "off");
        check("-Dstar_sword.ctrl=off 时 mode()==JAVA_FALLBACK",
                CtrlPlane.mode() == CtrlPlane.Mode.JAVA_FALLBACK);
        check("java-fallback 下 native 快照不可用（snapshotBool 返回 null，由 Java 兜底）",
                CtrlPlane.snapshotBool("attack_dispatch_hollow") == null
                        && CtrlPlane.snapshotBool("attack_remove_including_players") == null
                        && CtrlPlane.snapshotBool("anti_disarm") == null);
        check("java-fallback 下 describeControl()==java-fallback",
                "java-fallback".equals(CtrlPlane.describeControl()));
        check("java-fallback 下 origin==java-fallback",
                "java-fallback".equals(CtrlPlane.origin()));
        check("关闭后 setBool 不发命令、返回 false",
                !CtrlPlane.setBool("anti_disarm", true));
        System.setProperty(CtrlPlane.PROP_ENABLED, "true");
    }

    // ===================== 6. 危险区开关值不阻断编辑 =====================

    private static void testDangerousGate() throws Exception {
        Path dir = Files.createTempDirectory("ss-ctrl-gate-");
        System.setProperty(NativeCmdClient.PROP_DIR, dir.toString());
        System.setProperty(CtrlPlane.PROP_STATE, dir.resolve("mechanic.state.tsv").toString());
        System.setProperty(CtrlPlane.PROP_TIMEOUT_MS, "150");
        NativeCmdClient.reset();
        CtrlPlane.resetForTest();

        Files.writeString(dir.resolve("7.res.tsv"),
                "seq=7\ncmd=ctrl.dump\nok=1\n"
                        + "snapshot\t1\t9001\t3\t1700000001000\n"
                        + "ctrl\tattack_dispatch_hollow\tbool\t0\t1700000001000\tnative\n"
                        + "ctrl\tattack_dispatch_swapcontainer\tbool\t0\t1700000001000\tnative\n"
                        + "ctrl\tattack_remove_including_players\tbool\t0\t1700000001000\tnative\n",
                StandardCharsets.UTF_8);
        CtrlPlane.applySnapshotForTest(NativeCmdClient.readResult(7L));

        check("native 快照中三条危险开关为 false（默认关）",
                Boolean.FALSE.equals(CtrlPlane.snapshotBool("attack_dispatch_hollow"))
                        && Boolean.FALSE.equals(CtrlPlane.snapshotBool("attack_dispatch_swapcontainer"))
                        && Boolean.FALSE.equals(CtrlPlane.snapshotBool("attack_remove_including_players")));
        check("native 快照仍可读，模式判定不受编辑准入影响", CtrlPlane.isNative());

        String service = Files.readString(Path.of("src/main/java/cn/autoforged/star_sword_mod_1785589476/helper/MechanicService.java"), StandardCharsets.UTF_8);
        check("MechanicService 不再用 CtrlPlane/当前开关值做危险项编辑准入",
                !service.contains("CtrlPlane")
                        && !service.contains("native 闸门关闭"));
        check("MechanicService 仍保留 OP 与持剑校验",
                service.contains("hasPermissions(def.opLevel())")
                        && service.contains("isHoldingSword(player)"));
        String panel = Files.readString(Path.of("src/main/java/cn/autoforged/star_sword_mod_1785589476/client/gui/MechanicPanelScreen.java"), StandardCharsets.UTF_8);
        check("MechanicPanelScreen 不再用 gateAllows 额外灰掉危险项",
                !panel.contains("gateAllows")
                        && panel.contains("ClientMechanicState.editable(def.id)"));
        check("危险区开关值不再反向阻断编辑（native 快照为 false 不再是拒绝条件）",
                !service.contains("!CtrlPlane.gateAllows"));
    }

    // ===================== harness =====================

    private static void restore(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }

    private static void check(String name, boolean ok) {
        checks++;
        if (ok) {
            System.out.println("  ok " + checks + " - " + name);
        } else {
            failures++;
            System.out.println("  FAIL " + checks + " - " + name);
        }
    }

    private static void finish() {
        System.out.println();
        System.out.println("CtrlPlaneTest: " + checks + " checks, " + failures + " failure(s)");
        if (failures > 0) {
            System.out.println("CTRL PLANE TEST FAILED");
            System.exit(1);
        }
        System.out.println("CTRL PLANE TEST OK (" + checks + " checks)");
    }
}
