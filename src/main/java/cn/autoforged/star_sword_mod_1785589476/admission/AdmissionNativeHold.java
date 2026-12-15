package cn.autoforged.star_sword_mod_1785589476.admission;

import cn.autoforged.star_sword_mod_1785589476.dispatch.HollowStore;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Consumer;

/**
 * 3-4：把 AdmissionHold 里 V1（全类 hollow）持有的类同步给 native CFLH。
 *
 * <p>文件固定为 {@code <hollowdir>/admission.tsv}（native 读同目录同文件）：
 * <pre>
 * version 1
 * pid &lt;当前 JVM pid&gt;
 * keepclinit 0|1
 * class &lt;internal/name&gt;
 * ...
 * </pre>
 * native 在 ClassFileLoadHook 里每秒刷新；PID 不匹配或没有 class 行即整体失效。
 * V1 的标记进程内不可撤销，所以文件只增不减（当前进程内）。
 *
 * <p>纯 JDK；失败只记日志，不抛异常（native 只读文件，读写失败自然 fail-open）。
 */
public final class AdmissionNativeHold {

    public static final String FILE_NAME = "admission.tsv";
    public static final String PROP_DIR = HollowStore.PROP_DIR;

    private static volatile int lastCount = -1;
    private static volatile int lastKeep = -1;

    private AdmissionNativeHold() {
    }

    /** 当前 hollow 目录（与 HollowStore/native hollowdir 默认一致）。 */
    public static Path defaultDir() {
        try {
            String prop = System.getProperty(PROP_DIR);
            if (prop != null && !prop.isBlank()) {
                return Path.of(prop.trim());
            }
        } catch (Throwable ignored) {
            // fall through to default relative path
        }
        return Path.of(HollowStore.RELATIVE_DIR);
    }

    /** 当前所有 V1 持有的内部类名（排序、去重）。 */
    public static List<String> v1Classes() {
        List<String> out = new ArrayList<>();
        try {
            for (String name : AdmissionHold.heldNames()) {
                for (String marker : AdmissionHold.holders(name)) {
                    if (marker != null && marker.endsWith("|V1")) {
                        out.add(AdmissionHold.internalName(name));
                        break;
                    }
                }
            }
        } catch (Throwable ignored) {
            // no holds
        }
        Collections.sort(out);
        return out;
    }

    /**
     * 写 admission.tsv 并返回本次写入的 V1 类数；失败返回 -1。
     */
    public static int write(Path dir, boolean keepClinit) {
        if (dir == null) {
            return -1;
        }
        try {
            List<String> classes = v1Classes();
            Files.createDirectories(dir);
            StringBuilder out = new StringBuilder();
            out.append("version 1\n");
            out.append("pid ").append(ProcessHandle.current().pid()).append('\n');
            out.append("keepclinit ").append(keepClinit ? '1' : '0').append('\n');
            for (String name : classes) {
                if (name == null || name.isBlank()) {
                    continue;
                }
                out.append("class ").append(name.replace(' ', '_')).append('\n');
            }
            Path target = dir.resolve(FILE_NAME);
            Path tmp = dir.resolve(FILE_NAME + ".tmp-" + ProcessHandle.current().pid());
            Files.writeString(tmp, out.toString(), StandardCharsets.UTF_8);
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (Throwable t) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
            int count = classes.size();
            int previousCount = lastCount;
            int previousKeep = lastKeep;
            lastCount = count;
            lastKeep = keepClinit ? 1 : 0;
            if (previousCount != count || previousKeep != lastKeep) {
                logSinkAccept("admission.hold.sync path=" + target
                        + " classes=" + count + " keepclinit=" + (keepClinit ? 1 : 0)
                        + " v1=irreversible");
            }
            return count;
        } catch (Throwable t) {
            logSinkAccept("admission.hold.sync.fail reason=" + t.getClass().getSimpleName());
            return -1;
        }
    }

    /** 便捷入口：写默认目录；日志由调用方 sink 接收（可为 null）。 */
    public static int sync(boolean keepClinit, Consumer<String> log) {
        if (log != null) {
            LOG_SINK = log;
        }
        int count = write(defaultDir(), keepClinit);
        if (count < 0 && log != null) {
            try {
                log.accept("admission.hold.sync.fail path=" + defaultDir());
            } catch (Throwable ignored) {
                // never propagate
            }
        }
        return count;
    }

    private static void logSinkAccept(String line) {
        try {
            if (LOG_SINK != null) {
                LOG_SINK.accept(line);
            }
        } catch (Throwable ignored) {
            // logging must not break admission
        }
    }

    private static volatile Consumer<String> LOG_SINK;

    /** 供测试/运行期接线日志出口。 */
    public static void setLogSink(Consumer<String> sink) {
        LOG_SINK = sink;
    }

    /** 测试用：允许重复写同一份快照。 */
    public static void resetForTest() {
        lastCount = -1;
        lastKeep = -1;
        LOG_SINK = null;
    }
}
