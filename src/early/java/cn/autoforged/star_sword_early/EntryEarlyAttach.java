package cn.autoforged.star_sword_early;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.jar.JarFile;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Batches 3-0 / 3-2: the "T-1" helper prestart executed from the earliest
 * ModLauncher service (ITS loaded from the companion early jar).
 *
 * <p>It runs in the launcher/service class loader, therefore it is deliberately
 * pure JDK: no Minecraft/Forge/mod classes. It only uses JDK APIs, reads the
 * main mod jar from {@code mods/}, extracts the embedded agent jar + native
 * library into {@code config/star_sword/early/}, and spawns the standalone
 * {@code Attacher} helper process to load the native agent into this JVM before
 * mod discovery continues.
 *
 * <p>Every step is best-effort and never throws into ModLauncher. On failure the
 * reason is written to {@code star_sword.entry.fallback} and the entry log; the
 * mod's normal runtime attach ladder remains the fallback.
 */
final class EntryEarlyAttach {

    static final String PROP_SELECTED = "star_sword.entry.selected";
    static final String PROP_PRESTART = "star_sword.entry.prestart";
    static final String PROP_FALLBACK = "star_sword.entry.fallback";
    static final String PROP_MODJAR = "star_sword.entry.modjar";
    static final String PROP_DISABLE = "star_sword.entry.prestart";
    static final String VALUE_OFF = "off";
    static final String ENTRY_LOG = "logs/star_sword_entry.log";
    static final String READY_FILE = "config/star_sword/.attachguard-ready";
    static final String TRUST_CACHE = "config/star_sword/.trust-cache.tsv";
    static final String ATTACHER_CLASS = "cn.autoforged.star_sword_mod_1785589476.agent.Attacher";
    static final String AGENT_RESOURCE = "agent/star_sword_agent.jar";
    static final String AGENT_JAR_NAME = "star_sword_agent.jar";
    static final long HELPER_TIMEOUT_MS = 30_000L;
    static final String READY_WAIT_MS = "30000";

    private static final AtomicBoolean STARTED = new AtomicBoolean();

    private EntryEarlyAttach() {
    }

    /** Called by {@link EntryActivation#activate(String, String)} for ITS/ITDS. */
    static void startIfEnabled(String tag) {
        try {
            if (isOff()) {
                set(PROP_PRESTART, "off");
                log("entry.prestart=off reason=disabledByProperty");
                return;
            }
            if (!STARTED.compareAndSet(false, true)) {
                log("entry.prestart.duplicate reason=already-started tag=" + tag);
                return;
            }
            if (startupNativeAlreadyPresent()) {
                set(PROP_SELECTED, "premain-agentpath");
                set(PROP_PRESTART, "skipped");
                log("entry.selected=premain-agentpath entry.prestart=skipped reason=startupAgentPath");
                return;
            }
            set(PROP_SELECTED, tag == null || tag.isBlank() ? "its" : tag);
            set(PROP_PRESTART, "pending");
            log("entry.selected=" + get(PROP_SELECTED, "its") + " entry.prestart=pending pid="
                    + currentPid());
            Thread worker = new Thread(() -> prestart(tag), "ss-early-prestart");
            worker.setDaemon(true);
            worker.start();
        } catch (Throwable t) {
            fallback("prestart-init-" + simple(t));
        }
    }

