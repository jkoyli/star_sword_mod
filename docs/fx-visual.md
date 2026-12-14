# 星辉剑视觉特效（星空流转 / 界面黑洞）

> 适用版本：2.3.30 基线（2.6.3 核对） · 最后核对：2026-12-14

这一层**基本都是纯客户端装饰**：不改任何同步数据、不发包、不影响服务端判定。
所有开关都是系统属性，出问题可以单项关掉。

唯一的例外是第 6 节（彩色闪电）：服务端会为"本模组生成的闪电"发一条只含实体 id 的标记包。
它不改变任何游戏数据，也不参与判定——但确实是一条包，所以特此说明。

## 0. 硬约束：剑的形状不许改

`star_sword.png` 的 **alpha 蒙版必须和原图逐像素一致**——哪些像素存在、在哪里，一个都不能变。
允许改的只有颜色：

- 描边像素：重画成沿剑身的冷青渐变，并用**原图亮度**当阴影因子，保住体积感；
- 内部像素：重画成星空（深空底色 + 流动星云 + 星点）。

生成器每次自检这一条：`borderMismatch` 现在统计的是"有/无像素与原图不一致"的数量，
正常必须是 0。

## 1. 剑的星空流转 + 边缘泛光

- `assets/star_sword_mod_1785589476/textures/item/star_sword.png` 是**单帧静态图**（40×40），
  没有 `.mcmeta`：剑内的星空不做时间动画，靠剑本身随视角/身体转动来产生"在动"的感觉。
- 画布 40×40：原 16×16 图**最近邻放大 2 倍**（32×32）居中，四周留 4 像素空白专给泛光。
  这个比例是有意的——原版把贴图映射到 16×16 的模型空间，画布超过 ~40 就会在常见
  GUI 缩放下被 mipmap 压得太狠，细节（尤其是那圈边缘光）会被抹平。
- **原图最外一圈（放大后 2 texel）逐字节锁死**，生成器每次自检；泛光只能画在留白里。
- 三段效果叠在一起：
  1. **刃口高光**：贴着轮廓的最外 1-2 texel 往冷白提亮；
  2. **彗星头**：一道高光沿剑身从剑柄扫到剑尖，一圈走一次，首尾用 `frac` 对接保证无缝；
  3. **外圈泛光**：留白里的软光，alpha 跟着彗星头一起明暗。
- 生成器自检输出必须全是 0：`borderMismatch=0 strayPixels=0 seamDelta=0`。

### 为什么还要开附魔光晕

贴图只有 alpha 混合：压在浅灰的物品栏背景上，青色光晕只会"变淡"，不会"发亮"。
1.20.1 里唯一真正按**加色混合**逐帧滚动的物品层就是原版 glint，
所以 `StarSwordItem#isFoil` 是 **opt-in**：默认返回 `false`，加 `-Dstar_sword.fx.glint=true` 才开启。
开启后外观上会带一层和附魔物品一样的流光；不想要就保持默认，贴图那三层仍然生效。

## 2. 介绍框里的黑洞（进阶档 + 实时星云）

`client/render/BlackHoleCard.java` **只负责绘制**；事件入口注册在
`ModClientForgeEvents#onRenderTooltipPre`（取消原版 tooltip 绘制后转调 `BlackHoleCard.render`），
把星辉剑的 tooltip 换成一张卡片：左边逐字彩色文字，右边一颗实时黑洞。

| 层 | 来源 | 混合 | 作用 |
|---|---|---|---|
| 0 | `LensField` 动态纹理 | alpha | **深空照片背景 + 伪引力透镜**（整张卡片） |
| 1 | `NebulaField` 动态纹理 | 加色 | **会流动的星云**（差速旋转剪出螺旋，压得很淡） |
| 2 | `blackhole_halo` | 加色 | 周围辉光 |
| 3 | `blackhole_disk` | 加色 | 盘的远侧（压扁 0.38 当倾角） |
| 4 | `blackhole_core` | alpha | 事件视界，正圆，遮住背后的盘 |
| 5 | `blackhole_ring` | 加色 | 光子环 |
| 6 | `blackhole_disk` | 加色 + 剪刀 | 盘的近侧，只留中心线以下，形成前后关系 |
| 7 | `blackhole_streak` | 加色 | 被拉成弧的星光 |

