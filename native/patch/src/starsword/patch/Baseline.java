package starsword.patch;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Frozen version fingerprint table for the offline patch tool.
 *
 * <p>{@code baseline.tsv} is the canonical, committed file. It is a UTF-8 TSV with comment lines:
 *
 * <pre>
 * # star_sword offline patch baseline v1
 * # sourceKind=jar|classes
 * # sourceDir=...              (only for sourceKind=classes; absolute dump dir)
 * # sourceSha256=...           (jar SHA-256 or composite dump fingerprint)
 * # jarFileName=example.jar
 * # jarSize=415401
 * # jarSha256=...
 * [class]  internalName  classSha256
 * [method] internalName  methodName  descriptor  methodSha256  codeLength  accessFlags
 * </pre>
 *
 * <p>The {@code sourceKind}/{@code sourceDir}/{@code sourceSha256} lines were added for the runtime
 * byte workflow; old baselines without them still load (they are treated as {@code sourceKind=jar}).
 * The actual version lock is always the per-class {@code [class]} SHA-256, never the source fingerprint.
 *
 * <p>The patch refuses to run (exit code 3) when a target class's whole-class SHA-256 differs
 * from the baseline, and refuses (exit code 4) when a target method is missing or its method
 * fingerprint differs.
 */
public final class Baseline {
    public static final String MAGIC = "star_sword offline patch baseline v1";
    public static final int FORMAT_VERSION = 1;

    public String jarFileName = "";
    public long jarSize = -1;
    public String jarSha256 = "";

    /** {@code "jar"} (development artifact) or {@code "classes"} (runtime dump directory). */
    public String sourceKind = "jar";
    /** Absolute classes directory, only meaningful when {@link #sourceKind} is {@code classes}. */
    public String sourceDir = "";
    /** Source fingerprint: jar SHA-256 or the composite dump-directory SHA-256. */
    public String sourceSha256 = "";

    /** dotted internal class name -> whole-class SHA-256 hex. */
    public final Map<String, String> classSha256 = new LinkedHashMap<>();

    /** method key (see {@link #methodKey}) -> entry. */
    public final Map<String, MethodEntry> methods = new LinkedHashMap<>();

    public static final class MethodEntry {
        public final String internalName;
        public final String name;
        public final String descriptor;
        public final String fingerprintHex;
        public final int codeLength;
        public final int accessFlags;

        public MethodEntry(String internalName, String name, String descriptor, String fingerprintHex,
                           int codeLength, int accessFlags) {
            this.internalName = internalName;
            this.name = name;
            this.descriptor = descriptor;
            this.fingerprintHex = fingerprintHex;
            this.codeLength = codeLength;
            this.accessFlags = accessFlags;
        }
    }

    public static String methodKey(String internalName, String methodName, String descriptor) {
        return internalName + "#" + methodName + descriptor;
    }

    public String classSha(String internalName) {
        return classSha256.get(internalName);
    }

    public MethodEntry method(String internalName, String methodName, String descriptor) {
        return methods.get(methodKey(internalName, methodName, descriptor));
    }

    /** Best available source fingerprint ({@link #sourceSha256}, falling back to {@link #jarSha256}). */
    public String sourceFingerprint() {
        return sourceSha256 == null || sourceSha256.isEmpty() ? jarSha256 : sourceSha256;
    }

    // ------------------------------------------------------------------
    // Build from a class source (jar or loose-class directory)
    // ------------------------------------------------------------------

    public static Baseline build(ClassSource source, List<TargetSpec> targets) {
        Baseline b = new Baseline();
        b.sourceKind = source.kind();
        b.sourceSha256 = source.sha256();
        if (source instanceof Jar jar) {
            b.jarFileName = jar.file.getFileName().toString();
            b.jarSize = jar.size;
            b.jarSha256 = jar.sha256;
        } else {
            // loose-class dump: there is no jar, keep the fields informative only
            b.jarFileName = source.fileName();
            b.jarSize = -1;
            b.jarSha256 = "";
            b.sourceDir = source.location();
        }
        Map<String, List<TargetSpec>> grouped = TargetSpec.groupByClass(targets);
        for (Map.Entry<String, List<TargetSpec>> e : grouped.entrySet()) {
            String internalName = e.getKey();
            byte[] classBytes = source.readClass(internalName);
            ClassFileLite cf = ClassFileLite.parse(classBytes);
            if (!cf.internalName.equals(internalName)) {
                throw new PatchException(7, "source entry for " + internalName + " contains class "
                        + cf.internalName + " (baseline build)");
            }
            b.classSha256.put(internalName, Sha.sha256Hex(classBytes));
            for (TargetSpec spec : e.getValue()) {
                ClassFileLite.MethodInfo m = cf.findMethod(spec.methodName, spec.methodDescriptor);
                if (m == null) {
                    throw new PatchException(4, "target method not found while freezing baseline: " + spec.display());
                }
                if (m.code == null) {
                    throw new PatchException(4, "target method has no Code attribute: " + spec.display());
                }
                b.methods.put(methodKey(internalName, m.name, m.descriptor),
                        new MethodEntry(internalName, m.name, m.descriptor, cf.methodFingerprintHex(m),
                                m.code.codeLength, m.accessFlags));
            }
        }
        return b;
    }

