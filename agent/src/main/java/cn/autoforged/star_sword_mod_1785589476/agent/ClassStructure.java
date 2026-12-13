package cn.autoforged.star_sword_mod_1785589476.agent;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 最小 class 文件结构指纹，用于回答一个问题：
 * <b>我们产出的字节是否只改了方法体，没有动结构</b>。
 *
 * <p>为什么必须有这个前置检查：watchdog 的修复路径会用到
 * {@link java.lang.instrument.Instrumentation#redefineClasses}（回退路径），而
 * {@code redefineClasses} 的限制比 retransform 更硬——按 JVMTI {@code RedefineClasses} 规范，
 * 新定义<b>不得增删/改名方法或字段、不得改方法签名、不得改修饰符、不得改继承关系/接口</b>。
 * GuardTransformer 目前只用 Javassist 的 {@code insertBefore/insertAfter/setBody}，
 * 按理只动方法体；但"按理"不能写进修复路径，所以每次产出都实际比对一遍结构指纹，
 * 相等才允许进入 redefine 缓存，否则退回"重挂 + retransform"并在日志里说明。
 *
 * <p>指纹内容：类访问标志、类名、父类名、接口列表，以及字段/方法各自的
 * {@code access + name + descriptor} 集合（顺序无关）。属性（Code/StackMapTable/
 * BootstrapMethods 等）不参与比较——它们本来就会因为改方法体而变化。
 *
 * <p>纯 JDK、无 javassist 依赖，可离线单测（{@code tools/ClassStructureTest.java}）。
 */
public final class ClassStructure {

    private ClassStructure() {
    }

    /**
     * 结构是否完全相同。
     *
     * @return {@code true} 当且仅当两份字节都能解析且结构一致；任一方解析失败都返回
     *         {@code false}（无法证明安全时不允许 redefine）
     */
    public static boolean sameStructure(byte[] before, byte[] after) {
        String left = fingerprint(before);
        String right = fingerprint(after);
        return left != null && left.equals(right);
    }

    /** 结构指纹；解析失败返回 {@code null}。 */
    public static String fingerprint(byte[] bytes) {
        if (bytes == null || bytes.length < 10) {
            return null;
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            if (in.readInt() != 0xCAFEBABE) {
                return null;
            }
            in.readUnsignedShort(); // minor
            in.readUnsignedShort(); // major
            String[] utf8 = readConstantPool(in);
            int classAccess = in.readUnsignedShort();
            String thisName = utf8[in.readUnsignedShort()];
            int superIndex = in.readUnsignedShort();
            String superName = superIndex == 0 ? "-" : utf8[superIndex];
            int interfaceCount = in.readUnsignedShort();
            List<String> interfaces = new ArrayList<>();
            for (int i = 0; i < interfaceCount; i++) {
                interfaces.add(utf8[in.readUnsignedShort()]);
            }
            List<String> fields = readMembers(in, utf8);
            List<String> methods = readMembers(in, utf8);
            Collections.sort(fields);
            Collections.sort(methods);
            return "access=" + classAccess
                    + "|this=" + thisName
                    + "|super=" + superName
                    + "|interfaces=" + interfaces
                    + "|fields=" + fields
                    + "|methods=" + methods;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private static List<String> readMembers(DataInputStream in, String[] utf8) throws IOException {
        int count = in.readUnsignedShort();
        List<String> members = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            int access = in.readUnsignedShort();
            String name = utf8[in.readUnsignedShort()];
            String descriptor = utf8[in.readUnsignedShort()];
            int attributes = in.readUnsignedShort();
            for (int j = 0; j < attributes; j++) {
                in.readUnsignedShort();
                int length = in.readInt();
                in.skipNBytes(length);
            }
            members.add(access + ":" + name + ":" + descriptor);
        }
        return members;
    }

    /**
     * 读取常量池；返回下标到 UTF-8 字符串的映射（非 Utf8 项为 {@code null}）。
     *
     * <p>只解析长度，不解析语义；但必须完整走一遍，否则后面的结构字段会错位。
     */
    private static String[] readConstantPool(DataInputStream in) throws IOException {
        int count = in.readUnsignedShort();
        String[] utf8 = new String[count];
        for (int i = 1; i < count; i++) {
            int tag = in.readUnsignedByte();
            switch (tag) {
                case 1 -> {
                    int length = in.readUnsignedShort();
                    byte[] raw = new byte[length];
                    in.readFully(raw);
                    utf8[i] = new String(raw, StandardCharsets.UTF_8);
                }
                case 3, 4 -> in.skipNBytes(4);
                case 5, 6 -> {
                    in.skipNBytes(8);
                    i++; // long/double 占两个常量池槽位
                }
                case 7, 8, 16, 19, 20 -> in.skipNBytes(2);
                case 9, 10, 11, 12, 17, 18 -> in.skipNBytes(4);
                case 15 -> in.skipNBytes(3);
                default -> throw new IOException("unsupported constant pool tag " + tag);
            }
        }
        return utf8;
    }
}
