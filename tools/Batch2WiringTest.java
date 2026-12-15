import cn.autoforged.star_sword_mod_1785589476.agent.ExitBlock;
import cn.autoforged.star_sword_mod_1785589476.agent.PolicyStateView;
import cn.autoforged.star_sword_mod_1785589476.guard.GuardSupport;
import cn.autoforged.star_sword_mod_1785589476.policy.PolicyCatalog;
import cn.autoforged.star_sword_mod_1785589476.policy.PolicyDocument;
import cn.autoforged.star_sword_mod_1785589476.policy.PolicyResolver;
import cn.autoforged.star_sword_mod_1785589476.policy.PolicyStore;
import cn.autoforged.star_sword_mod_1785589476.policyeditor.StartupArgs;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Comparator;
import java.util.stream.Stream;

/**
 * 批次 2 接线自测：gameDir 解析、agent policy.state 热读、机制编辑器实例 launchGameDir、
 * restart 启动参数、GuardSupport sink。
 */
public final class Batch2WiringTest {

    private static int checks;
    private static int failures;

    public static void main(String[] args) {
        Path root = null;
        try {
            root = Files.createTempDirectory("ss-batch2-");
            commandLineGameDirChecks();
            policyGameDirChecks(root.resolve("policy"));
            agentPolicyStateChecks(root.resolve("agent"));
            mechanicInstanceGameDirChecks(root.resolve("hmcl"));
            startupArgsRestartChecks(root.resolve("args"));
            guardSupportSinkChecks();
        } catch (Throwable error) {
            failures++;
            System.out.println("[FAIL] 未捕获异常: " + error);
            error.printStackTrace(System.out);
        } finally {
            if (root != null) {
                deleteTree(root);
            }
        }
        System.out.println((failures == 0 ? "[PASS] " : "[FAIL] ")
                + (checks - failures) + "/" + checks + " checks (Batch2WiringTest)");
        if (failures > 0) {
            System.exit(1);
        }
    }

    private static void commandLineGameDirChecks() {
        String cmd = "cpw.mods.bootstraplauncher.BootstrapLauncher --launchTarget forgeclient"
                + " --gameDir \"C:\\Games\\My Instance\" --assetsDir C:\\assets";
        eq("sun.java.command 引号路径", "C:\\Games\\My Instance",
                PolicyStore.gameDirFromCommand(cmd));
        eq("sun.java.command = 形式", "/tmp/game",
                PolicyStore.gameDirFromCommand("Main --gameDir=/tmp/game"));
        eq("sun.java.command 缺省", null, PolicyStore.gameDirFromCommand("Main --foo bar"));
        eq("agent 侧解析一致", "C:\\Games\\My Instance",
                PolicyStateView.gameDirFromCommand(cmd));
    }

    private static void policyGameDirChecks(Path root) throws Exception {
        Path game = root.resolve("game");
        Files.createDirectories(game.resolve("config/star_sword"));
        Files.writeString(game.resolve("config/star_sword/policy.json"),
                "{\"version\":1,\"mode\":\"coexist\",\"override\":{\"exitblock\":\"scan\"}}",
                StandardCharsets.UTF_8);
        String oldDir = System.getProperty("user.dir");
        String oldCommand = System.getProperty("sun.java.command");
        String oldPolicyDir = System.getProperty(PolicyStore.DIR_PROPERTY);
        try {
            System.setProperty("user.dir", root.resolve("other").toString());
            System.setProperty(PolicyStore.DIR_PROPERTY, game.resolve("config/star_sword").toString());
            System.setProperty("sun.java.command", "Main --gameDir \"" + game + "\"");
            eq("policy.dir 显式优先", game.resolve("config/star_sword").toAbsolutePath().normalize(),
                    PolicyStore.defaultConfigDir().toAbsolutePath().normalize());
            System.clearProperty(PolicyStore.DIR_PROPERTY);
            eq("无 policy.dir 时从 --gameDir 取游戏目录",
                    game.toAbsolutePath().normalize(), PolicyStore.resolveGameDir());
            eq("来源标记", "sun.java.command:--gameDir", PolicyStore.gameDirSource());
            PolicyStore store = new PolicyStore(game.resolve("config/star_sword"));
            PolicyStore.LoadResult loaded = store.load();
            eq("旧 scan 迁移为 log", "log", loaded.resolved().value("exitblock"));
            check("迁移 diff reason", loaded.diffs().stream().anyMatch(d ->
                    "exitblock".equals(d.id()) && "scan".equals(d.declared())
                            && "log".equals(d.effective()) && "deprecated-scan".equals(d.reason())));
        } finally {
            restore("user.dir", oldDir);
            restore("sun.java.command", oldCommand);
            restore(PolicyStore.DIR_PROPERTY, oldPolicyDir);
        }
    }

