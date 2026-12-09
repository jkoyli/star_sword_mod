package starsword.selftest;

import com.sun.tools.attach.VirtualMachine;

/**
 * M5 自测的外部 "篡改" 进程：把一个 java agent jar 加载进目标 JVM。
 *
 * <p>必须独立进程：JVM 不允许 self-attach，所以由 run-watchdog-selftest.ps1 用
 * Start-Process 起一个独立的 java 进程，attach 目标 JVM 后 loadAgent 篡改 agent，
 * 篡改 agent 的 agentmain 在目标 JVM 内注册 ClassFileTransformer 并 retransform 目标类。
 *
 * <p>用法：{@code TamperAttachMain <pid> <agentJarPath> <agentArgs>}
 * 成功打印：{@code TAMPER OK pid=... attempt=...}
 */
public final class TamperAttachMain {

    private TamperAttachMain() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 3) {
            System.err.println("usage: TamperAttachMain <pid> <agentJarPath> <agentArgs>");
            System.exit(2);
        }
        String pid = args[0];
        String agentJar = args[1];
        String agentArgs = args[2];

        Exception last = null;
        for (int attempt = 1; attempt <= 10; attempt++) {
            VirtualMachine vm = null;
            try {
                vm = VirtualMachine.attach(pid);
                vm.loadAgent(agentJar, agentArgs);
                System.out.println("TAMPER OK pid=" + pid + " attempt=" + attempt);
                System.out.flush();
                return;
            } catch (Exception e) {
                last = e;
                System.err.println("TAMPER RETRY attempt=" + attempt
                        + " err=" + e.getClass().getSimpleName() + ": " + e.getMessage());
            } finally {
                if (vm != null) {
                    try {
                        vm.detach();
                    } catch (Exception ignore) {
                        // detach 失败不影响结论
                    }
                }
            }
            try {
                Thread.sleep(300L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            }
        }

        System.err.println("TAMPER FAILED: " + (last == null ? "unknown" : last.toString()));
        System.exit(1);
    }
}
