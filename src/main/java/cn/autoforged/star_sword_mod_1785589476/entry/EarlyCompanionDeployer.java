package cn.autoforged.star_sword_mod_1785589476.entry;

import cn.autoforged.star_sword_mod_1785589476.helper.ModLog;
import cn.autoforged.star_sword_mod_1785589476.policy.PolicyStore;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;

/**
 * 3-0/3-2 companion deployment: the main mod jar carries the tiny early service
 * jar as {@code /early/star_sword_early.jar}. On startup the mod ensures that
 * {@code mods/star_sword_early.jar} exists so the next launch has the ITS
 * service ({@code EarlyEntryService}) on ModLauncher's transformer-discovery
 * path without the player changing any launcher argument.
 *
 * <p>Why two jars: Forge's {@code ModDirTransformerDiscoverer} treats a jar in
 * {@code mods/} that provides {@code ITransformationService} as an early-service
 * jar and excludes it from normal mod discovery. A single jar therefore cannot
 * be both the mod and the ITS provider. The companion jar has no mods.toml and
 * only contains the pure-JDK entry classes.
 */
public final class EarlyCompanionDeployer {

    /** Resource inside the main mod jar. */
    public static final String RESOURCE = "/early/star_sword_early.jar";
    /** File name in the game's mods directory. */
    public static final String TARGET_NAME = "star_sword_early.jar";

    private static final java.util.concurrent.atomic.AtomicBoolean DEPLOYED =
            new java.util.concurrent.atomic.AtomicBoolean();

    private EarlyCompanionDeployer() {
    }

    /** Best-effort; never throws. */
    public static void deployIfPresent() {
        if (!DEPLOYED.compareAndSet(false, true)) {
            notice("entry.companion.deploy.duplicate action=skip reason=already-attempted");
            return;
        }
        try {
            byte[] bytes;
            try (InputStream in = EarlyCompanionDeployer.class.getResourceAsStream(RESOURCE)) {
                if (in == null) {
                    ModLog.log(ModLog.AGENT, "entry.companion.deploy action=skip reason=resource-missing");
                    return;
                }
                bytes = in.readAllBytes();
            }
            if (bytes.length == 0) {
                ModLog.log(ModLog.AGENT, "entry.companion.deploy action=skip reason=empty-resource");
                return;
            }
            Path gameDir = PolicyStore.resolveGameDir();
            Path mods = gameDir.resolve("mods");
            if (!Files.isDirectory(mods)) {
                ModLog.log(ModLog.AGENT, "entry.companion.deploy action=skip reason=mods-missing"
                        + " gameDir=" + gameDir);
                return;
            }
            Path target = mods.resolve(TARGET_NAME);
            boolean same = false;
            if (Files.isRegularFile(target)) {
                byte[] existing = Files.readAllBytes(target);
                same = Arrays.equals(existing, bytes);
            }
            if (same) {
                try {
                    cn.autoforged.star_sword_mod_1785589476.helper.selfexempt.SelfExempt
                            .registerSelfPath(target);
                } catch (Throwable ignored) {
                    // self-exemption registration is best effort
                }
                System.setProperty("star_sword.entry.companion", "present");
                ModLog.log(ModLog.AGENT, "entry.companion.deploy action=present path=" + target
                        + " bytes=" + bytes.length);
                return;
            }
            boolean existed = Files.isRegularFile(target);
            Path tmp = mods.resolve(TARGET_NAME + ".tmp-" + ProcessHandle.current().pid());
            Files.write(tmp, bytes);
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (Throwable t) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
            try {
                cn.autoforged.star_sword_mod_1785589476.helper.selfexempt.SelfExempt
                        .registerSelfPath(target);
            } catch (Throwable ignored) {
                // self-exemption registration is best effort
            }
            String action = existed ? "updated" : "installed";
            System.setProperty("star_sword.entry.companion", action + "-next-launch");
            ModLog.log(ModLog.AGENT, "entry.companion.deploy action=" + action
                    + " path=" + target + " bytes=" + bytes.length
                    + " note=active-next-launch");
            // 4-0b：首次/更新分发必须明确告知玩家与日志阅读者：
            // 本次启动仍走运行期 attach fallback，下一次启动才由 ITS 早进场。
            notice("entry.companion.deploy action=" + action + " path=" + target
                    + " bytes=" + bytes.length
                    + " 本次启动=fallback/runtime-attach 下次启动=early-ITS-active"
                    + " 提示=请重启游戏使其生效");
            System.out.println("[star_sword] early companion deployed (" + action + "): " + target
                    + " — 本次启动走运行期 attach fallback，下次启动才早进场生效；"
                    + "若希望首次启动即早进场，请随发布包提供 star_sword_early.jar。");
        } catch (Throwable t) {
            ModLog.log(ModLog.AGENT, "entry.companion.deploy action=skip reason="
                    + t.getClass().getSimpleName());
        }
    }

    /** 始终落盘到 logs/star_sword_entry.log + stderr（不依赖 ModLog 开关）。 */
    private static void notice(String message) {
        try {
            java.nio.file.Path gameDir = PolicyStore.resolveGameDir();
            java.nio.file.Path file = gameDir.resolve("logs/star_sword_entry.log");
            java.nio.file.Path parent = file.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(file, "at=" + java.time.Instant.now() + " " + message
                            + System.lineSeparator(), java.nio.charset.StandardCharsets.UTF_8,
                    java.nio.file.StandardOpenOption.CREATE,
                    java.nio.file.StandardOpenOption.APPEND,
                    java.nio.file.StandardOpenOption.WRITE);
            System.err.println("[star_sword:entry] " + message);
        } catch (Throwable ignored) {
            // diagnostics must never break startup
        }
    }
}
