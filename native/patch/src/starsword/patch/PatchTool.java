package starsword.patch;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Generic offline patch tool: class-file fingerprint + method-body patch + verification.
 *
 * <p>Pure JDK 17, no third-party dependencies. This tool contains <b>no built-in targets</b>:
 * the caller supplies an external spec file (see {@link TargetSpec}). The input class source is only
 * read; all outputs go to a caller-provided directory (normally {@code native/patch/build/...}).
 *
 * <p>Two interchangeable input sources exist:
 * <ul>
 *   <li>a <b>jar</b> positional argument (development artifact; original mode, unchanged);
 *   <li>a <b>loose-class directory</b> via {@code --classes=<dir>} (or as the positional input when it
 *       is a directory): recursive {@code *.class} scan indexed by class internal name, file names
 *       ignored. This is the <b>runtime byte workflow</b>: dump classes from the live JVM, freeze a
 *       baseline from the dumped bytes, then patch those same bytes. The {@code origClassSha256}
 *       written to {@code manifest.tsv} is then exactly the SHA-256 the native agent computes over
 *       the bytes it receives in {@code ClassFileLoadHook}.</li>
 * </ul>
 *
 * <pre>
 * Commands (paths relative to the current directory, normally run from native/patch/):
 *   scan        &lt;jar&gt; --spec=&lt;spec.tsv&gt; [--baseline=&lt;baseline.tsv&gt;] [--list-methods]
 *   scan        --classes=&lt;dir&gt; --spec=&lt;spec.tsv&gt; ...
 *   fingerprint &lt;jar&gt; --spec=&lt;spec.tsv&gt; [--out=&lt;file|-&gt;]
 *   fingerprint --classes=&lt;dir&gt; --spec=&lt;spec.tsv&gt; [--out=&lt;file|-&gt;]
 *   baseline    &lt;jar&gt; --spec=&lt;spec.tsv&gt; --out=&lt;baseline.tsv&gt; [--json=&lt;file&gt;]
 *   baseline    --classes=&lt;dir&gt; --spec=&lt;spec.tsv&gt; --out=&lt;baseline.tsv&gt; [--json=&lt;file&gt;]
 *   patch       &lt;jar&gt; &lt;outDir&gt; --spec=&lt;spec.tsv&gt; [--baseline=&lt;baseline.tsv&gt;]
 *   patch       --classes=&lt;dir&gt; &lt;outDir&gt; --spec=&lt;spec.tsv&gt; [--baseline=&lt;baseline.tsv&gt;]
 *   verify      &lt;jar&gt; &lt;outDir&gt; --spec=&lt;spec.tsv&gt; [--baseline=&lt;baseline.tsv&gt;]
 *   verify      --classes=&lt;dir&gt; &lt;outDir&gt; --spec=&lt;spec.tsv&gt; [--baseline=&lt;baseline.tsv&gt;]
 *   diff        &lt;a.class|dirA&gt; &lt;b.class|dirB&gt; [--verbose]
 * </pre>
 *
 * <p>Version lock is fully caller-driven: an expected whole-class SHA-256 may come from the spec's
 * optional {@code origClassSha256} column, from an external {@code --baseline} file, or be absent
 * (first generation; the tool prints a warning and locks onto whatever bytes are in the source).
 *
 * <p>{@code patch} writes the native-agent "patchDir" contract:
 * <pre>
 * outDir/classes/&lt;dotted.InternalName&gt;.class
 * outDir/manifest.tsv      internalName \t origClassSha256 \t patchedClassSha256 \t patchedMethodCount
 * outDir/fingerprints.json human readable detail
 * </pre>
 */
public final class PatchTool {
    public static final String SCHEMA = "star_sword-offline-patch/1";
    public static final String MANIFEST = "manifest.tsv";
    public static final String FINGERPRINTS = "fingerprints.json";
    public static final String CLASSES_DIR = "classes";

    /** Exit code of {@code diff} when the two inputs differ (scripts can assert non-zero). */
    public static final int DIFF_FOUND_EXIT = 1;

    private PatchTool() {
    }

    public static void main(String[] args) {
        System.exit(run(args));
    }

    /** Testable entry point; returns the process exit code. */
    public static int run(String[] args) {
        try {
            if (args.length == 0 || args[0].equals("help") || args[0].equals("--help") || args[0].equals("-h")) {
                printUsage();
                return args.length == 0 ? 2 : 0;
            }
            String command = args[0];
            Args a = Args.parse(args, 1);
            switch (command) {
                case "scan":
                    return cmdScan(a);
                case "fingerprint":
                    return cmdFingerprint(a);
                case "baseline":
                    return cmdBaseline(a);
                case "patch":
                    return cmdPatch(a);
                case "verify":
                    return cmdVerify(a);
                case "diff":
                    return cmdDiff(a);
                default:
                    System.err.println("[ERROR] unknown command: " + command);
                    printUsage();
                    return 2;
            }
        } catch (PatchException e) {
            System.err.println("[FAIL] exit=" + e.exitCode + " " + e.getMessage());
            if (e.getCause() != null && System.getenv("PATCH_DEBUG") != null) {
                e.printStackTrace();
            }
            return e.exitCode;
        } catch (RuntimeException e) {
            System.err.println("[FAIL] exit=7 unexpected: " + e);
            e.printStackTrace();
            return 7;
        }
    }

