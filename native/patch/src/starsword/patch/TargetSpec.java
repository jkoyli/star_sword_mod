package starsword.patch;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * One patch target: force a method to return a constant.
 *
 * <p>Targets are supplied by the caller as an external <b>spec</b> file (UTF-8, tab separated,
 * {@code #} comment lines allowed). This repository intentionally ships no real targets -- only a
 * neutral placeholder file {@code targets.example.tsv}:
 *
 * <pre>
 * internalName	kind	value	methodName	methodDescriptor	[origClassSha256]
 * com.example.selftest.Guard	boolean	true	allow	()Z
 * com.example.selftest.Guard	void	-	doSomething	(I)V
 * com.example.selftest.Guard	null	-	objectTag	()Ljava/lang/String;
 * </pre>
 *
 * <p>Columns:
 * <ul>
 *   <li>{@code internalName} - dotted internal class name;</li>
 *   <li>{@code kind} - {@code boolean}, {@code int}, {@code void}, {@code null} or {@code identity}
 *       (case-insensitive);</li>
 *   <li>{@code value} - {@code true}/{@code false} for boolean, {@code -32768..32767} for int;
 *       ignored for void/null/identity (write {@code -} or leave empty);</li>
 *   <li>{@code methodName} + {@code methodDescriptor} - exact JVM method signature;</li>
 *   <li>{@code origClassSha256} - <b>optional</b> (6th column, may be empty). When present for a class
 *       it is used as an expected whole-class SHA-256 version lock for that class. When empty the
 *       caller has no version lock unless {@code --baseline} is supplied.</li>
 * </ul>
 *
 * <p>Patched body: for {@code boolean}/{@code int} it is exactly {@code <const>; ireturn}; for
 * {@code void} it is exactly {@code return} (a no-op method body); for {@code null} it is exactly
 * {@code aconst_null; areturn} (the method returns {@code null}). For {@code identity} it is
 * exactly {@code <aload_first_arg>; areturn} (the method returns its <b>first argument unchanged</b>):
 * instance methods use {@code aload_1; areturn} (local slot 1 = first parameter), static methods use
 * {@code aload_0; areturn} (slot 0 = first parameter). In all cases
 * {@code max_stack=1}, {@code max_locals} preserved, no exception table, no Code sub-attributes.
 *
 * <p>{@code void} targets must be void-returning methods ({@code (... )V}); {@code null} targets
 * must return an object or an array (return type {@code L...;} or starting with {@code [}).
 * Neither may be a constructor ({@code <init>}) or a static initializer ({@code <clinit>}).
 *
 * <p>{@code identity} is the <b>safe no-op</b> for "pass-through" methods such as a transformer's
 * {@code transform(input)}: returning {@code null} there would feed a {@code null} into the caller's
 * plugin chain and crash it, whereas returning the first argument makes the method a true no-op.
 * Its validation: not {@code <init>}/{@code <clinit>}, return type must be an object/array, at least
 * one parameter, and the first parameter must be a <b>reference type</b> ({@code L...;} or an array
 * type). Primitive first parameters (notably {@code long}/{@code double}, which occupy two local
 * variable slots and would need {@code aload_2}) are rejected at spec-parse time.
 */
public final class TargetSpec {
    public static final String HEADER =
            "internalName\tkind\tvalue\tmethodName\tmethodDescriptor\torigClassSha256";

    public final String internalName; // dotted
    public final String kind;         // "boolean" | "int" | "void" | "null" | "identity"
    public final String valueText;
    public final String methodName;
    public final String methodDescriptor;
    /** Optional expected whole-class SHA-256 ("" when the spec does not lock the class version). */
    public final String origClassSha256;
    /**
     * Bytecode replacing the method body for non-identity kinds. Empty for {@code identity}: that
     * body depends on the target method's static-ness, so use {@link #code(boolean)}.
     */
    public final byte[] patchCode;
    /** Human readable expected body for non-identity kinds (e.g. {@code iconst_1; ireturn}). */
    public final List<String> expectedInstructions;

    private TargetSpec(String internalName, String kind, String valueText, String methodName,
                       String methodDescriptor, String origClassSha256, byte[] patchCode,
                       List<String> expectedInstructions) {
        this.internalName = internalName;
        this.kind = kind;
        this.valueText = valueText;
        this.methodName = methodName;
        this.methodDescriptor = methodDescriptor;
        this.origClassSha256 = origClassSha256 == null ? "" : origClassSha256;
        this.patchCode = patchCode;
        this.expectedInstructions = List.copyOf(expectedInstructions);
    }

    public String methodKey() {
        return methodName + methodDescriptor;
    }

    public String display() {
        return internalName + "#" + methodName + methodDescriptor;
    }

    public boolean isBoolean() {
        return "boolean".equals(kind);
    }

    public boolean isVoid() {
        return "void".equals(kind);
    }

    public boolean isNull() {
        return "null".equals(kind);
    }

    /** {@code true} = return the first argument unchanged (safe pass-through no-op). */
    public boolean isIdentity() {
        return "identity".equals(kind);
    }

    /**
     * Bytecode to install for this spec.
     *
     * <p>Constant kinds are method-independent. {@code identity} depends on the target method being
     * static or not: instance methods take their first parameter from local slot 1 ({@code aload_1}),
     * static methods from slot 0 ({@code aload_0}); both end with {@code areturn}.
     *
     * @param staticMethod whether the target method has {@code ACC_STATIC} (ignored for constants)
     */
    public byte[] code(boolean staticMethod) {
        if (!isIdentity()) {
            return patchCode;
        }
        return new byte[]{(byte) (staticMethod ? 0x2A : 0x2B), (byte) 0xB0};
    }

    /**
     * Human readable expected javap body for this spec (mode-aware for {@code identity}).
     *
     * @param staticMethod whether the target method is static (ignored for constant kinds)
     */
    public List<String> instructions(boolean staticMethod) {
        if (!isIdentity()) {
            return expectedInstructions;
        }
        return staticMethod ? List.of("aload_0", "areturn") : List.of("aload_1", "areturn");
    }

    /**
     * Human readable patch target for logs: {@code 42 (int)}, {@code true (boolean)},
     * {@code void}, {@code null} or {@code identity}.
     */
    public String patchDisplay() {
        return isVoid() || isNull() || isIdentity() ? kind : valueText + " (" + kind + ")";
    }

    // ------------------------------------------------------------------
    // Spec I/O
    // ------------------------------------------------------------------

    /** Load and validate an external spec file. */
    public static List<TargetSpec> load(Path specFile) {
        List<String> lines;
        try {
            lines = Files.readAllLines(specFile, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new PatchException(5, "cannot read spec file " + specFile + ": " + e.getMessage()
                    + " (spec is an external input, e.g. targets.example.tsv or the caller's own file)", e);
        }
        List<TargetSpec> out = new ArrayList<>();
        Map<String, String> classLocks = new LinkedHashMap<>();
        int lineNo = 0;
        for (String raw : lines) {
            lineNo++;
            String s = raw.trim();
            if (s.isEmpty() || s.startsWith("#") || s.startsWith("internalName\t")) {
                continue;
            }
            TargetSpec spec = parseColumns(s, lineNo);
            String prev = classLocks.putIfAbsent(spec.internalName, spec.origClassSha256);
            if (prev != null && !prev.equals(spec.origClassSha256)) {
                throw new PatchException(5, "spec line " + lineNo + ": inconsistent origClassSha256 for class "
                        + spec.internalName + " (previous='" + prev + "', now='" + spec.origClassSha256 + "')");
            }
            out.add(spec);
        }
        if (out.isEmpty()) {
            throw new PatchException(5, "spec file contains no targets: " + specFile);
        }
        return out;
    }

    private static TargetSpec parseColumns(String s, int lineNo) {
        String[] parts = s.split("\t", -1);
        if (parts.length != 5 && parts.length != 6) {
            throw new PatchException(5, "spec line " + lineNo + ": expected 5 or 6 tab-separated columns "
                    + "(internalName, kind, value, methodName, methodDescriptor, [origClassSha256]), got "
                    + parts.length + " -> " + s);
        }
        String internalName = parts[0].trim();
        String kindRaw = parts[1].trim();
        String kind = kindRaw.toLowerCase(java.util.Locale.ROOT); // kind is case-insensitive
        String value = parts[2].trim();
        String methodName = parts[3].trim();
        String descriptor = parts[4].trim();
        String origClassSha256 = parts.length == 6 ? parts[5].trim() : "";
        if (internalName.isEmpty() || methodName.isEmpty() || descriptor.isEmpty()) {
            throw new PatchException(5, "spec line " + lineNo + ": empty column -> " + s);
        }
        if (!origClassSha256.isEmpty()) {
            if (!origClassSha256.matches("[0-9a-fA-F]{64}")) {
                throw new PatchException(5, "spec line " + lineNo
                        + ": origClassSha256 must be 64 hex chars when present, got '" + origClassSha256 + "'");
            }
            origClassSha256 = origClassSha256.toLowerCase();
        }
        if (!kind.equals("boolean") && !kind.equals("int") && !kind.equals("void")
                && !kind.equals("null") && !kind.equals("identity")) {
            throw new PatchException(5, "spec line " + lineNo + ": unsupported kind '" + kindRaw
                    + "' (supported: boolean, int, void, null, identity)");
        }
        byte[] code;
        List<String> instr = new ArrayList<>(2);
        if (kind.equals("identity")) {
            // identity = return the first argument unchanged (safe pass-through no-op).
            if (methodName.startsWith("<")) {
                throw new PatchException(5, "spec line " + lineNo + ": kind identity cannot target "
                        + methodName + " (constructors/<clinit> are not supported)");
            }
            if (!returnsObjectOrArray(descriptor)) {
                throw new PatchException(5, "spec line " + lineNo + ": kind identity requires an object/array"
                        + " return descriptor (return type 'L...;' or starting with '['), got '"
                        + descriptor + "' for " + methodName);
            }
            List<String> params = parameterTypes(descriptor);
            if (params == null) {
                throw new PatchException(5, "spec line " + lineNo
                        + ": malformed method descriptor for kind identity: '" + descriptor + "'");
            }
            if (params.isEmpty()) {
                throw new PatchException(5, "spec line " + lineNo + ": kind identity requires at least one"
                        + " parameter (it returns the first argument), got '" + descriptor + "' for " + methodName);
            }
            String first = params.get(0);
            if (first.equals("J") || first.equals("D")) {
                throw new PatchException(5, "spec line " + lineNo + ": kind identity does not support a "
                        + (first.equals("J") ? "long" : "double") + " first parameter (it occupies two local"
                        + " variable slots and would need aload_2); first parameter must be a reference type"
                        + " ('L...;' or '['), got '" + descriptor + "' for " + methodName);
            }
            if (!isReferenceType(first)) {
                throw new PatchException(5, "spec line " + lineNo + ": kind identity requires the first"
                        + " parameter to be a reference type ('L...;' or '['), got '" + first
                        + "' in '" + descriptor + "' for " + methodName
                        + " (primitive first parameters are rejected)");
            }
            value = "-"; // the value column is ignored for identity
            code = new byte[0]; // method-static-dependent: see TargetSpec#code(boolean)
        } else if (kind.equals("null")) {
            if (methodName.startsWith("<")) {
                throw new PatchException(5, "spec line " + lineNo + ": kind null cannot target "
                        + methodName + " (constructors/<clinit> are not supported)");
            }
            if (!returnsObjectOrArray(descriptor)) {
                throw new PatchException(5, "spec line " + lineNo + ": kind null requires an object/array"
                        + " return descriptor (return type 'L...;' or starting with '['), got '"
                        + descriptor + "' for " + methodName);
            }
            value = "-"; // the value column is ignored for null (may be "-", "null" or empty)
            code = new byte[]{(byte) 0x01, (byte) 0xB0}; // aconst_null; areturn
            instr.add("aconst_null");
            instr.add("areturn");
        } else if (kind.equals("void")) {
            if (!descriptor.endsWith(")V")) {
                throw new PatchException(5, "spec line " + lineNo + ": kind void requires a void-returning"
                        + " descriptor ending in ')V', got '" + descriptor + "' for " + methodName);
            }
            if (methodName.startsWith("<")) {
                throw new PatchException(5, "spec line " + lineNo + ": kind void cannot target "
                        + methodName + " (constructors/<clinit> are not supported)");
            }
            value = "-"; // the value column is ignored for void (may be "-", "void" or empty)
            code = new byte[]{(byte) 0xB1};
            instr.add("return");
        } else if (kind.equals("boolean")) {
            boolean v;
            if (value.equals("true")) {
                v = true;
            } else if (value.equals("false")) {
                v = false;
            } else {
                throw new PatchException(5, "spec line " + lineNo + ": boolean value must be true/false");
            }
            code = new byte[]{(byte) (v ? 0x04 : 0x03), (byte) 0xAC};
            instr.add(v ? "iconst_1" : "iconst_0");
            instr.add("ireturn");
        } else {
            int v;
            try {
                v = Integer.parseInt(value);
            } catch (NumberFormatException e) {
                throw new PatchException(5, "spec line " + lineNo + ": bad int value '" + value + "'");
            }
            if (v == -1) {
                code = new byte[]{(byte) 0x02, (byte) 0xAC};
                instr.add("iconst_m1");
            } else if (v >= 0 && v <= 5) {
                code = new byte[]{(byte) (0x03 + v), (byte) 0xAC};
                instr.add("iconst_" + v);
            } else if (v >= -128 && v <= 127) {
                code = new byte[]{(byte) 0x10, (byte) v, (byte) 0xAC};
                instr.add("bipush " + v);
            } else if (v >= -32768 && v <= 32767) {
                code = new byte[]{(byte) 0x11, (byte) (v >>> 8), (byte) v, (byte) 0xAC};
                instr.add("sipush " + v);
            } else {
                throw new PatchException(5, "spec line " + lineNo
                        + ": int value " + v + " out of supported range (-32768..32767)");
            }
            instr.add("ireturn");
        }
        return new TargetSpec(internalName, kind, value, methodName, descriptor, origClassSha256, code, instr);
    }

    /**
     * True when the return type of a JVM method descriptor is an object reference
     * ({@code L...;}) or an array ({@code [}-prefixed, including primitive arrays such as {@code [B}).
     */
    private static boolean returnsObjectOrArray(String descriptor) {
        int close = descriptor.lastIndexOf(')');
        if (close < 0 || close + 1 >= descriptor.length()) {
            return false;
        }
        String ret = descriptor.substring(close + 1);
        if (ret.startsWith("[")) {
            return true;
        }
        return ret.startsWith("L") && ret.endsWith(";") && ret.length() >= 3;
    }

    /**
     * Parse the parameter part of a JVM method descriptor into raw type strings
     * (e.g. {@code ["Ljava/lang/String;", "[B", "J", "D", "I"]}).
     *
     * @return list of types (empty = no parameters), or {@code null} when the descriptor is malformed
     */
    private static List<String> parameterTypes(String descriptor) {
        if (descriptor == null || !descriptor.startsWith("(")) {
            return null;
        }
        int close = descriptor.indexOf(')');
        if (close < 0) {
            return null;
        }
        List<String> types = new ArrayList<>(4);
        int i = 1;
        while (i < close) {
            int start = i;
            while (i < close && descriptor.charAt(i) == '[') {
                i++;
            }
            if (i >= close) {
                return null;
            }
            char c = descriptor.charAt(i);
            if (c == 'L') {
                int semi = descriptor.indexOf(';', i);
                if (semi < 0 || semi >= close) {
                    return null;
                }
                i = semi + 1;
            } else if (c == 'Z' || c == 'B' || c == 'C' || c == 'S' || c == 'I'
                    || c == 'J' || c == 'F' || c == 'D') {
                i++;
            } else {
                return null;
            }
            types.add(descriptor.substring(start, i));
        }
        return types;
    }

    /** True for a reference type token: {@code L...;} object or an array ({@code [}-prefixed). */
    private static boolean isReferenceType(String type) {
        if (type == null || type.isEmpty()) {
            return false;
        }
        if (type.startsWith("[")) {
            return true;
        }
        return type.startsWith("L") && type.endsWith(";") && type.length() >= 3;
    }

    /** Group targets by class internal name, preserving file order. */
    public static Map<String, List<TargetSpec>> groupByClass(List<TargetSpec> specs) {
        Map<String, List<TargetSpec>> map = new LinkedHashMap<>();
        for (TargetSpec t : specs) {
            map.computeIfAbsent(t.internalName, k -> new ArrayList<>()).add(t);
        }
        return map;
    }

    /** Expected whole-class SHA-256 supplied by the spec, or "" when the spec does not lock it. */
    public static String specClassLock(List<TargetSpec> specsForClass) {
        for (TargetSpec t : specsForClass) {
            if (!t.origClassSha256.isEmpty()) {
                return t.origClassSha256;
            }
        }
        return "";
    }
}
