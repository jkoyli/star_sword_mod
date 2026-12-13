import cn.autoforged.star_sword_mod_1785589476.agent.TransformerAttribution;
import cn.autoforged.star_sword_mod_1785589476.agent.TransformerInventory;
import cn.autoforged.star_sword_mod_1785589476.agent.TrustAnchor;

import java.lang.instrument.ClassFileTransformer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;
import java.security.ProtectionDomain;
import java.security.cert.Certificate;
import java.util.List;

/**
 * S3′ 候选集/归属的离线测试：分类只看 CodeSource、空 CodeSource、trust 命中/变更、
 * SELF/PLATFORM、候选去重、快照摘要、不可 modify 标注。
 */
public final class TransformerInventoryTest {

    private static int checks;
    private static int failures;

    public static void main(String[] args) throws Exception {
        Path root = Files.createDirectories(Path.of("build", "tools-test", "tmp-inventory"))
                .toAbsolutePath().normalize();
        Path artifact = root.resolve("mods").resolve("trusted.jar");
        Files.createDirectories(artifact.getParent());
        Files.write(artifact, "trusted-bytes".getBytes(StandardCharsets.UTF_8));
        String sha = TrustAnchor.sha256(artifact);
        Path trustFile = root.resolve("trust.jsonl");
        Files.writeString(trustFile, "{\"path\":\"mods/trusted.jar\",\"sha256\":\"" + sha
                + "\",\"note\":\"test\",\"sig\":null}\n", StandardCharsets.UTF_8);
        TrustAnchor trust = TrustAnchor.load(trustFile, root);
        check("trust anchor valid", trust.valid());
        check("trust anchor size", trust.size() == 1);

        platformClassification();
        selfClassification();
        trustedClassification(artifact, trust);
        unknownClassification();
        emptyCodeSource();
        frameworkVsName();
        snapshotAndCandidate();
        realClassDescribe(trust);

        System.out.println("--- " + checks + " checks, " + failures + " failure(s) ---");
        if (failures > 0) {
            System.out.println("TRANSFORMER INVENTORY TEST FAILED");
            System.exit(1);
        }
        System.out.println("TRANSFORMER INVENTORY TEST OK");
    }

    private static void platformClassification() throws Exception {
        TransformerAttribution.Source modlauncher = TransformerAttribution.classifyDomain(
                domain("file:/C:/srv/libraries/net/minecraftforge/forge/modlauncher-10.0.9.jar"), null);
        check("modlauncher path = PLATFORM",
                modlauncher.kind() == TransformerAttribution.Kind.PLATFORM);
        check("modlauncher detail", modlauncher.detail().equals("framework"));

        TransformerAttribution.Source mixin = TransformerAttribution.classifyDomain(
                domain("file:/C:/srv/libraries/org/spongepowered/mixin-0.8.5.jar"), null);
        check("mixin path = PLATFORM",
                mixin.kind() == TransformerAttribution.Kind.PLATFORM);

        TransformerAttribution.Source forge = TransformerAttribution.classifyDomain(
                domain("file:/C:/srv/libraries/net/minecraftforge/forge-1.20.1-47.4.29.jar"), null);
        check("forge path = PLATFORM", forge.kind() == TransformerAttribution.Kind.PLATFORM);

        TransformerAttribution.Source jrt = TransformerAttribution.classifyDomain(
                domain("jrt:/java.base"), null);
        check("jrt = PLATFORM", jrt.kind() == TransformerAttribution.Kind.PLATFORM);
        check("jrt detail", jrt.detail().equals("jrt"));
    }

    private static void selfClassification() throws Exception {
        String self = TransformerAttribution.selfCodeSource();
        check("self CodeSource is available", self != null && !self.isBlank());
        TransformerAttribution.Source source = TransformerAttribution.classifyDomain(
                domain(self), null);
        check("own jar = SELF", source.kind() == TransformerAttribution.Kind.SELF);
        check("self detail", source.detail().equals("self-code-source"));
    }

