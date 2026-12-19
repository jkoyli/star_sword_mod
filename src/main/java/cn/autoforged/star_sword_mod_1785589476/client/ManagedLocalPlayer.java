package cn.autoforged.star_sword_mod_1785589476.client;

import cn.autoforged.star_sword_mod_1785589476.helper.SwordGuard;
import cn.autoforged.star_sword_mod_1785589476.hijack.PlayerDefense;
import net.minecraft.client.ClientRecipeBook;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.stats.StatsCounter;

/**
 * 客户端受管本地玩家身份（仅客户端）。
 *
 * <p>与 {@code selfguard.identity.ManagedServerPlayer} 同构：不声明实例字段，只通过对象头
 * klass 指针切换；方法都委托 {@code super} 或读我方权威血量。
 *
 * <h2>为什么需要它</h2>
 * <p>外部实现会在客户端把 {@code LocalPlayer} 的对象头换成隐藏的死亡子类。该子类覆写
 * {@code getHealth=0}、{@code isDeadOrDying=true}、{@code isAlive=false}，父类上的
 * Mixin/agent 注入对该对象不再执行，于是 HUD 读到 0、死亡判定变 true。
 * 本类声明同样的读侧方法，但先查我方权威值：受保护玩家返回旁路血量，而不是 0。
 * 这样即使父类方法已被包装/覆盖，本地显示仍然有正确的血量来源。
 *
 * <p>ObjectClassSwap 不调用构造器；构造器只用于让类成为合法的 LocalPlayer 子类。
 */
public final class ManagedLocalPlayer extends LocalPlayer {

    public ManagedLocalPlayer(Minecraft minecraft, ClientLevel level,
                              ClientPacketListener connection, StatsCounter stats,
                              ClientRecipeBook recipeBook, boolean wasShiftKeyDown,
                              boolean wasSprinting) {
        super(minecraft, level, connection, stats, recipeBook, wasShiftKeyDown, wasSprinting);
    }

    @Override
    public float getHealth() {
        float authoritative = protectedHealth();
        if (!Float.isNaN(authoritative)) {
            return authoritative;
        }
        return super.getHealth();
    }

    @Override
    public boolean isDeadOrDying() {
        if (SwordGuard.isProtected(this)) {
            return false;
        }
        return super.isDeadOrDying();
    }

    @Override
    public boolean isAlive() {
        if (SwordGuard.isProtected(this)) {
            return true;
        }
        return super.isAlive();
    }

    /**
     * 受保护本地玩家的可见血量：旁路值 → 直读同步数据项 → 最大血量 → NaN。
     *
     * <p>绝不调用 {@code getHealth()} 自身，避免与父类/注入形成递归。全部读取都绕过
     * {@code getHealth()}；任一来源失败就回到父类实现，不伪造死亡。
     */
    private float protectedHealth() {
        if (!SwordGuard.isProtected(this)) {
            return Float.NaN;
        }
        try {
            float real = PlayerDefense.getRealHealth(this, Float.NaN);
            if (usable(real)) {
                return real;
            }
            float raw = PlayerDefense.rawSyncedHealth(this);
            if (usable(raw)) {
                return raw;
            }
            float max = this.getMaxHealth();
            if (usable(max)) {
                return max;
            }
        } catch (Throwable ignored) {
            // 客户端早期/实体数据未就绪：回退父类，绝不因读血量异常打断渲染。
        }
        return Float.NaN;
    }

    private static boolean usable(float value) {
        return !Float.isNaN(value) && !Float.isInfinite(value) && value > 0.0F;
    }
}
