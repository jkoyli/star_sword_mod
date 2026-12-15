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

    private EarlyCompanionDeployer() {
    }

    /** Best-effort; never throws. */
    public static void deployIfPresent() {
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
            ModLog.log(ModLog.AGENT, "entry.companion.deploy action=" + (existed ? "updated" : "installed")
                    + " path=" + target + " bytes=" + bytes.length
                    + " note=active-next-launch");
        } catch (Throwable t) {
            ModLog.log(ModLog.AGENT, "entry.companion.deploy action=skip reason="
                    + t.getClass().getSimpleName());
        }
    }
}
