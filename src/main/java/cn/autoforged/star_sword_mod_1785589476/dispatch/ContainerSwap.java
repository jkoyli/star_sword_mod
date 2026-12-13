package cn.autoforged.star_sword_mod_1785589476.dispatch;

import cn.autoforged.star_sword_mod_1785589476.helper.ModLog;
import cn.autoforged.star_sword_mod_1785589476.util.ReflectionHelper;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.entity.EntityLookup;
import net.minecraft.world.level.entity.EntitySection;
import net.minecraft.world.level.entity.EntitySectionStorage;
import net.minecraft.world.level.entity.EntityTickList;
import net.minecraft.world.level.entity.LevelEntityGetterAdapter;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;

/**
 * B4 容器重建：只做两类最可控的共享容器。
 *
 * <ul>
 *   <li>{@code --entities}：把 {@code ServerLevel.entityTickList} 换成全新的普通
 *       {@link EntityTickList}，并把旧表里的实体逐个 {@code add} 进去；</li>
 *   <li>{@code --sections}：把 {@code PersistentEntitySectionManager.visibleEntityStorage}
 *       换成全新的 {@link EntityLookup}，复制全部实体（byId/byUuid 同时重建）。</li>
 * </ul>
 *
 * <p><b>这是共享结构</b>：换掉之后其它模组看到的也是新容器。失败立即写回原引用并记
 * {@code swap.rollback}；成功后只对本次进程生效，重启恢复。不使用“构造器反射 + 逐字段拷贝”
 * 那套更激进的方案，因为目标容器里有异步队列/回调，复制不完整会比不换更危险。
 */
public final class ContainerSwap {

    private ContainerSwap() {
    }

    /** 执行结果。 */
    public static final class Result {
        public final boolean ok;
        public final String detail;

        private Result(boolean ok, String detail) {
            this.ok = ok;
            this.detail = detail;
        }
    }

    /** 交换 {@code ServerLevel.entityTickList}。 */
    public static Result swapEntities(MinecraftServer server) {
        if (server == null) {
            return new Result(false, "no-server");
        }
        return swapEntities(server.overworld());
    }

    /**
     * 交换<b>指定维度</b>的 {@code ServerLevel.entityTickList}。
     *
     * <p>危险区（{@code attack_dispatch_swapcontainer}）要重建的是"目标所在维度"的容器，
     * 不是永远主世界：跨维度目标在别的 {@code ServerLevel} 上，换错维度等于没换。
     */
    public static Result swapEntities(ServerLevel level) {
        if (level == null) {
            return new Result(false, "no-level");
        }
        Field field = ReflectionHelper.findFieldCompat(ServerLevel.class, "f_143243_", "entityTickList");
        if (field == null) {
            field = findField(ServerLevel.class, EntityTickList.class);
        }
        if (field == null) {
            return new Result(false, "field-not-found");
        }
        Object original = null;
        try {
            original = field.get(level);
            if (!(original instanceof EntityTickList oldList)) {
                return new Result(false, "unexpected-type:" + (original == null ? "null"
                        : original.getClass().getName()));
            }
            EntityTickList replacement = new EntityTickList();
            List<net.minecraft.world.entity.Entity> entities = new ArrayList<>();
            oldList.forEach(entities::add);
            for (net.minecraft.world.entity.Entity entity : entities) {
                replacement.add(entity);
            }
            setFinal(field, level, replacement);
            if (field.get(level) != replacement) {
                throw new IllegalStateException("field did not change");
            }
            ModLog.log(ModLog.AGENT, "swap.done target=entities dimension=" + level.dimension().location()
                    + " copied=" + entities.size()
                    + " old=" + original.getClass().getName()
                    + " new=" + replacement.getClass().getName()
                    + " 提示：这是共享结构，其它模组看到的是新容器；重启服务器恢复");
            return new Result(true, "copied=" + entities.size());
        } catch (Throwable throwable) {
            if (original != null) {
                try {
                    setFinal(field, level, original);
                    ModLog.log(ModLog.AGENT, "swap.rollback target=entities reason=" + throwable);
                } catch (Throwable rollback) {
                    ModLog.log(ModLog.AGENT, "swap.rollback target=entities ok=0 reason="
                            + rollback);
                }
            }
            return new Result(false, "rollback:" + throwable);
        }
    }

