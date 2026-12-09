package starsword.selftest;

import com.sun.tools.attach.VirtualMachine;

/**
 * M0 自测的外部 attach 进程（纯 JDK Attach API）。
 *
 * 为什么必须是**外部进程**：JVMTI attach 不允许同一个 JVM 自附加（self-attach），
 * 所以由 run-m0-selftest.ps1 用 Start-Process 起一个独立的 java 进程来 attach 目标 JVM。
 *
 * 为什么用 loadAgentPath 而不是 loadAgentLibrary：
 *   Windows 上 loadAgentLibrary 走 System.loadLibrary 语义，传绝对路径时会报
 *   "Can't find dependent libraries"；loadAgentPath 才是"绝对路径加载"。
 *
 * 用法：AttachMain <pid> <agentPath> <options>
 * 成功打印：ATTACH OK pid=... attempt=...
 */
public final class AttachMain {

    private AttachMain() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 3) {
            System.err.println("usage: AttachMain <pid> <agentPath> <options>");
            System.exit(2);
        }
        String pid = args[0];
        String agentPath = args[1];
        String options = args[2];

        Exception last = null;
        for (int attempt = 1; attempt <= 10; attempt++) {
            VirtualMachine vm = null;
            try {
                vm = VirtualMachine.attach(pid);
                vm.loadAgentPath(agentPath, options);
                System.out.println("ATTACH OK pid=" + pid + " attempt=" + attempt);
                System.out.flush();
                return;
            } catch (Exception e) {
                last = e;
                System.err.println("ATTACH RETRY attempt=" + attempt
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

        System.err.println("ATTACH FAILED: " + (last == null ? "unknown" : last.toString()));
        System.exit(1);
    }
}