### 星空照片

`blackhole_stars.png`（256×256，`tools/GenFx.starfield()` 生成）是一张**四边可无缝平铺**
的星图：格子哈希决定有没有星、星的格内位置、亮度（幂律，暗星多亮星少）、色温（蓝白到暖黄），
星点用高斯核绘制并对坐标取模，所以平铺不会出现接缝；最亮的一小撮带十字星芒。
疏密场用整数频率的正弦叠出来，因此"星团-空洞"的分布同样可以平铺。

渲染时按 256 像素平铺成 2×2 张、每帧把偏移量对 256 取模，沿对角线以约 4.5 / 2.1 px/s
漂移——所以看起来是"一张照片在缓慢移动"，而不是星云在旋转。整层裁在卡片内，透明度 0x90。


### 深空照片 + 伪引力透镜

素材是 `blackhole_deepspace.png`（512×288，由你提供的星云照片降采样而来，
换成自己的照片只要保持同名同尺寸即可）。

界面是二维的，没法做屏幕空间后处理，所以"扭曲"在**采样时**完成：
`LensField` 每 90ms 重算一张 160×80 的贴图，对每个输出像素算出它到黑洞中心的距离 `r`，

- 偏折量是贴着视界的**高斯环** `bend = 0.85·R·exp(-((r/R-1)/0.55)²)`，
  于是视界边缘出现一圈被压缩的星空（爱因斯坦环），而环外几乎不动；
- 红/蓝通道用 ±6% 的偏折强度采样，环附近自然出现彩虹边；
- 素材照片不可平铺，用**镜像延拓**（mirror wrap）无限接下去，边界天然连续；
  再叠一个 9 / 4 像素每秒的漂移，"照片在流动"。

生成分辨率只有 160×80，被拉伸到卡片大小——背景本来就是虚的，这样足够且便宜
（每次约 1ms）。文字区仍压一条从左到右渐隐的底色（32 条竖带拼的横向渐变，0xB4 → 0；
1.20.1 只有纵向 `fillGradient`），只保证文字可读，不再把整张照片压黑。

### 流动感从哪来

静态贴图无论怎么旋转都只是"整块在转"。`NebulaField` 每 80ms 在 CPU 上重算一张
160×160 的 RGBA 并上传，靠两件事做出流动：

1. **差速旋转** `shear = 1.35*t / (0.16 + r²)`：内圈角速度远大于外圈，
   同一团气体被越拧越长的螺旋剪切；
2. **噪声场本身随 t 演化**，不是整体平移。

再加一层大尺度扇区调制，星云才有明暗块而不是一圈圈均匀的弧。
开销约 0.2ms/次，只在介绍框打开时跑；任何异常都会永久关掉这一层，不影响 tooltip 其余部分。

关掉整个特效：`-Dstar_sword.fx.tooltip=false`（退回原来的纯色边框介绍框）。

## 3. 离线预览（不启动游戏）

```
java tools/PreviewTooltip.java
```

把层顺序 / 压扁 / 旋转 / 加色 / 双线性采样在 CPU 上复刻一遍，输出
`tools/preview/tooltip_preview.png`。**改效果时两边要一起改**：
`PreviewTooltip.drawBlackHole` 与 `BlackHoleCard.drawBlackHole`、
`PreviewTooltip.nebulaPixels` 与 `NebulaField.fill` 必须保持一致。

`tools/preview/sword_ingame.png` 是把帧序列按 16px / 32px 实际显示尺寸重采样后的样子，
用来判断"在游戏里到底看不看得见"——比放大看帧序列可靠。

## 4. 已知取舍

- 物品图标这一层不靠预烘焙贴图：贴图只是 alpha 遮罩，颜色由 `cosmic.fsh` 实时生成（见第 5 节），
  所以不存在"动画帧与着色器互相打架"的情况。