    private static void agentPolicyStateChecks(Path root) throws Exception {
        Path dir = root.resolve("state");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve(PolicyStateView.STATE_FILE),
                "exitblock\tblock\ns3\tenforce\ndeathtrap.counter\thollow\n",
                StandardCharsets.UTF_8);
        String oldPolicyDir = System.getProperty(PolicyStateView.DIR_PROPERTY);
        String oldMode = System.getProperty(ExitBlock.PROP_MODE);
        try {
            System.setProperty(PolicyStateView.DIR_PROPERTY, dir.toString());
            System.setProperty(ExitBlock.PROP_MODE, "off");
            PolicyStateView.reloadNow();
            eq("agent 读 policy.state exitblock", "block", ExitBlock.current().name().toLowerCase());
            eq("policy.state 高于 -D", "block", PolicyStateView.value("exitblock"));
            eq("s3 热读值", "enforce", PolicyStateView.value("s3"));
            Path stateFile = PolicyStateView.stateFile();
            check("state 路径 = policy.dir/policy.state.tsv",
                    stateFile.toAbsolutePath().normalize()
                            .equals(dir.resolve(PolicyStateView.STATE_FILE).toAbsolutePath().normalize()));
        } finally {
            restore(PolicyStateView.DIR_PROPERTY, oldPolicyDir);
            restore(ExitBlock.PROP_MODE, oldMode);
        }
    }

    private static void mechanicInstanceGameDirChecks(Path root) throws Exception {
        Path isolated = root.resolve("versions/isolated");
        Path shared = root.resolve("versions/shared");
        Files.createDirectories(isolated.resolve("mods"));
        Files.createDirectories(isolated.resolve(".hmcl"));
        Files.createDirectories(shared.resolve("mods"));
        Files.createDirectories(root.resolve("mods"));
        Class<?> instance = Class.forName(
                "cn.autoforged.star_sword_mod_1785589476.editor.Instance");
        Method scan = instance.getDeclaredMethod("scan", Path.class);
        scan.setAccessible(true);
        List<?> list = (List<?>) scan.invoke(null, root);
        Object isolatedObj = find(list, "isolated");
        Object sharedObj = find(list, "shared");
        check("识别隔离/非隔离两个实例", isolatedObj != null && sharedObj != null);
        if (isolatedObj != null) {
            Path launch = (Path) field(isolatedObj, "launchGameDir");
            check("隔离实例 gameDir=实例目录",
                    launch.toAbsolutePath().normalize().equals(isolated.toAbsolutePath().normalize()));
        }
        if (sharedObj != null) {
            Path launch = (Path) field(sharedObj, "launchGameDir");
            check("非隔离实例 gameDir=HMCL 根目录",
                    launch.toAbsolutePath().normalize().equals(root.toAbsolutePath().normalize()));
            Method configMethod = instance.getDeclaredMethod("configDir");
            configMethod.setAccessible(true);
            Path config = (Path) configMethod.invoke(sharedObj);
            check("非隔离实例配置写根 config",
                    config.toAbsolutePath().normalize()
                            .equals(root.resolve("config").toAbsolutePath().normalize()));
        }
    }

    private static void startupArgsRestartChecks(Path root) throws Exception {
        Path game = root.resolve("game");
        Files.createDirectories(game);
        Path jar = root.resolve("agent.jar");
        Path dll = root.resolve("starsword_jvmti.dll");
        Files.writeString(jar, "jar", StandardCharsets.UTF_8);
        Files.writeString(dll, "dll", StandardCharsets.UTF_8);
        String oldJar = System.getProperty(StartupArgs.AGENT_JAR_PROPERTY);
        String oldDll = System.getProperty(StartupArgs.NATIVE_LIB_PROPERTY);
        try {
            System.setProperty(StartupArgs.AGENT_JAR_PROPERTY, jar.toString());
            System.setProperty(StartupArgs.NATIVE_LIB_PROPERTY, dll.toString());
            PolicyDocument doc = PolicyDocument.defaults();
            PolicyResolver.Result resolved = PolicyResolver.resolve(doc);
            StartupArgs.Plan plan = StartupArgs.build(game, resolved);
            String text = plan.text();
            check("restart 参数含 attachguard=block",
                    text.contains("-Dstar_sword.attachguard=block")
                            && text.contains("attachguard=block"));
            check("restart 参数含 jvmtilock.mode=error",
                    text.contains("-Dstar_sword.jvmtilock.mode=error")
                            && text.contains("jvmtilock=error"));
            check("restart 参数含 exitblock=log",
                    text.contains("-Dstar_sword.exitblock=log"));
            check("restart 参数含 pluginguard/daemon",
                    text.contains("-Dstar_sword.pluginguard=report")
                            && text.contains("-Dstar_sword.daemon=on"));
            check("agentpath 含 native 默认基线",
                    plan.first().contains("-agentpath:") && plan.first().contains("attachguard=block")
                            && plan.first().contains("jvmtilock=error"));
            check("javaagent 含 exitblock 选项",
                    text.contains("-javaagent:") && text.contains("exitblock=log"));
        } finally {
            restore(StartupArgs.AGENT_JAR_PROPERTY, oldJar);
            restore(StartupArgs.NATIVE_LIB_PROPERTY, oldDll);
        }
    }

    private static void guardSupportSinkChecks() {
        List<String> lines = new ArrayList<>();
        GuardSupport.setSink(lines::add);
        GuardSupport.emit("injectguard.report", "point=NT_CREATE_THREAD caller=fixture");
        GuardSupport.emit("libguard.report", "path=x.dll");
        check("GuardSupport sink 落盘两条", lines.size() == 2
                && lines.get(0).startsWith("injectguard.report ")
                && lines.get(1).startsWith("libguard.report "));
        GuardSupport.resetSinkForTest();
        GuardSupport.emit("injectguard.report", "point=after-reset");
        check("reset 后 noop", lines.size() == 2);
    }

    private static Object find(List<?> list, String name) throws Exception {
        for (Object item : list) {
            Object value = field(item, "name");
            if (name.equals(value)) {
                return item;
            }
        }
        return null;
    }

    private static Object field(Object target, String name) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }

    private static void restore(String key, String old) {
        if (old == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, old);
        }
    }

    private static void check(String name, boolean ok) {
        checks++;
        if (!ok) {
            failures++;
            System.out.println("[FAIL] " + name);
        }
    }

    private static void eq(String name, Object expected, Object actual) {
        check(name + " (expected=" + expected + ", actual=" + actual + ")",
                expected == null ? actual == null : expected.equals(actual));
    }

    private static void deleteTree(Path root) {
        try (Stream<Path> stream = Files.walk(root)) {
            stream.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (Exception ignored) {
                    // best effort
                }
            });
        } catch (Exception ignored) {
            // best effort
        }
    }
}
