package cn.autoforged.star_sword_mod_1785589476.dispatch;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 打空补丁的结构指纹。与 {@code agent/ClassStructure} 同算法、同判据：
 * <b>只允许改方法体</b>，类访问标志/类名/父类/接口/字段/方法（access+name+descriptor）必须完全一致。
 *
 * <p>为什么不直接引用 agent 子项目的那份：agent jar 由 system 类加载器加载，模组侧
 * （ModLauncher GAME 层）看不到它；为了不把 agent 类复制进发布 jar，这里保留一份纯 JDK 实现。
 * 两份的离线回归必须同时通过（{@code ClassStructureTest} / {@code DispatchTest}）。
 */
public final class HollowStructure {

    private HollowStructure() {
    }

    public static boolean sameStructure(byte[] before, byte[] after) {
        String left = fingerprint(before);
        String right = fingerprint(after);
        return left != null && left.equals(right);
    }

    public static String fingerprint(byte[] bytes) {
        if (bytes == null || bytes.length < 10) {
            return null;
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            if (in.readInt() != 0xCAFEBABE) {
                return null;
            }
            in.readUnsignedShort();
            in.readUnsignedShort();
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
                    i++;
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
