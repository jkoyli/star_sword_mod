package starsword.selftest;

import java.nio.file.Files;
import java.nio.file.Path;

/** P4 Native Hook v1 离线目标 JVM：加载夹具后按场景真实调用受管入口。 */
public final class GuardTarget {
    private GuardTarget() {
    }

    public static void main(String[] args) throws Exception {
        String scenario = args.length > 0 ? args[0] : "f5";
        Path go = Path.of(args.length > 1 ? args[1] : "go");
        String mode = args.length > 2 ? args[2] : "report";
        String fixture = System.getProperty("ss.fixture.dll", "");
        if (!fixture.isEmpty()) {
            System.load(fixture);
        }
        System.out.println("PID=" + ProcessHandle.current().pid());
        System.out.println("READY");
        System.out.flush();

        long deadline = System.currentTimeMillis() + 60000L;
        while (!Files.exists(go) && System.currentTimeMillis() < deadline) {
            Thread.sleep(50L);
        }
        // 等 policy.state.tsv 被 native 200ms 轮询读入，避免把默认 report 误当目标档位。
        Thread.sleep(1500L);

        if ("f1".equals(scenario)) {
            runF1(mode);
        } else {
            runF5(mode);
        }
        // 留出时间让 native 状态线程（1s 周期）写入最新计数，脚本在退出前读取。
        Thread.sleep(2500L);
        System.out.println("DONE");
        System.out.flush();
    }

    private static void runF1(String mode) {
        int self = GuardFixture.selfEnvCall();
        int first = GuardFixture.secondEnvLoadedClasses();
        int last = first;
        for (int i = 0; i < 100; i++) {
            last = GuardFixture.secondEnvLoadedClasses();
        }
        int selfVerdict = GuardFixture.jvlVerdict("GetLoadedClasses",
                "starsword_jvmti.dll", "C:/tmp/starsword_jvmti/starsword_jvmti.dll", mode);
        int platformVerdict = GuardFixture.jvlVerdict("GetLoadedClasses",
                "jvm.dll", "C:/Java/jdk-17/bin/server/jvm.dll", mode);
        int unknownVerdict = GuardFixture.jvlVerdict("GetLoadedClasses", "", "", mode);
        int foreignVerdict = GuardFixture.jvlVerdict("GetLoadedClasses",
                "evil.dll", "C:/tmp/foreign-tool/evil.dll", mode);
        int selfModuleVerdict = GuardFixture.jvlVerdict("GetLoadedClasses",
                "starsword_jvmti.dll", "C:/tmp/starsword_jvmti/starsword_jvmti.dll", mode);
        System.out.println("F1 self=" + self + " second=" + first + " last=" + last
                + " selfVerdict=" + selfVerdict + " platformVerdict=" + platformVerdict
                + " unknownVerdict=" + unknownVerdict + " foreignVerdict=" + foreignVerdict
                + " selfModuleVerdict=" + selfModuleVerdict);
        System.out.flush();
    }

    private static void runF5(String mode) {
        int env = GuardFixture.getEnvCall();
        int apc = GuardFixture.queueUserApc();
        int unknown = GuardFixture.unknownQueueUserApc();
        int hookFail = GuardFixture.hookFail();
        int selfVerdict = GuardFixture.injectVerdict("queue_user_apc",
                "starsword_jvmti.dll", "C:/tmp/starsword_jvmti/starsword_jvmti.dll", mode);
        int platformVerdict = GuardFixture.injectVerdict("get_env",
                "jvm.dll", "C:/Java/jdk-17/bin/server/jvm.dll", mode);
        int unknownVerdict = GuardFixture.injectVerdict("queue_user_apc", "", "", mode);
        int outOfScopeVerdict = GuardFixture.injectVerdict("agent_on_attach",
                "tool.jar", "C:/tools/libraries/tool.jar", mode);
        int reportVerdict = GuardFixture.injectVerdict("queue_user_apc",
                "evil.dll", "C:/tmp/mods/evil.dll", mode);
        GuardFixture.markSelfThread(true);
        int selfThreadApc = GuardFixture.queueUserApc();
        GuardFixture.markSelfThread(false);
        System.out.println("F5 env=" + env + " apc=" + apc + " unknown=" + unknown
                + " selfThreadApc=" + selfThreadApc + " hookFail=" + hookFail
                + " selfVerdict=" + selfVerdict + " platformVerdict=" + platformVerdict
                + " unknownVerdict=" + unknownVerdict + " outOfScopeVerdict=" + outOfScopeVerdict
                + " reportVerdict=" + reportVerdict);
        System.out.flush();
    }
}
