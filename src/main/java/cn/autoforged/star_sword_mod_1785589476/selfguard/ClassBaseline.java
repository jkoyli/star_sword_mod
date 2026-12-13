package cn.autoforged.star_sword_mod_1785589476.selfguard;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;

/**
 * 一个关键类的“标准字节 + 结构”基线。
 *
 * <p>三层信息，缺一不可：
 * <ul>
 *   <li>{@link #byteHash()}：标准 class 文件字节的 SHA-256，用于回答“字节是否被改过”；</li>
 *   <li>{@link #structureHash()}：常量池之外的方法/字段数量与名称+描述符列表的 SHA-256，
 *       用于回答“是不是只换了方法体（结构可 redefine）还是增删了成员（不可 redefine）”；</li>
 *   <li>{@link #savedAtMillis()}：抓取时刻，排查“基线是不是旧版本残留”。</li>
 * </ul>
 *
 * <p>TSV 一行一个类，首行是注释头；写入走同目录临时文件 + 原子 rename，读坏文件
 * 返回空列表而不是半份数据（调用方必须重新 capture，绝不拿坏基线做“未篡改”判断）。
 *
 * <p>纯 JDK：不引用任何 MC/Forge/模组类型，可在无游戏的测试进程里直接使用。
 */
public final class ClassBaseline {

    /** TSV 表头（以 {@code #} 开头，解析时跳过）。 */
    public static final String TSV_HEADER =
            "#class\tbyte_sha256\tstructure_sha256\tsaved_at_millis";

    private static final int HASH_HEX_LENGTH = 64;

    private final String className;
    private final String byteHash;
    private final String structureHash;
    private final long savedAtMillis;

    private ClassBaseline(String className, String byteHash, String structureHash, long savedAtMillis) {
        this.className = className;
        this.byteHash = byteHash;
        this.structureHash = structureHash;
        this.savedAtMillis = savedAtMillis;
    }

    /**
     * 从标准字节创建基线。
     *
     * @throws IllegalArgumentException 类名空白或字节不是可解析的 class 文件
     */
    public static ClassBaseline create(String className, byte[] standardBytes, long savedAtMillis) {
        if (className == null || className.isBlank()) {
            throw new IllegalArgumentException("className blank");
        }
        String structure = structureFingerprint(standardBytes);
        if (structure == null) {
            throw new IllegalArgumentException("not a parseable class file: " + className);
        }
        return new ClassBaseline(className, sha256(standardBytes), structure, savedAtMillis);
    }

    /** TSV 行（不含换行符）。 */
    public String toTsvLine() {
        return className + '\t' + byteHash + '\t' + structureHash + '\t' + savedAtMillis;
    }

    public String className() {
        return className;
    }

    /** 标准字节的 SHA-256（小写十六进制）。 */
    public String byteHash() {
        return byteHash;
    }

    /** 结构指纹（小写十六进制，64 字符）。 */
    public String structureHash() {
        return structureHash;
    }

    public long savedAtMillis() {
        return savedAtMillis;
    }

    /** 保存时刻的 ISO-8601 字符串（只用于日志，不参与比较）。 */
    public String savedAtIso() {
        return java.time.Instant.ofEpochMilli(savedAtMillis).toString();
    }

    /** 当前字节是否与标准字节完全一致。 */
    public boolean matches(byte[] currentBytes) {
        return currentBytes != null && byteHash.equals(sha256(currentBytes));
    }

    /** 当前字节的结构是否与基线一致（忽略方法体/常量池差异）。 */
    public boolean sameStructure(byte[] currentBytes) {
        String current = structureFingerprint(currentBytes);
        return current != null && current.equals(structureHash);
    }

    /** 两个字节数组的结构是否相同；任一不可解析 ⇒ {@code false}。 */
    public static boolean structureEquals(byte[] left, byte[] right) {
        String a = structureFingerprint(left);
        String b = structureFingerprint(right);
        return a != null && a.equals(b);
    }