    private static void prestart(String tag) {
        Path gameDir;
        try {
            gameDir = EntryActivation.gameDir().toAbsolutePath().normalize();
        } catch (Throwable t) {
            fallback("gameDir-" + simple(t));
            return;
        }
        try {
            Path mainJar = findMainJar(gameDir);
            if (mainJar == null) {
                fallback("main-jar-not-found");
                return;
            }
            byte[] agentBytes;
            byte[] libBytes;
            String libName = platformLibName();
            try (ZipFile zip = new ZipFile(mainJar.toFile())) {
                agentBytes = readEntry(zip, AGENT_RESOURCE);
                if (agentBytes == null) {
                    fallback("agent-jar-missing");
                    return;
                }
                libBytes = readEntry(zip, nativeResource(libName));
                if (libBytes == null) {
                    // Tolerate a slightly different resource directory while keeping the
                    // platform file name exact (win-x64/linux-x64/mac-*).
                    ZipEntry entry = findLibEntry(zip, libName);
                    libBytes = entry == null ? null : readEntry(zip, entry);
                }
                if (libBytes == null) {
                    fallback("native-lib-missing:" + libName);
                    return;
                }
            }

            String agentSha = sha256(agentBytes);
            String libSha = sha256(libBytes);
            Path agentJar = gameDir.resolve("config/star_sword/early/agent")
                    .resolve(agentSha.substring(0, 12)).resolve(AGENT_JAR_NAME);
            Path libFile = gameDir.resolve("config/star_sword/early/native")
                    .resolve(libSha.substring(0, 12)).resolve(libName);
            writeAtomically(agentJar, agentBytes);
            writeAtomically(libFile, libBytes);

            // Stale per-process identity files must not make the early native agent arm
            // block with a previous run's trust entries. The Java agent rewrites both.
            deleteQuietly(gameDir.resolve(READY_FILE));
            deleteQuietly(gameDir.resolve(TRUST_CACHE));

            String options = nativeOptions(gameDir);
            Path helperLog = gameDir.resolve("logs/star_sword_early_helper.log");
            Files.createDirectories(helperLog.getParent());
            Path javaExe = javaExecutable();
            if (javaExe == null || !Files.isRegularFile(javaExe)) {
                fallback("no-java-exe");
                return;
            }
            List<String> command = new ArrayList<>();
            command.add(javaExe.toString());
            command.add("-Xms16m");
            command.add("-Xmx64m");
            command.add("-XX:MaxMetaspaceSize=96m");
            command.add("-XX:ReservedCodeCacheSize=32m");
            command.add("-Dstar_sword.premain.helper=true");
            command.add("-cp");
            command.add(agentJar.toString());
            command.add(ATTACHER_CLASS);
            command.add(Long.toString(currentPid()));
            command.add("--lib");
            command.add(libFile.toString());
            command.add("--lib-options");
            command.add(options);

            ProcessBuilder builder = new ProcessBuilder(command);
            builder.directory(gameDir.toFile());
            builder.redirectErrorStream(true);
            builder.redirectOutput(helperLog.toFile());
            Map<String, String> env = builder.environment();
            for (String name : new String[]{"JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS"}) {
                env.remove(name);
            }
            long started = System.nanoTime();
            Process process = builder.start();
            log("entry.prestart.spawned selected=" + tag + " helperPid=" + process.pid()
                    + " mainJar=" + mainJar.getFileName() + " agentJar=" + agentJar
                    + " lib=" + libFile + " options=" + options);
            boolean finished = process.waitFor(HELPER_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            long tookMs = (System.nanoTime() - started) / 1_000_000L;
            if (!finished) {
                try {
                    process.destroyForcibly();
                } catch (Throwable ignored) {
                    // best effort
                }
                fallback("helper-timeout:" + tookMs + "ms");
                return;
            }
            int exit = process.exitValue();
            if (exit == 0) {
                String selected = (tag == null || tag.isBlank() ? "its" : tag) + "+helper";
                set(PROP_SELECTED, selected);
                set(PROP_PRESTART, "ok");
                log("entry.selected=" + selected + " entry.prestart=ok exit=0 tookMs=" + tookMs
                        + " helperLog=" + helperLog);
            } else {
                fallback("helper-exit-" + exit + ":tookMs=" + tookMs);
            }
        } catch (Throwable t) {
            fallback("exception-" + simple(t));
        }
    }

    private static Path findMainJar(Path gameDir) {
        String explicit = System.getProperty(PROP_MODJAR);
        if (explicit != null && !explicit.isBlank()) {
            Path path = Path.of(explicit.trim());
            if (!path.isAbsolute()) {
                path = gameDir.resolve(path);
            }
            return Files.isRegularFile(path) ? path.toAbsolutePath().normalize() : null;
        }
        Path mods = gameDir.resolve("mods");
        if (!Files.isDirectory(mods)) {
            return null;
        }
        List<Path> candidates = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(mods)) {
            for (Path path : stream) {
                String name = path.getFileName().toString().toLowerCase(Locale.ROOT);
                if (Files.isRegularFile(path) && name.startsWith("star_sword_mod-")
                        && name.endsWith(".jar")) {
                    candidates.add(path);
                }
            }
        } catch (Throwable t) {
            return null;
        }
        candidates.sort(Comparator.comparingLong((Path p) -> {
            try {
                return Files.getLastModifiedTime(p).toMillis();
            } catch (Throwable t) {
                return 0L;
            }
        }).reversed());
        for (Path candidate : candidates) {
            try (ZipFile zip = new ZipFile(candidate.toFile())) {
                if (zip.getEntry(AGENT_RESOURCE) != null) {
                    return candidate.toAbsolutePath().normalize();
                }
            } catch (Throwable ignored) {
                // try the next jar
            }
        }
        return null;
    }

