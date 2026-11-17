package cn.autoforged.star_sword_mod_1785589476.entity;

import cn.autoforged.star_sword_mod_1785589476.helper.AttackOptions;
import cn.autoforged.star_sword_mod_1785589476.helper.ModLog;
import cn.autoforged.star_sword_mod_1785589476.helper.StarSwordAttack;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.entity.projectile.ProjectileUtil;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.network.NetworkHooks;

import javax.annotation.Nullable;

/**
 * 星辉投射物：右键丢出的"一道雷的前导"。
 *
 * <h2>行为契约</h2>
 * <ul>
 *   <li><b>无抛物线</b>：{@code setNoGravity(true)}，且位移由我们自己每 tick 直线推进，
 *       不经过 {@code move()}，所以不会被水/蛛网/气泡柱拖慢或改向；</li>
 *   <li><b>极高速</b>：{@link AttackOptions#projectileSpeed()}（默认 8 格/tick）。碰撞用
 *       {@code getHitResultOnMoveVector} 做<b>扫掠</b>检测，不会因为一 tick 跨 8 格而穿墙；</li>
 *   <li><b>运动被改变就引爆</b>：每 tick 比对当前 deltaMovement 与发射时的速度向量，
 *       任何速度或方向的改动（别的模组的偏转、拦截、推力）都立即原地落雷；</li>
 *   <li><b>碰到方块/实体就引爆</b>：命中点落雷，撞到的实体即使溅射半径为 0 也要挨打；</li>
 *   <li><b>飞满射程也引爆</b>：避免一路飞到世界边界。</li>
 * </ul>
 *
 * <p><b>为什么不直接继承 {@code AbstractArrow}</b>：箭自带伤害、拾取、卡墙、暴击、着火、
 * 水中减速，每一条都要覆写掉；而它的拖速会被"运动被改变就引爆"判据当成异常，一发射就炸。
 * 直接继承 {@link Projectile} 只保留"有 owner、有追踪包"这两件真正需要的东西。
 *
 * <p><b>完全不可见</b>：不注册可见渲染（渲染器是空实现）、{@code setInvisible(true)}、无影子、
 * 碰撞箱缩到 0.2 格，也不撒任何粒子。玩家能看到的只有命中瞬间那道品红→红的雷——
 * 8 格/tick 的速度本来也来不及"看"它。
 */
public class StarBoltProjectile extends Projectile {

    /** 兜底寿命：速度被外部改成极小值时，靠它保证一定会引爆。 */
    private static final int MAX_LIFETIME_TICKS = 200;

    /** 判定"运动被改变"的阈值（平方）：速度 8 时远大于浮点误差，又小于任何有意义的偏转。 */
    private static final double MOVEMENT_EPSILON_SQR = 1.0E-6D;

    /** 发射时的速度向量（服务端判据；不参与同步，客户端 tick 不做判定）。 */
    private Vec3 launchVelocity = Vec3.ZERO;
    /** 发射点（算射程用）。 */
    private Vec3 origin = Vec3.ZERO;
    private boolean detonated;

    public StarBoltProjectile(EntityType<? extends StarBoltProjectile> type, Level level) {
        super(type, level);
        this.setNoGravity(true);
        this.noPhysics = true;
        this.setInvisible(true);
    }

    /** 服务端发射：方向必须已归一化前的视线向量，速度取 {@link AttackOptions#projectileSpeed()}。 */
    public void launch(Vec3 direction) {
        Vec3 dir = direction.normalize();
        double speed = AttackOptions.projectileSpeed();
        this.launchVelocity = dir.scale(speed);
        this.origin = position();
        this.setDeltaMovement(this.launchVelocity);
        this.setYRot((float) (Mth.atan2(dir.x, dir.z) * (180.0D / Math.PI)));
        this.setXRot((float) (Mth.atan2(dir.y, dir.horizontalDistance()) * (180.0D / Math.PI)));
        this.yRotO = this.getYRot();
        this.xRotO = this.getXRot();
    }

    @Override
    public void tick() {
        super.tick();
        if (this.level().isClientSide) {
            // 客户端没有渲染也没有判定；让它原地待着，位置以服务端同步为准。
            return;
        }
        if (this.detonated) {
            return;
        }

        // 1) 运动被改变（速度或方向）→ 立刻原地引爆
        if (this.tickCount > 1 && movementChanged()) {
            ModLog.attack("StarBoltProjectile 运动被改变，原地引爆", ownerPlayer(), null,
                    "pos=" + position() + " 期望=" + launchVelocity + " 实际=" + getDeltaMovement());
            detonate(position(), null);
            return;
        }

        // 2) 射程 / 寿命兜底
        double range = AttackOptions.projectileRange();
        if (position().distanceToSqr(origin) >= range * range || tickCount > MAX_LIFETIME_TICKS) {
            detonate(position(), null);
            return;
        }

        // 3) 沿本 tick 的位移做扫掠碰撞（方块 + 实体）
        HitResult hit = ProjectileUtil.getHitResultOnMoveVector(this, this::canHitEntity);
        if (hit.getType() != HitResult.Type.MISS) {
            Entity direct = hit instanceof EntityHitResult entityHit ? entityHit.getEntity() : null;
            detonate(hit.getLocation(), direct);
            return;
        }

        // 4) 直线推进（投射物完全不可见：不画实体、不撒粒子、没有影子）
        setPos(position().add(getDeltaMovement()));
    }

    /** 不接管父类的 onHit：引爆逻辑全在 {@link #tick()} 里，避免两条路径各引爆一次。 */
    @Override
    protected void onHit(HitResult result) {
        // 刻意留空
    }

    @Override
    protected boolean canHitEntity(Entity target) {
        return target != getOwner() && super.canHitEntity(target);
    }

    /** 当前速度向量与发射时是否不再一致（方向或大小任一变化都算）。 */
    private boolean movementChanged() {
        return getDeltaMovement().distanceToSqr(launchVelocity) > MOVEMENT_EPSILON_SQR;
    }

    private void detonate(Vec3 at, @Nullable Entity directHit) {
        if (this.detonated) {
            return;
        }
        this.detonated = true;
        if (this.level() instanceof ServerLevel serverLevel) {
            StarSwordAttack.projectileImpact(serverLevel, ownerPlayer(), at, directHit);
        }
        discard();
    }

    @Nullable
    private ServerPlayer ownerPlayer() {
        return getOwner() instanceof ServerPlayer player ? player : null;
    }

    // ===================== 序列化 / 同步 =====================

    @Override
    protected void defineSynchedData() {
        // 没有需要同步的字段：类型由实体类型本身表达，位置由追踪包同步
    }

    @Override
    protected void readAdditionalSaveData(CompoundTag compound) {
        super.readAdditionalSaveData(compound);
    }

    @Override
    protected void addAdditionalSaveData(CompoundTag compound) {
        super.addAdditionalSaveData(compound);
    }

    @Override
    public Packet<ClientGamePacketListener> getAddEntityPacket() {
        return NetworkHooks.getEntitySpawningPacket(this);
    }
}
