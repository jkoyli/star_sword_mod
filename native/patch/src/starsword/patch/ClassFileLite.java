package starsword.patch;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;

/**
 * Minimal class-file parser / inspector (pure JDK, no ASM).
 *
 * <p>Only the parts needed by the offline patcher are modelled:
 * magic/version, the complete constant pool (kept byte-for-byte so it can be
 * copied verbatim), class header, fields (offsets only), methods with their
 * attributes and the {@code Code} attribute layout, and class attributes range.
 *
 * <p>The parser is deliberately allocation-light on the byte side: all offsets
 * are offsets into {@link #bytes}, so callers can splice the original file.
 */
public final class ClassFileLite {

    // ----- constant pool tags (JVMS 4.4) -----
    public static final int CP_UTF8 = 1;
    public static final int CP_INTEGER = 3;
    public static final int CP_FLOAT = 4;
    public static final int CP_LONG = 5;
    public static final int CP_DOUBLE = 6;
    public static final int CP_CLASS = 7;
    public static final int CP_STRING = 8;
    public static final int CP_FIELDREF = 9;
    public static final int CP_METHODREF = 10;
    public static final int CP_INTERFACE_METHODREF = 11;
    public static final int CP_NAME_AND_TYPE = 12;
    public static final int CP_METHOD_HANDLE = 15;
    public static final int CP_METHOD_TYPE = 16;
    public static final int CP_DYNAMIC = 17;
    public static final int CP_INVOKE_DYNAMIC = 18;
    public static final int CP_MODULE = 19;
    public static final int CP_PACKAGE = 20;

    public final byte[] bytes;
    public final int minorVersion;
    public final int majorVersion;

    public final int cpCount;
    public final int[] cpTag;
    public final int[] cpDataOffset;
    public final String[] cpUtf8;

    /** Offset just past the constant pool. */
    public final int cpEnd;
    /** Offset of {@code access_flags} of the class header. */
    public final int headerStart;
    /** Offset just past the interfaces table == start of the fields section. */
    public final int headerEnd;

    public final int accessFlags;
    public final int thisClassIndex;
    public final String internalName; // dotted, e.g. com.example.selftest.Guard
    public final int superClassIndex;
    public final String superName; // dotted, or null (java/lang/Object)
    public final List<String> interfaces; // dotted

    /** Offset of fields_count. */
    public final int fieldsStart;
    /** Offset just past the fields table == start of the methods section. */
    public final int fieldsEnd;
    /** Offset of methods_count. */
    public final int methodsStart;
    /** Offset just past the methods table == start of the class attributes. */
    public final int methodsEnd;

    public final List<FieldInfo> fields;
    public final List<MethodInfo> methods;

    // ------------------------------------------------------------------
    // Nested model
    // ------------------------------------------------------------------

    public static final class AttrInfo {
        public final int nameIndex;
        public final String name;
        /** Offset of the u2 attribute_name_index. */
        public final int start;
        /** Offset of the attribute payload (the u4 length is at start+2). */
        public final int dataOffset;
        public final int length;
        /** Offset just past this attribute. */
        public final int end;

        AttrInfo(int nameIndex, String name, int start, int dataOffset, int length, int end) {
            this.nameIndex = nameIndex;
            this.name = name;
            this.start = start;
            this.dataOffset = dataOffset;
            this.length = length;
            this.end = end;
        }
    }

    public static final class FieldInfo {
        public final int accessFlags;
        public final int nameIndex;
        public final String name;
        public final int descriptorIndex;
        public final String descriptor;
        public final List<AttrInfo> attributes;

        FieldInfo(int accessFlags, int nameIndex, String name, int descriptorIndex, String descriptor,
                  List<AttrInfo> attributes) {
            this.accessFlags = accessFlags;
            this.nameIndex = nameIndex;
            this.name = name;
            this.descriptorIndex = descriptorIndex;
            this.descriptor = descriptor;
            this.attributes = attributes;
        }
    }

    public static final class CodeInfo {
        public final AttrInfo attr;
        public final int maxStack;
        public final int maxLocals;
        public final int codeLength;
        /** Offset of the first bytecode byte. */
        public final int codeOffset;
        public final int exceptionTableLength;
        public final int attributesCount;

