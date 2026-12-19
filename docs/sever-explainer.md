# 断根（清引用）实现讲解

> 面向：另一个 AI / 第一次读这套代码的人。
> 适用版本：2.6.3（源码核对日期 2026-12-18）。行号以当时工作树为准，方法名比行号稳定。
> 相关文档：[`sever-commands.md`](sever-commands.md)（命令与开关）、[`attack-handover.md`](attack-handover.md) §1.6 / §2.6 / §4 / §5（契约与已知缺陷）。

**一句话**：断根 = 在 JVM 堆的对象图上，从"静态根"（已加载类的 `static` 引用字段）出发做 BFS，
找到通往目标实体的引用路径后，**直接改容器的底层存储 / 直接改静态字段引用**，把这条边摘掉。
它**不调用**目标模组的 `remove()` / `clear()` / `setRemoved()`，**不替换方法体**，**不改字节码**。

---

## 0. 先排除 6 个误解（对方读了代码还不理解，多半卡在这里）

1. **"断根 = 调 remove / clear / setRemoved"** —— 不是。目标模组常把这些方法重写为空操作或加调用栈检查；
   断根完全不经过它们，而是写 `ArrayList.elementData/size`、写静态字段、重建数组。
2. **"这是字节码改写 / Mixin / JVMTI redefine"** —— 不是。`sever/` 包全部是运行期堆内存写 + 反射/Unsafe，
   没有任何字节码变换。（方法层的改写是仓库里另一条线：`mixin/`、`agent/`、`native/`。）
3. **"反射改不了 static final 字段"** —— 普通反射确实不行，但 `SeverReflect.staticWrite` 走
   `sun.misc.Unsafe.putObject(staticFieldBase, staticFieldOffset, v)`，可以写 `static final`。
   另一个相关坑：换字段后 JIT 可能把 `static final` 当常量、或别处缓存了旧容器引用，
   所以**换字段之外还必须把旧容器就地清空**（见 §4.4）。
4. **"必须提前知道目标模组的类名/字段名"** —— 不用。主路径（`SeverScan`）是纯结构化的对象图 BFS，
   不点名任何模组类；只有 `rootclass` / 自动持有类探测才按类名（操作者给的 token，或"同包同名前缀"的结构规则）。
5. **"断根能清掉所有引用"** —— 不能。只覆盖静态根可达的引用；`ThreadLocal`、仅 lambda 捕获、原生内存、
   `WeakReference` 扫不到；混合大 Map 不动内部 Node 链；fastutil 不做哈希手术；有预算上限（见 §8）。
6. **"断根就是把实体从世界里移除"** —— 不是。断根只切断"外置来源引用"；真正的实体移除是
   `EntityRemover` 的字段级身份清扫（L1–L8）+ 回读验证。两步在 `SeverEngine` 里串起来，但语义、验证方式不同（见 §7）。

---

## 1. 心智模型：对象图 + 根 + 边

```
类 A 的 static 字段 ──> 一个 List ──> Controller 对象 ──> 目标 Entity
     (根)                (容器)        (路径节点)          (目标)
                          ● 手术点通常是"路径上第一个容器"
```

- **根**：所有已加载类的 `static` 非原始类型字段的值。
- **边**：容器元素（数组槽、Collection 元素、Map 的 key/value）、普通对象的实例字段。
- **断根**：把"根 → … → 目标"这条路径上的边删掉——从容器里摘掉相关条目、整张表换空、数组重建变短。
- 为什么叫"根"：目标模组常常每 tick 从静态容器里重建实体（实测本例：Boss 本体每 tick 检查
  `metapotentFlashfurProxy` 为空就 `new` 一只代理）。只把世界里的实体删掉，下一 tick 又生出来；
  必须断掉"静态根 → 目标"的引用来源。
- 被断掉的是**引用**，不是目标对象本身。目标对象随后交给实体移除层处理。

---

## 2. 调用树（从攻击到写内存）

入口在 `sever/SeverEngine.java`：