    private static String nativeResource(String libName) {
        return "starsword/native/" + platformDir() + "/" + libName;
    }

    private static ZipEntry findLibEntry(ZipFile zip, String libName) {
        var entries = zip.entries();
        while (entries.hasMoreElements()) {
            ZipEntry entry = entries.nextElement();
            String name = entry.getName();
            if (!entry.isDirectory() && name.startsWith("starsword/native/")
                    && name.toLowerCase(Locale.ROOT).endsWith("/" + libName.toLowerCase(Locale.ROOT))) {
                return entry;
            }
        }
        return null;
    }

    private static byte[] readEntry(ZipFile zip, String name) {
        ZipEntry entry = zip.getEntry(name);
        return entry == null || entry.isDirectory() ? null : readEntry(zip, entry);
    }

    private static byte[] readEntry(ZipFile zip, ZipEntry entry) {
        try (InputStream in = zip.getInputStream(entry)) {
            return in.readAllBytes();
        } catch (Throwable t) {
            return null;
        }
    }

    private static void writeAtomically(Path target, byte[] bytes) throws IOException {
        Files.createDirectories(target.getParent());
        boolean same = false;
        if (Files.isRegularFile(target)) {
            try {
                same = Files.size(target) == bytes.length
                        && sha256(Files.readAllBytes(target)).equals(sha256(bytes));
            } catch (Throwable ignored) {
                same = false;
            }
        }
        if (same) {
            return;
        }
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp-" + currentPid());
        Files.write(tmp, bytes);
        try {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } catch (Throwable t) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static String nativeOptions(Path gameDir) {
        StringBuilder out = new StringBuilder();
        out.append("log=").append(gameDir.resolve("logs/star_sword_jvmti.log").toAbsolutePath());
        out.append(",attachguardreadywait=").append(READY_WAIT_MS);
        // policy 的 attachguard 真正接线到 native：读实际生效的 policy.json（mods/config 兼容
        // override 优先），解析失败/缺失一律回落 block（绝不把 policy 失败当 off）。
        EarlyAttachGuardPolicy.Effective attachguard =
                EarlyAttachGuardPolicy.effectiveAttachguard(gameDir);
        out.append(",attachguard=").append(attachguard.value());
        out.append(",attachguardsource=").append(attachguard.source());
        log("entry.attachguard value=" + attachguard.value()
                + " source=" + attachguard.source()
                + " policy=" + attachguard.path()
                + (attachguard.fallback() ? " fallback=" + attachguard.reason() : ""));
        String extra = properties(gameDir.resolve("config/star_sword/agent.properties"))
                .getOrDefault("star_sword.native.options", "");
        if (!extra.isBlank()) {
            out.append(',').append(extra.trim());
        }
        return out.toString();
    }

    private static Map<String, String> properties(Path file) {
        Map<String, String> values = new java.util.LinkedHashMap<>();
        try {
            if (!Files.isRegularFile(file)) {
                return values;
            }
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith(";")) {
                    continue;
                }
                int split = trimmed.indexOf('=');
                if (split > 0) {
                    values.put(trimmed.substring(0, split).trim(),
                            trimmed.substring(split + 1).trim());
                }
            }
        } catch (Throwable ignored) {
            // no config is a valid config
        }
        return values;
    }

    private static void fallback(String reason) {
        String safe = reason == null || reason.isBlank() ? "unknown" : reason;
        set(PROP_PRESTART, "fail");
        set(PROP_FALLBACK, safe);
        log("entry.fallback reason=" + safe + " action=runtime-attach-later");
    }

    private static boolean isOff() {
        String value = System.getProperty(PROP_DISABLE);
        return value != null && VALUE_OFF.equalsIgnoreCase(value.trim());
    }

    private static boolean startupNativeAlreadyPresent() {
        try {
            String entry = System.getProperty("star_sword.agent.entry");
            if ("STARTUP_AGENTPATH".equalsIgnoreCase(entry == null ? "" : entry.trim())) {
                return true;
            }
            for (String raw : java.lang.management.ManagementFactory.getRuntimeMXBean()
                    .getInputArguments()) {
                if (raw == null) {
                    continue;
                }
                String arg = raw.trim().toLowerCase(Locale.ROOT);
                if (arg.startsWith("-agentpath:") && arg.contains("starsword_jvmti")) {
                    return true;
                }
                if (arg.startsWith("-javaagent:") && arg.contains("nativeattach=")
                        && !arg.contains("nativeattach=off") && !arg.contains("nativeattach=0")
                        && !arg.contains("nativeattach=none")) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
            // conservative: proceed with prestart
        }
        return false;
    }

    private static String platformDir() {
        String os = String.valueOf(System.getProperty("os.name", "")).toLowerCase(Locale.ROOT);
        String arch = String.valueOf(System.getProperty("os.arch", "")).toLowerCase(Locale.ROOT);
        String cpu = arch.contains("aarch64") || arch.contains("arm64") ? "arm64" : "x64";
        if (os.contains("win")) {
            return "win-" + cpu;
        }
        if (os.contains("mac") || os.contains("darwin")) {
            return "mac-" + cpu;
        }
        return "linux-" + cpu;
    }

    private static String platformLibName() {
        String os = String.valueOf(System.getProperty("os.name", "")).toLowerCase(Locale.ROOT);
        if (os.contains("win")) {
            return "starsword_jvmti.dll";
        }
        if (os.contains("mac") || os.contains("darwin")) {
            return "libstarsword_jvmti.dylib";
        }
        return "libstarsword_jvmti.so";
    }

    private static Path javaExecutable() {
        try {
            String home = System.getProperty("java.home");
            if (home == null || home.isBlank()) {
                return null;
            }
            boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT)
                    .contains("win");
            return Path.of(home, "bin", windows ? "java.exe" : "java");
        } catch (Throwable t) {
            return null;
        }
    }

    private static long currentPid() {
        try {
            return ProcessHandle.current().pid();
        } catch (Throwable t) {
            return -1L;
        }
    }

    private static String sha256(byte[] bytes) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(bytes);
            StringBuilder out = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                out.append(String.format("%02x", b));
            }
            return out.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    private static void set(String key, String value) {
        try {
            System.setProperty(key, value);
        } catch (Throwable ignored) {
            // best effort
        }
    }

    private static String get(String key, String fallback) {
        try {
            String value = System.getProperty(key);
            return value == null || value.isBlank() ? fallback : value.trim();
        } catch (Throwable t) {
            return fallback;
        }
    }

    private static void deleteQuietly(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (Throwable ignored) {
            // best effort
        }
    }

    private static String simple(Throwable t) {
        return t == null ? "unknown" : t.getClass().getSimpleName();
    }

    private static void log(String message) {
        try {
            Path file = EntryActivation.gameDir().resolve(ENTRY_LOG);
            Path parent = file.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            String line = "at=" + Instant.now() + " " + message + System.lineSeparator();
            Files.writeString(file, line, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND, StandardOpenOption.WRITE);
        } catch (Throwable ignored) {
            // logging must never break startup
        }
    }
}