    private static void printUsage() {
        System.out.println("star_sword generic offline patch tool (pure JDK, no built-in targets)");
        System.out.println("usage:");
        System.out.println("  -- development jar input (original mode, unchanged behaviour)");
        System.out.println("  PatchTool scan        <jar> --spec=<spec.tsv> [--baseline=<baseline.tsv>] [--list-methods]");
        System.out.println("  PatchTool fingerprint <jar> --spec=<spec.tsv> [--out=<file|->]");
        System.out.println("  PatchTool baseline    <jar> --spec=<spec.tsv> --out=<baseline.tsv> [--json=<file>]");
        System.out.println("  PatchTool patch       <jar> <outDir> --spec=<spec.tsv> [--baseline=<baseline.tsv>]");
        System.out.println("  PatchTool verify      <jar> <outDir> --spec=<spec.tsv> [--baseline=<baseline.tsv>]");
        System.out.println("  -- runtime dump input: loose .class files (recursive, file names ignored)");
        System.out.println("  PatchTool scan        --classes=<dumpDir> --spec=<spec.tsv> [--baseline=<...>] [--list-methods]");
        System.out.println("  PatchTool fingerprint --classes=<dumpDir> --spec=<spec.tsv> [--out=<file|->]");
        System.out.println("  PatchTool baseline    --classes=<dumpDir> --spec=<spec.tsv> --out=<baseline.tsv> [--json=<file>]");
        System.out.println("  PatchTool patch       --classes=<dumpDir> <outDir> --spec=<spec.tsv> [--baseline=<...>]");
        System.out.println("  PatchTool verify      --classes=<dumpDir> <outDir> --spec=<spec.tsv> [--baseline=<...>]");
        System.out.println("  (a classes directory positional is also accepted instead of --classes=<dir>)");
        System.out.println("  -- compare two byte sets of the same class(es); exit 1 when they differ");
        System.out.println("  PatchTool diff        <a.class|dirA> <b.class|dirB> [--verbose]");
        System.out.println();
        System.out.println("spec file = UTF-8 TSV, 5 or 6 columns, no built-in targets:");
        System.out.println("  internalName<TAB>kind<TAB>value<TAB>methodName<TAB>methodDescriptor[<TAB>origClassSha256]");
        System.out.println("  kind=boolean|int|void|null|identity (case-insensitive); origClassSha256 optional version lock for that class");
        System.out.println("  identity = return the first argument unchanged (safe pass-through no-op; e.g. transform(ClassNode) instead of null)");
        System.out.println("  boolean/int -> constant return; void -> empty body (single 'return', no-op);");
        System.out.println("  null -> object/array method returns null ('aconst_null; areturn')");
        System.out.println("see targets.example.tsv (neutral placeholder) and README.md");
        System.out.println("exit codes: 0 ok, 1 diff found, 2 usage, 3 version mismatch (refused), 4 target mismatch,");
        System.out.println("            5 spec/baseline missing or malformed, 6 verify failed, 7 I/O or parse error");
    }

    // ==================================================================
    // scan
    // ==================================================================

    private static int cmdScan(Args a) {
        Path specPath = requireSpec(a);
        List<TargetSpec> targets = TargetSpec.load(specPath);
        Path baselinePath = optPath(a, "baseline");
        Baseline baseline = baselinePath == null ? null : Baseline.load(baselinePath);
        boolean listMethods = a.has("list-methods");

        try (ClassSource source = openSource(a)) {
            a.requireNoMorePositionals("scan takes no positional arguments after the input source");
            System.out.println("== offline patch scan ==");
            printSource(source);
            System.out.println("specFile     : " + specPath.toAbsolutePath());
            System.out.println("baseline     : " + (baseline == null ? "<none> (optional external version lock)"
                    : baselinePath.toAbsolutePath() + " (" + baseline.classSha256.size() + " class(es), "
                    + baseline.methods.size() + " method(s))"));

            Map<String, List<TargetSpec>> grouped = TargetSpec.groupByClass(targets);
            int foundTargets = 0;
            int foundClasses = 0;
            for (Map.Entry<String, List<TargetSpec>> e : grouped.entrySet()) {
                String internalName = e.getKey();
                System.out.println();
                System.out.println("[class] " + internalName);
                if (!source.hasClass(internalName)) {
                    String loc = source.entryNameOf(internalName);
                    System.out.println("  MISSING FROM " + source.kind().toUpperCase(Locale.ROOT)
                            + " (" + (loc == null ? "<not found>" : loc) + ")");
                    continue;
                }
                foundClasses++;
                byte[] classBytes = source.readClass(internalName);
                ClassFileLite cf = ClassFileLite.parse(classBytes);
                String classSha = Sha.sha256Hex(classBytes);
                String specLock = TargetSpec.specClassLock(e.getValue());
                System.out.println("  classSha256 : " + classSha);
                System.out.println("  classVersion: " + cf.majorVersionString() + "  access=" + cf.accessFlagsHex()
                        + "  bytes=" + classBytes.length);
                if (!specLock.isEmpty()) {
                    System.out.println("  specLock    : " + (classSha.equals(specLock) ? "MATCH" : "MISMATCH ("
                            + specLock + ")"));
                } else if (baseline != null) {
                    String baseClassSha = baseline.classSha(internalName);
                    System.out.println("  baselineLock: " + (baseClassSha == null ? "class not in baseline"
                            : (classSha.equals(baseClassSha) ? "MATCH" : "MISMATCH (" + baseClassSha + ")")));
                } else {
                    System.out.println("  versionLock : none (spec has no origClassSha256 and no --baseline given)");
                }
                for (TargetSpec spec : e.getValue()) {
                    ClassFileLite.MethodInfo m = cf.findMethod(spec.methodName, spec.methodDescriptor);
                    if (m == null) {
                        System.out.println("  [target] " + spec.methodName + spec.methodDescriptor
                                + "  MISSING FROM CLASS  -> patch " + spec.patchDisplay());
                        continue;
                    }
                    foundTargets++;
                    String methodSha = cf.methodFingerprintHex(m);
                    String status;
                    if (baseline != null) {
                        Baseline.MethodEntry be = baseline.method(internalName, m.name, m.descriptor);
                        if (be == null) {
                            status = "METHOD NOT IN BASELINE";
                        } else if (!be.fingerprintHex.equals(methodSha)) {
                            status = "METHOD FINGERPRINT MISMATCH (baseline="
                                    + be.fingerprintHex.substring(0, 12) + ")";
                        } else {
                            status = "baseline MATCH";
                        }
                    } else {
                        status = "no-baseline";
                    }
                    System.out.println("  [target] " + flagsString(m.accessFlags) + " " + m.name + m.descriptor
                            + "  codeLength=" + (m.code == null ? -1 : m.code.codeLength)
                            + "  maxStack=" + (m.code == null ? -1 : m.code.maxStack)
                            + "  maxLocals=" + (m.code == null ? -1 : m.code.maxLocals));
                    System.out.println("           methodFp=" + methodSha.substring(0, 12)
                            + "  bodyHex=" + cf.codeBytesHex(m)
                            + "  -> patch " + spec.patchDisplay() + "  " + status);
                }
                if (listMethods) {
                    System.out.println("  [all methods in class]");
                    for (ClassFileLite.MethodInfo m : cf.methods) {
                        System.out.println("    " + flagsString(m.accessFlags) + " " + m.name + m.descriptor
                                + "  methodFp=" + cf.methodFingerprintShort(m)
                                + (m.code == null ? "" : "  codeLength=" + m.code.codeLength));
                    }
                }
            }
            System.out.println();
            System.out.println("summary: target classes found " + foundClasses + "/" + grouped.size()
                    + ", target methods found " + foundTargets + "/" + targets.size());
            return 0;
        }
    }

