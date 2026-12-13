package cn.autoforged.dispatchfixture.mixin;

import cn.autoforged.dispatchfixture.FixtureRuntime;
import net.minecraft.server.level.ServerLevel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 每 tick 调一次夹具自愈。
 *
 * <p>{@code remap = false} + SRG 方法名 {@code m_8793_}（ServerLevel.tick(BooleanSupplier)）：
 * 夹具是 javac + jar 直接构建的，没有 Mixin refmap；生产 1.20.1 运行时类名稳定、方法名是 SRG，
 * 所以直接写 SRG 名并关掉 Mixin 的注解重映射。开发环境（Mojmap）不适用，本夹具只用于验收服。
 */
@Mixin(value = ServerLevel.class, remap = false)
public abstract class ServerLevelMixin {
    @Inject(method = "m_8793_", at = @At("HEAD"))
    private void dispatchfixture$tick(CallbackInfo ci) {
        FixtureRuntime.tick((ServerLevel) (Object) this);
    }
}
