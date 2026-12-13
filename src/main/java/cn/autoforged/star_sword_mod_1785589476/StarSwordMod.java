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
}