```
KillHelper / 命令 / 清理窗口
  └─ SeverEngine.trySever(target, player, level, reason)            ← 唯一入口，绝不抛异常
       ├─ 开关裁决 SeverOptions.enabled / onlyWhenSurvives / 冷却 / 每 tick 扫描配额
       ├─ LoadedClassProvider.loadedClasses()                       ← 已加载类清单（agent 提供）
       ├─ SeverScan.scan(target, classes, limits, log)              ← 只读：BFS 找静态根 → 目标
       ├─ mode == FIND ? 只打印命中 : 继续
       ├─ SeverSurgery.sever(result, target, log)                   ← 唯一的写阶段
       ├─ 命中属于"目标同包持有类" → 补一次 trySeverClass(...)     ← 对齐 rootclass 语义
       └─ removeEntity 开 ? hardRemoveEntity(target, ...)           ← 实体移除层（EntityRemover）
```

兜底与按类路径：

```
SeverScan 没命中 / 手术被跳过
  └─ fallbackToHolder(...)
       ├─ 显式 token 优先
       └─ autoHolderFallback：找"静态容器里装着与目标同包、同名前缀对象"的持有类
            → 命中缓存 AUTO_HOLDER_CACHE → trySeverClass(className, ...)
                  ├─ SeverSurgery.severClass(...)                   ← 按类清所有静态容器字段
                  ├─ removeReachableEntities(...)                    ← 快照出来的元素里持有的代理实体
                  ├─ removeOrphanEntities(...)                       ← 同包孤儿实体
                  └─ 清理窗口 tickPostSeverPurge(...)                ← 之后 60 tick 每 tick 再清一次
```

命令入口：`/starsword root <target>` → `trySever`；`/starsword rootclass <类>` → `trySeverClass`
（见 `docs/sever-commands.md`）。

---

## 3. 扫描阶段 `SeverScan`（只读）

文件：`src/main/java/cn/autoforged/star_sword_mod_1785589476/sever/SeverScan.java`

1. **收集根**：遍历 `loadedClasses`，对每个类取 `getDeclaredFields()`，只留 `static` 且非 primitive 的字段。
   先按优先级排序：模组/第三方类 = 0（先扫）、`net.minecraft.*` / `net.minecraftforge.*` / `cpw.mods.*` = 1，
   JDK / ASM / slf4j / log4j / com.google / com.mojang / 本模组 `sever` 包 = -1（跳过）。
   读值用 `SeverReflect.staticValue`（Unsafe，不触发类初始化）；值为 null、或为
   `String/Class/ClassLoader/Thread/Module` 的跳过。
2. **BFS**：队列 + `IdentityHashMap` 去重（按 `==` 身份，不按 `equals`）。
   - 节点是容器（数组 / `Collection` / `Map`）→ 遍历元素：数组用 `Array.get`；Map 同时看 key 和 value；
     `ArrayList` 直接读 `elementData/size`（绕过可能被保护的迭代器），其它 Collection 用迭代器；
   - 节点是普通对象 → 反射全部实例字段递归（`SeverReflect.instanceFields`）。
   - 游戏对象不深入：`net.minecraft.world.entity.Entity` 及子类、`Level`；MC/Forge 类本身也不做实例字段深入，
     避免 `MinecraftServer → ServerLevel → 全部实体` 这张巨型图拖死扫描。
3. **命中**：BFS 中某节点的直接子对象 `== target` → `recordHit`：
   从根到该父节点的路径链上，**取第一个容器**作为手术点；记 `Hit{rootDesc, rootField, rootValue,
   container, kind, containerSize, element, index, key, path}`。
   `element` 是"容器里通向目标的那一个对象"；`index` / `key` 是它在容器里的位置。
4. **related 集合**：命中路径上的所有对象都记进 `IdentityMap`。因为 BFS 用 identity 去重，
   "同一个 controller 被 Map 和 List 同时装着"时第二个容器不会再次展开，所以还有**第二轮**：
   扫所有已访问容器，凡是直接装着 `related` 对象或目标对象的，补一条命中。
   `related` 同时也是手术阶段"该摘谁"的判据（`SeverSurgery.keep`）。
5. **静态字段直接 `== target`**：路径上没有容器，`Hit.container == null`，只能报告，不能手术（§4.5）。
6. **预算**：`maxStaticFields` / `maxNodes` / `maxDepth` / `maxHits` / `maxElements` / `scanBudgetMs`
   全是硬上限，超限只标 `[truncated]`/`[timeout]` 继续，不抛。默认预算见 `SeverOptions.Limits`。

关键点：**扫描阶段只读**，不改任何东西；改只发生在 `SeverSurgery`。

---

## 4. 手术阶段 `SeverSurgery`（唯一的写）

文件：`src/main/java/cn/autoforged/star_sword_mod_1785589476/sever/SeverSurgery.java`

