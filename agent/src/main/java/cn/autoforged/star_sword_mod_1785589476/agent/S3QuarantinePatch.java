package cn.autoforged.star_sword_mod_1785589476.agent;

import java.util.ArrayList;
import java.util.List;

/**
 * S3′ 的<b>唯一字节改写件</b>：把一个 {@code ClassFileTransformer} 实现类的
 * {@code transform(...)} 方法体替换成 {@code return null}。
 *
 * <h2>为什么只改方法体</h2>
 * <p>改完的类必须能过 {@link ClassStructure#sameStructure(byte[], byte[])}，否则
 * {@code redefineClasses} 会被 JVM 拒绝（不能增删/改名成员、不能改签名/修饰符/继承）。
 * 本类只重写目标方法的 {@code Code} 属性，常量池、字段、方法表、访问标志一律原样拷贝，
 * 因此结构指纹天然不变；仍然每次产出都实际比对一遍，不把"按理"写进隔离路径。
 *
 * <h2>覆盖哪些方法</h2>
 * <p>{@link java.lang.instrument.ClassFileTransformer} 有两个 {@code transform} 重载：
 * Java 9 的 6 参默认方法和老的 5 参方法。JPLIS 调用的是 6 参版本（默认实现会委托 5 参）；
 * 只改 5 参时，一个"只覆写 6 参"的 transformer 仍然生效。所以本类对两个已知签名都改，
 * 但<b>不新增方法</b>：类里没有哪个重载，就不动哪个。
 *
 * <p>纯 JDK、可离线单测，不依赖 javassist / 游戏类。
 */
public final class S3QuarantinePatch {

    /** 老的 5 参签名（Java 6/8 的实现通常覆写它）。 */
    public static final String DESC_LEGACY =
            "(Ljava/lang/ClassLoader;Ljava/lang/String;Ljava/lang/Class;"
                    + "Ljava/security/ProtectionDomain;[B)[B";

    /** Java 9+ 的 6 参签名（JPLIS 实际调用它）。 */
    public static final String DESC_MODULE =
            "(Ljava/lang/Module;Ljava/lang/ClassLoader;Ljava/lang/String;Ljava/lang/Class;"
                    + "Ljava/security/ProtectionDomain;[B)[B";

    private static final String METHOD_NAME = "transform";
    private static final int ACC_STATIC = 0x0008;

    /** 改写结果。{@code ok=false} 时 {@code patched} 为 {@code null}，{@code reason} 可直接入日志。 */
    public record Result(boolean ok, byte[] patched, List<String> descriptors,
                         List<String> keptDescriptors, String reason) {
        public Result {
            descriptors = List.copyOf(descriptors);
            keptDescriptors = List.copyOf(keptDescriptors);
        }

        public static Result reject(String reason) {
            return new Result(false, null, List.of(), List.of(), reason);
        }
    }

    private S3QuarantinePatch() {
    }

    /**
     * 把 {@code transform} 的两个已知重载改成 {@code return null}。
     *
     * @param classBytes 类的<b>当前基线</b>整类字节（必须能 redefine）
     * @return 成功时 {@code patched} 是重写后的整类字节，且结构指纹与输入相同
     */
    public static Result patchTransformReturnNull(byte[] classBytes) {
        if (classBytes == null || classBytes.length < 10) {
            return Result.reject("bytes-empty");
        }
        if (!ClassStructure.sameStructure(classBytes, classBytes)) {
            return Result.reject("unparseable");
        }
        try {
            ClassFile file = ClassFile.parse(classBytes);
            List<String> patched = new ArrayList<>();
            List<String> kept = new ArrayList<>();
            for (Method method : file.methods) {
                if (!METHOD_NAME.equals(method.name)) {
                    continue;
                }
                if (!DESC_LEGACY.equals(method.descriptor) && !DESC_MODULE.equals(method.descriptor)) {
                    // 别的 transform 重载不碰：只处理共享契约里那两个已知签名。
                    continue;
                }
                if (method.codeAttributeIndex < 0) {
                    kept.add(method.descriptor); // 抽象/无 Code：不能改，也不假装改了
                    continue;
                }
                patched.add(method.descriptor);
            }
            if (patched.isEmpty()) {
                return Result.reject("no-transform-method");
            }
            byte[] output = file.rewrite(patched);
            if (output == null) {
                return Result.reject("rewrite-failed");
            }
            if (!ClassStructure.sameStructure(classBytes, output)) {
                // 理论上不会发生；真发生就说明改写器动了结构，宁可放弃。
                return Result.reject("structure-changed");
            }
            return new Result(true, output, patched, kept, "");
        } catch (Throwable t) {
            return Result.reject("parse-error:" + t.getClass().getSimpleName());
        }
    }

