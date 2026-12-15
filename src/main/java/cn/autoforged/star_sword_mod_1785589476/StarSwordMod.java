package cn.autoforged.star_sword_mod_1785589476;

import cn.autoforged.star_sword_mod_1785589476.dispatch.NativeCmdBridge;
import cn.autoforged.star_sword_mod_1785589476.entity.ModEntities;
import cn.autoforged.star_sword_mod_1785589476.helper.ModLog;
import cn.autoforged.star_sword_mod_1785589476.item.ModCreativeTab;
import cn.autoforged.star_sword_mod_1785589476.item.ModItems;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.eventbus.api.IEventBus;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;
import net.minecraftforge.fml.loading.FMLEnvironment;

@Mod(StarSwordMod.MOD_ID)
public class StarSwordMod {
    public static final String MOD_ID = "star_sword_mod_1785589476";

    public StarSwordMod() {
        ModLog.init();
        // 4-0c：启动期诊断与退出钩子（始终落盘到 logs/star_sword_entry.log）。
        cn.autoforged.star_sword_mod_1785589476.entry.StartupDiagnostics.install();
        // 3-0/3-2：自部署 mods/star_sword_early.jar（下一次启动由 ModLauncher 以 ITS 加载）。
        try {
            cn.autoforged.star_sword_mod_1785589476.entry.EarlyCompanionDeployer.deployIfPresent();
        } catch (Throwable throwable) {
            ModLog.log(ModLog.AGENT, "entry.companion.deploy.skip reason=" + throwable);
        }
        cn.autoforged.star_sword_mod_1785589476.entry.StartupDiagnostics.phase("mod-construct-after-companion");
        // 2.5.0：策略层（policy.json 200ms 热加载 + order.premain 自检）。纯 JDK，
        // 不依赖游戏类；失败只记日志，不影响 mod 构造。
        cn.autoforged.star_sword_mod_1785589476.policy.PolicyRuntime policyRuntime = null;
        try {
            policyRuntime = cn.autoforged.star_sword_mod_1785589476.policy.PolicyBootstrap.start();
            emitStartupTimingWarnings(policyRuntime);
        } catch (Throwable throwable) {
            ModLog.log(ModLog.AGENT, "policy.start.skip reason=" + throwable);
        }
        try {
            // 1-3：native 控制表是本进程权威。安装镜像后，每次成功的 ctrl.dump 都会把
            // 变化项推到 Java 执行层（AttackOptions/HealthWritePolicy 等），面板与执行层不再双轨。
            cn.autoforged.star_sword_mod_1785589476.helper.ControlMirror.install();
        } catch (Throwable throwable) {
            ModLog.log(ModLog.AGENT, "control.mirror.install.skip reason=" + throwable);
        }
        // 2.5.0（I1/I2）：自保护 + 席位运行期、进程外看门狗。三个类都是纯 JDK，
        // 构造期可安全启动；任何一个失败只记 WARN，绝不影响 mod 构造。
        try {
            cn.autoforged.star_sword_mod_1785589476.selfguard.GuardRuntime.startGlobal();
        } catch (Throwable throwable) {
            ModLog.log(ModLog.AGENT, "guardruntime.start.skip reason=" + throwable);
        }
        try {
            cn.autoforged.star_sword_mod_1785589476.entry.SeatGuardRuntime.start();
        } catch (Throwable throwable) {
            ModLog.log(ModLog.AGENT, "seatguard.start.skip reason=" + throwable);
        }
        // 2.6.0（P3）：第三档准入制调度。默认 tier=1/learn=auto 时只空转，不做任何动作。
        try {
            java.nio.file.Path modsDir = cn.autoforged.star_sword_mod_1785589476.dispatch
                    .PluginGuardDispatch.modsDir(null);
            cn.autoforged.star_sword_mod_1785589476.admission.AdmissionRuntime.startGlobal(modsDir);
        } catch (Throwable throwable) {
            ModLog.log(ModLog.AGENT, "admission.start.skip reason=" + throwable);
        }
        // 2.6.0（P4）：常驻拦截面（服务表/事件/字段/注入/库/线程/渲染）。默认 report。
        try {
            final cn.autoforged.star_sword_mod_1785589476.policy.PolicyRuntime sinkRuntime =
                    policyRuntime;
            cn.autoforged.star_sword_mod_1785589476.guard.GuardSupport.setSink(line -> {
                String event = line == null ? "" : line;
                if (sinkRuntime != null) {
                    sinkRuntime.log(event);
                } else {
                    ModLog.log(ModLog.AGENT, event);
                }
            });
            ModLog.log(ModLog.AGENT, "guardsupport.sink="
                    + (sinkRuntime != null ? "policyfile" : "modlog"));
            cn.autoforged.star_sword_mod_1785589476.guard.GuardService.startGlobal();
        } catch (Throwable throwable) {
            ModLog.log(ModLog.AGENT, "guardservice.start.skip reason=" + throwable);
        }
        // 看门狗读 <GameDir>/logs/star_sword.heartbeat（native 每 2s 覆盖写）；
        // 脚本缺失/拉起失败只 WARN，不阻断启动。
        try {
            cn.autoforged.star_sword_mod_1785589476.watchdog.WatchdogLauncher.start();
        } catch (Throwable throwable) {
            ModLog.log(ModLog.AGENT, "watchdog.start.skip reason=" + throwable);
        }
        // 2.5.0（P2）：静态识别“抢跑者”jar（mods/*.jar 的 META-INF/services）。
        // 这类 jar 不在 TransformerManager 里，只能静态识别；结果进 policy.state.tsv 的
        // pluginsSeen 与 agent status 的 pluginJars=N。
        try {
            java.nio.file.Path gameDir = java.nio.file.Path.of(
                    System.getProperty("user.dir", "."));
            int pluginsBefore = policyRuntime == null ? 0 : policyRuntime.snapshot().pluginsSeen();
            cn.autoforged.star_sword_mod_1785589476.entry.PluginJarScanner.ScanResult scan =
                    cn.autoforged.star_sword_mod_1785589476.entry.PluginJarScanner.scan(gameDir);
            cn.autoforged.star_sword_mod_1785589476.policy.PolicyBootstrap
                    .markPluginsSeen(scan.pluginJars());
            String pluginsLine = cn.autoforged.star_sword_mod_1785589476.entry.StartupTimingCheck
                    .pluginsLine(pluginsBefore, scan.pluginJars(), scan.jarsScanned(),
                            scan.badJars().size());
            ModLog.log(ModLog.AGENT, pluginsLine);
            if (policyRuntime != null) {
                policyRuntime.log(pluginsLine);
            }
            ModLog.log(ModLog.AGENT, "plugins " + scan.summary());
            for (cn.autoforged.star_sword_mod_1785589476.entry.PluginJarScanner.Entry entry
                    : scan.plugins()) {
                ModLog.log(ModLog.AGENT, "plugins jar=" + entry.jar().getFileName()
                        + " sha12=" + entry.sha12()
                        + " interfaces=" + String.join(",", entry.interfaces()));
            }
        } catch (Throwable throwable) {
            ModLog.log(ModLog.AGENT, "plugins.scan.skip reason=" + throwable);
        }
        // agent 不在这里附加：构造期还处于 mod 加载阶段（其它模组的 sided_setup 正在跑），
        // 此时注入/重放会打断它们的遍历，实测导致别的模组抛 ConcurrentModificationException。
        // 改到 FMLLoadCompleteEvent（ModBusEvents.onLoadComplete）再附加。
        IEventBus modEventBus = FMLJavaModLoadingContext.get().getModEventBus();

        ModItems.register(modEventBus);
        ModEntities.register(modEventBus);
        ModCreativeTab.register(modEventBus);

        MinecraftForge.EVENT_BUS.register(this);

        // B4：把“监听器对象 + 事件总线 + 预期监听器数”发布到静态字段，供 native
        // rereg 命令/2s 自检读取（文件式通道不要求 JNI 反向绑定）。
        NativeCmdBridge.publishEventBus(this, MinecraftForge.EVENT_BUS);

        // C：OS 级热键进程（输入被吞时的最后出口）。客户端才拉起；失败只记 WARN。
        if (FMLEnvironment.dist.isClient()) {
            try {
                cn.autoforged.star_sword_mod_1785589476.client.HotkeyLauncher.start();
            } catch (Throwable throwable) {
                ModLog.log(ModLog.AGENT, "hotkey.start.skip reason=" + throwable);
            }
        }
    }

    /**
     * 1-5：启动期 agent 缺失的显式告警。没有启动参数、也没有 ITDS/ITS 抢跑时，
     * 本进程只能运行期 attach，必须如实提示对手可能已经先手，并指出补参数入口。
     */
    private static void emitStartupTimingWarnings(
            cn.autoforged.star_sword_mod_1785589476.policy.PolicyRuntime runtime) {
        try {
            java.util.List<String> args = java.lang.management.ManagementFactory
                    .getRuntimeMXBean().getInputArguments();
            String line = cn.autoforged.star_sword_mod_1785589476.entry.StartupTimingCheck
                    .agentWarning(args,
                            System.getProperty("star_sword.earlyentry"),
                            System.getProperty("star_sword.agent.entry"));
            if (!line.isEmpty()) {
                ModLog.log(ModLog.AGENT, line);
                if (runtime != null) {
                    runtime.log(line);
                }
            }
        } catch (Throwable throwable) {
            ModLog.log(ModLog.AGENT, "policy.startup.selfcheck.skip reason=" + throwable);
        }
    }
}