入口 `sever(Result, target, log)` 对每条 `Hit` 调 `severOne`（按容器去重）。`keep(el, r, target)` 判定：
元素 `== target` 或元素在 `r.related` 里 → 该摘（`keep` 返回 false）。

### 4.1 ArrayList（含子类，如 `ProtectedArrayList`）

`severList`：
1. `SeverStorage.listData(list)` / `listSize(list)` 读实例字段 `elementData` / `size`；
2. **先探测** `listSetSize(list, size)`（写同值）确认 `size` 可写，失败就跳过，避免"数组已移位但 size 没变"的半坏状态；
3. 压缩：`keep` 为真的元素前移，其余丢弃；尾部槽位写 null；写回新 size；
4. 若清空且这个 list 就是静态字段的值 → `replaceField` 换成同类型空容器 + 清旧容器。

### 4.2 Map

v1 **不动** `HashMap` 内部 Node 链（不摘单个 Node）。逻辑：
- 遍历 entrySet，数 `related`（key 或 value 命中）；
- `map == rootValue` 且（全部相关 **或** 仅 1 条相关且 `size <= 32`）→ `replaceField` 整体换空 Map + 清旧；
- 否则若全部相关（嵌套 Map）→ `tryClear`（调 `clear()`）；
- 混合的大 Map → 跳过并记日志（`MAP surgery skipped（v1 只换静态字段上的小 Map / 整表相关）`）。

### 4.3 其它 Collection / 数组

- 其它 `Collection`：全相关 → 根字段替换或 `clear()`；混合 → 跳过；fastutil 只报告、不动内部哈希结构
  （除非整表相关且是静态字段值，才换字段）。
- 数组：必须是静态字段值；按 `keep` 重建一个更短的数组，`SeverReflect.staticWrite` 写回字段。
- 嵌套容器但"不是静态字段值"时：ArrayList 就地清空即可，不换字段。

### 4.4 替换静态字段 + 清旧容器（必须成对）

`replaceField`：
1. `containerReplacement` 选新容器：默认 `ContainerMode.EMPTY` → 同类型空容器（`emptyLike` 依次试
   `无参构造 / int 构造 / Collection 构造 / Map 构造 / (int,float) 构造`，接口/抽象类给默认实现）：
   可选 `BLACKHOLE` → 字段声明类型是接口时换"黑洞容器"（`SeverSinkContainers`：恒空、吞掉后续 `add/put`、`size` 恒 0）。
2. `SeverReflect.staticWrite(field, empty)` 写字段（Unsafe，能写 final）。
3. 写成功 → `clearOldContainerInPlace(old)` 把**旧容器就地清空**。

两条铁律：
- **绝不把静态字段写成 null**：目标模组每 tick 遍历自己的静态集合，null 会直接 NPE 打断服务端 tick。
  构造不出同类型空容器时，ArrayList 系退化为"就地清空"，其它记失败。
- **换字段和清旧容器必须一起做**：只换字段时，JIT 可能把 `static final` 当常量、或别处缓存了旧容器引用
  （实测：字段 size=0 但 Boss 仍每 tick 重建代理）。旧容器清空后，任何还拿着旧引用的代码只能迭代到空表。

### 4.5 不能手术的情况

`Hit.container == null`（静态字段直接是目标）→ 只报告；混合大 Map / 受保护且写不进去 / 嵌套数组 →
记日志并跳过。`sever` 的返回值是"真正执行成功的手术条数"，`acted == 0` 时 `SeverEngine` 会走兜底（§6）。

---

## 5. 写原语：为什么绕得过去

文件：`sever/SeverReflect.java`、`sever/SeverStorage.java`

- 目标模组保护的是**容器的方法**（`remove` / `clear` 被重写为 no-op 或检查调用栈），
  没有保护**容器的底层字段**（`ArrayList.elementData/size`、`HashMap.table/size`）和**静态字段本身**。
- `SeverStorage` 预先持有 `ArrayList.elementData/size`、`HashMap.table/size` 的 `Field`（通过 `SeverReflect.findField`）。
- `SeverReflect.instanceValue` / `instanceIntWrite`：先 `setAccessible(true)`；遇到 JDK 模块封闭
  （`InaccessibleObjectException`，`java.base` 不 open）→ 记入 `UNSAFE_ONLY`，改走
  `Unsafe.objectFieldOffset` + `getObject/putObject/getInt/putInt`。