    /**
     * <b>通用扩展（死亡页加速器复用 S3′ 原语）</b>：把任意一个方法的方法体替换成
     * "按返回类型返回默认值"（void→return；int 族→0；long/float/double→0；对象/数组→null）。
     *
     * <p>与 {@link #patchTransformReturnNull(byte[])} 共用同一个 class 解析/重写器：
     * 只改目标方法（名字 + 描述符双重匹配，天然区分同名重载）的 {@code Code} 属性，
     * 常量池/字段/方法表/访问标志原样拷贝，产出必定过 {@link ClassStructure#sameStructure}。
     *
     * <p>本方法不读磁盘、不碰 applydump：基线有效性由调用方（{@link S3Baseline}）负责。
     */
    public static Result patchMethodReturnDefault(byte[] classBytes, String methodName, String descriptor) {
        if (classBytes == null || classBytes.length < 10) {
            return Result.reject("bytes-empty");
        }
        if (methodName == null || methodName.isBlank() || descriptor == null || descriptor.isBlank()) {
            return Result.reject("bad-target");
        }
        if (!ClassStructure.sameStructure(classBytes, classBytes)) {
            return Result.reject("unparseable");
        }
        try {
            ClassFile file = ClassFile.parse(classBytes);
            boolean found = false;
            boolean hasCode = false;
            for (Method method : file.methods) {
                if (methodName.equals(method.name) && descriptor.equals(method.descriptor)) {
                    found = true;
                    hasCode = method.codeAttributeIndex >= 0;
                    break;
                }
            }
            if (!found) {
                return Result.reject("no-such-method");
            }
            if (!hasCode) {
                return Result.reject("no-code");
            }
            byte[] output = file.rewriteMethod(methodName, descriptor);
            if (output == null) {
                return Result.reject("rewrite-failed");
            }
            if (!ClassStructure.sameStructure(classBytes, output)) {
                return Result.reject("structure-changed");
            }
            return new Result(true, output, List.of(descriptor), List.of(), "");
        } catch (Throwable t) {
            return Result.reject("parse-error:" + t.getClass().getSimpleName());
        }
    }

    /**
     * 取某个方法 {@code Code} 属性里的原始字节码（不含 max_stack/max_locals/异常表）。
     *
     * <p>用途：把磁盘类字节里的 {@code transform} 与 native {@code applydump} 读到的
     * "当前已应用字节"比对，证明磁盘字节就是当前生效的基线，而不是一份过期副本。
     *
     * @return 找不到方法 / 方法没有 Code / 解析失败返回 {@code null}
     */
    public static byte[] methodCode(byte[] classBytes, String methodName, String descriptor) {
        if (classBytes == null) {
            return null;
        }
        try {
            ClassFile file = ClassFile.parse(classBytes);
            for (Method method : file.methods) {
                if (methodName.equals(method.name)
                        && (descriptor == null || descriptor.equals(method.descriptor))
                        && method.code != null) {
                    return method.code.clone();
                }
            }
        } catch (Throwable ignored) {
            // fall through
        }
        return null;
    }

    /** 类里声明的 {@code transform} 重载（已知签名），用于日志/判定。 */
    public static List<String> transformDescriptors(byte[] classBytes) {
        List<String> out = new ArrayList<>();
        try {
            ClassFile file = ClassFile.parse(classBytes);
            for (Method method : file.methods) {
                if (METHOD_NAME.equals(method.name)
                        && (DESC_LEGACY.equals(method.descriptor)
                        || DESC_MODULE.equals(method.descriptor))) {
                    out.add(method.descriptor);
                }
            }
        } catch (Throwable ignored) {
            // 解析失败返回空表
        }
        return out;
    }

    // ------------------------------------------------------------------ parser

    private static final class Method {
        int access;
        String name;
        String descriptor;
        int codeAttributeIndex = -1;
        byte[] code;
        int returnSlots;
    }

    /**
     * 只解析到"方法表 + 属性边界"的最小 class 读取器。
     *
     * <p>重写时不做常量池重排：目标方法的 Code 属性长度固定成 14 字节
     * （max_stack=1, max_locals=参数槽, code_length=2, code={aconst_null, areturn},
     * 异常表 0, Code 子属性 0），其余字节逐段拷贝。
     */
    private static final class ClassFile {
        final byte[] data;
        int methodsCountOffset;
        int methodsStart;
        int methodsEnd;
        final List<Method> methods = new ArrayList<>();
        String[] utf8;

        private ClassFile(byte[] data) {
            this.data = data;
        }

        static ClassFile parse(byte[] data) {
            ClassFile file = new ClassFile(data);
            file.doParse();
            return file;
        }

