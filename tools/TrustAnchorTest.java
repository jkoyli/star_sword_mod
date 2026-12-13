import cn.autoforged.star_sword_mod_1785589476.agent.TrustAnchor;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * ⓪ 信任锚点离线回归（纯 JDK，无 MC）。
 *
 * <pre>
 * javac -encoding UTF-8 -d build/tools-test \
 *   agent/src/main/java/.../agent/TrustAnchor.java tools/TrustAnchorTest.java
 * java -cp build/tools-test TrustAnchorTest
 * </pre>
 */
public final class TrustAnchorTest {

    private static int checks;
    private static int failures;

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("ss-trust-");
        Path mods = Files.createDirectories(root.resolve("mods"));
        Path good = mods.resolve("good.jar");
        Path changed = mods.resolve("changed.jar");
        Path missing = mods.resolve("missing.jar");
        Files.writeString(good, "good-jar-bytes", StandardCharsets.UTF_8);
        Files.writeString(changed, "changed-jar-bytes", StandardCharsets.UTF_8);
        String goodSha = TrustAnchor.sha256(good);
        String changedSha = TrustAnchor.sha256(changed);

        Path trustFile = root.resolve("trust.jsonl");
        String json = "# operator allowlist\n"
                + "// second comment style\n"
                + "{\"path\":\"mods/good.jar\",\"sha256\":\"" + goodSha + "\","
                + "\"note\":\"reviewed\",\"addedBy\":\"tester\",\"addedAt\":\"2026-12-12\","
                + "\"sig\":null}\n"
                + "\n"
                + "{\"path\":\"" + good.toAbsolutePath().toString().replace("\\", "\\\\")
                + "\",\"sha256\":\"" + goodSha.toUpperCase() + "\",\"sig\":\"future-slot\"}\n"
                + "{\"path\":\"mods/changed.jar\",\"sha256\":\""
                + "0".repeat(64) + "\"}\n"
                + "{\"path\":\"mods/missing.jar\",\"sha256\":\"" + goodSha + "\"}\n";
        Files.writeString(trustFile, json, StandardCharsets.UTF_8);

        TrustAnchor anchor = TrustAnchor.load(trustFile, root);
        expect("锚点文件可用", anchor.valid());
        expect("条目数 = 4", anchor.size() == 4);
        expect("相对路径 + 精确哈希 = TRUSTED",
                anchor.lookup(good).match() == TrustAnchor.Match.TRUSTED);
        expect("绝对路径条目也命中",
                anchor.lookup(good.toAbsolutePath()).match() == TrustAnchor.Match.TRUSTED);
        expect("TRUSTED 返回实际 SHA-256", goodSha.equals(anchor.lookup(good).actualSha256()));
        expect("sig 字段被保留（可插拔扩展位）",
                "future-slot".equals(anchor.entries().get(1).sig()));
        expect("sig=null 被保留为 null", anchor.entries().get(0).sig() == null);
        expect("路径未列出 = UNKNOWN",
                anchor.lookup(root.resolve("mods/other.jar")).match() == TrustAnchor.Match.UNKNOWN);
        expect("路径命中但哈希不同 = CHANGED",
                anchor.lookup(root.resolve("mods/changed.jar")).match() == TrustAnchor.Match.CHANGED);
        expect("CHANGED 不是 trusted", !anchor.isTrusted(root.resolve("mods/changed.jar")));
        expect("列出的文件不在磁盘 = UNKNOWN（不猜）",
                anchor.lookup(root.resolve("mods/missing.jar")).match() == TrustAnchor.Match.UNKNOWN);
        expect("lookupWithHash 不重复读盘且命中",
                anchor.lookupWithHash(good, goodSha).match() == TrustAnchor.Match.TRUSTED);
        expect("lookupWithHash 哈希不同 = CHANGED",
                anchor.lookupWithHash(good, "f".repeat(64)).match() == TrustAnchor.Match.CHANGED);
        expect("相对路径的 . / .. 被规范化后仍命中",
                anchor.lookup(root.resolve("mods/./../mods/good.jar")).match()
                        == TrustAnchor.Match.TRUSTED);
        expect("空文件是合法的空锚点（不自动信任）",
                emptyAnchor(root.resolve("empty.jsonl"), root).valid());
        expect("空文件 size=0", emptyAnchor(root.resolve("empty.jsonl"), root).size() == 0);
        expect("文件缺失 → 无效锚点",
                !TrustAnchor.load(root.resolve("nope.jsonl"), root).valid());
        expect("文件缺失 → 查询全 UNKNOWN",
                TrustAnchor.load(root.resolve("nope.jsonl"), root).lookup(good).match()
                        == TrustAnchor.Match.UNKNOWN);
        expect("任意坏行 → 整份锚点无效（不部分信任）",
                !malformed(root, goodSha).valid());
        expect("坏行锚点里连好路径也不可信",
                malformed(root, goodSha).lookup(good).match() == TrustAnchor.Match.UNKNOWN);
        expect("非 64 hex 的 sha256 → 无效",
                !TrustAnchor.load(write(root, "badsha.jsonl",
                        "{\"path\":\"mods/good.jar\",\"sha256\":\"abc\"}"), root).valid());
        expect("缺 path → 无效",
                !TrustAnchor.load(write(root, "nopath.jsonl",
                        "{\"sha256\":\"" + goodSha + "\"}"), root).valid());
        expect("JSON 尾随垃圾 → 无效",
                !TrustAnchor.load(write(root, "trail.jsonl",
                        "{\"path\":\"mods/good.jar\",\"sha256\":\"" + goodSha + "\"} extra"),
                        root).valid());
        expect("带转义的 note 能解析",
                "a\\b".equals(TrustAnchor.load(write(root, "esc.jsonl",
                        "{\"path\":\"mods/good.jar\",\"sha256\":\"" + goodSha
                                + "\",\"note\":\"a\\\\b\"}"), root).entries().get(0).note()));
        expect("模板文件存在且为空（无预置真实条目）",
                Files.isRegularFile(Path.of("config", "star_sword", "trust.jsonl"))
                        && TrustAnchor.load(Path.of("config", "star_sword", "trust.jsonl"),
                        Path.of("")).size() == 0);
        expect("describe() 不伪装可用", anchor.describe().contains("valid=true")
                && anchor.describe().contains("entries=4"));

        finish();
    }

    private static Path write(Path root, String name, String content) throws Exception {
        Path file = root.resolve(name);
        Files.writeString(file, content, StandardCharsets.UTF_8);
        return file;
    }

    private static TrustAnchor emptyAnchor(Path file, Path root) throws Exception {
        Files.writeString(file, "# empty template\n\n// no entries\n", StandardCharsets.UTF_8);
        return TrustAnchor.load(file, root);
    }

    private static TrustAnchor malformed(Path root, String goodSha) throws Exception {
        Path file = root.resolve("malformed.jsonl");
        Files.writeString(file, "{\"path\":\"mods/good.jar\",\"sha256\":\"" + goodSha + "\"}\n"
                + "{\"path\":\"broken\"\n", StandardCharsets.UTF_8);
        return TrustAnchor.load(file, root);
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
        System.out.println("TrustAnchorTest: " + checks + " checks, " + failures + " failure(s)");
        if (failures > 0) {
            System.exit(1);
        }
        System.out.println("TRUST ANCHOR TEST OK (" + checks + " checks)");
    }
}
