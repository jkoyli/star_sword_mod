package cn.autoforged.star_sword_early;

import cpw.mods.modlauncher.api.IEnvironment;
import cpw.mods.modlauncher.api.ITransformer;
import cpw.mods.modlauncher.api.ITransformationService;

import java.util.List;
import java.util.Set;

/**
 * <b>ITS 次早层</b>：通过 {@code META-INF/services/cpw.mods.modlauncher.api.ITransformationService}
 * 注册。若 {@link EarlyDiscoveryHook} 因运行环境没有 ITDS 而未被调用，本服务是兜底入口。
 *
 * <p>职责边界（P1）：
 * <ul>
 *   <li>{@link #name()} 固定为 {@value #NAME}；</li>
 *   <li>{@link #initialize(IEnvironment)} 写 marker / 设置属性 / 尝试启动 policy，全包 try/catch；</li>
 *   <li>{@link #onLoad} 空实现；{@link #transformers()} 恒为空（只占时序，不改字节）；</li>
 *   <li>{@code -Dstar_sword.earlyentry=off} 时全部 no-op，但类仍必须可加载。</li>
 * </ul>
 *
 * <p><b>约束</b>：本文件不得 import {@code net.minecraft*} / {@code net.minecraftforge*}。
 */
public final class EarlyEntryService implements ITransformationService {

    /** ModLauncher 服务标识（日志 / 诊断用）。 */
    public static final String NAME = "star_sword_earlyentry";

    /** 写进 {@code star_sword.earlyentry} / marker 的入口标识。 */
    public static final String ENTRY = "its";

    static {
        // 实验 2：provider 实例化（clinit）早于所有 ITS onLoad/initialize；但同一 SERVICE 层内
        // 其他 provider 的 clinit 可能先于我方（ServiceLoader 遍历 Set.of 模块集合，每个 JVM 随机），
        // 因此这里不能保证先于对手 clinit。详见 docs/pig2-default-restart-crash.md。
        // 默认开启（-Dstar_sword.earlyguard=off 可关）；任何异常都不得阻断启动。
        try {
            EarlyExecGuard.installIfEnabled();
        } catch (Throwable t) {
            EntryActivation.warn("early guard clinit failed: " + t);
        }
        // 早进场不依赖 onLoad/initialize：对手可能在 provider 实例化后、onLoad/initialize 前
        // 摘掉我方 ITS 席位（实测 pig2mod），因此 marker / 属性 / T-1 helper 预启动提前到 clinit。
        // 按当前口径，-Dstar_sword.earlyentry=off 时 activateOnce 为 no-op。
        try {
            EntryActivation.activateOnce(ENTRY, null);
        } catch (Throwable t) {
            EntryActivation.warn("ITS clinit activate failed: " + t);
        }
    }

    @Override
    public String name() {
        try {
            return NAME;
        } catch (Throwable t) {
            EntryActivation.warn("ITS name failed: " + t);
            return NAME;
        }
    }

    /**
     * 服务初始化：与 ITDS 相同的进程级副作用，但拿不到游戏目录参数，
     * 走 {@code star_sword.gamedir} / {@code user.dir} 回落。
     */
    @Override
    public void initialize(IEnvironment environment) {
        try {
            if (EntryActivation.isOff()) {
                return;
            }
            // clinit 已经进场时这里静默跳过（activateOnce）；仅在 clinit 未完成时兜底。
            EntryActivation.activateOnce(ENTRY, null);
        } catch (Throwable t) {
            EntryActivation.warn("ITS initialize failed: " + t);
        }
    }

    /**
     * 不参与任何加载期校验；空实现也整体包住，避免异常冒泡成启动失败。
     */
    @Override
    public void onLoad(IEnvironment environment, Set<String> otherServices) {
        try {
            // intentionally empty: 本服务只抢时序，不改变加载结果。
        } catch (Throwable t) {
            EntryActivation.warn("ITS onLoad failed: " + t);
        }
    }

    /** 不注册任何 transformer：{@code candidates()} / {@code transformers()} 都必须为空。 */
    @Override
    public List<ITransformer> transformers() {
        try {
            return List.of();
        } catch (Throwable t) {
            EntryActivation.warn("ITS transformers failed: " + t);
            return List.of();
        }
    }
}
