package starsword.patch;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Runs the JDK's own {@code javap} against a patched {@code .class} file and asserts the target
 * method really disassembles to {@code <const>; ireturn}. This is the "second pair of eyes"
 * verifier required by the task (the first being {@link Patcher#validatePatchedClass}).
 */
public final class JavapRunner {
    private static final Pattern INSTRUCTION =
            Pattern.compile("^\\s*(\\d+):\\s+([a-z][a-z0-9_]*)(?:\\s+([^/\\s]+))?.*$");

    private JavapRunner() {
    }

    /** Locate javap: java.home, JAVA_HOME, then the pinned local JDK 17 path, then PATH. */
    public static String findJavap() {
        return findTool("javap");
    }

    /** Locate a JDK tool ({@code javap}/{@code javac}): java.home, JAVA_HOME, pinned path, then PATH. */
    public static String findTool(String base) {
        List<String> candidates = new ArrayList<>();
        String javaHome = System.getProperty("java.home");
        if (javaHome != null && !javaHome.isEmpty()) {
            candidates.add(Path.of(javaHome, "bin", exe(base)).toString());
        }
        String envHome = System.getenv("JAVA_HOME");
        if (envHome != null && !envHome.isEmpty()) {
            candidates.add(Path.of(envHome, "bin", exe(base)).toString());
        }
        candidates.add("C:\\Program Files\\Microsoft\\jdk-17.0.11.9-hotspot\\bin\\" + exe(base));
        for (String c : candidates) {
            if (Files.isRegularFile(Path.of(c))) {
                return c;
            }
        }
        return base; // rely on PATH; failure is reported by the caller
    }

    private static String exe(String base) {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        return os.contains("win") ? base + ".exe" : base;
    }

    /** Run {@code javap -c -p <file>}, return UTF-8 decoded output lines. */
    public static List<String> disassemble(Path classFile) {
        String javap = findJavap();
        ProcessBuilder pb = new ProcessBuilder(javap, "-c", "-p", classFile.toAbsolutePath().toString());
        pb.redirectErrorStream(true);
        ByteArrayOutputStream sink = new ByteArrayOutputStream();
        int exit;
        try {
            Process proc = pb.start();
            try (InputStream in = proc.getInputStream()) {
                in.transferTo(sink);
            }
            exit = proc.waitFor();
        } catch (IOException e) {
            throw new PatchException(6, "cannot run javap (" + javap + "): " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new PatchException(6, "javap interrupted", e);
        }
        String text = sink.toString(StandardCharsets.UTF_8);
        if (exit != 0) {
            throw new PatchException(6, "javap failed (exit " + exit + ") on " + classFile + ":\n" + text);
        }
        if (text.contains("Error:") || text.contains("error:")) {
            throw new PatchException(6, "javap error output on " + classFile + ":\n" + text);
        }
        List<String> lines = new ArrayList<>();
        for (String line : text.split("\\R", -1)) {
            lines.add(line);
        }
        return lines;
    }

    /**
     * Assert that method {@code methodName} in the javap output has exactly the expected
     * instruction sequence. Throws {@link PatchException} exit 6 otherwise.
     */
    public static void assertMethodBody(List<String> javapLines, String classLabel, String methodName,
                                        List<String> expectedInstructions) {
        int sig = findMethodBlock(javapLines, methodName);
        if (sig < 0) {
            throw new PatchException(6, "javap shows no method '" + methodName + "' in " + classLabel);
        }
        List<String> actual = new ArrayList<>();
        for (int i = sig + 1; i < javapLines.size(); i++) {
            String line = javapLines.get(i);
            Matcher m = INSTRUCTION.matcher(line);
            if (m.matches()) {
                String instr = m.group(2);
                if (m.group(3) != null && !m.group(3).startsWith("//")) {
                    instr = instr + " " + m.group(3).trim();
                }
                actual.add(normalize(instr));
                continue;
            }
            if (!line.trim().isEmpty() && line.trim().startsWith("Code:")) {
                continue;
            }
            if (line.trim().isEmpty()) {
                break;
            }
        }
        List<String> expected = new ArrayList<>();
        for (String e : expectedInstructions) {
            expected.add(normalize(e));
        }
        if (!actual.equals(expected)) {
            throw new PatchException(6, "javap body mismatch for " + classLabel + "#" + methodName
                    + ": actual=" + actual + " expected=" + expected);
        }
    }

    /** Find the javap signature line for a method (not an instruction/comment line). */
    private static int findMethodBlock(List<String> lines, String methodName) {
        String needle = methodName + "(";
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            String t = line.trim();
            if (t.isEmpty() || Character.isDigit(t.charAt(0)) || t.startsWith("//")) {
                continue;
            }
            if (t.contains(needle) && t.endsWith(";")) {
                return i;
            }
        }
        return -1;
    }

    private static String normalize(String s) {
        return s.trim().replaceAll("\\s+", " ");
    }
}
