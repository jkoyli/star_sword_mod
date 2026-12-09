package starsword.patch;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.util.Enumeration;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Read-only view of the target jar (the jar itself is never modified).
 *
 * <p>Also the {@code sourceKind=jar} implementation of {@link ClassSource}; the loose-class
 * alternative for runtime bytes is {@link ClassDir}.
 */
public final class Jar implements ClassSource {
    public final Path file;
    public final long size;
    public final String sha256;

    private final ZipFile zip;

    private Jar(Path file, long size, String sha256, ZipFile zip) {
        this.file = file;
        this.size = size;
        this.sha256 = sha256;
        this.zip = zip;
    }

    public static Jar open(Path file) {
        if (!Files.isRegularFile(file)) {
            throw new PatchException(7, "jar not found: " + file.toAbsolutePath());
        }
        long size;
        String sha;
        try {
            size = Files.size(file);
            MessageDigest md = Sha.sha256();
            try (InputStream in = Files.newInputStream(file);
                 DigestInputStream din = new DigestInputStream(in, md)) {
                byte[] buf = new byte[64 * 1024];
                while (din.read(buf) >= 0) {
                    // digest only
                }
            }
            sha = Sha.hex(md.digest());
        } catch (IOException e) {
            throw PatchException.io("cannot read jar " + file + ": " + e.getMessage(), e);
        }
        try {
            return new Jar(file, size, sha, new ZipFile(file.toFile()));
        } catch (IOException e) {
            throw PatchException.io("cannot open jar " + file + ": " + e.getMessage(), e);
        }
    }

    public String fileName() {
        return file.getFileName().toString();
    }

    /** Entry name for a dotted internal class name, e.g. com.example.selftest.Guard -> .../Guard.class. */
    public static String entryName(String internalNameDotted) {
        return internalNameDotted.replace('.', '/') + ".class";
    }

    public boolean hasClass(String internalNameDotted) {
        ZipEntry e = zip.getEntry(entryName(internalNameDotted));
        return e != null && !e.isDirectory();
    }

    public byte[] readClass(String internalNameDotted) {
        String entry = entryName(internalNameDotted);
        ZipEntry e = zip.getEntry(entry);
        if (e == null || e.isDirectory()) {
            throw new PatchException(4, "class not found in jar: " + internalNameDotted + " (entry " + entry + ")");
        }
        try (InputStream in = zip.getInputStream(e)) {
            return in.readAllBytes();
        } catch (IOException ex) {
            throw PatchException.io("cannot read jar entry " + entry + ": " + ex.getMessage(), ex);
        }
    }

    public int classCount() {
        return listClassNames().size();
    }

    // ------------------------------------------------------------------
    // ClassSource implementation (jar mode)
    // ------------------------------------------------------------------

    @Override
    public String kind() {
        return "jar";
    }

    @Override
    public String label() {
        return "jar:" + file.toAbsolutePath();
    }

    @Override
    public String location() {
        return file.toAbsolutePath().toString();
    }

    @Override
    public long size() {
        return size;
    }

    @Override
    public String sha256() {
        return sha256;
    }

    @Override
    public List<String> listInternalNames() {
        List<String> names = new java.util.ArrayList<>();
        for (String entry : listClassNames()) {
            names.add(entry.substring(0, entry.length() - ".class".length()).replace('/', '.'));
        }
        names.sort(String::compareTo);
        return names;
    }

    @Override
    public String entryNameOf(String internalNameDotted) {
        return hasClass(internalNameDotted) ? entryName(internalNameDotted) : null;
    }

    /** All class entries in the jar, as slash-separated entry names (e.g. com/example/selftest/Guard.class). */
    public List<String> listClassNames() {
        java.util.List<String> names = new java.util.ArrayList<>();
        Enumeration<? extends ZipEntry> en = zip.entries();
        while (en.hasMoreElements()) {
            ZipEntry e = en.nextElement();
            if (!e.isDirectory() && e.getName().endsWith(".class")) {
                names.add(e.getName());
            }
        }
        return names;
    }

    @Override
    public void close() {
        try {
            zip.close();
        } catch (IOException ignored) {
            // read-only
        }
    }
}