- `SeverReflect.staticValue` / `staticWrite`：`Unsafe.staticFieldBase` + `staticFieldOffset`；
  **不用 `Field.get(null)` 读静态字段**，因为那会触发目标类初始化，在上万个已加载类的服务端上是灾难；
  Unsafe 读不触发类初始化。
- 所以整套东西是"对象可达内存上的直接操作"，不依赖任何目标模组 API，也不是 JVM 之外的黑魔法。

---

## 6. `rootclass` 与自动兜底（BFS 无命中时）

- **场景**：静态列表里装的是 controller，controller 的对象字段并不直接引用实体 → BFS 找不到"根 → 目标"路径
  → `hits=0`。但持有类本身仍要清。
- `fallbackToHolder`：`SeverScan` 无命中时调用。优先用显式 token；没配时 `autoHolderFallback`：
  遍历静态字段的容器，找"元素与目标同包、类名同前缀"的持有类（如 `MetapotentFlashfurLevel` 的列表装
  `MetapotentFlashfur…` 对象），唯一命中就直接 rootclass；另有常见后缀
  `Level/Manager/Handler/Registry/Holder/Tracker/Store/Controller` 的命名约定兜底；多候选只记日志不猜。
  探测结果写 `AUTO_HOLDER_CACHE`：即使列表已被清空，后续同类实体仍能复用。
- `trySeverClass` → `SeverSurgery.severClass`：不要求"能到达实体"，直接把目标类上的**所有静态容器字段**
  换成同类型空容器（构造不出时 ArrayList 系就地清空），旧容器一并清空。
  清之前先 `snapshotStaticContainerElements` 快照容器元素——元素对象（如 controller）里往往还持有代理实体引用，
  清空列表后只能靠快照把这些实体找出来移除。
- 之后：`removeReachableEntities`（顺着快照元素引用移实体）+ `removeOrphanEntities`（同包孤儿实体扫描）+
  清 `ServerBossEvent` + 调持有类的清存档目录入口（否则"空列表跳过保存"让旧文件残留、重进世界重建）+ 开
  **60 tick 清理窗口**（`tickPostSeverPurge`，由 `ModForgeEvents.onServerTickStart` 每 tick 调）。
- `/starsword rootclass` 与剑攻击的差别（`attack-handover.md` S9 结论）：命令走 `trySeverClass`（整表 + 孤儿 + 落盘），
  剑攻击走 `trySever`（BFS 摘单链）后，若命中根属于同包持有类，会补一次 `trySeverClass` 对齐语义。

---

## 7. 实体移除层：另一套"清引用"，别和断根混为一谈

`SeverEngine.hardRemoveEntity` → `helper/EntityRemover.clearFromLists`：字段级身份清扫（L1–L8）：
- L1 `EntityLookup`（byId/byUuid）、L2 `EntityTickList`、L3 `EntitySection`（`allInstances` + `byClass` 的 List）、
  L4 knownUuids/loadingInbox、L5 第 4 档、L6 `ChunkMap`、L7 同模组静态容器、L8 `ServerLevel.navigatingMobs`；
- 同样**不依赖 remove 方法**：按引用身份直接清 HashMap/ArrayList 等底层容器；再直写
  `removalReason` / `levelCallback`、回读验证、发客户端移除包；直调 `Entity.setRemoved(RemovalReason)`
  （final 方法）触发原版副作用。

通用工具：
- `sever/IdentitySweeper`（`sweep(root, target, maxDepth, skip)`）：从给定 root 递归遍历 Collection/Map/普通对象，
  删掉 `== target` 的条目、`key == target` 的条目、value 是"引用 target 的包装对象"的条目；
  用 identity visited 防环；受保护集合的 `remove` 无效时退化为写 `elementData/size`。
- `sever/StaticContainerIsolator`：对静态字段装着的容器做三档身份隔离：
  `CLEAR_SWAP`（整表相关：换空容器 + 清旧，O(1)）→ `FILTER_REBUILD`（混合表：新建同类型容器 + 复制 +
  换字段 + 在**新容器**上清扫 + 清旧；先探测受保护容器是否真的接受写入；验证失败回滚旧容器）→ `INPLACE`
  （就地摘除）。数组单独走 `ARRAY_REBUILD`（重建短数组 + 旧数组相关槽置 null）。

分工：断根 = 切断外置来源引用（验证：容器回读）；实体移除 = 让实体从世界存储里消失（验证：字段清扫回读 +
延迟复扫，持续不干净显式记 `移除判定 FAILED`，不掩盖）。

