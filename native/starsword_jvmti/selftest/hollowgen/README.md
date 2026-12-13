# hollowgen — B3 native 打空生成器测试

验证 `src/ss_hollowgen.c`（与最终 DLL 同一份源码）能按 B3 规则把方法体替换为默认返回，
并验证集成 DLL 在真实 JVM 的 `ClassFileLoadHook` 里优先使用 native 生成、失败时回退预生成。

## 文件

| 文件 | 作用 |
| --- | --- |
| `Fixture.java` | 生成器规则夹具：构造器 + int/String/void/long/float/double/boolean + static 方法 + `<clinit>` |
| `hollowgen_harness.c` | 独立 C harness：读原始 `.class`，调用 `ss_hollowgen_generate`，写生成 `.class`，打印方法数/指纹 |
| `HollowGenVerify.java` | 加载生成类：断言构造器仍执行、各方法返回默认值、void 不改状态；用 `HollowStructure` 判结构不变 |
| `run-hollowgen-selftest.ps1` | 离线编排：javac + gcc + harness + java + javap 结构对比 |
| `NativeHollowTarget.java` | 真实 JVM 目标：打印 PID，等 flag，加载 `LateTarget`/`FallbackOnly`，输出 `PROBE=0` |
| `LateTarget.java` | 正常命中类：原始 `probe()` 返回 42，打空后应为 0；`noop()` 用于计数 |
| `FallbackOnly.java` | 只有构造器（无可打空方法）：native 生成失败，验证回退预生成字节 |
| `run-native-hollow-selftest.ps1` | 真实 JVM 集成：`-agentpath` + 写 active.tsv/标记，断言 `source=nativeGenerated` 与 `source=preGenerated fallback=1` |

## 运行

```powershell
# 1) 纯离线生成器（不需要 DLL）
powershell -NoProfile -ExecutionPolicy Bypass -File .\run-hollowgen-selftest.ps1
# 期望：HOLLOWGEN SELFTEST OK (methods=9)

# 2) 真实 JVM + 已构建 DLL（先构建 build-gen\starsword_jvmti.dll）
powershell -NoProfile -ExecutionPolicy Bypass -File .\run-native-hollow-selftest.ps1
# 期望：NATIVE HOLLOW SELFTEST OK
```

脚本把产物放在各自目录的 `build*/`（可随时删除）；不写 `config/star_sword/hollow`。

## 边界

- 离线测试只验证“生成算法 + 生成类可加载”，不验证 CFLH/PID 门/目标集合；
- 真实 JVM 测试验证 CFLH + PID 门 + 目标集合 + native 生成 + 预生成回退，但**不是 Forge/模组服**；
  真实 Forge 服务器的等价验证仍需 `tools/DispatchFixture`。
- 生成规则与 Java `HollowPatcher` 的差异仅在 `max_stack`：native 按返回类型取最小安全值
  （void=0、long/double=2、其余=1）；Java 侧由 ASM `COMPUTE_MAXS` 重算，最终字节可能不同，
  结构指纹与运行行为一致。