    // ==================================================================
    // fingerprint
    // ==================================================================

    private static int cmdFingerprint(Args a) {
        Path specPath = requireSpec(a);
        List<TargetSpec> targets = TargetSpec.load(specPath);
        String out = a.opt("out", "-");

        try (ClassSource source = openSource(a)) {
            a.requireNoMorePositionals("fingerprint takes no positional arguments after the input source");
            Map<String, Object> root = fingerprintJson(source, specPath, targets, "fingerprint", null);
            String json = Json.write(root);
            if ("-".equals(out)) {
                System.out.print(json);
            } else {
                Path outPath = Path.of(out);
                writeFile(outPath, json);
                System.out.println("wrote " + outPath.toAbsolutePath());
            }
            return 0;
        }
    }

    private static Map<String, Object> fingerprintJson(ClassSource source, Path specPath, List<TargetSpec> targets,
                                                       String kind, Map<String, PatchedClassResult> patched) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("schema", SCHEMA);
        root.put("kind", kind);
        root.put("tool", "native/patch PatchTool (pure JDK 17, no built-in targets)");
        root.put("contract",
                "match by internalName + originalSha256; replace class bytes with classes/<internalName>.class; "
                        + "mismatch => refuse replacement. manifest.tsv is the machine-readable form of this file.");
        root.put("source", source.label());
        root.put("sourceKind", source.kind());
        Map<String, Object> sourceDetail = new LinkedHashMap<>();
        sourceDetail.put("fileName", source.fileName());
        sourceDetail.put("size", source.size());
        sourceDetail.put("classCount", source.classCount());
        sourceDetail.put("sha256", source.sha256());
        if (!(source instanceof Jar)) {
            sourceDetail.put("dir", source.location());
        }
        root.put("sourceDetail", sourceDetail);
        if (source instanceof Jar jar) {
            Map<String, Object> jarJson = new LinkedHashMap<>();
            jarJson.put("fileName", jar.fileName());
            jarJson.put("size", jar.size);
            jarJson.put("sha256", jar.sha256);
            jarJson.put("classCount", jar.classCount());
            root.put("jar", jarJson);
        }
        root.put("specFile", specPath.toString());