        private void doParse() {
            int pos = 0;
            if (u4(pos) != 0xCAFEBABE) {
                throw new IllegalArgumentException("bad-magic");
            }
            pos += 8; // magic + minor + major
            int cpCount = u2(pos);
            pos += 2;
            utf8 = new String[cpCount];
            for (int i = 1; i < cpCount; i++) {
                int tag = u1(pos++);
                switch (tag) {
                    case 1 -> {
                        int length = u2(pos);
                        pos += 2;
                        utf8[i] = new String(data, pos, length, java.nio.charset.StandardCharsets.UTF_8);
                        pos += length;
                    }
                    case 3, 4 -> pos += 4;
                    case 5, 6 -> {
                        pos += 8;
                        i++;
                    }
                    case 7, 8, 16, 19, 20 -> pos += 2;
                    case 9, 10, 11, 12, 17, 18 -> pos += 4;
                    case 15 -> pos += 3;
                    default -> throw new IllegalArgumentException("cp-tag-" + tag);
                }
            }
            pos += 6; // access, this, super
            int interfaces = u2(pos);
            pos += 2 + interfaces * 2;
            int fields = u2(pos);
            pos += 2;
            for (int i = 0; i < fields; i++) {
                pos += 6;
                int attributes = u2(pos);
                pos += 2;
                for (int j = 0; j < attributes; j++) {
                    pos += 2;
                    int length = u4(pos);
                    pos += 4 + length;
                }
            }
            methodsCountOffset = pos;
            int methodCount = u2(pos);
            pos += 2;
            methodsStart = pos;
            for (int i = 0; i < methodCount; i++) {
                Method method = new Method();
                method.access = u2(pos);
                int nameIndex = u2(pos + 2);
                int descIndex = u2(pos + 4);
                method.name = utf8[nameIndex];
                method.descriptor = utf8[descIndex];
                pos += 6;
                int attributes = u2(pos);
                pos += 2;
                for (int j = 0; j < attributes; j++) {
                    int attrNameIndex = u2(pos);
                    int attrLength = u4(pos + 2);
                    int info = pos + 6;
                    if ("Code".equals(utf8[attrNameIndex]) && method.codeAttributeIndex < 0) {
                        method.codeAttributeIndex = pos;
                        method.code = parseCode(info, attrLength);
                        method.returnSlots = returnSlots(method.descriptor, method.access);
                    }
                    pos = info + attrLength;
                }
                methods.add(method);
            }
            methodsEnd = pos;
            // 类属性不参与改写：保留原始尾部即可（直接拷到 methodsEnd 之后的字节）。
        }

        private byte[] parseCode(int info, int attrLength) {
            // max_stack(2) max_locals(2) code_length(4) code(...)
            int codeLength = u4(info + 4);
            if (codeLength < 0 || codeLength > attrLength - 8 || info + 8 + codeLength > data.length) {
                throw new IllegalArgumentException("bad-code");
            }
            byte[] code = new byte[codeLength];
            System.arraycopy(data, info + 8, code, 0, codeLength);
            return code;
        }

        byte[] rewrite(List<String> descriptors) {
            try {
                java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(data.length + 32);
                out.write(data, 0, methodsStart); // 到方法表内容之前（含 methods_count）
                int pos = methodsStart;
                for (Method method : methods) {
                    out.write(data, pos, 6);
                    int attributes = u2(pos + 6);
                    pos += 8; // 6 字节成员头 + attributes_count
                    writeU2(out, attributes);
                    boolean patch = descriptors.contains(method.descriptor)
                            && METHOD_NAME.equals(method.name);
                    for (int j = 0; j < attributes; j++) {
                        int attrNameIndex = u2(pos);
                        int attrLength = u4(pos + 2);
                        int info = pos + 6;
                        if (patch && "Code".equals(utf8[attrNameIndex])) {
                            writeU2(out, attrNameIndex);
                            writeU4(out, 14);
                            writeU2(out, 1); // max_stack
                            writeU2(out, Math.max(method.returnSlots, 1)); // max_locals
                            writeU4(out, 2); // code_length
                            out.write(0x01); // aconst_null
                            out.write(0xb0); // areturn
                            writeU2(out, 0); // exception_table_length
                            writeU2(out, 0); // attributes_count
                            patch = false; // 一个方法只可能有一个 Code
                        } else {
                            out.write(data, pos, 6 + attrLength);
                        }
                        pos = info + attrLength;
                    }
                }
                out.write(data, methodsEnd, data.length - methodsEnd); // 类属性
                return out.toByteArray();
            } catch (Throwable t) {
                return null;
            }
        }