    /**
     * 结构指纹：字段数量 + {@code name:descriptor} 列表 + 方法数量 + {@code name:descriptor} 列表，
     * 再对整个规范化文本做 SHA-256。
     *
     * <p>刻意<b>不</b>包含常量池、方法体、class 文件版本与类名：前两者变化不影响 redefine 可行性，
     * 类名由每条基线自己携带。解析失败（截断/魔数错误/未知常量池标签）返回 {@code null}。
     */
    public static String structureFingerprint(byte[] classBytes) {
        if (classBytes == null || classBytes.length < 10) {
            return null;
        }
        try {
            DataInputStream in = new DataInputStream(new ByteArrayInputStream(classBytes));
            if (in.readInt() != 0xCAFEBABE) {
                return null;
            }
            in.readUnsignedShort(); // minor
            in.readUnsignedShort(); // major

            int constantPoolCount = in.readUnsignedShort();
            String[] utf8 = new String[constantPoolCount];
            for (int index = 1; index < constantPoolCount; index++) {
                int tag = in.readUnsignedByte();
                switch (tag) {
                    case 1 -> utf8[index] = in.readUTF();
                    case 3, 4 -> in.skipNBytes(4);
                    case 5, 6 -> {
                        in.skipNBytes(8);
                        index++;
                    }
                    case 7, 8, 16, 19, 20 -> in.skipNBytes(2);
                    case 9, 10, 11, 12, 17, 18 -> in.skipNBytes(4);
                    case 15 -> in.skipNBytes(3);
                    default -> {
                        return null;
                    }
                }
            }

            in.readUnsignedShort(); // access_flags
            in.readUnsignedShort(); // this_class
            in.readUnsignedShort(); // super_class

            int interfaceCount = in.readUnsignedShort();
            in.skipNBytes((long) interfaceCount * 2);

            StringBuilder canonical = new StringBuilder(768);

            int fieldCount = in.readUnsignedShort();
            canonical.append("F:").append(fieldCount).append('\n');
            for (int i = 0; i < fieldCount; i++) {
                in.readUnsignedShort(); // access
                String name = utf8At(utf8, in.readUnsignedShort());
                String descriptor = utf8At(utf8, in.readUnsignedShort());
                if (name == null || descriptor == null) {
                    return null;
                }
                canonical.append(name).append(':').append(descriptor).append('\n');
                skipAttributes(in);
            }

            int methodCount = in.readUnsignedShort();
            canonical.append("M:").append(methodCount).append('\n');
            for (int i = 0; i < methodCount; i++) {
                in.readUnsignedShort(); // access
                String name = utf8At(utf8, in.readUnsignedShort());
                String descriptor = utf8At(utf8, in.readUnsignedShort());
                if (name == null || descriptor == null) {
                    return null;
                }
                canonical.append(name).append(':').append(descriptor).append('\n');
                skipAttributes(in);
            }

            return sha256(canonical.toString().getBytes(StandardCharsets.UTF_8));
        } catch (EOFException truncated) {
            return null;
        } catch (IOException | RuntimeException broken) {
            return null;
        }
    }

    private static String utf8At(String[] pool, int index) {
        return index > 0 && index < pool.length ? pool[index] : null;
    }

    private static void skipAttributes(DataInputStream in) throws IOException {
        int count = in.readUnsignedShort();
        for (int i = 0; i < count; i++) {
            in.readUnsignedShort(); // attribute_name_index
            long length = Integer.toUnsignedLong(in.readInt());
            in.skipNBytes(length);
        }
    }

    /** SHA-256 小写十六进制。 */
    public static String sha256(byte[] bytes) {
        if (bytes == null) {
            return "";
        }
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    // ===================== TSV 持久化 =====================

    /** 单条基线原子写入（覆盖目标文件；目标为空时写表头）。 */
    public void save(Path file) throws IOException {
        saveAll(file, List.of(this));
    }

    /** 多条基线原子写入：同目录 temp 文件 → 原子 move（不支持时退化为 replace）。 */
    public static void saveAll(Path file, Collection<ClassBaseline> baselines) throws IOException {
        Objects.requireNonNull(file, "file");
        Objects.requireNonNull(baselines, "baselines");
        StringBuilder out = new StringBuilder(TSV_HEADER).append('\n');
        for (ClassBaseline baseline : baselines) {
            out.append(baseline.toTsvLine()).append('\n');
        }
        Path parent = file.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Path temp = Files.createTempFile(parent, "selfguard-baseline-", ".tmp");
        boolean moved = false;
        try {
            Files.writeString(temp, out.toString(), StandardCharsets.UTF_8);
            try {
                Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException noAtomic) {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
            }
            moved = true;
        } finally {
            if (!moved) {
                Files.deleteIfExists(temp);
            }
        }
    }

    /** 读取第一条基线；文件缺失/损坏/为空返回 {@code null}。 */
    public static ClassBaseline load(Path file) {
        List<ClassBaseline> all = loadAll(file);
        return all.isEmpty() ? null : all.get(0);
    }

    /**
     * 读取所有基线。文件缺失返回空列表；任一数据行不合法则整体返回空列表
     * （宁可让调用方重新 capture，也不使用半份/坏基线）。
     */
    public static List<ClassBaseline> loadAll(Path file) {
        if (file == null) {
            return List.of();
        }
        try {
            if (!Files.isRegularFile(file)) {
                return List.of();
            }
            List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            List<ClassBaseline> result = new ArrayList<>();
            for (String raw : lines) {
                if (raw == null) {
                    return List.of();
                }
                String line = raw.strip();
                if (line.isEmpty() || line.startsWith("#")) {
                    continue;
                }
                String[] cells = line.split("\t", -1);
                if (cells.length != 4) {
                    return List.of();
                }
                String className = cells[0];
                String byteHash = cells[1];
                String structureHash = cells[2];
                if (className.isBlank()
                        || !isHexHash(byteHash)
                        || !isHexHash(structureHash)) {
                    return List.of();
                }
                long savedAt;
                try {
                    savedAt = Long.parseLong(cells[3]);
                } catch (NumberFormatException badTime) {
                    return List.of();
                }
                result.add(new ClassBaseline(className, byteHash, structureHash, savedAt));
            }
            return List.copyOf(result);
        } catch (IOException | RuntimeException broken) {
            return List.of();
        }
    }

    private static boolean isHexHash(String value) {
        if (value == null || value.length() != HASH_HEX_LENGTH) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f');
            if (!hex) {
                return false;
            }
        }
        return true;
    }

    @Override
    public String toString() {
        return "ClassBaseline{" + className + ", bytes=" + byteHash
                + ", structure=" + structureHash + ", savedAt=" + savedAtIso() + '}';
    }
}
