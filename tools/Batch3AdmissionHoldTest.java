import cn.autoforged.star_sword_mod_1785589476.admission.AdmissionHold;
import cn.autoforged.star_sword_mod_1785589476.admission.AdmissionNativeHold;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** Batch 3-4 Java-side AdmissionHold -> admission.tsv snapshot checks. */
public final class Batch3AdmissionHoldTest {
    private static int checks;
    private static int failures;

    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory("ss-batch3-admission-");
        List<String> logs = new ArrayList<>();
        try {
            AdmissionNativeHold.resetForTest();
            AdmissionNativeHold.setLogSink(logs::add);
            AdmissionHold.hold("fixture/LateTarget", "ABCDEF012345", "V1");
            AdmissionHold.hold("fixture/Other", "ABCDEF012345", "V2");
            int count = AdmissionNativeHold.write(dir, false);
            check("write returns V1 class count", count == 1);
            String text = Files.readString(dir.resolve("admission.tsv"), StandardCharsets.UTF_8);
            check("tsv has version 1", text.contains("version 1"));
            check("tsv has current pid", text.contains("pid " + ProcessHandle.current().pid()));
            check("tsv keepclinit 0", text.contains("keepclinit 0"));
            check("tsv has V1 class", text.contains("class fixture/LateTarget"));
            check("tsv excludes V2-only class", !text.contains("fixture/Other"));
            check("log records v1=irreversible",
                    logs.stream().anyMatch(l -> l.contains("v1=irreversible")));
            check("log records classes=1", logs.stream().anyMatch(l -> l.contains("classes=1")));
            AdmissionNativeHold.write(dir, true);
            String text2 = Files.readString(dir.resolve("admission.tsv"), StandardCharsets.UTF_8);
            check("tsv keepclinit 1", text2.contains("keepclinit 1"));
            check("V1 marker remains held (executor never releases V1)",
                    AdmissionHold.heldCount() == 2 && AdmissionHold.isHeld("fixture/LateTarget"));
            check("V1 holder marker recorded",
                    AdmissionHold.holders("fixture/LateTarget").contains("abcdef012345|V1"));
        } finally {
            deleteTree(dir);
        }
        System.out.println((failures == 0 ? "[PASS] " : "[FAIL] ")
                + (checks - failures) + "/" + checks + " checks (Batch3AdmissionHoldTest)");
        if (failures != 0) {
            System.exit(1);
        }
    }

    private static void deleteTree(Path root) {
        try (var stream = Files.walk(root)) {
            stream.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (Throwable ignored) {
                    // best effort
                }
            });
        } catch (Throwable ignored) {
            // best effort
        }
    }

    private static void check(String name, boolean condition) {
        checks++;
        if (condition) {
            System.out.println("[ OK ] " + name);
        } else {
            failures++;
            System.out.println("[FAIL] " + name);
        }
    }
}