    /**
     * 交换 section manager 的三件套：{@code visibleEntityStorage}（EntityLookup）、
     * {@code sectionStorage}（EntitySectionStorage）与 {@code levelEntityGetter}
     * （LevelEntityGetterAdapter）。
     *
     * <p>为什么要一起换：只换 lookup 时，{@code LevelEntityGetterAdapter} 仍持有旧 storage，
     * 实体的"按 AABB / 按 section 查询"路径会继续看到旧段落表；三件套必须来自同一代。
     *
     * <p>新 storage 用旧 storage 自己的 {@code f_156850_}（实体基类）与 {@code f_156851_}
     * （visibility 函数）构造，然后遍历旧 {@code f_156852_} 的 section 映射：按 chunk key
     * 在新 storage 建同名 section、复制 visibility 与全部实体。失败时把三个引用逐一写回并记
     * {@code swap.rollback}。
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public static Result swapSections(MinecraftServer server) {
        if (server == null) {
            return new Result(false, "no-server");
        }
        ServerLevel level = server.overworld();
        Object manager = null;
        Field lookupField = null;
        Field storageField = null;
        Field getterField = null;
        Object oldLookup = null;
        Object oldStorage = null;
        Object oldGetter = null;
        int copiedEntities = 0;
        int copiedSections = 0;
        try {
            Field managerField = ReflectionHelper.findFieldCompat(ServerLevel.class,
                    "f_143244_", "entityManager");
            if (managerField == null) {
                return new Result(false, "entity-manager-not-found");
            }
            manager = managerField.get(level);
            if (manager == null) {
                return new Result(false, "entity-manager-null");
            }
            lookupField = findFieldByNames(manager.getClass(),
                    "f_157494_", "visibleEntityStorage");
            storageField = findFieldByNames(manager.getClass(),
                    "f_157495_", "sectionStorage");
            getterField = findFieldByNames(manager.getClass(),
                    "f_157496_", "levelEntityGetter");
            if (lookupField == null || storageField == null || getterField == null) {
                return new Result(false, "sections-fields-not-found lookup="
                        + (lookupField != null) + " storage=" + (storageField != null)
                        + " getter=" + (getterField != null));
            }
            oldLookup = lookupField.get(manager);
            oldStorage = storageField.get(manager);
            oldGetter = getterField.get(manager);
            if (!(oldLookup instanceof EntityLookup lookup)) {
                return new Result(false, "unexpected-lookup:"
                        + (oldLookup == null ? "null" : oldLookup.getClass().getName()));
            }
            if (!(oldStorage instanceof EntitySectionStorage storage)) {
                return new Result(false, "unexpected-storage:"
                        + (oldStorage == null ? "null" : oldStorage.getClass().getName()));
            }

            // 1) 新 EntityLookup：byId / byUuid 一起重建。
            EntityLookup newLookup = new EntityLookup();
            for (Object entity : lookup.getAllEntities()) {
                newLookup.add((net.minecraft.world.level.entity.EntityAccess) entity);
                copiedEntities++;
            }

            // 2) 新 EntitySectionStorage：复用旧的实体基类 + visibility 函数，按 chunk key 复制 section。
            Field classField = findFieldByNames(storage.getClass(), "f_156850_");
            Field visibilityField = findFieldByNames(storage.getClass(), "f_156851_");
            Field sectionsField = findFieldByNames(storage.getClass(), "f_156852_");
            if (classField == null || visibilityField == null || sectionsField == null) {
                throw new IllegalStateException("section-storage-fields-not-found");
            }
            Class<?> entityClass = (Class<?>) classField.get(storage);
            Object visibilityFn = visibilityField.get(storage);
            EntitySectionStorage newStorage = new EntitySectionStorage(entityClass,
                    (it.unimi.dsi.fastutil.longs.Long2ObjectFunction) visibilityFn);
            Object sectionsObject = sectionsField.get(storage);
            if (!(sectionsObject instanceof java.util.Map<?, ?> sections)) {
                throw new IllegalStateException("section-map-unexpected:"
                        + (sectionsObject == null ? "null" : sectionsObject.getClass().getName()));
            }
            for (java.util.Map.Entry<?, ?> entry : sections.entrySet()) {
                long key = ((Number) entry.getKey()).longValue();
                EntitySection oldSection = (EntitySection) entry.getValue();
                EntitySection newSection = (EntitySection) newStorage.getOrCreateSection(key);
                if (newSection == null) {
                    continue;
                }
                newSection.updateChunkStatus(oldSection.getStatus());
                java.util.stream.Stream<?> entities = oldSection.getEntities();
                entities.forEach(entity ->
                        newSection.add((net.minecraft.world.level.entity.EntityAccess) entity));
                copiedSections++;
            }

            // 3) 新 LevelEntityGetterAdapter：lookup + storage 同一代。
            LevelEntityGetterAdapter newGetter = new LevelEntityGetterAdapter(newLookup, newStorage);

            setFinal(lookupField, manager, newLookup);
            setFinal(storageField, manager, newStorage);
            setFinal(getterField, manager, newGetter);
            if (lookupField.get(manager) != newLookup
                    || storageField.get(manager) != newStorage
                    || getterField.get(manager) != newGetter) {
                throw new IllegalStateException("field did not change");
            }
            ModLog.log(ModLog.AGENT, "swap.done target=sections entities=" + copiedEntities
                    + " sections=" + copiedSections
                    + " lookup=" + newLookup.getClass().getName()
                    + " storage=" + newStorage.getClass().getName()
                    + " getter=" + newGetter.getClass().getName()
                    + " note=shared-structure-restart-to-restore");
            return new Result(true, "entities=" + copiedEntities + " sections=" + copiedSections);
        } catch (Throwable throwable) {
            if (manager != null) {
                int restored = 0;
                restored += restoreFinal(lookupField, manager, oldLookup) ? 1 : 0;
                restored += restoreFinal(storageField, manager, oldStorage) ? 1 : 0;
                restored += restoreFinal(getterField, manager, oldGetter) ? 1 : 0;
                ModLog.log(ModLog.AGENT, "swap.rollback target=sections restored=" + restored + "/3"
                        + " reason=" + throwable);
            }
            return new Result(false, "rollback:" + throwable);
        }
    }

    /** 把 final 字段写回旧引用；字段/旧值缺失或写入失败返回 false。 */
    private static boolean restoreFinal(Field field, Object owner, Object value) {
        if (field == null || owner == null || value == null) {
            return false;
        }
        try {
            setFinal(field, owner, value);
            return field.get(owner) == value;
        } catch (Throwable throwable) {
            ModLog.log(ModLog.AGENT, "swap.rollback.field-fail field=" + field.getName()
                    + " reason=" + throwable);
            return false;
        }
    }

