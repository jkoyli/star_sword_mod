# native/selftest — 通用离线补丁端到端夹具（给 native agent 的 M2 通用验证用）

> 本目录**完全合成、完全中性**：类名/方法名/数据都是为测试造的（`starsword.selftest.*`），
> **不包含、也不指向任何真实模组**。它只用来验证"离线补丁字节 + ClassFileLoadHook 字节替换"这条通用机制。

工具本体在 [`../patch/`](../patch/README.md)。本目录只负责生成一份**可复现的通用 patchDir + 行为翻转期望**。

---

## 1. 一键生成

```powershell
powershell -ExecutionPolicy Bypass -File native/selftest/make-fixture.ps1
# 成功时最后一行: FIXTURE OK，退出码 0
```

脚本会自动：定位 JDK 17 → 编译 `src/starsword/selftest/*.java` → 打包 `build/inputs.jar` →
调用 `native/patch` 的 CLI 依次 `scan` / `patch` / `verify` →
用 `Runner` 分别跑"未打补丁字节"和"补丁后字节"得到行为翻转 →
自检 `manifest.tsv` 的 SHA-256 与磁盘字节一致 → 写 `build/expected.txt`。

产物（可随时删除重建，已 gitignore）：

```
native/selftest/build/
├─ inputs.jar                     # 合成输入 jar（Guard + Runner），≈ 未补丁的"目标 jar"
├─ classes/                       # 编译出的原始 class
├─ after-classes/                 # 磁盘模拟"补丁替换后"的 class 目录
├─ patchdir/                      # ★ 交给 native agent 的 patchDir
│  ├─ classes/starsword.selftest.Guard.class
│  ├─ manifest.tsv                # 无表头 4 列
│  └─ fingerprints.json
├─ scan.txt / patch.txt / verify.txt
├─ before.txt                     # GUARD allow=false limit=1 untouched=5
├─ after.txt                      # GUARD allow=true  limit=42 untouched=5
└─ expected.txt                   # 机器可读的期望说明（含上面的 manifest 行与前后行为）
```

`make-fixture.ps1` 会打印本次生成的 SHA-256；**class 字节与 SHA 随 JDK 版本变化**，以脚本/ manifest 输出为准，
不要硬编码本文件里的数值。

---

## 2. 夹具内容

| 文件 | 作用 |
| --- | --- |
| `src/starsword/selftest/Guard.java` | 被补丁的合成类：`allow()Z` 默认 false、`limit()I` 默认 1、`untouched(I)I` 非目标（必须保持不变） |
| `src/starsword/selftest/Runner.java` | 行为观察器 `main`：打印 `GUARD allow=<bool> limit=<int> untouched=<int>` |
| `targets.synthetic.tsv` | 中性 spec：`Guard.allow()Z -> true`、`Guard.limit()I -> 42`（无 `origClassSha256` 列 = 首次生成模式） |
| `make-fixture.ps1` | 生成/自检脚本 |

期望行为翻转（`build/expected.txt` 同款）：

```
BEFORE: GUARD allow=false limit=1 untouched=5
AFTER:  GUARD allow=true  limit=42 untouched=5
```

---

## 3. patchDir 契约（与 native agent 对齐，保持不变）

```
<patchdir>/
├─ classes/<dotted.internalName>.class   # 补丁后的完整 class 字节（文件名用点号形式）
├─ manifest.tsv                         # UTF-8，无表头，每行 4 列 TAB 分隔：
│                                       #   internalName <TAB> origClassSha256Hex <TAB> patchedClassSha256Hex <TAB> patchedMethodCount
└─ fingerprints.json                    # 人类可读明细（jar/spec 标识、类/方法指纹、补丁前后 SHA）
```

**匹配判据 = `internalName` + 原始类字节 SHA-256**。`manifest.tsv` 的 `origClassSha256Hex` 必须与实际收到的
原始 class 字节 SHA-256 一致才允许替换；`patchedClassSha256Hex` 必须与 `classes/<internalName>.class` 文件字节一致。
`make-fixture.ps1` 已对这两列做过自检（见 §1），`verify` 命令也会再核一遍。

---

## 4. native agent 侧怎么用（M2 通用行为翻转测试）

1. 运行 `make-fixture.ps1`，拿到 `native/selftest/build/patchdir/` 与 `native/selftest/build/inputs.jar`。
2. native agent 加载 `patchdir/manifest.tsv`（4 列、无表头；`#` 开头行应跳过）。
3. 注册 `ClassFileLoadHook`；对回调收到的**原始 class 字节**算 SHA-256：
   - 等于某行 `origClassSha256Hex` → 用 `patchdir/classes/<internalName>.class` 的字节替换
     `new_class_data`（`new_class_data_len` 用补丁文件长度），记录日志；
   - 不匹配 → **拒绝替换**并记录（不要按类名盲替换）。
4. 让一个 JVM 加载 `inputs.jar`（或等价的类加载场景），由 agent 在类加载时完成替换；
   `starsword.selftest.Runner` 的输出应从 `build/before.txt` 的内容翻转为 `build/after.txt` 的内容：
   `allow=false → true`、`limit=1 → 42`，`untouched` 不变。
5. 这一步验证的是**通用机制**（patchDir 格式、SHA 双匹配、字节替换、行为翻转），
   与任何具体模组/目标无关；真实目标的验证由运行者提供自己的 spec/jar 后用同一流程完成。

## 5. 本地"替换"模拟说明

`make-fixture.ps1` 生成 `build/after-classes/` 只是为了在**没有 native agent 时**也能本地看到行为翻转：
它把 `patchdir/classes/starsword.selftest.Guard.class` 拷贝成 `after-classes/starsword/selftest/Guard.class`
再跑 Runner。native agent 的真实做法是在内存 hook 里替换字节，不落盘、不改任何 jar。

## 6. 限制

- 夹具只覆盖 boolean/int 常量返回目标的通用路径；其它返回类型不在 M0-C 范围。
- 夹具的 class 指纹随 JDK 版本变化；每次重新生成都以当次 `manifest.tsv`/`expected.txt` 输出为准。
- 这里不涉及任何真实 jar 的文件修改（`inputs.jar` 是临时合成产物，可随时删除）。
