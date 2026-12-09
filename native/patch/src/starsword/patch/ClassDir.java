package starsword.patch;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * Read-only view of a directory tree of loose {@code *.class} files.
 *
 * <p>Intended for <b>runtime class bytes</b> exported from a live JVM (a "dump dir"): the directory
 * is walked recursively and every regular file ending in {@code .class} is parsed and indexed by the
 * class's own internal name. <b>File names and directory layout are ignored</b> — only the bytes
 * matter, so renamed/relocated dumps behave exactly like the original jar entries.
 *
 * <p>Duplicate internal names (two files containing the same class) are rejected: that would make
 * the runtime match ambiguous. Pass a directory containing only the classes you want to work with.
 *
 * <p>The composite {@code sha256()} of a classes source is
 * {@code SHA-256(concat over classes in name order of UTF8(internalName TAB classSha256 LF))};
 * it is only a human/脚本 convenience fingerprint of the whole dump, never a match key.
 */
public final class ClassDir implements ClassSource {
    public final Path dir;

    /** dotted internal name -> file, sorted by internal name. */
    private final Map<String, Path> byName = new TreeMap<>();
    /** dotted internal name -> SHA-256 of the file bytes (cached during the scan). */
    private final Map<String, String> classSha = new LinkedHashMap<>();

    private ClassDir(Path dir) {
        this.dir = dir;
    }

    public static ClassDir open(Path dir) {
        if (!Files.isDirectory(dir)) {
            throw new PatchException(7, "classes directory not found: " + dir.toAbsolutePath()
                    + " (pass --classes=<dir> pointing at a directory of loose .class files)");
        }
        ClassDir cd = new ClassDir(dir.toAbsolutePath().normalize());
        cd.scan();
        return cd;
    }

    private void scan() {
        List<Path> files;
        try (Stream<Path> stream = Files.walk(dir)) {
            files = stream.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".class"))
                    .sorted()
                    .toList();
        } catch (IOException e) {
            throw PatchException.io("cannot walk classes directory " + dir + ": " + e.getMessage(), e);
        }
        for (Path file : files) {
            byte[] bytes = PatchTool.readAll(file);
            ClassFileLite cf;
            try {
                cf = ClassFileLite.parse(bytes);
            } catch (PatchException e) {
                throw new PatchException(7, "not a class file: " + file + " (" + e.getMessage() + ")", e);
            }
            Path previous = byName.putIfAbsent(cf.internalName, file);
            if (previous != null) {
                throw new PatchException(7, "duplicate class " + cf.internalName + " in " + dir
                        + ": " + previous + " and " + file
                        + " (a classes source must contain at most one file per internal name)");
            }
            classSha.put(cf.internalName, Sha.sha256Hex(bytes));
        }
        if (byName.isEmpty()) {
            throw new PatchException(7, "no .class files found in " + dir
                    + " (the directory is scanned recursively; is this really the dump dir?)");
        }
    }

    /** Composite fingerprint of the whole dump (name-sorted): see class javadoc. */
    @Override
    public String sha256() {
        MessageDigest md = Sha.sha256();
        for (Map.Entry<String, String> e : classSha.entrySet()) {
            md.update((e.getKey() + "\t" + e.getValue() + "\n").getBytes(StandardCharsets.UTF_8));
        }
        return Sha.hex(md.digest());
    }

    @Override
    public String kind() {
        return "classes";
    }

    @Override
    public String label() {
        return "classes:" + dir;
    }

    @Override
    public String location() {
        return dir.toString();
    }

    @Override
    public String fileName() {
        Path name = dir.getFileName();
        return name == null ? dir.toString() : name.toString();
    }

    @Override
    public long size() {
        return -1;
    }

    @Override
    public int classCount() {
        return byName.size();
    }

    @Override
    public List<String> listInternalNames() {
        return new ArrayList<>(byName.keySet());
    }

    @Override
    public String entryNameOf(String internalNameDotted) {
        Path file = byName.get(internalNameDotted);
        if (file == null) {
            return null;
        }
        return dir.relativize(file).toString().replace('\\', '/');
    }

    @Override
    public boolean hasClass(String internalNameDotted) {
        return byName.containsKey(internalNameDotted);
    }

    @Override
    public byte[] readClass(String internalNameDotted) {
        Path file = byName.get(internalNameDotted);
        if (file == null) {
            throw new PatchException(4, "class not found in classes directory " + dir + ": "
                    + internalNameDotted + " (the directory is scanned recursively by internal name)");
        }
        return PatchTool.readAll(file);
    }
}
