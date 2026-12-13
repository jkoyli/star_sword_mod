import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * D 段 ctrl 控制面自测夹具（纯 JVM，不加载游戏/Forge）。
 *
 * <p>它只做三件事：把当前进程 pid 写到 {@code <work>/fixture.pid}（native 的 nativecmd
 * 文件通道按“写入者 pid == JVM pid”校验）、打印一行 STARTED，然后轮询
 * {@code <work>/exit} 直到自测脚本收尾。真正的命令文件由 PowerShell 侧写入，
 * 这样脚本可以在 JVM 存活期间改写状态文件并观察 200ms 级重载。
 */
public final class CtrlFixture {

    private CtrlFixture() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.err.println("usage: CtrlFixture <workDir>");
            System.exit(2);
        }
        Path work = Paths.get(args[0]).toAbsolutePath();
        Files.createDirectories(work);
        long pid = ProcessHandle.current().pid();
        Files.writeString(work.resolve("fixture.pid"), Long.toString(pid),
                StandardCharsets.UTF_8);
        System.out.println("CTRL_FIXTURE_STARTED pid=" + pid);
        System.out.flush();

        Path exit = work.resolve("exit");
        long deadline = System.currentTimeMillis() + 120_000L;
        while (System.currentTimeMillis() < deadline) {
            if (Files.exists(exit)) {
                break;
            }
            Thread.sleep(50L);
        }
        System.out.println("CTRL_FIXTURE_DONE");
        System.out.flush();
    }
}
