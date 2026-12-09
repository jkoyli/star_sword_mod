package starsword.patch;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Rewrites a class file so that selected methods return a constant, return {@code null}, become
 * a no-op ({@code kind=void}: a single {@code return}), or return their first argument unchanged
 * ({@code kind=identity}: {@code aload_<first-arg>; areturn}).
 *
 * <p>Patch strategy ("minimum surgery"):
 * <ul>
 *   <li>constant pool, class header, fields and class attributes are copied byte-for-byte;</li>
 *   <li>method count and per-method attribute count are unchanged;</li>
 *   <li>only the {@code Code} attribute payload of the target method is replaced with
 *       {@code max_stack=1, max_locals=<original>, code_length=N, <iconst|bipush|sipush>; ireturn}
 *       (or {@code return} for {@code kind=void}, {@code aconst_null; areturn} for {@code kind=null},
 *       {@code aload_1; areturn} / {@code aload_0; areturn} for {@code kind=identity}),
 *       {@code exception_table_length=0, attributes_count=0} and its u4 length is rewritten;</li>
 *   <li>all length fields are therefore recomputed implicitly because we re-emit the file
 *       sequentially (no in-place splice).</li>
 * </ul>
 */
public final class Patcher {
    /** JVM {@code ACC_STATIC} access flag. */
    private static final int ACC_STATIC = 0x0008;

    private Patcher() {
    }

    /** True when the given method access flags contain {@code ACC_STATIC}. */
    public static boolean isStaticMethod(int methodAccessFlags) {
        return (methodAccessFlags & ACC_STATIC) != 0;
    }

    /** Build a patched class file from original bytes. */
    public static byte[] patchClass(ClassFileLite cf, List<TargetSpec> specs) {
        Map<String, TargetSpec> plan = new LinkedHashMap<>();
        for (TargetSpec spec : specs) {
            if (cf.findMethod(spec.methodName, spec.methodDescriptor) == null) {
                throw new PatchException(4, "target method not found in " + cf.internalName + ": " + spec.display());
            }
            TargetSpec prev = plan.put(spec.methodKey(), spec);
            if (prev != null) {
                throw new PatchException(5, "duplicate target for " + spec.display());
            }
        }
        return rebuild(cf, plan);
    }