    /** 按多个候选名找字段（SRG / Mojmap 兼容）。 */
    private static Field findFieldByNames(Class<?> owner, String... names) {
        for (String name : names) {
            Field field = findFieldByName(owner, name);
            if (field != null) {
                return field;
            }
        }
        return null;
    }

    /** 按类型找字段（避免写死映射名）。 */
    private static Field findField(Class<?> owner, Class<?> type) {
        for (Class<?> current = owner; current != null; current = current.getSuperclass()) {
            for (Field field : current.getDeclaredFields()) {
                if (field.getType() == type) {
                    try {
                        field.setAccessible(true);
                        return field;
                    } catch (Throwable ignored) {
                        // 继续找
                    }
                }
            }
        }
        return null;
    }

    private static Field findFieldByName(Class<?> owner, String name) {
        for (Class<?> current = owner; current != null; current = current.getSuperclass()) {
            try {
                Field field = current.getDeclaredField(name);
                field.setAccessible(true);
                return field;
            } catch (Throwable ignored) {
                // 继续找父类
            }
        }
        return null;
    }

    /** 用 Unsafe 写 final 字段；不依赖反射对 final 的具体实现差异。 */
    @SuppressWarnings("removal")
    private static void setFinal(Field field, Object owner, Object value) throws Exception {
        Class<?> unsafeType = Class.forName("sun.misc.Unsafe");
        Field theUnsafe = unsafeType.getDeclaredField("theUnsafe");
        theUnsafe.setAccessible(true);
        Object unsafe = theUnsafe.get(null);
        java.lang.reflect.Method offset = unsafeType.getMethod("objectFieldOffset", Field.class);
        java.lang.reflect.Method putObject = unsafeType.getMethod("putObject", Object.class,
                long.class, Object.class);
        long address = (Long) offset.invoke(unsafe, field);
        putObject.invoke(unsafe, owner, address, value);
    }
}