- 黑洞没有做真正的引力透镜后处理（要读主 framebuffer + 全屏 UV 扭曲），
  现在的层次感是靠"盘的后半 / 视界 / 盘的前半"三段叠出来的。

## 5. 球面星空着色器（参考 Avaritia 思路，非逐行移植）

思路可以借鉴，实现不照搬：本项目的原则是只借结构/契约，不逐行复制外部代码。下面列的是
Avaritia 的核心做法与本模组各自的落点，不是移植清单。

参考实现：`SpitefulFox/Avaritia` 的 `render/CosmicItemRenderer` + `shader/cosmic.frag`
（已存档到 `tools/ref/avaritia/`）。核心只有三句话：

1. 物品贴图**只当 alpha 遮罩**，颜色完全由着色器算；
2. 片元里把视线方向按玩家 **yaw / pitch** 旋转，再按球面坐标 `atan(z,x)` / `asin(y)` 采样星空；
3. 叠十几层各自随机旋转的星空 → 转动视角时看到的是同一个天球的不同部分。

本模组的实现：

| 文件 | 作用 |
|---|---|
| `shaders/core/cosmic.json` | 顶点格式 `NEW_ENTITY`（物品的真实格式），uniforms：Yaw / Pitch / ExternalScale / Opacity |
| `shaders/core/cosmic.vsh` | 把模型空间坐标、UV、顶点色传给片元 |
| `shaders/core/cosmic.fsh` | 旋转视线 → 球面坐标 → 12 层哈希星点 + 星云；alpha 取遮罩 |
| `client/render/cosmic/CosmicShaders` | 注册着色器、每帧写 uniform、把模型包一层 |
| `client/render/cosmic/CosmicRenderTypes` | 只换 Shader 的 RenderType（其余状态照抄物品） |
| `client/render/cosmic/CosmicModel` | 只覆写 `getRenderTypes` 的 BakedModel 包装器 |
| `META-INF/accesstransformer.cfg` | 放开 `RenderType.create`（状态常量走反射，见下） |

**回退链**：着色器没编译成功 → `CosmicShaders.get()` 返回 null →
`CosmicRenderTypes` 返回 null → `CosmicModel` 用原版 RenderType →
显示生成器烘出来的静态星空贴图。整个过程不会把物品画坏。
总开关：`-Dstar_sword.fx.cosmic=false`。
### 贴图现在只是遮罩

`star_sword.png` 里**没有任何星空绘制**：所有不透明像素都刷成一个极浅的冷白
（`lerp(0xbfe8f5, 0xffffff, 原图亮度)`），只为在着色器失效时还能看出是把剑。
真正的星空全部由 `cosmic.fsh` 实时生成——这与无尽贪婪一致：贴图提供 alpha，颜色交给着色器。
之前"烘星空 + 叠一层"的做法会让两者互相打架，又暗又糊。

## 6. 彩色闪电（三种触发，三种雷）

闪电不是"全局变彩色"：只有**本模组触发的**闪电上色，而且**触发方式决定色带与攻击逻辑**——
一份 `LightningKind` 同时管"看起来是哪一家的雷"和"打起来是哪一家的雷"，两处不会漂移。

| 触发 | 落雷位置 | 攻击逻辑 | 色带 |
|---|---|---|---|
| **左键**（近战命中 / 80 格射线命中实体） | 该实体中心 | 单体：`executeFullAttack`；Shift 时血量归零 + 延迟补刀 | 青 → 蓝（锚点 0.50，抖动 0.10，跨度 0.14） |
| **右键**（投掷投射物命中 / 被改变 / 撞方块） | 命中点 / 引爆点 | 落点溅射（半径 `projectileSplash`，默认 6） | 品红 → 红（锚点 0.92，抖动 0.10，跨度 0.14） |
| **Shift + 右键**（范围清场） | 半径内**每个实体**的位置，一人一道 | 逐实体清场（怪物：归零血量 + 移除；玩家：只吃普通攻击，不剥实体） | 全色环（抖动 1.0，跨度 1.0，饱和度 ×0.85） |

两条硬契约（外加一条"没有粒子"的约定）：

