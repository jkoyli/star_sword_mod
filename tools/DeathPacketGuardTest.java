import cn.autoforged.star_sword_mod_1785589476.client.DeathPacketGuard;

import java.util.List;

/**
 * 纯 JDK 测试：重复死亡载荷自动识别。
 *
 * <pre>
 * javac -encoding UTF-8 -cp "build\classes\java\main" -d build\tools-deathpacket tools\DeathPacketGuardTest.java
 * java -cp "build\tools-deathpacket;build\classes\java\main" DeathPacketGuardTest
 * </pre>
 */
public final class DeathPacketGuardTest {

    private static int checks;
    private static int failures;

    private DeathPacketGuardTest() {
    }

    public static void main(String[] args) {
        DeathPacketGuard.reset();
        long now = 10_000L;

        DeathPacketGuard.noteCandidate("example:channel", 2, now);
        check("one occurrence is not enough", DeathPacketGuard.markHostileFromRecent(now).isEmpty());
        check("single occurrence never drops", !DeathPacketGuard.shouldDrop("example:channel", 2));

        DeathPacketGuard.noteCandidate("example:channel", 2, now + 10);
        DeathPacketGuard.noteCandidate("example:channel", 2, now + 20);
        List<DeathPacketGuard.Signature> marked = DeathPacketGuard.markHostileFromRecent(now + 30);
        check("repeated signature gets blocked", marked.size() == 1
                && marked.get(0).equals(new DeathPacketGuard.Signature("example:channel", 2)));
        check("blocked signature drops", DeathPacketGuard.shouldDrop("example:channel", 2));
        check("same channel other id stays allowed", !DeathPacketGuard.shouldDrop("example:channel", 3));
        check("other channel stays allowed", !DeathPacketGuard.shouldDrop("other:channel", 2));

        DeathPacketGuard.reset();
        DeathPacketGuard.noteCandidate("old:channel", 1, 1_000L);
        DeathPacketGuard.noteCandidate("old:channel", 1, 1_100L);
        check("expired candidates are not attributed",
                DeathPacketGuard.markHostileFromRecent(10_000L).isEmpty());

        DeathPacketGuard.reset();
        DeathPacketGuard.noteCandidate("a:channel", 1, 20_000L);
        DeathPacketGuard.noteCandidate("a:channel", 1, 20_010L);
        DeathPacketGuard.noteCandidate("b:channel", 9, 20_020L);
        List<DeathPacketGuard.Signature> winner = DeathPacketGuard.markHostileFromRecent(20_030L);
        check("only most frequent signature is blocked", winner.size() == 1
                && winner.get(0).equals(new DeathPacketGuard.Signature("a:channel", 1)));
        check("less frequent signature stays allowed", !DeathPacketGuard.shouldDrop("b:channel", 9));

        DeathPacketGuard.reset();
        DeathPacketGuard.noteCandidate("a:channel", 1, 21_000L);
        DeathPacketGuard.noteCandidate("a:channel", 1, 21_010L);
        DeathPacketGuard.noteCandidate("b:channel", 1, 21_020L);
        DeathPacketGuard.noteCandidate("b:channel", 1, 21_030L);
        check("tie between signatures is not auto-blocked",
                DeathPacketGuard.markHostileFromRecent(21_040L).isEmpty());
        check("tie leaves both allowed", !DeathPacketGuard.shouldDrop("a:channel", 1)
                && !DeathPacketGuard.shouldDrop("b:channel", 1));

        DeathPacketGuard.reset();
        check("reset clears blocklist", !DeathPacketGuard.shouldDrop("example:channel", 2));

        System.out.println("checks=" + checks + " failures=" + failures);
        if (failures == 0) {
            System.out.println("DEATH PACKET GUARD OK (" + checks + " checks)");
        } else {
            System.out.println("DEATH PACKET GUARD FAIL (" + failures + "/" + checks + ")");
            System.exit(1);
        }
    }

    private static void check(String name, boolean ok) {
        checks++;
        System.out.println((ok ? "  ok   " : "  FAIL ") + name);
        if (!ok) {
            failures++;
        }
    }
}