        CodeInfo(AttrInfo attr, int maxStack, int maxLocals, int codeLength, int codeOffset,
                 int exceptionTableLength, int attributesCount) {
            this.attr = attr;
            this.maxStack = maxStack;
            this.maxLocals = maxLocals;
            this.codeLength = codeLength;
            this.codeOffset = codeOffset;
            this.exceptionTableLength = exceptionTableLength;
            this.attributesCount = attributesCount;
        }

        /** Raw bytecode bytes (copy). */
        public byte[] codeBytes(byte[] fileBytes) {
            byte[] out = new byte[codeLength];
            System.arraycopy(fileBytes, codeOffset, out, 0, codeLength);
            return out;
        }
    }

    public static final class MethodInfo {
        public final int accessFlags;
        public final int nameIndex;
        public final String name;
        public final int descriptorIndex;
        public final String descriptor;
        /** Offset of the u2 access_flags of this method_info. */
        public final int start;
        /** Offset of the u2 attributes_count of this method_info. */
        public final int attributesCountOffset;
        public final List<AttrInfo> attributes;
        /** Code attribute model, or null for abstract/native methods. */
        public final CodeInfo code;
        /** Offset just past this method_info. */
        public final int end;

        MethodInfo(int accessFlags, int nameIndex, String name, int descriptorIndex, String descriptor,
                   int start, int attributesCountOffset, List<AttrInfo> attributes, CodeInfo code, int end) {
            this.accessFlags = accessFlags;
            this.nameIndex = nameIndex;
            this.name = name;
            this.descriptorIndex = descriptorIndex;
            this.descriptor = descriptor;
            this.start = start;
            this.attributesCountOffset = attributesCountOffset;
            this.attributes = attributes;
            this.code = code;
            this.end = end;
        }

        public String key() {
            return name + descriptor;
        }

        public String display() {
            return name + descriptor;
        }
    }

    // ------------------------------------------------------------------
    // Parse
    // ------------------------------------------------------------------

    private ClassFileLite(Parser p) {
        this.bytes = p.b;

        int magic = p.u4();
        if (magic != 0xCAFEBABE) {
            throw new PatchException(7, "not a class file: bad magic 0x" + Integer.toHexString(magic));
        }
        this.minorVersion = p.u2();
        this.majorVersion = p.u2();
        this.cpCount = p.u2();
        if (cpCount < 1) {
            throw new PatchException(7, "bad constant_pool_count " + cpCount);
        }
        this.cpTag = new int[cpCount];
        this.cpDataOffset = new int[cpCount];
        this.cpUtf8 = new String[cpCount];
        for (int i = 1; i < cpCount; i++) {
            int tag = p.u1();
            cpTag[i] = tag;
            cpDataOffset[i] = p.pos;
            switch (tag) {
                case CP_UTF8: {
                    int len = p.u2();
                    p.need(len);
                    cpUtf8[i] = new String(p.b, p.pos, len, StandardCharsets.UTF_8);
                    p.pos += len;
                    break;
                }
                case CP_INTEGER:
                case CP_FLOAT:
                    p.skip(4);
                    break;
                case CP_LONG:
                case CP_DOUBLE:
                    p.skip(8);
                    i++; // occupies two constant-pool slots
                    break;
                case CP_CLASS:
                case CP_STRING:
                case CP_METHOD_TYPE:
                case CP_MODULE:
                case CP_PACKAGE:
                    p.skip(2);
                    break;
                case CP_FIELDREF:
                case CP_METHODREF:
                case CP_INTERFACE_METHODREF:
                case CP_NAME_AND_TYPE:
                case CP_DYNAMIC:
                case CP_INVOKE_DYNAMIC:
                    p.skip(4);
                    break;
                case CP_METHOD_HANDLE:
                    p.skip(3);
                    break;
                default:
                    throw new PatchException(7, "unknown constant pool tag " + tag + " at index " + i);
            }
        }
        this.cpEnd = p.pos;

        this.headerStart = p.pos;
        this.accessFlags = p.u2();
        this.thisClassIndex = p.u2();
        this.superClassIndex = p.u2();
        this.internalName = className(p, thisClassIndex);
        this.superName = superClassIndex == 0 ? null : className(p, superClassIndex);

        int interfaceCount = p.u2();
        List<String> ifaces = new ArrayList<>(interfaceCount);
        for (int i = 0; i < interfaceCount; i++) {
            ifaces.add(className(p, p.u2()));
        }
        this.interfaces = List.copyOf(ifaces);
        this.headerEnd = p.pos;

        // ----- fields -----
        this.fieldsStart = p.pos;
        int fieldCount = p.u2();
        List<FieldInfo> fieldList = new ArrayList<>(fieldCount);
        for (int i = 0; i < fieldCount; i++) {
            int af = p.u2();
            int nameIdx = p.u2();
            int descIdx = p.u2();
            List<AttrInfo> attrs = readAttributes(p);
            fieldList.add(new FieldInfo(af, nameIdx, utf8(nameIdx), descIdx, utf8(descIdx), attrs));
        }
        this.fields = List.copyOf(fieldList);
        this.fieldsEnd = p.pos;

        // ----- methods -----
        this.methodsStart = p.pos;
        int methodCount = p.u2();
        List<MethodInfo> methodList = new ArrayList<>(methodCount);
        for (int i = 0; i < methodCount; i++) {
            int methodStart = p.pos;
            int af = p.u2();
            int nameIdx = p.u2();
            int descIdx = p.u2();
            int attrCountOffset = p.pos;
            List<AttrInfo> attrs = readAttributes(p);
            CodeInfo code = null;
            for (AttrInfo a : attrs) {
                if ("Code".equals(a.name)) {
                    code = parseCode(a);
                    break;
                }
            }
            methodList.add(new MethodInfo(af, nameIdx, utf8(nameIdx), descIdx, utf8(descIdx),
                    methodStart, attrCountOffset, attrs, code, p.pos));
        }
        this.methods = List.copyOf(methodList);
        this.methodsEnd = p.pos;

        // ----- class attributes (kept opaque, copied verbatim) -----
        int attrCount = p.u2();
        for (int i = 0; i < attrCount; i++) {
            p.u2(); // name_index
            int len = p.u4();
            p.skip(len);
        }
        if (p.pos != p.b.length) {
            throw new PatchException(7, "trailing bytes after class file: pos=" + p.pos + " len=" + p.b.length);
        }
    }