---

## 8. 边界与失败语义（别把它当万能）

- 只覆盖静态根；`ThreadLocal`、仅 lambda 捕获、原生内存、`WeakReference` 扫不到（`attack-handover.md` S2）。
- 混合大 Map 不摘内部 Node；fastutil 不手术（S3）；静态字段直接等于目标只能报告。
- 同步跑在服务端线程，有 `scanBudgetMs` 默认 1000ms；每 tick 最多 `maxScansPerTick` 次扫描；
  同一目标 `cooldownTicks` 冷却（默认 200t）；`removeEntity` / `onlyWhenSurvives` / `autoHolderFallback` 为子开关。
- 没有 agent（`LoadedClassProvider` 拿不到已加载类）→ 能力不可用，限频日志跳过（S5）。
- 与 V1 hollow 无关；`contested` 要如实报告。
- 默认关闭：`SeverOptions.enabled` 为 false 时**连扫描都不发生**（总闸关 = 能力不存在）。
- 解决不了的形态（S9）：目标本体每 tick 重建代理（删 1 只生 1 只新 UUID）→ 单次断根清不完；
  现有对策是清列表停 tick 源、缓存持有类快速兜底、60 tick 清理窗口，而不是靠加大扫描力度。

---

## 9. 快速对照表（文件 / 方法 / 职责）

| 文件 | 关键方法 | 职责 |
| --- | --- | --- |
| `sever/SeverEngine.java` | `trySever` / `trySever0` / `trySeverClass` / `fallbackToHolder` / `tickPostSeverPurge` / `hardRemoveEntity` | 唯一入口：开关、冷却、配额、类清单、扫描→手术→移除、兜底、清理窗口 |
| `sever/SeverScan.java` | `scan` / `secondPass` / `recordHit` / `priority` / `traversable` | 只读 BFS：静态根 → 目标，产出 `Hit` 与 `related` |
| `sever/SeverSurgery.java` | `sever` / `severList` / `severMap` / `severCollection` / `severArray` / `severClass` / `replaceField` / `clearOldContainerInPlace` / `keep` | 唯一的写：按容器类型摘引用 / 换字段 / 清旧 |
| `sever/SeverStorage.java` | `listData` / `listSize` / `listSetSize` / `sizeOfContainer` | 底层存储读取（elementData/size、table/size） |
| `sever/SeverReflect.java` | `staticValue` / `staticWrite` / `instanceValue` / `instanceIntWrite` / `findClassByToken` | 反射 + Unsafe 读写的唯一底层；类名 token 解析 |
| `sever/IdentitySweeper.java` | `sweep` / `contains` | 按身份递归清扫容器/对象（实体移除层用） |
| `sever/StaticContainerIsolator.java` | `isolate` / `clearSwap` / `filterRebuild` / `isolateArray` | 静态容器三档身份隔离 + 数组重建 |
| `sever/SeverOptions.java` | `enabled` / `mode` / `containerMode` / `Limits` | 开关表与预算（纯 JDK，可离线断言） |
| `sever/SeverSinkContainers.java` | `newList` / `newSet` / `newMap` | 黑洞容器（恒空，吞写入） |

---

## 10. 给对方 AI 的 10 行速记

1. 根 = 已加载类的 static 引用字段；断根 = 删掉"根 → 目标"路径上的边。
2. 找到路径靠 BFS（`SeverScan`），按 `==` 身份去重，不调 `equals`，不点名模组类。
3. 写只发生在 `SeverSurgery`：ArrayList 压缩后写 `elementData/size`；Map 整表相关才换；数组重建。
4. 静态字段替换用 Unsafe 写（可写 final），并且必须同时清空旧容器。
5. 绝不把静态字段写 null——目标模组 tick 会 NPE。
6. 容器方法被保护没用：直接写它们的私有底层字段。
7. 静态字段直接是目标、混合大 Map、fastutil、嵌套数组 → 只报告/跳过，不硬来。
8. BFS 无命中时走 `rootclass`：按类名或同包同前缀自动探测持有类，清该类所有静态容器。
9. 断根 ≠ 实体移除：后者是 `EntityRemover` 的 L1–L8 字段级身份清扫 + 回读验证。
10. 总闸默认关；关掉时连扫描都不发生。验证证据看日志 `RootSever …` 与 `SeverSelfTest`。