* **左键打空什么也不发生**：不再有"射线末端补一个粒子正方体"的兜底；粒子立方体整套代码已删除。
* **右键不再做任何范围攻击**：所有 AoE / 清场 / 远距离拾取都收在 Shift + 右键；
  右键只剩一个用途——向前丢一枚投射物。
* **不再有任何粒子**：原先铺满范围的白点阵、范围圈（END_ROD 白点环）、第三人称下绕玩家旋转的粒子、
  以及投射物拖尾（尘粒子 + 电火花）全部删除，`END_ROD` / `ELECTRIC_SPARK` 在代码里已无引用。
  现在视觉只剩"每个实体头顶一道彩雷"与命中瞬间的那道雷。

### 为什么不需要写着色器

`rendertype_lightning` 的片元着色器只有 `vertexColor * ColorModulator * fog`，**没有贴图采样**
（client-extra 里的 `assets/minecraft/shaders/core/rendertype_lightning.fsh`）。
原版 `LightningBoltRenderer` 逐顶点写死的是 `(0.45, 0.45, 0.5, 0.3)`，所以"彩色闪电"= 换顶点色：
不新增 `RenderType`、不加 uniform、不做资源包，也不会和光影的闪电管线抢渲染状态。

### 归属与类型（为什么需要一条包）

Forge 1.20.1 没有闪电渲染事件，改顶点色只能换 `EntityType.LIGHTNING_BOLT` 的渲染器，
而渲染器是按实体类型**全局**挂的——接管之后必须自己把非本模组的闪电原样放行：

| 环节 | 行为 |
|---|---|
| `EffectHelper.spawnTintedLightning` | **唯一**落雷出口；创建实体 + 把实体 id 与该次的 `LightningKind` 一起广播 |
| `ModMessages.sendLightningTint` | 一条 `LightningTintPacket` 发给同维度客户端；一次范围清场几百道也只发**一条** |
| `helper/LightningTint` | 客户端缓存 id → (类型, 到期时间)；窗口 1.5 s，过期即失效，避免实体 id 复用误染 |
| `client/render/lightning/ColoredLightningRenderer` | 命中标记才包装缓冲；否则 `super.render(...)`，输出与不装本模组一致 |

**色带三要素缺一不可**（只收紧跨度会让两个色带随机落在色环任意位置，看起来仍是"随机彩色"）：

| 参数 | 含义 | 不这么做的后果 |
|---|---|---|
| `hueOffset` | 整类闪电的锚点 | 三类的雷在同一片颜色里混着 |
| `hueJitter` | 单道闪电在锚点附近的抖动 | 同一类闪电每道颜色都不同，反而更像"没规律" |
| `spanFactor` | 一道闪电从底到顶的跨度 | 只有"整条彩虹"和"单色"两种极端 |

颜色仍受全局开关约束（`span` / `saturation` / `brightness` / `speed`），调全局时三类一起动。

### 投射物（右键）

`entity/StarBoltProjectile` 继承 `Projectile`，但**不继承任何箭 / 火球的物理**：

| 契约 | 实现 |
|---|---|
| 无抛物线 | `setNoGravity(true)`，位移由自己每 tick 直线推进，不经过 `move()` |
| 极高速 | `AttackOptions.projectileSpeed()`，默认 8 格/tick |
| 不穿模 | `ProjectileUtil.getHitResultOnMoveVector` 做**扫掠**裁剪，一 tick 跨 8 格也撞得到 |
| 运动被改变就引爆 | 每 tick 比对当前 `deltaMovement` 与发射向量，速度或方向任一变化立即原地落雷 |
| 撞方块 / 实体就引爆 | 命中点落雷；被直接撞到的实体即使溅射半径为 0 也要挨打 |
| 飞满射程也引爆 | `projectileRange`，默认 128 格 |
| 完全不可见 | 渲染器空实现 + `shadowRadius = 0` + `setInvisible(true)` + 碰撞箱 0.2 格；**不撒任何粒子**。玩家只看到命中瞬间那道品红→红的雷 |

**为什么不继承 `AbstractArrow`**：箭自带伤害、拾取、卡墙、暴击、着火、水中减速，每项都要覆写；
它的拖速还会被"运动被改变就引爆"判据当成异常，一发射就炸。