        Map<String, List<TargetSpec>> grouped = TargetSpec.groupByClass(targets);
        List<Object> classes = new ArrayList<>();
        for (Map.Entry<String, List<TargetSpec>> e : grouped.entrySet()) {
            String internalName = e.getKey();
            byte[] classBytes = source.readClass(internalName);
            ClassFileLite cf = ClassFileLite.parse(classBytes);
            Map<String, Object> c = new LinkedHashMap<>();
            c.put("internalName", internalName);
            c.put("entryName", source.entryNameOf(internalName));
            c.put("patchedFile", CLASSES_DIR + "/" + internalName + ".class");
            c.put("originalSha256", Sha.sha256Hex(classBytes));
            c.put("specLockSha256", TargetSpec.specClassLock(e.getValue()));
            c.put("classMajorVersion", cf.majorVersion);
            c.put("classAccessFlags", cf.accessFlags);
            PatchedClassResult result = patched == null ? null : patched.get(internalName);
            if (result != null) {
                c.put("patchedSha256", result.patchedSha256);
            }
            List<Object> methods = new ArrayList<>();
            for (ClassFileLite.MethodInfo m : cf.methods) {
                TargetSpec targetSpec = null;
                for (TargetSpec spec : e.getValue()) {
                    if (spec.methodName.equals(m.name) && spec.methodDescriptor.equals(m.descriptor)) {
                        targetSpec = spec;
                        break;
                    }
                }
                Map<String, Object> mj = new LinkedHashMap<>();
                mj.put("name", m.name);
                mj.put("descriptor", m.descriptor);
                mj.put("accessFlags", m.accessFlags);
                mj.put("codeLength", m.code == null ? -1 : m.code.codeLength);
                mj.put("fingerprintSha256", cf.methodFingerprintHex(m));
                mj.put("fingerprintShort", cf.methodFingerprintShort(m));
                mj.put("patchTarget", targetSpec != null);
                mj.put("patchValue", targetSpec == null ? null : targetSpec.patchDisplay());
                mj.put("patchedBody", targetSpec == null ? null
                        : String.join("; ", targetSpec.instructions(Patcher.isStaticMethod(m.accessFlags))));
                methods.add(mj);
            }
            c.put("methods", methods);
            classes.add(c);
        }
        root.put("classes", classes);
        return root;
    }

    // ==================================================================
    // baseline (optional external version lock)
    // ==================================================================

    private static int cmdBaseline(Args a) {
        String outOpt = a.opt("out", null);
        if (outOpt == null || outOpt.isEmpty()) {
            throw new PatchException(2, "baseline requires --out=<baseline.tsv>");
        }
        Path outPath = Path.of(outOpt);
        Path specPath = requireSpec(a);
        List<TargetSpec> targets = TargetSpec.load(specPath);
        try (ClassSource source = openSource(a)) {
            a.requireNoMorePositionals("baseline takes no positional arguments after the input source");
            Baseline baseline = Baseline.build(source, targets);
            baseline.write(outPath);
            System.out.println("wrote " + outPath.toAbsolutePath());
            printSource(source);
            System.out.println("classes      : " + baseline.classSha256.size());
            System.out.println("methods      : " + baseline.methods.size());
            for (Map.Entry<String, String> e : baseline.classSha256.entrySet()) {
                System.out.println("  [class]  " + e.getKey() + "  " + e.getValue());
            }
            for (Baseline.MethodEntry m : baseline.methods.values()) {
                System.out.println("  [method] " + m.internalName + "#" + m.name + m.descriptor
                        + "  fp=" + m.fingerprintHex.substring(0, 12) + "  codeLength=" + m.codeLength);
            }
            String jsonOut = a.opt("json", null);
            if (jsonOut != null && !jsonOut.isEmpty()) {
                Map<String, Object> json = baselineJson(baseline, specPath, targets);
                writeFile(Path.of(jsonOut), Json.write(json));
                System.out.println("wrote " + Path.of(jsonOut).toAbsolutePath());
            }
            return 0;
        }
    }

    private static Map<String, Object> baselineJson(Baseline baseline, Path specPath, List<TargetSpec> targets) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("schema", SCHEMA);
        root.put("kind", "baseline-snapshot");
        root.put("note", "informational snapshot; canonical machine-readable baseline is baseline.tsv");
        root.put("sourceKind", baseline.sourceKind);
        root.put("sourceSha256", baseline.sourceFingerprint());
        Map<String, Object> jar = new LinkedHashMap<>();
        jar.put("fileName", baseline.jarFileName);
        jar.put("size", baseline.jarSize);
        jar.put("sha256", baseline.jarSha256);
        if ("classes".equals(baseline.sourceKind) && !baseline.sourceDir.isEmpty()) {
            jar.put("dir", baseline.sourceDir);
        }
        root.put("jar", jar);
        root.put("specFile", specPath.toString());
        List<Object> classes = new ArrayList<>();
        Map<String, List<TargetSpec>> grouped = TargetSpec.groupByClass(targets);
        for (Map.Entry<String, String> e : baseline.classSha256.entrySet()) {
            Map<String, Object> c = new LinkedHashMap<>();
            c.put("internalName", e.getKey());
            c.put("originalSha256", e.getValue());
            List<Object> methods = new ArrayList<>();
            for (TargetSpec spec : grouped.getOrDefault(e.getKey(), List.of())) {
                Baseline.MethodEntry me = baseline.method(e.getKey(), spec.methodName, spec.methodDescriptor);
                if (me == null) {
                    continue;
                }
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("name", me.name);
                m.put("descriptor", me.descriptor);
                m.put("fingerprintSha256", me.fingerprintHex);
                m.put("codeLength", me.codeLength);
                m.put("accessFlags", me.accessFlags);
                m.put("patchValue", spec.patchDisplay());
                methods.add(m);
            }
            c.put("methods", methods);
            classes.add(c);
        }
        root.put("classes", classes);
        return root;
    }

    // ==================================================================
    // patch
    // ==================================================================

    private static int cmdPatch(Args a) {
        Path specPath = requireSpec(a);
        Path baselinePath = optPath(a, "baseline");
        List<TargetSpec> targets = TargetSpec.load(specPath);
        Baseline baseline = baselinePath == null ? null : Baseline.load(baselinePath);

        try (ClassSource source = openSource(a)) {
            Path outDir = Path.of(a.requirePositional(0, "outDir"));
            a.requirePositionalsExactly(1, "patch expects <outDir> after the input source"
                    + " (jar mode: patch <jar> <outDir>; classes mode: patch --classes=<dir> <outDir>)");
            Path classOutputDir = outDir.resolve(CLASSES_DIR);
            try {
                Files.createDirectories(classOutputDir);
            } catch (IOException e) {
                throw PatchException.io("cannot create " + classOutputDir + ": " + e.getMessage(), e);
            }

            System.out.println("== offline patch ==");
            printSource(source);
            System.out.println("outDir     : " + outDir.toAbsolutePath());
            System.out.println("spec       : " + specPath.toAbsolutePath());
            System.out.println("baseline   : " + (baseline == null ? "<none> (version lock from spec only)"
                    : baselinePath.toAbsolutePath()));
            if (baseline != null) {
                String expectedSourceSha = baseline.sourceFingerprint();
                String actualSourceSha = source.sha256();
                System.out.println("sourceSha  : " + actualSourceSha
                        + (expectedSourceSha.isEmpty() || expectedSourceSha.equals(actualSourceSha) ? ""
                        : "  [WARN] differs from baseline source fingerprint " + expectedSourceSha
                        + " (class fingerprints still enforced per class)"));
            }

            Map<String, PatchedClassResult> patched = new LinkedHashMap<>();
            Map<String, String> originalSha = new LinkedHashMap<>();
            int totalMethods = 0;
            int unlockedClasses = 0;
            Map<String, List<TargetSpec>> grouped = TargetSpec.groupByClass(targets);
            for (Map.Entry<String, List<TargetSpec>> e : grouped.entrySet()) {
                String internalName = e.getKey();
                byte[] originalBytes = source.readClass(internalName);
                String origSha = Sha.sha256Hex(originalBytes);
                ClassFileLite original = ClassFileLite.parse(originalBytes);
                if (!original.internalName.equals(internalName)) {
                    throw new PatchException(7, "source entry " + source.entryNameOf(internalName)
                            + " contains class " + original.internalName);
                }
                // ---- VERSION GUARD: expected whole-class SHA-256 comes from caller inputs only ----
                String expected = baseline != null ? baseline.classSha(internalName)
                        : TargetSpec.specClassLock(e.getValue());
                if (expected == null || expected.isEmpty()) {
                    unlockedClasses++;
                    System.out.println("[WARN] no version lock for " + internalName
                            + " (spec has no origClassSha256 and no --baseline): locking onto current "
                            + source.kind() + " bytes " + origSha.substring(0, 12) + "...");
                } else if (!expected.equals(origSha)) {
                    throw new PatchException(3, "VERSION MISMATCH for " + internalName + " (refused):\n"
                            + "  " + source.kind() + " class sha256 = " + origSha + "\n"
                            + "  expected sha256        = " + expected + "\n"
                            + "  reason: target class bytes differ from the caller's spec/baseline version lock; "
                            + "re-freeze the lock only after verifying the class version is the intended one");
                }
                // ---- METHOD GUARD: only when a full external baseline is supplied ----
                if (baseline != null) {
                    for (TargetSpec spec : e.getValue()) {
                        ClassFileLite.MethodInfo m = original.findMethod(spec.methodName, spec.methodDescriptor);
                        if (m == null) {
                            throw new PatchException(4, "TARGET MISSING: " + spec.display());
                        }
                        if (m.code == null) {
                            throw new PatchException(4, "target method has no Code attribute: " + spec.display());
                        }
                        Baseline.MethodEntry be = baseline.method(internalName, m.name, m.descriptor);
                        if (be == null) {
                            throw new PatchException(4, "baseline has no method fingerprint for " + spec.display());
                        }
                        String fp = original.methodFingerprintHex(m);
                        if (!be.fingerprintHex.equals(fp)) {
                            throw new PatchException(4, "METHOD FINGERPRINT MISMATCH for " + spec.display()
                                    + ": source=" + fp.substring(0, 12) + " baseline="
                                    + be.fingerprintHex.substring(0, 12));
                        }
                    }
                }
                // ---- patch ----
                byte[] patchedBytes = Patcher.patchClass(original, e.getValue());
                ClassFileLite patchedCf = ClassFileLite.parse(patchedBytes);
                Patcher.validatePatchedClass(patchedCf, original, e.getValue());
                String patchedSha = Sha.sha256Hex(patchedBytes);
                Path classFile = classOutputDir.resolve(internalName + ".class");
                writeBytes(classFile, patchedBytes);
                patched.put(internalName, new PatchedClassResult(internalName, patchedBytes, patchedSha,
                        classFile, e.getValue()));
                originalSha.put(internalName, origSha);
                totalMethods += e.getValue().size();
                System.out.println("[patched] " + internalName);
                System.out.println("  originalSha256 : " + origSha);
                System.out.println("  patchedSha256  : " + patchedSha);
                System.out.println("  classMajor     : " + original.majorVersion + " (unchanged)");
                for (TargetSpec spec : e.getValue()) {
                    ClassFileLite.MethodInfo m = patchedCf.findMethod(spec.methodName, spec.methodDescriptor);
                    System.out.println("  " + spec.methodName + spec.methodDescriptor + " -> "
                            + m.code.codeLength + " bytes [" + Patcher.hex(m.code.codeBytes(patchedCf.bytes))
                            + "] max_stack=" + m.code.maxStack + " max_locals=" + m.code.maxLocals
                            + "  body=" + String.join("; ",
                            spec.instructions(Patcher.isStaticMethod(m.accessFlags))));
                }
                System.out.println("  patchedFile    : " + classFile.toAbsolutePath());
            }

            // ---- manifest.tsv (machine-readable contract for the native agent) ----
            StringBuilder manifest = new StringBuilder();
            for (Map.Entry<String, PatchedClassResult> e : patched.entrySet()) {
                PatchedClassResult r = e.getValue();
                manifest.append(r.internalName).append('\t')
                        .append(originalSha.get(r.internalName)).append('\t')
                        .append(r.patchedSha256).append('\t')
                        .append(r.targets.size()).append('\n');
            }
            writeFile(outDir.resolve(MANIFEST), manifest.toString());

            // ---- fingerprints.json (human readable detail) ----
            Map<String, Object> json = fingerprintJson(source, specPath, targets, "patch", patched);
            writeFile(outDir.resolve(FINGERPRINTS), Json.write(json));

            System.out.println();
            System.out.println("patched classes : " + patched.size());
            System.out.println("patched methods : " + totalMethods);
            if (unlockedClasses > 0) {
                System.out.println("unlocked classes: " + unlockedClasses
                        + " (no caller-supplied version lock; set origClassSha256 in spec or pass --baseline)");
            }
            System.out.println("manifest        : " + outDir.resolve(MANIFEST).toAbsolutePath());
            System.out.println("fingerprints    : " + outDir.resolve(FINGERPRINTS).toAbsolutePath());
            System.out.println("classes dir     : " + classOutputDir.toAbsolutePath());
            System.out.println("PATCH OK");
            return 0;
        }
    }

    // ==================================================================
    // verify
    // ==================================================================

    private static int cmdVerify(Args a) {
        Path specPath = requireSpec(a);
        Path baselinePath = optPath(a, "baseline");
        Baseline baseline = baselinePath == null ? null : Baseline.load(baselinePath);

        List<TargetSpec> targets = TargetSpec.load(specPath);
        Map<String, List<TargetSpec>> grouped = TargetSpec.groupByClass(targets);

        try (ClassSource source = openSource(a)) {
            Path outDir = Path.of(a.requirePositional(0, "outDir"));
            a.requirePositionalsExactly(1, "verify expects <outDir> after the input source"
                    + " (jar mode: verify <jar> <outDir>; classes mode: verify --classes=<dir> <outDir>)");
            Path classOutputDir = outDir.resolve(CLASSES_DIR);
            Path manifestPath = outDir.resolve(MANIFEST);
            if (!Files.isRegularFile(manifestPath)) {
                throw new PatchException(6, "manifest missing: " + manifestPath.toAbsolutePath()
                        + " (run patch first)");
            }
            List<ManifestEntry> manifest = readManifest(manifestPath);
            if (manifest.isEmpty()) {
                throw new PatchException(6, "manifest is empty: " + manifestPath);
            }

            System.out.println("== offline patch verify ==");
            printSource(source);
            System.out.println("outDir   : " + outDir.toAbsolutePath());
            System.out.println("spec     : " + specPath.toAbsolutePath());
            System.out.println("manifest : " + manifestPath.toAbsolutePath() + " (" + manifest.size() + " class(es))");

            int checkedMethods = 0;
            for (ManifestEntry me : manifest) {
                List<TargetSpec> specs = grouped.get(me.internalName);
                if (specs == null) {
                    throw new PatchException(6, "manifest lists class without spec targets: " + me.internalName);
                }
                Path classFile = classOutputDir.resolve(me.internalName + ".class");
                if (!Files.isRegularFile(classFile)) {
                    throw new PatchException(6, "patched class file missing: " + classFile.toAbsolutePath());
                }
                byte[] patchedBytes = readAll(classFile);
                String actualPatchedSha = Sha.sha256Hex(patchedBytes);
                if (!actualPatchedSha.equals(me.patchedClassSha256)) {
                    throw new PatchException(6, "patched file sha256 mismatch for " + me.internalName
                            + ": file=" + actualPatchedSha + " manifest=" + me.patchedClassSha256);
                }
                byte[] originalBytes = source.readClass(me.internalName);
                String actualOrigSha = Sha.sha256Hex(originalBytes);
                if (!actualOrigSha.equals(me.origClassSha256)) {
                    throw new PatchException(6, "original class sha256 mismatch for " + me.internalName
                            + ": source=" + actualOrigSha + " manifest=" + me.origClassSha256
                            + " (wrong input source or wrong patchDir)");
                }
                // caller-supplied lock cross-check (spec column / external baseline)
                String expected = baseline != null ? baseline.classSha(me.internalName)
                        : TargetSpec.specClassLock(specs);
                if (expected != null && !expected.isEmpty() && !expected.equals(actualOrigSha)) {
                    throw new PatchException(6, "version lock mismatch during verify for " + me.internalName
                            + ": expected=" + expected + " source=" + actualOrigSha);
                }
                ClassFileLite original = ClassFileLite.parse(originalBytes);
                ClassFileLite patchedCf = ClassFileLite.parse(patchedBytes);
                if (!patchedCf.internalName.equals(me.internalName)) {
                    throw new PatchException(6, "patched class internal name mismatch: " + patchedCf.internalName);
                }
                if (me.methodCount != specs.size()) {
                    throw new PatchException(6, "manifest methodCount " + me.methodCount + " != spec "
                            + specs.size() + " for " + me.internalName);
                }
                // structural bytecode assertions on the patched class
                Patcher.validatePatchedClass(patchedCf, original, specs);
                checkedMethods += specs.size();
                System.out.println("[class] " + me.internalName);
                System.out.println("  originalSha256 : " + actualOrigSha);
                System.out.println("  patchedSha256  : " + actualPatchedSha);
                System.out.println("  classFilesize  : " + patchedBytes.length + " bytes (original "
                        + originalBytes.length + ")");
                // javap second-opinion verification of the patched .class on disk
                List<String> javapLines = JavapRunner.disassemble(classFile);
                for (TargetSpec spec : specs) {
                    ClassFileLite.MethodInfo m = patchedCf.findMethod(spec.methodName, spec.methodDescriptor);
                    List<String> expectedBody = new ArrayList<>(
                            spec.instructions(Patcher.isStaticMethod(m.accessFlags)));
                    JavapRunner.assertMethodBody(javapLines, me.internalName, spec.methodName, expectedBody);
                    System.out.println("  [javap OK] " + spec.methodName + spec.methodDescriptor
                            + " -> " + String.join("; ", expectedBody)
                            + "  (max_stack=" + m.code.maxStack + ", code_length=" + m.code.codeLength
                            + ", exception_table=0, code_attributes=0)");
                }
            }
            // no unexpected class files in patchDir
            List<Path> classFiles = listClassFiles(classOutputDir);
            if (classFiles.size() != manifest.size()) {
                throw new PatchException(6, "classes/ contains " + classFiles.size()
                        + " file(s) but manifest lists " + manifest.size());
            }
            System.out.println();
            System.out.println("VERIFY OK: " + manifest.size() + " class(es), " + checkedMethods
                    + " method(s) patched, javap-confirmed, non-target methods unchanged");
            return 0;
        }
    }

    // ==================================================================
    // diff
    // ==================================================================

    private static int cmdDiff(Args a) {
        Path aPath = Path.of(a.requirePositional(0, "a.class|dirA"));
        Path bPath = Path.of(a.requirePositional(1, "b.class|dirB"));
        a.requirePositionalsExactly(2, "diff needs exactly two inputs: diff <a.class|dir> <b.class|dir>");
        boolean verbose = a.has("verbose");

        Map<String, byte[]> left = loadDiffSide(aPath, "A");
        Map<String, byte[]> right = loadDiffSide(bPath, "B");

        System.out.println("== offline patch diff ==");
        System.out.println("A         : " + aPath.toAbsolutePath());
        System.out.println("B         : " + bPath.toAbsolutePath());
        System.out.println("A classes : " + left.size());
        System.out.println("B classes : " + right.size());

        Set<String> names = new TreeSet<>();
        names.addAll(left.keySet());
        names.addAll(right.keySet());

        int identical = 0;
        int changed = 0;
        int onlyInA = 0;
        int onlyInB = 0;
        for (String name : names) {
            byte[] bytesA = left.get(name);
            byte[] bytesB = right.get(name);
            if (bytesA == null) {
                onlyInB++;
                System.out.println();
                System.out.println("[only-in-B] " + name + "  sha256=" + Sha.sha256Hex(bytesB).substring(0, 12));
                continue;
            }
            if (bytesB == null) {
                onlyInA++;
                System.out.println();
                System.out.println("[only-in-A] " + name + "  sha256=" + Sha.sha256Hex(bytesA).substring(0, 12));
                continue;
            }
            String shaA = Sha.sha256Hex(bytesA);
            String shaB = Sha.sha256Hex(bytesB);
            if (shaA.equals(shaB)) {
                identical++;
                if (verbose) {
                    System.out.println();
                    System.out.println("[same] " + name + "  sha256=" + shaA);
                }
                continue;
            }
            changed++;
            System.out.println();
            System.out.println("[different] " + name);
            System.out.println("  sha256  : A=" + shaA);
            System.out.println("            B=" + shaB);
            System.out.println("  size    : " + bytesA.length + " -> " + bytesB.length + " bytes");
            ClassFileLite ca = ClassFileLite.parse(bytesA);
            ClassFileLite cb = ClassFileLite.parse(bytesB);
            diffClassDetail(ca, cb);
        }

        System.out.println();
        System.out.println("summary: " + names.size() + " class(es) compared, " + identical + " identical, "
                + changed + " different, " + onlyInA + " only-in-A, " + onlyInB + " only-in-B");
        if (changed > 0 || onlyInA > 0 || onlyInB > 0) {
            System.out.println("DIFF FOUND (exit " + DIFF_FOUND_EXIT + ")");
            return DIFF_FOUND_EXIT;
        }
        System.out.println("IDENTICAL (exit 0)");
        return 0;
    }

    /** Load one diff side: a directory tree of loose classes, or a single {@code .class} file. */
    private static Map<String, byte[]> loadDiffSide(Path path, String label) {
        Map<String, byte[]> map = new TreeMap<>();
        if (Files.isDirectory(path)) {
            try (ClassDir dir = ClassDir.open(path)) {
                for (String internalName : dir.listInternalNames()) {
                    map.put(internalName, dir.readClass(internalName));
                }
            }
            return map;
        }
        if (!Files.isRegularFile(path)) {
            throw new PatchException(2, label + " input not found: " + path.toAbsolutePath()
                    + " (diff takes .class files or directories, not jars)");
        }
        byte[] bytes = readAll(path);
        ClassFileLite cf;
        try {
            cf = ClassFileLite.parse(bytes);
        } catch (PatchException e) {
            throw new PatchException(2, label + " input is neither a class file nor a directory: "
                    + path.toAbsolutePath() + " (" + e.getMessage() + ")");
        }
        map.put(cf.internalName, bytes);
        return map;
    }

    /** Human-readable method/field/header level summary for two byte-different classes of the same name. */
    private static void diffClassDetail(ClassFileLite ca, ClassFileLite cb) {
        boolean headerDifference = false;
        if (ca.majorVersion != cb.majorVersion) {
            System.out.println("  version : " + ca.majorVersionString() + " -> " + cb.majorVersionString());
            headerDifference = true;
        }
        if (ca.accessFlags != cb.accessFlags) {
            System.out.println("  access  : " + ca.accessFlagsHex() + " -> " + cb.accessFlagsHex());
            headerDifference = true;
        }
        if (!Objects.equals(ca.superName, cb.superName)) {
            System.out.println("  super   : " + ca.superName + " -> " + cb.superName);
            headerDifference = true;
        }
        if (!ca.interfaces.equals(cb.interfaces)) {
            System.out.println("  ifaces  : " + ca.interfaces + " -> " + cb.interfaces);
            headerDifference = true;
        }

        Map<String, ClassFileLite.MethodInfo> methodsA = new LinkedHashMap<>();
        for (ClassFileLite.MethodInfo m : ca.methods) {
            methodsA.put(m.key(), m);
        }
        Map<String, ClassFileLite.MethodInfo> methodsB = new LinkedHashMap<>();
        for (ClassFileLite.MethodInfo m : cb.methods) {
            methodsB.put(m.key(), m);
        }
        int mChanged = 0;
        int mAdded = 0;
        int mRemoved = 0;
        int mSame = 0;
        List<String> methodLines = new ArrayList<>();
        for (ClassFileLite.MethodInfo m : ca.methods) {
            ClassFileLite.MethodInfo other = methodsB.get(m.key());
            if (other == null) {
                mRemoved++;
                methodLines.add("[removed] " + m.name + m.descriptor
                        + "  fp=" + ca.methodFingerprintShort(m));
            } else if (!ca.methodFingerprintHex(m).equals(cb.methodFingerprintHex(other))) {
                mChanged++;
                methodLines.add("[changed] " + m.name + m.descriptor
                        + "  fp=" + ca.methodFingerprintShort(m) + " -> " + cb.methodFingerprintShort(other)
                        + "  codeLength=" + (m.code == null ? -1 : m.code.codeLength)
                        + " -> " + (other.code == null ? -1 : other.code.codeLength));
            } else {
                mSame++;
            }
        }
        for (ClassFileLite.MethodInfo m : cb.methods) {
            if (!methodsA.containsKey(m.key())) {
                mAdded++;
                methodLines.add("[added]   " + m.name + m.descriptor
                        + "  fp=" + cb.methodFingerprintShort(m));
            }
        }
        if (methodLines.isEmpty()) {
            System.out.println("  methods : all " + mSame + " method fingerprint(s) identical");
        } else {
            System.out.println("  methods : " + mChanged + " changed, " + mAdded + " added, "
                    + mRemoved + " removed, " + mSame + " identical");
            for (String line : methodLines) {
                System.out.println("    " + line);
            }
        }

        Map<String, ClassFileLite.FieldInfo> fieldsA = new LinkedHashMap<>();
        for (ClassFileLite.FieldInfo f : ca.fields) {
            fieldsA.put(f.name + f.descriptor, f);
        }
        int fChanged = 0;
        int fAdded = 0;
        int fRemoved = 0;
        for (ClassFileLite.FieldInfo f : ca.fields) {
            ClassFileLite.FieldInfo other = null;
            for (ClassFileLite.FieldInfo candidate : cb.fields) {
                if (candidate.name.equals(f.name) && candidate.descriptor.equals(f.descriptor)) {
                    other = candidate;
                    break;
                }
            }
            if (other == null) {
                fRemoved++;
            } else if (other.accessFlags != f.accessFlags) {
                fChanged++;
            }
        }
        for (ClassFileLite.FieldInfo f : cb.fields) {
            if (!fieldsA.containsKey(f.name + f.descriptor)) {
                fAdded++;
            }
        }
        if (fChanged + fAdded + fRemoved > 0) {
            System.out.println("  fields  : " + fChanged + " changed, " + fAdded + " added, "
                    + fRemoved + " removed");
        }

        if (!headerDifference && methodLines.isEmpty() && fChanged + fAdded + fRemoved == 0) {
            System.out.println("  note    : bytes differ but no class-header/method/field difference detected"
                    + " (constant-pool or attribute-only change)");
        }
    }

    // ==================================================================
    // input source resolution
    // ==================================================================

    /**
     * Resolve the input source.
     *
     * <p>{@code --classes=<dir>} explicitly selects a loose-class directory; otherwise the first
     * positional is the source, and a directory there also means loose classes (a directory can never
     * be a jar). When {@code --classes} is given, a redundant positional naming the same directory is
     * accepted and consumed, so both {@code patch --classes=<dir> <outDir>} and
     * {@code patch <classesDir> <outDir>} work.
     */
    private static ClassSource openSource(Args a) {
        String classesOpt = a.opt("classes", null);
        if (classesOpt != null && !classesOpt.isEmpty()) {
            ClassDir dir = ClassDir.open(Path.of(classesOpt));
            if (a.remainingPositionals() > 0) {
                Path first = Path.of(a.positionals.get(a.positionalOffset));
                if (Files.isDirectory(first) && samePath(first, dir.dir)) {
                    a.positionalOffset++;
                }
            }
            return dir;
        }
        String positional = a.requirePositional(0, "jar|classesDir");
        a.positionalOffset++;
        Path path = Path.of(positional);
        if (!Files.exists(path)) {
            throw new PatchException(7, "input source not found: " + path.toAbsolutePath()
                    + " (pass a jar file, a classes directory, or --classes=<dir>)");
        }
        if (Files.isDirectory(path)) {
            return ClassDir.open(path);
        }
        return Jar.open(path);
    }

    private static boolean samePath(Path a, Path b) {
        try {
            return Files.isSameFile(a, b);
        } catch (IOException e) {
            return a.toAbsolutePath().normalize().equals(b.toAbsolutePath().normalize());
        }
    }

    /** Print the input source header shared by all commands ({@code sourceKind}, jar or classes). */
    private static void printSource(ClassSource source) {
        System.out.println("sourceKind   : " + source.kind());
        System.out.println("source       : " + source.label());
        if (source instanceof Jar jar) {
            System.out.println("jar          : " + jar.file.toAbsolutePath());
            System.out.println("jarFileName  : " + jar.fileName());
            System.out.println("jarSize      : " + jar.size);
            System.out.println("jarSha256    : " + jar.sha256);
        } else {
            System.out.println("classesDir   : " + source.location());
            System.out.println("sourceSha256 : " + source.sha256());
        }
        System.out.println("classCount   : " + source.classCount());
    }

    // ==================================================================
    // helpers
    // ==================================================================

    /** Result of patching one class (used for manifest + JSON). */
    record PatchedClassResult(String internalName, byte[] patchedBytes, String patchedSha256,
                              Path classFile, List<TargetSpec> targets) {
    }

    record ManifestEntry(String internalName, String origClassSha256, String patchedClassSha256, int methodCount) {
    }

    private static Path requireSpec(Args a) {
        String spec = a.opt("spec", a.opt("targets", null));
        if (spec == null || spec.isEmpty()) {
            throw new PatchException(2, "missing required --spec=<spec.tsv> "
                    + "(this tool has no built-in targets; see targets.example.tsv / README.md)");
        }
        return Path.of(spec);
    }

    /** Optional path option: returns null when absent/empty. */
    private static Path optPath(Args a, String name) {
        String v = a.opt(name, null);
        if (v == null || v.isEmpty()) {
            return null;
        }
        return Path.of(v);
    }

    private static List<ManifestEntry> readManifest(Path manifestPath) {
        List<String> lines;
        try {
            lines = Files.readAllLines(manifestPath, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw PatchException.io("cannot read manifest " + manifestPath + ": " + e.getMessage(), e);
        }
        List<ManifestEntry> entries = new ArrayList<>();
        int lineNo = 0;
        for (String raw : lines) {
            lineNo++;
            String s = raw.trim();
            if (s.isEmpty() || s.startsWith("#")) {
                continue;
            }
            String[] p = s.split("\t", -1);
            if (p.length != 4) {
                throw new PatchException(6, "manifest line " + lineNo
                        + ": expected 4 tab-separated columns, got " + p.length);
            }
            int count;
            try {
                count = Integer.parseInt(p[3].trim());
            } catch (NumberFormatException e) {
                throw new PatchException(6, "manifest line " + lineNo + ": bad methodCount '" + p[3] + "'");
            }
            entries.add(new ManifestEntry(p[0].trim(), p[1].trim(), p[2].trim(), count));
        }
        return entries;
    }

    private static List<Path> listClassFiles(Path dir) {
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        try (var stream = Files.list(dir)) {
            List<Path> out = new ArrayList<>();
            stream.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".class"))
                    .forEach(out::add);
            return out;
        } catch (IOException e) {
            throw PatchException.io("cannot list " + dir + ": " + e.getMessage(), e);
        }
    }

    private static String flagsString(int flags) {
        StringBuilder sb = new StringBuilder();
        if ((flags & 0x0001) != 0) sb.append("public ");
        if ((flags & 0x0002) != 0) sb.append("private ");
        if ((flags & 0x0004) != 0) sb.append("protected ");
        if ((flags & 0x0008) != 0) sb.append("static ");
        if ((flags & 0x0010) != 0) sb.append("final ");
        if ((flags & 0x0020) != 0) sb.append("synchronized ");
        if ((flags & 0x0100) != 0) sb.append("native ");
        if ((flags & 0x0400) != 0) sb.append("abstract ");
        return sb.toString().trim();
    }

    static void writeFile(Path file, String content) {
        try {
            Path parent = file.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(file, content, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw PatchException.io("cannot write " + file + ": " + e.getMessage(), e);
        }
    }

    static void writeBytes(Path file, byte[] bytes) {
        try {
            Path parent = file.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.write(file, bytes);
        } catch (IOException e) {
            throw PatchException.io("cannot write " + file + ": " + e.getMessage(), e);
        }
    }

    static byte[] readAll(Path file) {
        try {
            return Files.readAllBytes(file);
        } catch (IOException e) {
            throw PatchException.io("cannot read " + file + ": " + e.getMessage(), e);
        }
    }

    /** Minimal {@code --key=value} option + positional argument parser. */
    static final class Args {
        final List<String> positionals = new ArrayList<>();
        final Map<String, String> options = new LinkedHashMap<>();
        /** Number of leading positionals already consumed by input-source resolution. */
        int positionalOffset = 0;

        static Args parse(String[] argv, int start) {
            Args a = new Args();
            for (int i = start; i < argv.length; i++) {
                String s = argv[i];
                if (s.startsWith("--")) {
                    int eq = s.indexOf('=');
                    if (eq < 0) {
                        // boolean flag, e.g. --list-methods
                        a.options.put(s.substring(2), "true");
                    } else {
                        a.options.put(s.substring(2, eq), s.substring(eq + 1));
                    }
                } else {
                    a.positionals.add(s);
                }
            }
            return a;
        }

        String opt(String name, String defaultValue) {
            return options.getOrDefault(name, defaultValue);
        }

        boolean has(String name) {
            return options.containsKey(name);
        }

        int remainingPositionals() {
            return positionals.size() - positionalOffset;
        }

        String requirePositional(int index, String what) {
            int i = positionalOffset + index;
            if (i >= positionals.size()) {
                throw new PatchException(2, "missing positional argument <" + what + ">");
            }
            return positionals.get(i);
        }

        void requireNoMorePositionals(String usage) {
            requirePositionalsExactly(0, usage);
        }

        void requirePositionalsExactly(int count, String usage) {
            if (remainingPositionals() != count) {
                throw new PatchException(2, "unexpected positional argument(s) "
                        + positionals.subList(positionalOffset, positionals.size()) + "; " + usage);
            }
        }
    }
}