    // ------------------------------------------------------------------
    // Load / write TSV
    // ------------------------------------------------------------------

    public static Baseline load(Path file) {
        List<String> lines;
        try {
            lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new PatchException(5, "cannot read baseline " + file + ": " + e.getMessage()
                    + " (run 'baseline <jar> --out=" + file.getFileName() + "' first)", e);
        }
        Baseline b = new Baseline();
        int lineNo = 0;
        boolean sawMagic = false;
        for (String raw : lines) {
            lineNo++;
            String s = raw.trim();
            if (s.isEmpty()) {
                continue;
            }
            if (s.startsWith("#")) {
                String body = s.substring(1).trim();
                if (body.startsWith("jarFileName=")) {
                    b.jarFileName = body.substring("jarFileName=".length());
                } else if (body.startsWith("jarSize=")) {
                    b.jarSize = parseLong(body.substring("jarSize=".length()), lineNo);
                } else if (body.startsWith("jarSha256=")) {
                    b.jarSha256 = body.substring("jarSha256=".length());
                } else if (body.startsWith("sourceKind=")) {
                    b.sourceKind = body.substring("sourceKind=".length()).trim();
                } else if (body.startsWith("sourceDir=")) {
                    b.sourceDir = body.substring("sourceDir=".length());
                } else if (body.startsWith("sourceSha256=")) {
                    b.sourceSha256 = body.substring("sourceSha256=".length()).trim();
                } else if (body.equals(MAGIC)) {
                    sawMagic = true;
                }
                continue;
            }
            String[] p = s.split("\t", -1);
            if (p.length == 3 && p[0].equals("[class]")) {
                b.classSha256.put(p[1].trim(), p[2].trim());
            } else if (p.length == 7 && p[0].equals("[method]")) {
                String internalName = p[1].trim();
                String name = p[2].trim();
                String desc = p[3].trim();
                b.methods.put(methodKey(internalName, name, desc), new MethodEntry(internalName, name, desc,
                        p[4].trim(), parseInt(p[5].trim(), lineNo), Integer.parseInt(p[6].trim())));
            } else if (p.length == 3 && p[0].equals("class")) {
                // legacy/plain form
                b.classSha256.put(p[1].trim(), p[2].trim());
            } else {
                throw new PatchException(5, "baseline line " + lineNo + ": unrecognized record -> " + s);
            }
        }
        if (!sawMagic) {
            // comment is optional for hand-written baselines, but an empty file is not.
        }
        if (b.classSha256.isEmpty()) {
            throw new PatchException(5, "baseline " + file + " contains no class fingerprints");
        }
        return b;
    }

    private static long parseLong(String v, int lineNo) {
        try {
            return Long.parseLong(v.trim());
        } catch (NumberFormatException e) {
            throw new PatchException(5, "baseline line " + lineNo + ": bad long value '" + v + "'");
        }
    }

    private static int parseInt(String v, int lineNo) {
        try {
            return Integer.parseInt(v.trim());
        } catch (NumberFormatException e) {
            throw new PatchException(5, "baseline line " + lineNo + ": bad int value '" + v + "'");
        }
    }

    public void write(Path file) {
        StringBuilder sb = new StringBuilder();
        sb.append("# ").append(MAGIC).append('\n');
        sb.append("# format=").append(FORMAT_VERSION).append('\n');
        sb.append("# generated by native/patch PatchTool baseline\n");
        sb.append("# sourceKind=").append(sourceKind).append('\n');
        if (sourceDir != null && !sourceDir.isEmpty()) {
            sb.append("# sourceDir=").append(sourceDir).append('\n');
        }
        if (sourceSha256 != null && !sourceSha256.isEmpty()) {
            sb.append("# sourceSha256=").append(sourceSha256).append('\n');
        }
        sb.append("# jarFileName=").append(jarFileName).append('\n');
        sb.append("# jarSize=").append(jarSize).append('\n');
        sb.append("# jarSha256=").append(jarSha256).append('\n');
        for (Map.Entry<String, String> e : classSha256.entrySet()) {
            sb.append("[class]\t").append(e.getKey()).append('\t').append(e.getValue()).append('\n');
        }
        for (MethodEntry m : methods.values()) {
            sb.append("[method]\t").append(m.internalName).append('\t').append(m.name).append('\t')
                    .append(m.descriptor).append('\t').append(m.fingerprintHex).append('\t')
                    .append(m.codeLength).append('\t').append(m.accessFlags).append('\n');
        }
        try {
            Path parent = file.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(file, sb.toString(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw PatchException.io("cannot write baseline " + file + ": " + e.getMessage(), e);
        }
    }
}
