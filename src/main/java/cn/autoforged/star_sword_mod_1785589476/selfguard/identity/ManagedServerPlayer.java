package cn.autoforged.star_sword_mod_1785589476.selfguard.identity;

import com.mojang.authlib.GameProfile;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;

/**
 * 受管服务端玩家身份：只作为“对象头换类”的目标类存在，<b>不新增任何实例字段</b>。
 *
 * <p>约束：
 * <ul>
 *   <li>不声明实例字段（{@link IdentityGuardPolicy#checkLayout} 会拒绝带字段的目标）；</li>
 *   <li>覆写的三个读侧方法只委托 {@code super}，因此父类（LivingEntity/Entity/ServerPlayer）上的
 *       Forge/Mixin/agent 钩子仍然按原顺序执行，不绕过任何既有行为；</li>
 *   <li>本类不会通过构造器创建玩家：换类只改对象头 klass 指针，不跑构造器、不复制字段；</li>
 *   <li>它不解决 MPatch/JCplrMsg 这类“任意改类/执行”入口，也不是它们的替代方案。</li>
 * </ul>
 */
public final class ManagedServerPlayer extends ServerPlayer {

    public ManagedServerPlayer(MinecraftServer server, ServerLevel level, GameProfile profile) {
        super(server, level, profile);
    }

    @Override
    public float getHealth() {
        return super.getHealth();
    }

    @Override
    public boolean isAlive() {
        return super.isAlive();
    }

    @Override
    public boolean isDeadOrDying() {
        return super.isDeadOrDying();
    }
}
