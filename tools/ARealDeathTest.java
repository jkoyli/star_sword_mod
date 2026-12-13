import dev.harness.bot.BotConnection;
import dev.harness.bot.BufW;
import dev.harness.bot.RconClient;
import dev.harness.bot.Trace;

/**
 * A 段真机死亡链路驱动：bot 进服 -> 给星辉剑（装代理）-> 清剑 -> 等防护宽限过期
 * -> /kill -> 客户端 respawn -> 退服重进。只用于验收。
 */
public final class ARealDeathTest {

    private ARealDeathTest() {
    }

    public static void main(String[] args) throws Exception {
        String host = args.length > 0 ? args[0] : "127.0.0.1";
        int port = args.length > 1 ? Integer.parseInt(args[1]) : 25567;
        int rconPort = args.length > 2 ? Integer.parseInt(args[2]) : 25578;
        String name = args.length > 3 ? args[3] : "ADeathBot";

        Trace trace = new Trace(System.out, null);
        BotConnection first = new BotConnection(host, port, name, trace);
        first.connect(10_000);
        first.login(30_000);
        System.out.println("BOT1_JOINED=" + first.joined());

        try (RconClient rcon = new RconClient(host, rconPort, "harness")) {
            System.out.println("GIVE=" + oneLine(rcon.command(
                    "give " + name + " star_sword_mod_1785589476:star_sword")));
            Thread.sleep(2_000);
            System.out.println("CLEAR=" + oneLine(rcon.command("clear " + name)));
            // 剑离开后保护宽限 400 tick=20s；等它过期，/kill 才会真正进入死亡。
            Thread.sleep(22_000);
            System.out.println("KILL=" + oneLine(rcon.command("kill " + name)));
            Thread.sleep(4_000);
            System.out.println("BOT1_CLOSED_AFTER_KILL=" + first.isClosed());
            if (!first.isClosed()) {
                try {
                    first.sendPlay("ServerboundClientCommandPacket",
                            new BufW().writeVarInt(0).toArray());
                    System.out.println("RESPAWN_SENT=1");
                } catch (Throwable throwable) {
                    System.out.println("RESPAWN_SENT=0 error=" + throwable);
                }
            }
            Thread.sleep(4_000);
            System.out.println("BOT1_CLOSED_AFTER_RESPAWN=" + first.isClosed());
            first.close();
            Thread.sleep(2_000);
            System.out.println("LIST_AFTER_CLOSE=" + oneLine(rcon.command("list")));
        }

        BotConnection second = new BotConnection(host, port, name, trace);
        second.connect(10_000);
        second.login(30_000);
        Thread.sleep(3_000);
        System.out.println("BOT2_REJOINED=" + second.joined());
        second.close();
        System.out.println("A REAL DEATH TEST DRIVER DONE");
    }

    private static String oneLine(String value) {
        return value == null ? "" : value.replace('\n', ' ').replace('\r', ' ').trim();
    }
}
