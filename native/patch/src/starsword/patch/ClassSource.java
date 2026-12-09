package starsword.patch;

import java.io.Closeable;
import java.util.List;

/**
 * Read-only input source of class bytes for the offline patch tool.
 *
 * <p>Two implementations exist:
 * <ul>
 *   <li>{@link Jar} — the development-time jar ({@code sourceKind=jar});</li>
 *   <li>{@link ClassDir} — a directory tree of loose {@code *.class} files, i.e. <b>runtime bytes
 *       dumped from a live JVM</b> ({@code sourceKind=classes}). File names are irrelevant: every
 *       {@code *.class} file is parsed and indexed by the class's own internal name.</li>
 * </ul>
 *
 * <p>All commands ({@code scan}/{@code fingerprint}/{@code baseline}/{@code patch}/{@code verify})
 * work identically on both sources. The native-agent match contract is always
 * <em>internalName + SHA-256 of the original class bytes</em>, so when the source is a runtime
 * dump directory the {@code origClassSha256} in {@code manifest.tsv} is exactly the SHA-256 of the
 * dumped file bytes — which is what the native agent sees at {@code ClassFileLoadHook} time.
 */
public interface ClassSource extends Closeable {
    /** {@code "jar"} or {@code "classes"}. */
    String kind();

    /** Stable one-line identity, e.g. {@code jar:/abs/path/x.jar} or {@code classes:/abs/dumpdir}. */
    String label();

    /** Absolute path of the jar file or of the classes directory. */
    String location();

    /** Jar file name, or the directory name for a classes source. */
    String fileName();

    /** Jar size in bytes, or {@code -1} for a classes directory. */
    long size();

    /**
     * Source fingerprint: the jar file SHA-256 ({@code sourceKind=jar}) or a stable composite
     * SHA-256 of all indexed classes ({@code sourceKind=classes}, see {@link ClassDir}).
     */
    String sha256();

    /** Number of classes visible in this source. */
    int classCount();

    /** All internal class names (dotted, e.g. {@code com.example.Foo}) in a deterministic order. */
    List<String> listInternalNames();

    /**
     * Informational locator of a class inside this source: the jar entry name or the source-relative
     * file path. Used only in human-readable reports / JSON; matching never depends on it.
     * Returns {@code null} when the class is not in this source.
     */
    String entryNameOf(String internalNameDotted);

    boolean hasClass(String internalNameDotted);

    byte[] readClass(String internalNameDotted);

    @Override
    default void close() {
        // most sources are stateless/pure reads
    }
}
