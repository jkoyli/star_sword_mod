import cn.autoforged.star_sword_mod_1785589476.admission.AdmissionWhitelist;
import cn.autoforged.star_sword_mod_1785589476.guard.GuardSupport;
import cn.autoforged.star_sword_mod_1785589476.guard.InjectGuard;
import cn.autoforged.star_sword_mod_1785589476.guard.JvmtiLock;
import cn.autoforged.star_sword_mod_1785589476.policy.PolicyCatalog;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * P4 Native Hook v1 / N4 离线断言：
 * pluginguard.tier=1/3 与 W3 trust 增删不得改变 F1/F5 的判定、计数与状态；
 * F1/F5 的豁免只看 E1–E7 与自身策略档位。
 */
public final class WhitelistDecouplingTest {

    private static int checks;
    private static int failures;

    private WhitelistDecouplingTest() {
    }

    public static void main(String[] args) throws Exception {
        Path temp = Files.createTempDirectory("ss-decouple-");
        Path modsJar = temp.resolve("mods").resolve("evil.jar");
        Files.createDirectories(modsJar.getParent());
        Files.writeString(modsJar, "evil", StandardCharsets.UTF_8);
        boolean[] trusted = {false};
        AdmissionWhitelist.Probe probe = new AdmissionWhitelist.Probe() {
            @Override
            public boolean isSelfJar(Path jar) {
                return false;
            }

            @Override
            public boolean isTrusted(Path jar) {
                return trusted[0];
            }

            @Override
            public boolean isPlatformLoader(String loaderName) {
                return false;
            }

            @Override
            public boolean inMods(Path jar) {
                return true;
            }
        };

        // W3 trust 增删：准入判定确实随之变化（证明测试真的切了白名单）。
        AdmissionWhitelist.Decision noTrust = AdmissionWhitelist.classify(modsJar, "forge", probe);
        trusted[0] = true;
        AdmissionWhitelist.Decision withTrust = AdmissionWhitelist.classify(modsJar, "forge", probe);
        check("W3 no-trust -> denied", noTrust.denied());
        check("W3 trust -> allowed/W3", !withTrust.denied()
                && AdmissionWhitelist.Reason.W3_TRUST.code().equals(withTrust.reason()));

        String statusOff = snapshot();
        DecisionCase off = evaluate();
        trusted[0] = false;
        String statusOff2 = snapshot();
        DecisionCase off2 = evaluate();
        check("W3 remove: F1 decision unchanged", off.equal(off2));
        check("W3 remove: F1/F5 status unchanged", statusOff.equals(statusOff2));

        trusted[0] = true;
        String statusOn = snapshot();
        DecisionCase on = evaluate();
        check("W3 add: F1 decision unchanged (still deny foreign in error)", off.denied()
                && on.denied());
        check("W3 add: F5 decision unchanged (still deny foreign in deny)", off.injectDenied()
                && on.injectDenied());
        check("W3 add: F1/F5 status/counters unchanged", off.detail().equals(on.detail()));

        // 默认值保持不变（第三档不参与 F1/F5）。
        check("default jvmtilock.mode=report",
                "report".equals(PolicyCatalog.get("jvmtilock.mode").defaultValue()));
        check("default injectguard=report",
                "report".equals(PolicyCatalog.get("injectguard").defaultValue()));
        check("default pluginguard.tier=1",
                "1".equals(PolicyCatalog.get("pluginguard.tier").defaultValue()));

        // 源码级：F1/F5 判定不引用第三档白名单字段。
        String lockSrc = Files.readString(Path.of(
                "src/main/java/cn/autoforged/star_sword_mod_1785589476/guard/JvmtiLock.java"),
                StandardCharsets.UTF_8);
        String injectSrc = Files.readString(Path.of(
                "src/main/java/cn/autoforged/star_sword_mod_1785589476/guard/InjectGuard.java"),
                StandardCharsets.UTF_8);
        String combined = lockSrc + "\n" + injectSrc;
        check("F1/F5 sources do not reference AdmissionWhitelist/pluginguard.tier/W1-W3",
                !combined.matches("(?s).*(AdmissionWhitelist|pluginguard\\.tier|\\bW1\\b|\\bW2\\b|\\bW3\\b).*"));

        System.out.println(failures == 0
                ? "WHITELIST DECOUPLING TEST OK (" + checks + " checks)"
                : "WHITELIST DECOUPLING TEST FAILED (" + failures + " failures, " + checks + " checks)");
        if (failures > 0) {
            System.exit(1);
        }
    }

    private static DecisionCase evaluate() {
        InjectGuard.resetForTest();
        JvmtiLock.resetForTest();
        InjectGuard.Decision inject = InjectGuard.evaluate(
                InjectGuard.Caller.nativeModule("evil.dll", "C:/tmp/evil.dll"),
                InjectGuard.Point.CREATE_REMOTE_THREAD, GuardSupport.Mode.ENFORCE);
        JvmtiLock.Decision jvl = JvmtiLock.check("RedefineClasses", "evil.Agent", "error");
        return new DecisionCase(inject.allowed(), jvl.denied(),
                "inj.deny=" + InjectGuard.counters().get("deny")
                        + "|status=" + InjectGuard.status() + "|" + JvmtiLock.describe());
    }

    private static String snapshot() {
        InjectGuard.resetForTest();
        JvmtiLock.resetForTest();
        return InjectGuard.status() + "|" + JvmtiLock.describe();
    }

    private record DecisionCase(boolean injectAllowed, boolean denied, String detail) {
        boolean injectDenied() {
            return !injectAllowed;
        }

        boolean equal(DecisionCase other) {
            return injectAllowed == other.injectAllowed && denied == other.denied
                    && detail.equals(other.detail);
        }
    }

    private static void check(String name, boolean ok) {
        checks++;
        if (ok) {
            System.out.println("[ ok ] " + name);
        } else {
            failures++;
            System.out.println("[FAIL] " + name);
        }
    }
}
