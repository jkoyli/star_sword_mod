package cn.autoforged.star_sword_early;

import cpw.mods.modlauncher.api.NamedPath;
import cpw.mods.modlauncher.serviceapi.ITransformerDiscoveryService;

import java.nio.file.Path;
import java.util.List;

/**
 * <b>ITDS 抢跑层</b>：通过 {@code META-INF/services/cpw.mods.modlauncher.serviceapi.ITransformerDiscoveryService}
 * 注册，ModLauncher 会在所有 mod 扫描之前调用 {@link #earlyInitialization(String, String[])}。
 *
 * <p>职责边界（P1）：
 * <ul>
 *   <li>{@link #candidates(Path)} 恒为空：只占进场时序，不注入、不发现额外 transformer；</li>
 *   <li>{@link #earlyInitialization(String, String[])} 只写 marker + 设置系统属性 + 尝试启动
 *       {@code PolicyRuntime}，全部动作 try/catch，绝不阻断游戏启动；</li>
 *   <li>{@code -Dstar_sword.earlyentry=off} 时退化为 no-op（类本身仍可加载）。</li>
 * </ul>
 *
 * <p><b>约束</b>：本文件不得 import {@code net.minecraft*} / {@code net.minecraftforge*}；
 * 此阶段它们尚未就绪。纯 JDK + ModLauncher API。
 */
public final class EarlyDiscoveryHook implements ITransformerDiscoveryService {

    static {
        // 实验 2：若 ITDS 通道被触发，这里是比 ITS 实例化更早的纯 Java 时机；默认开启、失败不阻断。
        try {
            EarlyExecGuard.installIfEnabled();
        } catch (Throwable t) {
            EntryActivation.warn("early guard (itds) clinit failed: " + t);
        }
    }

    /** 写进 {@code star_sword.earlyentry} / marker 的入口标识。 */
    public static final String ENTRY = "itds";

    /**
     * 不提供任何候选 transformer。返回值恒为空，保证“只抢时序、不改字节”。
     */
    @Override
    public List<NamedPath> candidates(Path gameDirectory) {
        try {
            return List.of();
        } catch (Throwable t) {
            EntryActivation.warn("ITDS candidates failed: " + t);
            return List.of();
        }
    }

    /**
     * ModLauncher 最早期回调：此时不能依赖任何游戏类，只做进程级副作用。
     *
     * @param gameDirectory 游戏目录（用于落 {@code logs/star_sword_early.marker}）
     * @param arguments     启动参数；本实现不消费
     */
    @Override
    public void earlyInitialization(String gameDirectory, String[] arguments) {
        try {
            if (EntryActivation.isOff()) {
                return;
            }
            EntryActivation.activate(ENTRY, gameDirectory);
        } catch (Throwable t) {
            EntryActivation.warn("ITDS earlyInitialization failed: " + t);
        }
    }
}
