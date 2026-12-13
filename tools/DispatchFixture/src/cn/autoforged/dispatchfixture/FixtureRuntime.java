package cn.autoforged.dispatchfixture;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.level.entity.EntityTickList;

import java.lang.reflect.Field;

/**
 * B6 夹具的运行期：每 tick 自愈 + 依赖一个自定义 EntityTickList 包装。
 *
 * <p>全部 Minecraft 调用都写成 <b>SRG 名</b>（{@code m_*} / {@code f_*}）：夹具按生产环境
 * 1.20.1 Forge 的 SRG 名称编译，不依赖 ForgeGradle 的 reobf 阶段。
 *
 * <p>自愈链路：
 * <ol>
 *   <li>第一次 tick 把 {@code ServerLevel.entityTickList} 换成 {@link FixtureTickList}（复制旧条目）；</li>
 *   <li>之后每 tick 只在"容器仍是 FixtureTickList"时补回标记盔甲架；</li>
 *   <li>{@code swapcontainer --entities} 把容器换回普通 {@code EntityTickList} 后，第 2 步直接
 *       返回，不再加回——这就是 D5 的观察点；重启后进程内状态清空，包装重新装上，自愈恢复。</li>
 * </ol>
 */
public final class FixtureRuntime {

    /** EntityTickList 的"我装的"标记子类；不 override 任何 SRG 方法，靠类型身份判断。 */
    public static final class FixtureTickList extends EntityTickList {
    }

    private static volatile boolean installed;
    private static volatile Entity marker;
    private static volatile long healCount;

    private FixtureRuntime() {
    }

    /** mixin 每 tick 调一次。 */
    public static void tick(ServerLevel level) {
        if (level == null) {
            return;
        }
        if (!installed) {
            installed = true;
            try {
                installWrapper(level);
            } catch (Throwable throwable) {
                System.out.println("[dispatchfixture] wrapper install failed: " + throwable);
            }
        }
        if (!(readList(level) instanceof FixtureTickList)) {
            // D5：容器被 swapcontainer 换成普通 EntityTickList 后，自愈"找不到包装"直接停。
            return;
        }
        heal(level);
    }

    /** 把 ServerLevel.entityTickList 换成 FixtureTickList（复制原条目）。 */
    private static void installWrapper(ServerLevel level) throws Exception {
        Field field = findTickListField();
        Object old = field.get(level);
        if (old instanceof FixtureTickList) {
            return;
        }
        FixtureTickList replacement = new FixtureTickList();
        if (old instanceof EntityTickList list) {
            // SRG: EntityTickList.m_156910_(Consumer) = forEach
            list.m_156910_(entity -> replacement.m_156908_(entity));
        }
        setFinal(field, level, replacement);
        System.out.println("[dispatchfixture] EntityTickList wrapper installed (copied="
                + (old instanceof EntityTickList ? "yes" : "no") + ")");
    }

    private static Object readList(ServerLevel level) {
        try {
            return findTickListField().get(level);
        } catch (Throwable throwable) {
            return null;
        }
    }

    /** 按类型找 entityTickList（不写死 SRG 字段名）。 */
    private static Field findTickListField() throws Exception {
        for (Class<?> current = ServerLevel.class; current != null; current = current.getSuperclass()) {
            for (Field field : current.getDeclaredFields()) {
                if (field.getType() == EntityTickList.class) {
                    field.setAccessible(true);
                    return field;
                }
            }
        }
        throw new NoSuchFieldException("entityTickList");
    }

    /** 自愈：标记实体不在/已被移除就新建一个。被 hollow 后本方法体为空，自愈停止。 */
    public static void heal(ServerLevel level) {
        try {
            Entity current = marker;
            if (current != null && !current.m_213877_() && current.m_9236_() == level) {
                return;
            }
            // SRG: EntityType.f_20529_ = ARMOR_STAND；m_20615_(Level) = create
            ArmorStand stand = EntityType.f_20529_.m_20615_(level);
            if (stand == null) {
                return;
            }
            // SRG: m_7678_ = moveTo
            stand.m_7678_(0.0D, 100.0D, 0.0D, 0.0F, 0.0F);
            // SRG: ServerLevel.m_7967_ = addFreshEntity
            level.m_7967_(stand);
            marker = stand;
            healCount++;
            System.out.println("[dispatchfixture] heal n=" + healCount
                    + " uuid=" + stand.m_20149_());
        } catch (Throwable throwable) {
            System.out.println("[dispatchfixture] heal failed: " + throwable);
        }
    }

    public static synchronized long heals() {
        return healCount;
    }

    /** 用 Unsafe 写 final 字段（与 ContainerSwap 同一手法）。 */
    @SuppressWarnings("removal")
    private static void setFinal(Field field, Object owner, Object value) throws Exception {
        Class<?> unsafeType = Class.forName("sun.misc.Unsafe");
        Field theUnsafe = unsafeType.getDeclaredField("theUnsafe");
        theUnsafe.setAccessible(true);
        Object unsafe = theUnsafe.get(null);
        long offset = (Long) unsafeType.getMethod("objectFieldOffset", Field.class)
                .invoke(unsafe, field);
        unsafeType.getMethod("putObject", Object.class, long.class, Object.class)
                .invoke(unsafe, owner, offset, value);
    }
}
