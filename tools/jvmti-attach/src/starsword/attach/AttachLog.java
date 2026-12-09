package starsword.attach;

import java.io.PrintStream;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * attach 器的独立日志：控制台回显 + 独立文件。
 *
 * <h2>为什么不写游戏日志</h2>
 * <p>attach 器是<b>进程外工具</b>，运行在自己的 JVM 里，看不到游戏/启动器的日志框架；
 * 而且排查"注入到哪一步失败"必须在游戏日志之外有一份自己的记录（延续 {@code agent/}
 * 里 {@code AgentLog} 的做法）。目标 JVM 侧由 native agent 写自己的日志
 * （默认 {@code starsword_jvmti.log}），两份日志用 pid / 时间戳对齐。
 *
 * <h2>格式</h2>
 * <pre>
 * 2026-06-01 12:00:00.123 [INFO ] [starsword-attach] 消息
 * </pre>
 * <p>文件固定 UTF-8（Windows 控制台可能是 GBK，文件不受影响）；文件采用追加模式，
 * 每次运行写一行 {@code ===== starsword-attach session ... =====} 分隔。
 *
 * <p>纯 JDK，无第三方依赖。
 */
public final class AttachLog implements AutoCloseable {

    private static final String PREFIX = "[starsword-attach]";

    private static final DateTimeFormatter TIME_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");

    private final PrintWriter file;
    private final PrintStream out;
    private final PrintStream err;
    private final Path filePath;

    private AttachLog(PrintWriter file, PrintStream out, PrintStream err, Path filePath) {
        this.file = file;
        this.out = out;
        this.err = err;
        this.filePath = filePath;
    }

    /**
     * 打开日志。文件打不开不算致命：降级为"只输出控制台"，但必须把原因说出来（绝不静默）。
     *
     * @param path 日志文件路径（父目录会被创建）
     * @param out  普通输出流（一般 {@code System.out}）
     * @param err  错误输出流（一般 {@code System.err}）
     */
    public static AttachLog open(Path path, PrintStream out, PrintStream err) {
        PrintWriter writer = null;
        try {
            Path absolute = path.toAbsolutePath().normalize();
            Path parent = absolute.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            writer = new PrintWriter(Files.newBufferedWriter(absolute,
                    StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND), true);
            writer.println("===== starsword-attach session " + now() + " =====");
        } catch (Throwable t) {
            if (err != null) {
                err.println(PREFIX + " 无法打开日志文件 " + path + ": " + Diag.describe(t)
                        + "；后续只输出到控制台");
            }
            writer = null;
        }
        return new AttachLog(writer, out, err, path);
    }

    public Path filePath() {
        return filePath;
    }

    public void info(String message) {
        write("INFO ", message, false);
    }

    public void warn(String message) {
        write("WARN ", message, true);
    }

    public void error(String message) {
        write("ERROR", message, true);
    }

    private synchronized void write(String level, String message, boolean toErr) {
        String line = now() + " [" + level + "] " + PREFIX + " " + message;
        if (file != null) {
            file.println(line);
        }
        PrintStream stream = toErr ? err : out;
        if (stream != null) {
            stream.println(line);
        }
    }

    private static String now() {
        return LocalDateTime.now().format(TIME_FORMAT);
    }

    @Override
    public synchronized void close() {
        if (file != null) {
            file.flush();
            file.close();
        }
    }
}