    private static void trustedClassification(Path artifact, TrustAnchor trust) throws Exception {
        TransformerAttribution.Source trusted = TransformerAttribution.classifyDomain(
                domain(artifact.toUri().toString()), trust);
        check("trust.jsonl hit = TRUSTED",
                trusted.kind() == TransformerAttribution.Kind.TRUSTED);
        check("trusted detail", trusted.detail().equals("trust.jsonl"));

        // Same path, different SHA -> CHANGED -> not trusted (UNKNOWN).
        Files.write(artifact, "changed-bytes".getBytes(StandardCharsets.UTF_8));
        TransformerAttribution.Source changed = TransformerAttribution.classifyDomain(
                domain(artifact.toUri().toString()), trust);
        check("changed hash = UNKNOWN",
                changed.kind() == TransformerAttribution.Kind.UNKNOWN);
        check("changed detail", changed.detail().equals("trust-sha256-changed"));
        Files.write(artifact, "trusted-bytes".getBytes(StandardCharsets.UTF_8));
    }

    private static void unknownClassification() throws Exception {
        TransformerAttribution.Source unknown = TransformerAttribution.classifyDomain(
                domain("file:/C:/srv/mods/random-mod.jar"), null);
        check("unlisted jar = UNKNOWN", unknown.kind() == TransformerAttribution.Kind.UNKNOWN);
        check("unlisted detail", unknown.detail().equals("code-source-untrusted"));
        check("source kept", "file:/C:/srv/mods/random-mod.jar".equals(unknown.source()));

        TransformerAttribution.Source changedWithoutAnchor = TransformerAttribution.classifyDomain(
                domain("file:/C:/srv/mods/random-mod.jar"), null);
        check("no anchor -> UNKNOWN not TRUSTED",
                changedWithoutAnchor.kind() == TransformerAttribution.Kind.UNKNOWN);
    }

    private static void emptyCodeSource() throws Exception {
        ProtectionDomain nullSource = new ProtectionDomain(
                new CodeSource(null, (Certificate[]) null), null);
        TransformerAttribution.Source empty = TransformerAttribution.classifyDomain(
                nullSource, null);
        check("empty CodeSource = UNKNOWN", empty.kind() == TransformerAttribution.Kind.UNKNOWN);
        check("empty CodeSource detail", empty.detail().equals("code-source-null"));
        check("empty CodeSource source null", empty.source() == null);

        TransformerAttribution.Source noDomain = TransformerAttribution.classifyDomain(null, null);
        check("null domain = UNKNOWN", noDomain.kind() == TransformerAttribution.Kind.UNKNOWN);
        check("null domain detail", noDomain.detail().equals("code-source-null"));

        // Runtime defineClass with a null-location CodeSource: same rule, still UNKNOWN.
        Class<?> defined = new DynamicLoader().defineDynamic();
        TransformerInventory.Candidate candidate = TransformerInventory.describe(
                defined, null, null);
        check("dynamic class = UNKNOWN",
                candidate.kind() == TransformerInventory.Kind.UNKNOWN);
        check("dynamic class detail", candidate.detail().equals("code-source-null"));
        check("dynamic class not modifiable (no instrumentation)", !candidate.modifiable());
    }

    /** 分类只看 CodeSource：类名/包名带框架关键字也不影响归属。 */
    private static void frameworkVsName() throws Exception {
        TransformerAttribution.Source fakeForgeName = TransformerAttribution.classifyDomain(
                domain("file:/C:/srv/mods/evil.jar"), null);
        check("forge-like class name not needed for PLATFORM",
                fakeForgeName.kind() == TransformerAttribution.Kind.UNKNOWN);
        TransformerAttribution.Source frameworkPath = TransformerAttribution.classifyDomain(
                domain("file:/C:/srv/libraries/modlauncher.jar"), null);
        check("framework path = PLATFORM regardless of name",
                frameworkPath.kind() == TransformerAttribution.Kind.PLATFORM);
    }

