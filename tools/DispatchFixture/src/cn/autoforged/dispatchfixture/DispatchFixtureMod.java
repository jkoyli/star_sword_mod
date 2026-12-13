package cn.autoforged.dispatchfixture;

import net.minecraftforge.fml.common.Mod;

/** B6 夹具入口；只用于验收，不随正式包发布。 */
@Mod("dispatchfixture")
public final class DispatchFixtureMod {
    public DispatchFixtureMod() {
        // 自愈在 ServerLevelMixin 里每 tick 调 FixtureRuntime.heal(level)。
    }
}
