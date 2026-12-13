import cn.autoforged.star_sword_mod_1785589476.dispatch.NativeCmdClient;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * B1 Java 侧（{@link NativeCmdClient}）的离线回归：文件格式 / 序号 / PID / 参数白名单 / 结果解析。
 *
 * <pre>
 * javac -encoding UTF-8 -cp build/classes/java/main -d build/tools-test tools/NativeCmdClientTest.java
 * java -cp "build/tools-test;build/classes/java/main" NativeCmdClientTest
 * </pre>
 */
public final class NativeCmdClientTest {

    private static int checks;
    private static int failures;

    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory("ss-nativecmd-");
        String oldDir = System.getProperty(NativeCmdClient.PROP_DIR);
        String oldEnabled = System.getProperty(NativeCmdClient.PROP_ENABLED);
        try {
            NativeCmdClient.reset();
            System.setProperty(NativeCmdClient.PROP_DIR, dir.toString());
            System.setProperty(NativeCmdClient.PROP_ENABLED, "true");

            defaultsAndFormat(dir);
            validation();
            sequence(dir);
            submitAndPid(dir);
            parseAndPoll(dir);
            ctrlRowsAndWait();
        } finally {
            restore(NativeCmdClient.PROP_DIR, oldDir);
            restore(NativeCmdClient.PROP_ENABLED, oldEnabled);
            NativeCmdClient.reset();
        }
        finish();
    }

    // ===================== 1. 默认值 / 文本格式 =====================

    private static void defaultsAndFormat(Path dir) {
        check("默认目录是 config/star_sword/nativecmd",
                NativeCmdClient.DEFAULT_DIR.equals("config/star_sword/nativecmd"));
        check("命令通道默认启用", NativeCmdClient.enabled());
        check("单条命令最多 50 类", NativeCmdClient.MAX_CLASSES == 50);

        String text = NativeCmdClient.formatCommand(4242L, "hollow", "com.example.A,com.example.B");
        String[] lines = text.split("\\R");
        check("第一行是 pid", lines[0].equals("pid=4242"));
        check("第二行是命令 + TAB 参数",
                lines[1].equals("hollow\tcom.example.A,com.example.B"));
        check("以换行结尾", text.endsWith("\n"));
        check("类清单去空白/去重",
                NativeCmdClient.splitClasses(" a.B , a.B ,c.D ").equals(List.of("a.B", "c.D")));
    }

    // ===================== 2. 参数白名单 =====================

    private static void validation() {
        check("合法 hollow", NativeCmdClient.validate("hollow",
                "com.example.mod.A,com.example.mod.B").isEmpty());
        check("平台类被拒（平台/我方一律拒绝）",
                NativeCmdClient.validate("hollow", "java.lang.String").startsWith("refused-class:"));
        check("我方类被拒",
                NativeCmdClient.validate("hollow",
                        "cn.autoforged.star_sword_mod_1785589476.client.PanicKey")
                        .startsWith("refused-class:"));
        check("非法类名被拒",
                NativeCmdClient.validate("hollow", "com/example/A").startsWith("bad-class:"));
        check("空类清单被拒", "no-class".equals(NativeCmdClient.validate("hollow", " , ")));
        StringBuilder many = new StringBuilder();
        for (int i = 0; i < 51; i++) {
            if (i > 0) {
                many.append(',');
            }
            many.append("com.example.C").append(i);
        }
        check("超过 50 类被拒", "too-many-classes".equals(
                NativeCmdClient.validate("hollow", many.toString())));
        check("未知命令被拒", "unknown-command".equals(NativeCmdClient.validate("reboot")));
        check("deepremove 需要 uuid + 模式",
                NativeCmdClient.validate("deepremove",
                        "123e4567-e89b-12d3-a456-426614174000", "KILLED").isEmpty()
                        && "bad-uuid".equals(NativeCmdClient.validate("deepremove", "x", "KILLED"))
                        && "bad-mode".equals(NativeCmdClient.validate("deepremove",
                        "123e4567-e89b-12d3-a456-426614174000", "DELETED")));
        check("swapcontainer 只接受 entities|sections",
                NativeCmdClient.validate("swapcontainer", "entities").isEmpty()
                        && NativeCmdClient.validate("swapcontainer", "sections").isEmpty()
                        && "bad-kind".equals(NativeCmdClient.validate("swapcontainer", "all")));
        check("rereg/status/panic 不接受参数",
                NativeCmdClient.validate("rereg").isEmpty()
                        && "args".equals(NativeCmdClient.validate("rereg", "x")));
    }

    // ===================== 3. 序号 =====================

    private static void sequence(Path dir) throws Exception {
        check("解析 cmd/res 文件序号",
                Long.valueOf(7L).equals(NativeCmdClient.sequenceOf("7.cmd.tsv"))
                        && Long.valueOf(9L).equals(NativeCmdClient.sequenceOf("9.res.tsv")));
        check("非命令文件不参与序号",
                NativeCmdClient.sequenceOf("notes.txt") == null
                        && NativeCmdClient.sequenceOf("x.cmd.tsv") == null);
        Files.writeString(dir.resolve("5.cmd.tsv"), "pid=1\nstatus\n", StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("99.res.tsv"), "pid=1\nok=1\n", StandardCharsets.UTF_8);
        check("下一个序号 = 目录内最大值 + 1",
                NativeCmdClient.nextSequence(dir) == 100L);
    }

    // ===================== 4. 下发 / PID =====================

    private static void submitAndPid(Path dir) throws Exception {
        long seq = NativeCmdClient.submit("status");
        check("submit 返回非 0 序号", seq > 0);
        Path file = dir.resolve(seq + ".cmd.tsv");
        check("命令文件已落盘", Files.isRegularFile(file));
        String text = Files.readString(file, StandardCharsets.UTF_8);
        check("首行 PID = 本进程", text.startsWith("pid=" + NativeCmdClient.currentPid() + "\n"));
        check("命令体正确", text.contains("\nstatus\n"));
        check("不残留 .tmp", !Files.exists(dir.resolve(seq + ".cmd.tsv.tmp")));
        check("被拒命令不落盘", NativeCmdClient.submit("hollow", "java.lang.String") == 0L);

        System.setProperty(NativeCmdClient.PROP_ENABLED, "false");
        check("关闭后 submit 返回 0", NativeCmdClient.submit("status") == 0L);
        System.setProperty(NativeCmdClient.PROP_ENABLED, "true");
    }

    // ===================== 5. 结果解析 / 轮询 =====================

    private static void parseAndPoll(Path dir) throws Exception {
        String text = "pid=100\n"
                + "seq=100\n"
                + "cmd=hollow\n"
                + "ok=1\n"
                + "count=2\n"
                + "done=1\n"
                + "failed=1\n"
                + "reason=\n"
                + "ms=37\n"
                + "class=com.example.mod.A\tok=1\treason=ok\tbytes=128\tundo=available\n"
                + "class=com.example.mod.B\tok=0\treason=unmodifiable\tundo=unavailable\n"
                + "garbage-without-equals\n";
        NativeCmdClient.Result result = NativeCmdClient.parseResult(100L, text);
        check("解析 seq/cmd", result.seq() == 100L && "hollow".equals(result.cmd()));
        check("解析 ok/count/done/failed/ms",
                result.ok() && result.count() == 2 && result.done() == 1
                        && result.failed() == 1 && result.tookMs() == 37L);
        check("解析逐类结果", result.classes().size() == 2
                && result.classes().get(0).ok()
                && "com.example.mod.A".equals(result.classes().get(0).className())
                && result.classes().get(0).bytes() == 128L
                && "available".equals(result.classes().get(0).undo()));
        check("坏类行被忽略（不抛异常）", result.classes().size() == 2);

        // 轮询：一条成功 + 一条失败。
        Files.writeString(dir.resolve("101.res.tsv"), "seq=101\ncmd=restore\nok=1\ncount=1\n"
                + "done=1\nfailed=0\nreason=\nms=5\nclass=com.example.mod.A\tok=1\treason=ok\n",
                StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("102.res.tsv"), "seq=102\ncmd=hollow\nok=0\ncount=1\n"
                + "done=0\nfailed=1\nreason=bad-command\n", StandardCharsets.UTF_8);
        NativeCmdClient.poll();
        List<String> status = NativeCmdClient.statusLines();
        String joined = String.join("\n", status);
        check("轮询回收成功结果", joined.contains("cmd=restore") && joined.contains("ok=1"));
        check("轮询回收失败结果", joined.contains("cmd=hollow") && joined.contains("bad-command"));
        check("状态行含目录与计数",
                joined.contains("nativecmd: enabled=1") && joined.contains("done=1")
                        && joined.contains("failed=1"));
        NativeCmdClient.poll();
        check("重复轮询不重复计数（按序号去重）",
                NativeCmdClient.statusLines().stream()
                        .filter(line -> line.contains("cmd=restore")).count() == 1);
    }

    // ===================== 6. ctrl 原始行 / 读取 / 等待 =====================

    private static void ctrlRowsAndWait() throws Exception {
        check("ctrl.set 参数通过校验",
                NativeCmdClient.validate("ctrl.set", "attack_dispatch_hollow", "1").isEmpty()
                        && NativeCmdClient.validate("ctrl.set", "attack_area_radius", "128.0").isEmpty());
        check("ctrl.set 拒绝坏 id / 坏 value",
                "args".equals(NativeCmdClient.validate("ctrl.set", "only-id"))
                        && "bad-id".equals(NativeCmdClient.validate("ctrl.set", "Bad-ID", "1"))
                        && "bad-value".equals(NativeCmdClient.validate("ctrl.set", "anti_disarm", "NaN"))
                        && "bad-value".equals(NativeCmdClient.validate("ctrl.set", "anti_disarm", "x")));
        check("ctrl.get / ctrl.dump 参数校验",
                NativeCmdClient.validate("ctrl.get", "anti_disarm").isEmpty()
                        && "args".equals(NativeCmdClient.validate("ctrl.get"))
                        && NativeCmdClient.validate("ctrl.dump").isEmpty()
                        && "args".equals(NativeCmdClient.validate("ctrl.dump", "x")));

        Path dir = Files.createTempDirectory("ss-nativecmd-ctrl-");
        System.setProperty(NativeCmdClient.PROP_DIR, dir.toString());
        String text = "pid=1\nseq=50\ncmd=ctrl.dump\nok=1\ncount=1\n"
                + "snapshot\t1\t77\t1\t1700000000000\n"
                + "ctrl\tanti_disarm\tbool\t1\t1700000000000\tnative\n"
                + "class=com.example.mod.A\tok=1\treason=ok\n";
        Files.writeString(dir.resolve("50.res.tsv"), text, StandardCharsets.UTF_8);

        NativeCmdClient.Result parsed = NativeCmdClient.parseResult(50L, text);
        check("parseResult 收集非 k=v / 非 class= 的原始行",
                parsed.rows().size() == 2
                        && parsed.rows().get(0).startsWith("snapshot\t")
                        && parsed.rows().get(1).startsWith("ctrl\t"));
        check("原始行不混入 class= 行", parsed.classes().size() == 1
                && parsed.rows().stream().noneMatch(row -> row.startsWith("class=")));
        NativeCmdClient.Result compat = new NativeCmdClient.Result(
                1L, "x", true, 1, 1, 0, "", 1L, List.of(), "");
        check("旧 10 参数 Result 构造仍可用（rows 为空）", compat.rows().isEmpty());

        NativeCmdClient.Result read = NativeCmdClient.readResult(50L);
        check("readResult 读取 <seq>.res.tsv", read != null && read.rows().size() == 2);
        check("readResult 对不存在的序号返回 null", NativeCmdClient.readResult(9999L) == null);
        NativeCmdClient.Result awaited = NativeCmdClient.awaitResult(50L, 500L);
        check("awaitResult 对已存在的结果立即返回", awaited != null && awaited.rows().size() == 2);

        long startNs = System.nanoTime();
        NativeCmdClient.Result missing = NativeCmdClient.awaitResult(9999L, 60L);
        long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
        check("awaitResult 超时返回 null（约 60ms，实测 " + elapsedMs + "ms）",
                missing == null && elapsedMs >= 30L && elapsedMs < 1000L);

        Thread writer = new Thread(() -> {
            try {
                Thread.sleep(80L);
                Files.writeString(dir.resolve("51.res.tsv"),
                        "seq=51\ncmd=ctrl.get\nok=1\n"
                                + "ctrl\tanti_disarm\tbool\t1\t1700000000000\tnative\n",
                        StandardCharsets.UTF_8);
            } catch (Exception ignored) {
                // 测试线程失败会在下面的断言里暴露
            }
        }, "ss-test-result-writer");
        writer.setDaemon(true);
        writer.start();
        NativeCmdClient.Result delayed = NativeCmdClient.awaitResult(51L, 2_000L);
        writer.join(2_000L);
        check("awaitResult 每 20ms 轮询到稍后出现的结果",
                delayed != null && delayed.rows().size() == 1);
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
        System.out.println("NativeCmdClientTest: " + checks + " checks, " + failures + " failure(s)");
        if (failures > 0) {
            System.out.println("NATIVE CMD CLIENT TEST FAILED");
            System.exit(1);
        }
        System.out.println("NATIVE CMD CLIENT TEST OK (" + checks + " checks)");
    }
}