    private static void snapshotAndCandidate() {
        TransformerInventory.Snapshot unavailable =
                TransformerInventory.inventory(null, null);
        check("null instrumentation -> unavailable", !unavailable.available());
        check("null instrumentation error", unavailable.error().equals("instrumentation-null"));
        check("unavailable describe", TransformerInventory.describe(unavailable)
                .startsWith("unavailable"));

        TransformerInventory.Candidate a = candidate("mods/a.jar", "a", TransformerInventory.Kind.UNKNOWN);
        TransformerInventory.Candidate b = candidate("mods/b.jar", "b", TransformerInventory.Kind.PLATFORM);
        TransformerInventory.Snapshot snapshot = new TransformerInventory.Snapshot(
                true, 2, 1, 0, 0, 1, 3L, List.of(a, b), "");
        check("snapshot describe", snapshot.describe()
                .equals("candidates=2 platform=1 self=0 trusted=0 unknown=1"));
        check("unknown filter", snapshot.unknownCandidates().size() == 1);
        check("unknown filter class", snapshot.unknownCandidates().get(0).className().equals("a"));
        check("kind filter helper", TransformerInventory.of(snapshot,
                TransformerInventory.Kind.PLATFORM).size() == 1);
        check("candidate key source+class", a.key().equals("mods/a.jar#a"));
        check("candidate key differs by class",
                !a.key().equals(new TransformerInventory.Candidate("b", "l", "mods/a.jar",
                        "-", true, "-", TransformerInventory.Kind.UNKNOWN, "", null, null).key()));
    }

    private static void realClassDescribe(TrustAnchor trust) {
        TransformerInventory.Candidate candidate = TransformerInventory.describe(
                FixtureTransformer.class, null, trust);
        check("real class candidate name", candidate.className()
                .equals(FixtureTransformer.class.getName()));
        // In this offline test the agent classes and the fixture share build/tools-test,
        // so the CodeSource is our own -> SELF (not UNKNOWN).
        check("real class shares self CodeSource", candidate.kind()
                == TransformerInventory.Kind.SELF);
        check("real class fingerprint computed", !"-".equals(candidate.fingerprint()));
        check("real class not modifiable without instrumentation", !candidate.modifiable());
        check("real class loader labelled", candidate.loader() != null
                && !candidate.loader().isBlank());
    }

    // ---------------------------------------------------------------- helpers

    private static ProtectionDomain domain(String location) throws Exception {
        return new ProtectionDomain(new CodeSource(new java.net.URL(location),
                (Certificate[]) null), null);
    }

    private static TransformerInventory.Candidate candidate(String source, String className,
                                                            TransformerInventory.Kind kind) {
        return new TransformerInventory.Candidate(className, "loader", source, "-", true, "-",
                kind, "", null, null);
    }

    public static class FixtureTransformer implements ClassFileTransformer {
        @Override
        public byte[] transform(ClassLoader loader, String className, Class<?> beingRedefined,
                                ProtectionDomain protectionDomain, byte[] classfileBuffer) {
            return null;
        }
    }

    private static final class DynamicLoader extends ClassLoader {
        Class<?> defineDynamic() throws Exception {
            byte[] bytes = readSelf();
            ProtectionDomain domain = new ProtectionDomain(
                    new CodeSource(null, (Certificate[]) null), null);
            // No explicit name: the JVM takes it from the class file, which is fine for
            // the "empty CodeSource" classification this test needs.
            return defineClass(null, bytes, 0, bytes.length, domain);
        }

        private byte[] readSelf() throws Exception {
            try (var in = FixtureTransformer.class.getResourceAsStream(
                    "TransformerInventoryTest$FixtureTransformer.class")) {
                return in.readAllBytes();
            }
        }
    }

    private static void check(String name, boolean okay) {
        checks++;
        if (!okay) {
            failures++;
            System.out.println("FAIL: " + name);
        }
    }
}