        /** 通用版：只替换"名字 + 描述符"精确命中的那一个方法的 Code。 */
        byte[] rewriteMethod(String targetName, String targetDescriptor) {
            try {
                java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(data.length + 32);
                out.write(data, 0, methodsStart);
                int pos = methodsStart;
                boolean done = false;
                for (Method method : methods) {
                    out.write(data, pos, 6);
                    int attributes = u2(pos + 6);
                    pos += 8;
                    writeU2(out, attributes);
                    boolean patch = !done
                            && targetName.equals(method.name)
                            && targetDescriptor.equals(method.descriptor);
                    for (int j = 0; j < attributes; j++) {
                        int attrNameIndex = u2(pos);
                        int attrLength = u4(pos + 2);
                        int info = pos + 6;
                        if (patch && "Code".equals(utf8[attrNameIndex])) {
                            ReturnShape shape = returnShape(method.descriptor);
                            if (shape == null) {
                                return null;
                            }
                            int codeLength = shape.codeLength;
                            writeU2(out, attrNameIndex);
                            writeU4(out, 12 + codeLength);
                            writeU2(out, shape.maxStack);
                            writeU2(out, Math.max(method.returnSlots, shape.minLocals));
                            writeU4(out, codeLength);
                            out.write(shape.prefix);
                            if (codeLength == 2) {
                                out.write(shape.returnOpcode);
                            }
                            writeU2(out, 0);
                            writeU2(out, 0);
                            patch = false;
                            done = true;
                        } else {
                            out.write(data, pos, 6 + attrLength);
                        }
                        pos = info + attrLength;
                    }
                }
                if (!done) {
                    return null;
                }
                out.write(data, methodsEnd, data.length - methodsEnd);
                return out.toByteArray();
            } catch (Throwable t) {
                return null;
            }
        }

        /** 目标方法的默认返回形状；不支持的类型返回 {@code null}（fail-open）。 */
        private static ReturnShape returnShape(String descriptor) {
            int close = descriptor == null ? -1 : descriptor.indexOf(')');
            if (close < 0 || close + 1 >= descriptor.length()) {
                return null;
            }
            char ret = descriptor.charAt(close + 1);
            return switch (ret) {
                case 'V' -> new ReturnShape(0xb1, 0, 1, 0, 1);
                case 'Z', 'B', 'C', 'S', 'I' -> new ReturnShape(0x03, 0xac, 2, 1, 1);
                case 'J' -> new ReturnShape(0x09, 0xad, 2, 2, 1);
                case 'F' -> new ReturnShape(0x0b, 0xae, 2, 1, 1);
                case 'D' -> new ReturnShape(0x0e, 0xaf, 2, 2, 1);
                case 'L', '[' -> new ReturnShape(0x01, 0xb0, 2, 1, 1);
                default -> null;
            };
        }

        private static final class ReturnShape {
            final int prefix;
            final int returnOpcode;
            final int codeLength;
            final int maxStack;
            final int minLocals;

            ReturnShape(int prefix, int returnOpcode, int codeLength, int maxStack, int minLocals) {
                this.prefix = prefix;
                this.returnOpcode = returnOpcode;
                this.codeLength = codeLength;
                this.maxStack = maxStack;
                this.minLocals = minLocals;
            }
        }

        private int u1(int pos) {
            return data[pos] & 0xff;
        }

        private int u2(int pos) {
            return ((data[pos] & 0xff) << 8) | (data[pos + 1] & 0xff);
        }

        private int u4(int pos) {
            return ((data[pos] & 0xff) << 24) | ((data[pos + 1] & 0xff) << 16)
                    | ((data[pos + 2] & 0xff) << 8) | (data[pos + 3] & 0xff);
        }

        private static void writeU2(java.io.ByteArrayOutputStream out, int value) {
            out.write((value >>> 8) & 0xff);
            out.write(value & 0xff);
        }

        private static void writeU4(java.io.ByteArrayOutputStream out, int value) {
            out.write((value >>> 24) & 0xff);
            out.write((value >>> 16) & 0xff);
            out.write((value >>> 8) & 0xff);
            out.write(value & 0xff);
        }

        /** 参数槽数（long/double 占 2）+（非静态）this。 */
        private static int returnSlots(String descriptor, int access) {
            int slots = (access & ACC_STATIC) == 0 ? 1 : 0;
            int i = 1;
            while (i < descriptor.length() && descriptor.charAt(i) != ')') {
                char c = descriptor.charAt(i);
                switch (c) {
                    case 'Z', 'B', 'C', 'S', 'I', 'F' -> {
                        slots++;
                        i++;
                    }
                    case 'J', 'D' -> {
                        slots += 2;
                        i++;
                    }
                    case 'L' -> {
                        slots++;
                        i = descriptor.indexOf(';', i) + 1;
                    }
                    case '[' -> {
                        slots++;
                        i++;
                        while (i < descriptor.length()
                                && (descriptor.charAt(i) == '[' || descriptor.charAt(i) == 'L')) {
                            if (descriptor.charAt(i) == 'L') {
                                i = descriptor.indexOf(';', i) + 1;
                                break;
                            }
                            i++;
                        }
                    }
                    default -> i++;
                }
            }
            return slots;
        }
    }
}