### 开关

| 开关（`-D`） | 默认 | 作用 |
|---|---|---|
| `star_sword.fx.lightning` | `true` | 总开关；`false` 连渲染器都不接管 |
| `star_sword.fx.lightning.mode` | `rainbow` | `rainbow` 沿高度渐变；`solid` 整道单色 |
| `star_sword.fx.lightning.span` | `1.0` | 全局跨度系数（各类按自己的 `spanFactor` 缩放） |
| `star_sword.fx.lightning.saturation` | `0.85` | 全局饱和度系数 |
| `star_sword.fx.lightning.brightness` | `0.9` | 0..1 |
| `star_sword.fx.lightning.speed` | `0.02` | 色相 / tick |
| `star_sword.attack.areaRadius` | `128` | **Shift+右键的半径**（AoE / 落雷扫描 / 拾取共用）。这是启动默认值；运行期从面板滑杆或编辑器改，按玩家 |
| `star_sword.attack.projectileSpeed` | `8` | 投射物速度（格 / tick）。**没有面板项**，只有 `-D` |
| `star_sword.attack.projectileRange` | `128` | 投射物最大飞行距离。**没有面板项**，只有 `-D` |
| `star_sword.attack.projectileSplash` | `6` | 投射物落点溅射半径（0 = 只打命中点那个实体）。运行期从面板滑杆或编辑器改，按玩家 |

### 离线验证（不启动游戏）

```powershell
$jdk='C:\path\to\jdk-17\bin'
$h='src/main/java/cn/autoforged/star_sword_mod_1785589476/helper'
& "$jdk\javac.exe" -encoding UTF-8 -d build/tools-test `
  "$h/LightningKind.java" "$h/LightningPalette.java" "$h/LightningTint.java" `
  tools/LightningPaletteTest.java tools/LightningTintTest.java tools/LightningPalettePreview.java
& "$jdk\java.exe" -cp build/tools-test LightningPaletteTest
& "$jdk\java.exe" -cp build/tools-test LightningTintTest
& "$jdk\java.exe" -cp build/tools-test LightningPalettePreview   # 输出 tools/preview/lightning_palette.png
```

`LightningPaletteTest` 覆盖：色相范围与确定性、1/4 与 1/2 高度处的位移 = `span` 对应比例
（不用 0/1 两端——`span=1` 时顶端会绕回底端，断言会退化成 `0 == 0`）、钳制、HSV 主色顺序、
亮度/饱和度边界、UUID 分散度，以及**三种类型的色带确实互不相同**。
`LightningTintTest` 覆盖：未标记不变色、类型随标记保留、121 道批量、窗口外自动失效、
空/null 输入、包体长度上限、**网络序号稳定且可逆**。

预览图每组 4 道：第一组青蓝、第二组品红→红、第三组整圈彩虹——三种触发一眼能分开；
颜色**直接调用** `LightningPalette.styleOf(...)`，不是复制一份公式。

### 已知取舍

- **纯客户端着色**：客户端没装本模组时闪电是灰白，两端不会因此不同步（这条链路不发任何游戏数据）。
- **标记有时效**：窗口 1.5 s。网络延迟超过 1.5 s 时闪电会来不及上色（仍然是正常的灰白闪电，不报错）。
- **实体 id 复用**：靠窗口规避；窗口内被复用的 id 理论上会误染，实际要 1.5 s 内复用同一个 id 才会发生。
- **与其它接管者共存**：本体换的是 `EntityType.LIGHTNING_BOLT` 的渲染器（Forge 官方事件，无字节码注入）。
  若有别的模组也接管了闪电渲染器，**最后注册的那个生效**——这是渲染器表 `put` 的语义。
- **投射物的"运动变化"判据只对服务端有效**：客户端不做判定（客户端那份没有被同步的发射向量）。
  别的模组若在客户端侧偏转投射物，视觉会以服务端位置为准。
- **光影**：若某套着色器完全忽略顶点色（把闪电画成固定白色），彩色不会生效——这时是光影的行为。