    private List<AttrInfo> readAttributes(Parser p) {
        int count = p.u2();
        List<AttrInfo> attrs = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            int start = p.pos;
            int nameIdx = p.u2();
            int len = p.u4();
            int dataOffset = p.pos;
            p.skip(len);
            attrs.add(new AttrInfo(nameIdx, utf8(nameIdx), start, dataOffset, len, p.pos));
        }
        return attrs;
    }

    private CodeInfo parseCode(AttrInfo attr) {
        // readAttributes() already advanced the main cursor past this attribute, so parse
        // the Code payload with an independent cursor positioned at its data offset.
        Parser p = new Parser(bytes);
        p.pos = attr.dataOffset;
        int bound = attr.dataOffset + attr.length;
        int maxStack = p.u2();
        int maxLocals = p.u2();
        int codeLength = p.u4();
        int codeOffset = p.pos;
        if (codeOffset + codeLength > bound) {
            throw new PatchException(7, "Code attribute overruns: code_length=" + codeLength);
        }
        p.skip(codeLength);
        int etl = p.u2();
        if (p.pos + etl * 8L > bound) {
            throw new PatchException(7, "exception_table overruns");
        }
        p.skip(etl * 8);
        int innerAttrCount = p.u2();
        for (int i = 0; i < innerAttrCount; i++) {
            p.u2();
            int len = p.u4();
            p.skip(len);
        }
        if (p.pos > bound) {
            throw new PatchException(7, "Code attribute inner attributes overrun");
        }
        p.pos = bound; // continue at the end of the attribute (defensive)
        return new CodeInfo(attr, maxStack, maxLocals, codeLength, codeOffset, etl, innerAttrCount);
    }

    private String className(Parser p, int index) {
        requireCpIndex(index, "class");
        if (cpTag[index] != CP_CLASS) {
            throw new PatchException(7, "constant pool index " + index + " is not CONSTANT_Class");
        }
        int nameIdx = p.u2At(cpDataOffset[index]);
        return utf8(nameIdx).replace('/', '.');
    }

    private String utf8(int index) {
        requireCpIndex(index, "utf8");
        if (cpTag[index] != CP_UTF8) {
            throw new PatchException(7, "constant pool index " + index + " is not CONSTANT_Utf8");
        }
        return cpUtf8[index];
    }

    private void requireCpIndex(int index, String what) {
        if (index <= 0 || index >= cpCount) {
            throw new PatchException(7, "bad " + what + " constant pool index " + index + " (cp_count=" + cpCount + ")");
        }
    }

    // ------------------------------------------------------------------
    // Public helpers
    // ------------------------------------------------------------------

    public static ClassFileLite parse(byte[] classBytes) {
        return new ClassFileLite(new Parser(classBytes));
    }

    public String majorVersionString() {
        return majorVersion + " (Java " + (majorVersion - 44) + ")";
    }

    public String accessFlagsHex() {
        return String.format("0x%04x", accessFlags);
    }

    public String classSha256Hex() {
        return Sha.sha256Hex(bytes);
    }

    /** Look up a method by exact name + descriptor; returns null when absent. */
    public MethodInfo findMethod(String name, String descriptor) {
        for (MethodInfo m : methods) {
            if (m.name.equals(name) && m.descriptor.equals(descriptor)) {
                return m;
            }
        }
        return null;
    }

    public MethodInfo findMethodByName(String name) {
        for (MethodInfo m : methods) {
            if (m.name.equals(name)) {
                return m;
            }
        }
        return null;
    }

    /**
     * Method fingerprint (stable across tool versions and stated in the README):
     *
     * <pre>
     * SHA-256( UTF8(descriptor) || u2(access_flags) || u4(code_length) || code_bytes )
     * </pre>
     *
     * For methods without a Code attribute (abstract/native) {@code code_length} is 0 and
     * the code section is empty.
     */
    public String methodFingerprintHex(MethodInfo m) {
        MessageDigest md = Sha.sha256();
        md.update(m.descriptor.getBytes(StandardCharsets.UTF_8));
        md.update((byte) ((m.accessFlags >>> 8) & 0xFF));
        md.update((byte) (m.accessFlags & 0xFF));
        int codeLength = m.code == null ? 0 : m.code.codeLength;
        md.update((byte) ((codeLength >>> 24) & 0xFF));
        md.update((byte) ((codeLength >>> 16) & 0xFF));
        md.update((byte) ((codeLength >>> 8) & 0xFF));
        md.update((byte) (codeLength & 0xFF));
        if (codeLength > 0) {
            md.update(bytes, m.code.codeOffset, codeLength);
        }
        return Sha.hex(md.digest());
    }

    public String methodFingerprintShort(MethodInfo m) {
        return methodFingerprintHex(m).substring(0, 12);
    }

    public String codeBytesHex(MethodInfo m) {
        if (m.code == null) {
            return "<no-code>";
        }
        StringBuilder sb = new StringBuilder(m.code.codeLength * 2);
        for (int i = 0; i < m.code.codeLength; i++) {
            int v = bytes[m.code.codeOffset + i] & 0xFF;
            sb.append(Character.forDigit(v >>> 4, 16));
            sb.append(Character.forDigit(v & 0xF, 16));
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------
    // Tiny big-endian cursor
    // ------------------------------------------------------------------

    private static final class Parser {
        final byte[] b;
        int pos;

        Parser(byte[] b) {
            if (b == null || b.length < 10) {
                throw new PatchException(7, "class file too short");
            }
            this.b = b;
        }

        void need(long n) {
            if (pos + n > b.length) {
                throw new PatchException(7, "truncated class file: need " + n + " byte(s) at " + pos
                        + ", length " + b.length);
            }
        }

        int u1() {
            need(1);
            return b[pos++] & 0xFF;
        }

        int u2() {
            need(2);
            int v = ((b[pos] & 0xFF) << 8) | (b[pos + 1] & 0xFF);
            pos += 2;
            return v;
        }

        int u4() {
            need(4);
            int v = ((b[pos] & 0xFF) << 24) | ((b[pos + 1] & 0xFF) << 16)
                    | ((b[pos + 2] & 0xFF) << 8) | (b[pos + 3] & 0xFF);
            pos += 4;
            return v;
        }

        /** Read a u2 at an absolute offset without moving the cursor. */
        int u2At(int off) {
            if (off < 0 || off + 2 > b.length) {
                throw new PatchException(7, "read out of bounds at " + off);
            }
            return ((b[off] & 0xFF) << 8) | (b[off + 1] & 0xFF);
        }

        void skip(long n) {
            need(n);
            pos += (int) n;
        }
    }
}
