package cn.autoforged.star_sword_early;

import net.minecraftforge.fml.loading.ImmediateWindowProvider;

import java.lang.ModuleLayer;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * 客户端最早的自定义类执行点（模仿 echoes-of-legend 的 EchoWindowProvider）：
 * Forge 的 {@code ModDirTransformerDiscoverer.earlyInitialization} 会调用
 * {@code ImmediateWindowHandler.load(...)}，其在 ITS provider 实例化之前用
 * {@code ServiceLoader.load(serviceLayer, ImmediateWindowProvider.class)} 枚举 IWP。
 * 本 provider 不需要被选中（{@link #name()} 不等于默认的 fmlearlywindow），只要被枚举/实例化，
 * 静态初始化里就能在 ModLauncher 的 ITS 随机顺序之前安装 EarlyExecGuard，并幂等触发 activateOnce（marker / 属性 / T-1 helper 预启动）。
 *
 * <p>客户端默认路径（HMCL/Forge 客户端，early window 开启）由此获得确定的先手；
 * 服务端不会枚举 IWP，回退到 EarlyEntryService.clinit（best-effort）或 -javaagent/-agentpath。
 */
public final class EarlyWindowHook implements ImmediateWindowProvider {

    static {
        boot();
    }

    public EarlyWindowHook() {
        boot();
    }

    private static void boot() {
        try {
            EarlyExecGuard.installIfEnabled();
        } catch (Throwable t) {
            try {
                EntryActivation.warn("early windowhook guard failed: " + t);
            } catch (Throwable ignored) {
                // 启动期只尽力记录，绝不阻断。
            }
        }
        try {
            // 与 ITS 路径相同的一次性进场（幂等；ITS clinit 之后会静默跳过）。
            // 放在 IWP 里使 marker / T-1 预启动也在 pig2 的 ITS clinit 之前完成。
            EntryActivation.activateOnce("its", null);
        } catch (Throwable t) {
            try {
                EntryActivation.warn("early windowhook activate failed: " + t);
            } catch (Throwable ignored) {
                // 启动期只尽力记录，绝不阻断。
            }
        }
    }

    @Override
    public String name() {
        return "star_sword_early";
    }

    @Override
    public Runnable initialize(String[] arguments) {
        return () -> {
            // 我们不应被选为实际窗口 provider；即使配置成这个名字，也保持无操作、不影响启动。
        };
    }

    @Override
    public void updateFramebufferSize(IntConsumer width, IntConsumer height) {
    }

    @Override
    public long setupMinecraftWindow(IntSupplier width, IntSupplier height, Supplier<String> title,
                                     LongSupplier monitor) {
        return 0L;
    }

    @Override
    public boolean positionWindow(Optional<Object> window, IntConsumer x, IntConsumer y,
                                  IntConsumer width, IntConsumer height) {
        return false;
    }

    @Override
    public <T> Supplier<T> loadingOverlay(Supplier<?> splash, Supplier<?> overlay,
                                          Consumer<Optional<Throwable>> errorConsumer, boolean showProgress) {
        return () -> null;
    }

    @Override
    public void updateModuleReads(ModuleLayer layer) {
    }

    @Override
    public void periodicTick() {
    }

    @Override
    public String getGLVersion() {
        return "";
    }
}