    private static byte[] rebuild(ClassFileLite cf, Map<String, TargetSpec> plan) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(cf.bytes.length + 64);
        byte[] b = cf.bytes;
        // magic..constant pool
        out.write(b, 0, cf.cpEnd);
        // class header: access_flags..interfaces
        out.write(b, cf.cpEnd, cf.headerEnd - cf.cpEnd);
        // fields
        out.write(b, cf.fieldsStart, cf.fieldsEnd - cf.fieldsStart);
        // methods
        writeU2(out, cf.methods.size());
        for (ClassFileLite.MethodInfo m : cf.methods) {
            TargetSpec spec = plan.get(m.key());
            if (spec == null) {
                out.write(b, m.start, m.end - m.start);
                continue;
            }
            if (m.code == null) {
                throw new PatchException(4, "target method has no Code attribute (abstract/native?): " + spec.display());
            }
            writeU2(out, m.accessFlags);
            writeU2(out, m.nameIndex);
            writeU2(out, m.descriptorIndex);
            writeU2(out, m.attributes.size());
            for (ClassFileLite.AttrInfo a : m.attributes) {
                if ("Code".equals(a.name)) {
                    byte[] code = spec.code(isStaticMethod(m.accessFlags));
                    // new Code attribute: 12 fixed bytes + patch code
                    int newLen = 12 + code.length;
                    writeU2(out, a.nameIndex);
                    writeU4(out, newLen);
                    writeU2(out, 1);                 // max_stack
                    writeU2(out, m.code.maxLocals);  // max_locals preserved
                    writeU4(out, code.length);
                    out.write(code, 0, code.length);
                    writeU2(out, 0);                 // exception_table_length
                    writeU2(out, 0);                 // attributes_count
                } else {
                    out.write(b, a.start, a.end - a.start);
                }
            }
        }
        // class attributes
        out.write(b, cf.methodsEnd, cf.bytes.length - cf.methodsEnd);
        return out.toByteArray();
    }

    /**
     * Post-patch structural validation. Throws {@link PatchException} with exit code 6 on mismatch.
     *
     * @param patched  parsed patched class
     * @param original parsed original class (may be null to skip "untouched method" comparison)
     * @param specs    targets applied to this class
     */
    public static void validatePatchedClass(ClassFileLite patched, ClassFileLite original, List<TargetSpec> specs) {
        if (original != null && !patched.internalName.equals(original.internalName)) {
            throw new PatchException(6, "patched class internal name changed: "
                    + original.internalName + " -> " + patched.internalName);
        }
        Set<String> patchedKeys = new LinkedHashSet<>();
        for (TargetSpec spec : specs) {
            patchedKeys.add(spec.methodKey());
            ClassFileLite.MethodInfo m = patched.findMethod(spec.methodName, spec.methodDescriptor);
            if (m == null) {
                throw new PatchException(6, "patched class lost target method: " + spec.display());
            }
            if (m.code == null) {
                throw new PatchException(6, "patched target method has no Code: " + spec.display());
            }
            if (m.code.maxStack != 1) {
                throw new PatchException(6, "max_stack expected 1, got " + m.code.maxStack + " for " + spec.display());
            }
            byte[] expectedCode = spec.code(isStaticMethod(m.accessFlags));
            if (m.code.codeLength != expectedCode.length) {
                throw new PatchException(6, "code_length expected " + expectedCode.length + ", got "
                        + m.code.codeLength + " for " + spec.display());
            }
            byte[] actual = m.code.codeBytes(patched.bytes);
            if (!java.util.Arrays.equals(actual, expectedCode)) {
                throw new PatchException(6, "patched bytecode mismatch for " + spec.display() + ": got "
                        + Patcher.hex(actual) + ", expected " + Patcher.hex(expectedCode));
            }
            if (m.code.exceptionTableLength != 0) {
                throw new PatchException(6, "exception_table_length expected 0 for " + spec.display());
            }
            if (m.code.attributesCount != 0) {
                throw new PatchException(6, "Code sub-attributes expected 0 for " + spec.display());
            }
            if (original != null) {
                ClassFileLite.MethodInfo om = original.findMethod(spec.methodName, spec.methodDescriptor);
                if (om != null && om.code != null && om.code.maxLocals != m.code.maxLocals) {
                    throw new PatchException(6, "max_locals changed for " + spec.display() + ": "
                            + om.code.maxLocals + " -> " + m.code.maxLocals);
                }
                if (om != null && om.accessFlags != m.accessFlags) {
                    throw new PatchException(6, "access_flags changed for " + spec.display());
                }
            }
        }
        if (original != null) {
            validateUntouchedMethods(original, patched, patchedKeys);
        }
    }

    /**
     * Every method that is not a patch target must keep the exact same fingerprint,
     * and method ordering/count must be unchanged.
     */
    public static void validateUntouchedMethods(ClassFileLite original, ClassFileLite patched,
                                                Set<String> patchedKeys) {
        if (original.methods.size() != patched.methods.size()) {
            throw new PatchException(6, "method count changed: " + original.methods.size()
                    + " -> " + patched.methods.size());
        }
        for (int i = 0; i < original.methods.size(); i++) {
            ClassFileLite.MethodInfo om = original.methods.get(i);
            ClassFileLite.MethodInfo pm = patched.findMethod(om.name, om.descriptor);
            if (pm == null) {
                throw new PatchException(6, "method disappeared after patch: " + om.name + om.descriptor);
            }
            if (!patchedKeys.contains(om.key())) {
                String of = original.methodFingerprintHex(om);
                String pf = patched.methodFingerprintHex(pm);
                if (!of.equals(pf)) {
                    throw new PatchException(6, "non-target method changed: " + original.internalName + "#"
                            + om.name + om.descriptor + " (" + of.substring(0, 12) + " -> " + pf.substring(0, 12) + ")");
                }
            }
        }
    }

    /** Validate that untouched classes are byte-identical (used for unrelated class / other outputs). */
    public static void validateUnchangedClass(ClassFileLite original, ClassFileLite patched) {
        String a = Sha.sha256Hex(original.bytes);
        String c = Sha.sha256Hex(patched.bytes);
        if (!a.equals(c)) {
            throw new PatchException(6, "class changed unexpectedly: " + original.internalName);
        }
    }

    public static String hex(byte[] data) {
        return Sha.hex(data);
    }

    /** Expected javap instruction texts for a spec (e.g. ["iconst_1", "ireturn"]); identity is mode-aware. */
    public static List<String> expectedInstructionList(TargetSpec spec, int methodAccessFlags) {
        return new ArrayList<>(spec.instructions(isStaticMethod(methodAccessFlags)));
    }

    private static void writeU2(ByteArrayOutputStream out, int v) {
        out.write((v >>> 8) & 0xFF);
        out.write(v & 0xFF);
    }

    private static void writeU4(ByteArrayOutputStream out, int v) {
        out.write((v >>> 24) & 0xFF);
        out.write((v >>> 16) & 0xFF);
        out.write((v >>> 8) & 0xFF);
        out.write(v & 0xFF);
    }
}
