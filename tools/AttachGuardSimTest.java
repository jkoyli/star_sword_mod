import cn.autoforged.star_sword_mod_1785589476.agent.AttachGuard;
import cn.autoforged.star_sword_mod_1785589476.agent.TrustAnchor;
import cn.autoforged.star_sword_mod_1785589476.agent.TrustCandidate;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * ⑩ attachguard 的"options → 判定"纯函数穷举（纯 JDK，无 MC、无 native）。
 *
 * <pre>
 * javac -encoding UTF-8 -d build/tools-test ^
 *   agent/src/main/java/.../agent/AttachGuard.java tools/AttachGuardSimTest.java
 * java -cp build/tools-test AttachGuardSimTest
 * </pre>
 *
 * <p>断言分三组：
 * <ol>
 *   <li><b>解析</b>：{@code sskey=} 在各种形态下的提取（大小写、引号、空白、{@code ss_} 前缀、
 *       段分隔符、注入字符、超长 options、空 options）；</li>
 *   <li><b>比对</b>：命中/缺失/错/空/超长/大小写；</li>
 *   <li><b>判据表</b>：四档 × 有无 key 的完整真值表（Phase B 语义；Phase A 的 native 只走 audit）。</li>
 * </ol>
 */
public final class AttachGuardSimTest {

    private static int checks;
    private static int failures;

    public static void main(String[] args) throws Exception {
        String key = "0123456789abcdef0123456789abcdef";

        // ---------------- 1) 档位解析 ----------------
        expect("默认档位是 audit（不是 block）", AttachGuard.parseMode(null) == AttachGuard.Mode.AUDIT);
        expect("空白串也是 audit", AttachGuard.parseMode("   ") == AttachGuard.Mode.AUDIT);
        expect("off 解析", AttachGuard.parseMode("off") == AttachGuard.Mode.OFF);
        expect("scan 不是 attachguard 的合法档（回落 audit）",
                AttachGuard.parseMode("scan") == AttachGuard.Mode.AUDIT);
        expect("log 解析", AttachGuard.parseMode("LOG") == AttachGuard.Mode.LOG);
        expect("block 解析", AttachGuard.parseMode("block") == AttachGuard.Mode.BLOCK);
        expect("未知档位回落 audit（不猜成 block）",
                AttachGuard.parseMode("enforce-all") == AttachGuard.Mode.AUDIT);
        expect("Phase B：log 不再降级（effective=log）",
                AttachGuard.effectiveMode(AttachGuard.Mode.LOG) == AttachGuard.Mode.LOG);
        expect("Phase B：block 不再降级（effective=block）",
                AttachGuard.effectiveMode(AttachGuard.Mode.BLOCK) == AttachGuard.Mode.BLOCK);
        expect("Phase B：off 保持 off", AttachGuard.effectiveMode(AttachGuard.Mode.OFF)
                == AttachGuard.Mode.OFF);

        // ---------------- 2) sskey 提取 ----------------
        expect("空 options → 没有 key", AttachGuard.extractSskey("") == null);
        expect("null options → 没有 key", AttachGuard.extractSskey(null) == null);
        expect("普通 sskey 提取", key.equals(AttachGuard.extractSskey("sskey=" + key)));
        expect("逗号分隔段里提取", key.equals(AttachGuard.extractSskey("mode=reclaim,sskey=" + key + ",x=1")));
        expect("分号分隔段里提取", key.equals(AttachGuard.extractSskey("a=1;sskey=" + key)));
        expect("key 名大小写不敏感", key.equals(AttachGuard.extractSskey("SSKEY=" + key)));
        expect("ss_ 前缀也认", key.equals(AttachGuard.extractSskey("ss_sskey=" + key)));
        expect("值两侧空白去掉", key.equals(AttachGuard.extractSskey("sskey=  " + key + "  ")));
        expect("成对双引号去掉", key.equals(AttachGuard.extractSskey("sskey=\"" + key + "\"")));
        expect("值里的逗号是段分隔符：key=a,b 不等于 a,b",
                !AttachGuard.keyMatches("sskey=a,b", "a,b"));
        expect("值里的逗号是段分隔符：key=a,b 等于 a", AttachGuard.keyMatches("sskey=a,b", "a"));
        expect("值里带 = 也原样保留", "a=b".equals(AttachGuard.extractSskey("sskey=a=b")));
        expect("换行注入不会变成命中",
                !AttachGuard.keyMatches("sskey=evil\nmode=reclaim", key));
        expect("空值 sskey= 提取为空串", "".equals(AttachGuard.extractSskey("sskey=")));
        expect("没有 sskey 段 → null", AttachGuard.extractSskey("mode=reclaim,log=x") == null);
        expect("超长 options（8KB）仍能命中",
                AttachGuard.keyMatches("pad=" + "x".repeat(8000) + ",sskey=" + key, key));
        // JPLIS 的 Java agent attach 会把 options 包成 "<jar 路径>=<options>"（实测）：
        expect("剥掉 JPLIS 的 <jar 路径>= 前缀后能命中",
                AttachGuard.keyMatches("C:/x/ss-tiny-agent.jar=sskey=" + key, key));
        expect("Windows 反斜杠路径 + 盘符也能剥",
                AttachGuard.keyMatches("C:\\x\\y.jar=sskey=" + key, key));
        expect("不是路径的键值不剥（a.jar=x 里没有分隔符）",
                AttachGuard.unwrapAgentPath("a.jar=sskey=" + key).startsWith("a.jar="));
        expect("普通 options 原样返回",
                "mode=reclaim,sskey=x".equals(AttachGuard.unwrapAgentPath("mode=reclaim,sskey=x")));
        expect("jar 前缀 + 无 key 不是命中",
                !AttachGuard.keyMatches("C:/x/y.jar=mode=reclaim", key));

        // ---------------- 3) 比对 ----------------
        expect("命中", AttachGuard.keyMatches("sskey=" + key, key));
        expect("缺失（空 options）不是命中——echoes 的 bug 不能学",
                !AttachGuard.keyMatches("", key));
        expect("缺失（其它 options）不是命中", !AttachGuard.keyMatches("mode=reclaim", key));
        expect("空值不是命中", !AttachGuard.keyMatches("sskey=", key));
        expect("错 key 不是命中", !AttachGuard.keyMatches("sskey=deadbeef", key));
        expect("expectedKey 为空 = 永远不命中（没有凭据就没有自己人）",
                !AttachGuard.keyMatches("sskey=" + key, ""));
        expect("expectedKey 为 null = 永远不命中", !AttachGuard.keyMatches("sskey=" + key, null));
        expect("key 值大小写敏感", !AttachGuard.keyMatches("sskey=" + key.toUpperCase(), key));
        expect("超长 presented（>95）不命中",
                !AttachGuard.keyMatches("sskey=" + "a".repeat(200), "a".repeat(96)));
        expect("前缀相同但长度不同不命中", !AttachGuard.keyMatches("sskey=" + key + "0", key));

        // ---------------- 4) 判据表（Phase B 语义） ----------------
        expect("off：任意都放行（不装 hook）",
                AttachGuard.specDecide(AttachGuard.Mode.OFF, "", key)
                        == AttachGuard.Verdict.PASS_UNTRUSTED);
        expect("audit：无 key 放行", AttachGuard.specDecide(AttachGuard.Mode.AUDIT, "", key)
                == AttachGuard.Verdict.PASS_UNTRUSTED);
        expect("audit：有 key 记为 trusted 且放行",
                AttachGuard.specDecide(AttachGuard.Mode.AUDIT, "sskey=" + key, key)
                        == AttachGuard.Verdict.PASS_TRUSTED);
        expect("log：无 key 放行（只记录）", AttachGuard.specDecide(AttachGuard.Mode.LOG, "", key)
                == AttachGuard.Verdict.PASS_UNTRUSTED);
        expect("block：有 key 放行", AttachGuard.specDecide(AttachGuard.Mode.BLOCK, "sskey=" + key, key)
                == AttachGuard.Verdict.PASS_TRUSTED);
        expect("block：无 key 拒绝", AttachGuard.specDecide(AttachGuard.Mode.BLOCK, "", key)
                == AttachGuard.Verdict.DENY_UNTRUSTED);
        expect("block：空 options 也拒绝（不重犯 echoes 的 bug）",
                AttachGuard.specDecide(AttachGuard.Mode.BLOCK, null, key)
                        == AttachGuard.Verdict.DENY_UNTRUSTED);
        expect("block：错 key 拒绝",
                AttachGuard.specDecide(AttachGuard.Mode.BLOCK, "sskey=wrong", key)
                        == AttachGuard.Verdict.DENY_UNTRUSTED);

        // ---------------- 5) appendSskey ----------------
        expect("append 到空 options", ("sskey=" + key).equals(AttachGuard.appendSskey("", key)));
        expect("append 到已有 options 末尾",
                ("mode=reclaim,sskey=" + key).equals(AttachGuard.appendSskey("mode=reclaim", key)));
        expect("重复 append 不产生两个 sskey",
                ("mode=reclaim,sskey=" + key).equals(
                        AttachGuard.appendSskey("mode=reclaim,sskey=old", key)));
        expect("key 为空时原样返回", "mode=reclaim".equals(AttachGuard.appendSskey("mode=reclaim", "")));

        // ---------------- 6) key 文件 ----------------
        Path dir = Files.createTempDirectory("ss-attachguard-sim-");
        Path file = AttachGuard.writeKeyFile(dir, key);
        expect("key 文件写出成功", file != null && Files.isRegularFile(file));
        expect("key 文件读回一致", key.equals(AttachGuard.readKeyFile(file)));
        expect("不存在的 key 文件读回 null",
                AttachGuard.readKeyFile(dir.resolve("nope.txt")) == null);
        String generated = AttachGuard.newKey();
        expect("newKey 是 32 hex", generated.matches("[0-9a-f]{32}"));
        expect("两次 newKey 不同", !generated.equals(AttachGuard.newKey()));
        expect("key 文件里的 key 可以放行 block",
                AttachGuard.specDecide(AttachGuard.Mode.BLOCK,
                        "sskey=" + AttachGuard.readKeyFile(file), key)
                        == AttachGuard.Verdict.PASS_TRUSTED);

        // ---------------- 7) 与 trust.jsonl 统一（OR 关系） ----------------
        Path agentJar = dir.resolve("agent.jar");
        Files.writeString(agentJar, "agent-jar", StandardCharsets.UTF_8);
        String agentSha = TrustAnchor.sha256(agentJar);
        Path trustFile = dir.resolve("trust.jsonl");
        Files.writeString(trustFile,
                "{\"path\":\"" + agentJar.toString().replace("\\", "\\\\")
                        + "\",\"sha256\":\"" + agentSha + "\",\"sig\":null}\n",
                StandardCharsets.UTF_8);
        TrustAnchor trust = TrustAnchor.load(trustFile, dir);
        String options = agentJar + "=mode=test";
        expect("从 JPLIS 前缀取 agent jar 绝对路径",
                agentJar.toString().equals(AttachGuard.agentPathFromOptions(options)));
        expect("路径 + SHA-256 命中 trust", AttachGuard.trustMatches(options, trust));
        expect("audit：trust 命中 = trusted",
                AttachGuard.decideWithTrust(AttachGuard.Mode.AUDIT, options, "", trust)
                        == AttachGuard.Verdict.PASS_TRUSTED);
        expect("block：trust 命中 = 放行（与 sskey 是或关系）",
                AttachGuard.decideWithTrust(AttachGuard.Mode.BLOCK, options, key, trust)
                        == AttachGuard.Verdict.PASS_TRUSTED);
        Files.writeString(agentJar, "tampered", StandardCharsets.UTF_8);
        expect("路径命中但 SHA-256 变了 = 不信任",
                !AttachGuard.trustMatches(options, trust));
        expect("block：trust 哈希变了 = 拒绝",
                AttachGuard.decideWithTrust(AttachGuard.Mode.BLOCK, options, key, trust)
                        == AttachGuard.Verdict.DENY_UNTRUSTED);
        expect("坏锚点 = 全 unknown，不部分信任",
                !AttachGuard.trustMatches(options,
                        TrustAnchor.load(dir.resolve("missing.jsonl"), dir)));

        // ---------------- 8) trust.jsonl → 紧凑 TSV（native 只读） ----------------
        Path cache = AttachGuard.writeTrustCache(trust, dir);
        expect("trust TSV 写出成功", cache != null && Files.isRegularFile(cache));
        expect("TSV 固定落点 = config/star_sword/.trust-cache.tsv",
                cache != null && cache.endsWith(Path.of("config", "star_sword", ".trust-cache.tsv")));
        List<AttachGuard.TrustCacheEntry> entries = AttachGuard.readTrustCache(cache);
        expect("TSV 读回 1 条", entries.size() == 1);
        expect("TSV 行的 sha256 与锚点一致",
                entries.size() == 1 && entries.get(0).sha256().equals(agentSha));
        expect("TSV 路径是规范化绝对路径（/ 分隔、小写盘符）",
                entries.size() == 1 && entries.get(0).path().matches("[a-z]:/.*"));
        expect("TSV 命中：<jar 路径>= 形态", AttachGuard.trustCacheMatches(options, cache));
        expect("TSV 命中：空 options 变体 <jar 路径>=",
                AttachGuard.trustCacheMatches(agentJar + "=", cache));
        expect("TSV 不命中：另一个路径不因前缀/包含命中",
                !AttachGuard.trustCacheMatches(agentJar + ".bak=", cache));
        expect("block + TSV 路径命中 = 放行",
                AttachGuard.decideWithTrustCache(AttachGuard.Mode.BLOCK, options, "", cache)
                        == AttachGuard.Verdict.PASS_TRUSTED);
        expect("block + 外来路径 = 拒绝",
                AttachGuard.decideWithTrustCache(AttachGuard.Mode.BLOCK,
                        "C:/not-ours/evil.jar=", "", cache)
                        == AttachGuard.Verdict.DENY_UNTRUSTED);
        expect("裸 jar 路径（无 =）也能取出 artifact path",
                agentJar.toString().equals(AttachGuard.loadedArtifactPath(agentJar.toString())));
        expect("空 options 不取出 artifact path",
                AttachGuard.loadedArtifactPath("") == null);
        expect("普通 key=value 不被当成 jar 路径",
                AttachGuard.loadedArtifactPath("mode=reclaim,sskey=x") == null);

        // 路径命中但 SHA 变了：native 只按路径放行（防误伤，不是防伪造）；Java 异步告警。
        List<AttachGuard.TrustShaMismatch> mismatches = AttachGuard.verifyTrustCacheSha(cache);
        expect("Java 异步 SHA 复核发现 1 条 changed",
                mismatches.size() == 1);
        expect("changed 带 expected/actual（actual 是真实哈希）",
                mismatches.size() == 1
                        && mismatches.get(0).expected().equals(agentSha)
                        && !mismatches.get(0).actual().equals(agentSha));
        expect("SHA 变了但不回滚放行决定（native 仍按路径命中）",
                AttachGuard.decideWithTrustCache(AttachGuard.Mode.BLOCK, options, "", cache)
                        == AttachGuard.Verdict.PASS_TRUSTED);

        Path emptyCache = dir.resolve("config/star_sword/none.tsv");
        expect("TSV 缺失 = 0 条", AttachGuard.readTrustCache(emptyCache).isEmpty());
        expect("TSV 缺失时路径不命中",
                !AttachGuard.trustCacheMatches(options, emptyCache));
        Path badCache = dir.resolve("bad-cache.tsv");
        Files.writeString(badCache, "not-a-tsv-line\n", StandardCharsets.UTF_8);
        expect("TSV 坏行 = 整个缓存不可用（不部分信任）",
                AttachGuard.readTrustCache(badCache).isEmpty());

        // 锚点无效时删除旧缓存（避免拿上一次的旧文件继续信任）
        Path staleCache = AttachGuard.writeTrustCache(trust, dir);
        expect("旧缓存已存在", staleCache != null && Files.isRegularFile(staleCache));
        expect("无效锚点写缓存返回 null",
                AttachGuard.writeTrustCache(TrustAnchor.load(dir.resolve("missing.jsonl"), dir), dir)
                        == null);
        expect("无效锚点会删除旧缓存", !Files.isRegularFile(staleCache));

        // ---------------- 8b) 自身 agent 的 E2 内存信任（不写 trust.jsonl） ----------------
        Path selfRoot = Files.createTempDirectory("ss-attachguard-self-");
        Path selfJar = selfRoot.resolve("star_sword_agent-self.jar");
        Files.writeString(selfJar, "self-agent-jar-bytes", StandardCharsets.UTF_8);
        TrustAnchor selfAnchor = TrustAnchor
                .load(selfRoot.resolve("trust.jsonl"), selfRoot)
                .withSelfArtifact(selfJar);
        expect("自身条目不要求运营者 trust.jsonl 存在",
                Files.notExists(selfRoot.resolve("trust.jsonl")));
        expect("自身锚点 fileValid=false 但 valid=true",
                !selfAnchor.fileValid() && selfAnchor.valid());
        expect("自身锚点 selfCount=1", selfAnchor.selfCount() == 1);
        expect("自身条目命中路径 + 实际 SHA",
                AttachGuard.trustMatches(selfJar + "=mode=test", selfAnchor));
        expect("block + 自身 jar、无 sskey = 放行（不把自身判 untrusted）",
                AttachGuard.decideWithTrust(AttachGuard.Mode.BLOCK,
                        selfJar + "=mode=test", "", selfAnchor)
                        == AttachGuard.Verdict.PASS_TRUSTED);
        Path selfCache = AttachGuard.writeTrustCache(selfAnchor, selfRoot);
        expect("自身条目可写入 native trust cache", selfCache != null
                && Files.isRegularFile(selfCache));
        expect("cache 含自身路径（native 仅按路径匹配）",
                AttachGuard.trustCacheMatches(selfJar + "=mode=test", selfCache));
        AttachGuard.SelfCheckResult selfCheck = AttachGuard.selfCheck(
                AttachGuard.Mode.BLOCK, "", selfCache);
        expect("自检：block + 无 sskey + 仅自身 trust = ok", selfCheck.ok());
        expect("自检：identity=trust（自身条目也是身份）",
                selfCheck.reason().contains("identity=trust"));
        expect("自检：外来路径仍被拒绝",
                AttachGuard.decideWithTrustCache(AttachGuard.Mode.BLOCK,
                        "C:/not-ours/evil.jar=", "", selfCache)
                        == AttachGuard.Verdict.DENY_UNTRUSTED);
        expect("合成自身条目没有伪造运营者 trust.jsonl",
                Files.notExists(selfRoot.resolve("trust.jsonl")));

        // ---------------- 9) 武装前豁免自检（同一份向量表） ----------------
        cache = AttachGuard.writeTrustCache(trust, dir);
        expect("自检前重建 TSV", cache != null && Files.isRegularFile(cache));
        AttachGuard.SelfCheckResult okWithKey = AttachGuard.selfCheck(
                AttachGuard.Mode.BLOCK, key, cache);
        expect("自检：block + key + trust = ok", okWithKey.ok());
        expect("自检：至少跑到 helper-sskey / trust-path 向量", okWithKey.vectors() >= 5);
        expect("自检：identity=sskey+trust", okWithKey.reason().contains("sskey")
                && okWithKey.reason().contains("trust"));

        AttachGuard.SelfCheckResult okKeyOnly = AttachGuard.selfCheck(
                AttachGuard.Mode.BLOCK, key, emptyCache);
        expect("自检：block + key、无 trust = ok（只剩 sskey 也可武装）", okKeyOnly.ok());
        expect("自检：identity=sskey", "identity=sskey".equals(okKeyOnly.reason()));

        AttachGuard.SelfCheckResult noIdentity = AttachGuard.selfCheck(
                AttachGuard.Mode.BLOCK, "", emptyCache);
        expect("自检：block + 无 key + 无 trust = 失败（否则锁死 reclaim）",
                !noIdentity.ok());
        expect("自检失败原因 = no-trusted-identity",
                "no-trusted-identity".equals(noIdentity.reason()));

        AttachGuard.SelfCheckResult auditNoIdentity = AttachGuard.selfCheck(
                AttachGuard.Mode.AUDIT, "", emptyCache);
        expect("自检：audit + 无身份 = ok（保留默认档可观测能力）", auditNoIdentity.ok());
        expect("自检：audit identity=none", "identity=none".equals(auditNoIdentity.reason()));

        // ---------------- 10) 接进 native options（唯一接线点） ----------------
        String withTrust = AttachGuard.nativeOptionsWithTrust(
                "log=C:/x.log,attachguard=audit", AttachGuard.Mode.BLOCK, cache,
                Path.of("C:/tmp/sskey.txt"), Path.of("C:/tmp/attachguard.status"));
        expect("native options 保留 log=", withTrust.contains("log=C:/x.log"));
        expect("native options 追加 attachguard.trust=",
                withTrust.contains("attachguard.trust=" + cache.toAbsolutePath()));
        expect("native options 追加 sskeyfile=",
                withTrust.contains("sskeyfile=" + Path.of("C:/tmp/sskey.txt")
                        .toAbsolutePath().toString()));
        expect("native options 追加 attachguardstatus=",
                withTrust.contains("attachguardstatus=" + Path.of("C:/tmp/attachguard.status")
                        .toAbsolutePath().toString()));
        expect("native options 覆盖档位为 block",
                withTrust.contains("attachguard=block"));
        expect("native options 不保留旧的 attachguard=audit",
                !withTrust.contains("attachguard=audit"));
        expect("withNativeOption 遇到旧 key 只保留一个",
                countOccurrences(AttachGuard.withNativeOption(
                        "attachguard=audit,x=1", "attachguard", "block"), "attachguard=") == 1);

        // ---------------- 11) 覆盖边界声明 ----------------
        expect("覆盖边界包含 java-agent only", AttachGuard.COVERAGE.contains("java-agent only"));
        expect("覆盖边界明确 loadAgentPath 未覆盖",
                AttachGuard.COVERAGE.contains("loadAgentPath"));
        expect("覆盖边界明确 -agentpath 未覆盖",
                AttachGuard.COVERAGE.contains("-agentpath"));

        // ---------------- 12) ⑩-C：拒绝即产出候选行（可直接粘贴） ----------------
        Path tempRoot = Files.createTempDirectory("ss-agtest");
        Path jar = tempRoot.resolve("mods").resolve("test-agent.jar");
        Files.createDirectories(jar.getParent());
        Files.writeString(jar, "candidate-jar-content", StandardCharsets.UTF_8);
        String jarSha = TrustAnchor.sha256(jar);
        String normalized = TrustCandidate.normalizeAbsolute(jar.toString());
        expect("候选路径被规范化为绝对路径 + / 分隔",
                normalized != null && normalized.endsWith("/mods/test-agent.jar")
                        && !normalized.contains("\\"));
        expect("相对路径不生成候选",
                TrustCandidate.normalizeAbsolute("mods/test-agent.jar") == null);
        String candidate = TrustCandidate.candidateJson(1765543200000L, jar.toString(), jarSha);
        expect("候选行字段与 trust.jsonl 同名（path/sha256/note/addedBy）",
                candidate.contains("\"path\":") && candidate.contains("\"sha256\":")
                        && candidate.contains("\"note\":") && candidate.contains("\"addedBy\":"));
        expect("候选行是单行 JSON（无换行）", !candidate.contains("\n") && !candidate.contains("\r"));
        expect("候选行 note=rejected by attachguard",
                candidate.contains("\"note\":\"rejected by attachguard\""));
        expect("候选行 addedBy=attachguard", candidate.contains("\"addedBy\":\"attachguard\""));
        expect("候选行 sha256 为小写 64 hex", candidate.contains(jarSha));

        // 把候选文件原样当作 trust.jsonl 加载：必须 TRUSTED（"可直接粘贴"的硬证明）。
        Path candidates = TrustCandidate.rejectedFile(tempRoot);
        expect("候选文件固定落点 logs/attach-rejected.jsonl",
                candidates.toString().replace('\\', '/').endsWith("/logs/attach-rejected.jsonl"));
        expect("appendCandidate 成功",
                TrustCandidate.appendCandidate(candidates, 1765543200000L, jar.toString(), jarSha));
        expect("appendCandidate 只追加一行",
                Files.readAllLines(candidates).size() == 1);
        TrustAnchor pasted = TrustAnchor.load(candidates, tempRoot);
        expect("候选文件可被 TrustAnchor 原样解析", pasted.valid());
        expect("粘贴后该 jar 变为 TRUSTED", pasted.isTrusted(jar));

        // native 日志尾解析：只认 blocked 行，路径从 path="..." 取。
        String blocked = "ts=... level=WARN event=attachguard.blocked options="
                + "c:_x.jar=mode=reclaim path=\"" + normalized
                + "\" source=unknown rc=-1 truncated=0 candidate=logs/attach-rejected.jsonl";
        expect("从 attachguard.blocked 行取到规范化路径",
                normalized.equals(TrustCandidate.extractBlockedPath(blocked)));
        expect("非 blocked 行不产出候选", TrustCandidate.extractBlockedPath(
                "event=attachguard.audit call=1 trusted=0") == null);
        expect("无 path= 字段的 blocked 行不瞎猜",
                TrustCandidate.extractBlockedPath("event=attachguard.blocked options=x rc=-1") == null);
        expect("带引号 path= 能解析", "c:/x/y.jar".equals(
                TrustCandidate.extractBlockedPath(
                        "event=attachguard.blocked path=\"C:/x/y.jar\" rc=-1")));
        expect("不带引号 path= 也能解析（老格式）", "c:/x/y.jar".equals(
                TrustCandidate.extractBlockedPath(
                        "event=attachguard.blocked path=C:/x/y.jar rc=-1")));

        // ---------------- 13) ⑩-C：就绪文件（Java 写入面） ----------------
        Path ready = AttachGuard.writeReadyFile(tempRoot, key, AttachGuard.Mode.BLOCK);
        expect("就绪文件写到 config/star_sword/.attachguard-ready",
                ready != null && ready.toString().replace('\\', '/')
                        .endsWith("/config/star_sword/.attachguard-ready"));
        String readyText = ready == null ? "" : Files.readString(ready, StandardCharsets.UTF_8);
        expect("就绪文件含 ts=", readyText.matches("(?s).*ts=\\d+.*"));
        expect("就绪文件含 key=", readyText.contains("key=" + key));
        expect("就绪文件 mode=block", readyText.contains("mode=block"));
        expect("off/panic 删除就绪文件", AttachGuard.deleteReadyFile(tempRoot));
        expect("删除后文件不存在", !Files.exists(AttachGuard.readyFilePath(tempRoot)));
        AttachGuard.writeReadyFile(tempRoot, key, AttachGuard.Mode.AUDIT);
        String auditReady = Files.readString(AttachGuard.readyFilePath(tempRoot),
                StandardCharsets.UTF_8);
        expect("自检失败/panic 的就绪文件写 mode=audit",
                auditReady.contains("mode=audit") && !auditReady.contains("mode=block"));

        // 状态行三态：block armed / degraded / unavailable。
        String oldStatus = System.getProperty(AttachGuard.PROP_STATUS_FILE);
        String oldMode = System.getProperty(AttachGuard.PROP_MODE);
        try {
            Path status = tempRoot.resolve("attachguard.status");
            System.setProperty(AttachGuard.PROP_STATUS_FILE, status.toString());
            System.setProperty(AttachGuard.PROP_MODE, "block");
            Files.writeString(status, "mode=block request=block armed=1 reason=ok "
                    + "target=instrument.dll!Agent_OnAttach patch=atomic8 module=getmodule "
                    + "trust=2 trustfile=x panic=0 selfcheck=ok ready=applied\n");
            String armedStatus = AttachGuard.describeStatus();
            expect("状态行：block armed 可见", armedStatus.contains("block armed"));
            expect("状态行：仍声明覆盖边界",
                    armedStatus.contains("java-agent only")
                            && armedStatus.contains("-agentpath NOT covered"));
            Files.writeString(status, "mode=audit request=block armed=1 "
                    + "reason=degraded(ready-timeout) target=instrument.dll!Agent_OnAttach "
                    + "patch=atomic8 module=getmodule trust=0 trustfile=<none> panic=0 "
                    + "selfcheck=ok ready=pending\n");
            String degradedStatus = AttachGuard.describeStatus();
            expect("状态行：audit degraded(ready-timeout) 可见",
                    degradedStatus.contains("block requested -> audit degraded(ready-timeout)"));
            Files.writeString(status, "mode=audit request=block armed=0 "
                    + "reason=selfcheck-fail:no-trusted-identity target=<none> patch=atomic8 "
                    + "module=none trust=0 trustfile=<none> panic=0 selfcheck=not-armed "
                    + "ready=applied\n");
            expect("状态行：自检失败显示 unavailable",
                    AttachGuard.describeStatus().contains("unavailable(selfcheck-fail:"));
        } finally {
            if (oldStatus == null) { System.clearProperty(AttachGuard.PROP_STATUS_FILE); }
            else { System.setProperty(AttachGuard.PROP_STATUS_FILE, oldStatus); }
            if (oldMode == null) { System.clearProperty(AttachGuard.PROP_MODE); }
            else { System.setProperty(AttachGuard.PROP_MODE, oldMode); }
        }

        // 就绪文件路径接进 native options。
        String withReady = AttachGuard.nativeOptionsWithTrust(
                "attachguard=block", AttachGuard.Mode.BLOCK, cache,
                Path.of("C:/tmp/sskey.txt"), Path.of("C:/tmp/attachguard.status"),
                AttachGuard.readyFilePath(tempRoot));
        expect("native options 追加 attachguardready=",
                withReady.contains("attachguardready=" + AttachGuard.readyFilePath(tempRoot)
                        .toAbsolutePath()));
        expect("native options 仍只保留一个 attachguard=",
                countOccurrences(withReady, "attachguard=") == 1);

        finish();
    }

    private static int countOccurrences(String text, String needle) {
        int count = 0;
        int from = 0;
        while ((from = text.indexOf(needle, from)) >= 0) {
            count++;
            from += needle.length();
        }
        return count;
    }

    private static void expect(String label, boolean condition) {
        checks++;
        if (condition) {
            System.out.println("  [PASS] " + label);
        } else {
            failures++;
            System.out.println("  [FAIL] " + label);
        }
    }

    private static void finish() {
        System.out.println("AttachGuardSimTest: " + checks + " checks, " + failures + " failure(s)");
        if (failures > 0) {
            System.exit(1);
        }
        System.out.println("ATTACHGUARD SIM TEST OK (" + checks + " checks)");
    }
}
