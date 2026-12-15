/*
 * 纯 JVM 夹具：验证 native A2 的 setScreen 判定/关屏/短路。
 *
 * 用法：java -agentpath:<dll>=deathtrap=1,deathtrapclass=fixture.FakeMinecraft,... fixture.FixtureMain <hp>
 *
 * 期望：
 *   hp=20  -> FINAL_SCREEN=null / SET_CALLS=1 / REMOVED=1 / GRABS=1（native 命中并短路）
 *   hp=0   -> FINAL_SCREEN=FakeDeathScreen / SET_CALLS=2（真死放行）
 *   hp=NaN -> FINAL_SCREEN=FakeDeathScreen（读不到血量 fail-open）
 */
package fixture;

public final class FixtureMain {

    public static void main(String[] args) {
        float hp = args.length > 0 ? Float.parseFloat(args[0]) : 20.0f;
        boolean srg = args.length > 1 && "srg".equals(args[1]);
        long sleepMs = args.length > 2 ? Long.parseLong(args[2]) : 1200L;
        Health.AUTHORITY_HEALTH = hp;

        // 先加载目标类，再给 native 解析线程一点时间；真实环境里它早在玩家进服前就武装好了。
        // 先加载回调类（真实环境里 NativeDeathScreenBridge 早已加载）。
        Hook.calls = 0;
        FakeMinecraft mc = srg ? new FakeSrgMinecraft() : new FakeMinecraft();
        FakeScreen normal = new FakeScreen("normal");
        try {
            Thread.sleep(sleepMs);
            String statusPath = System.getProperty("fixture.status", "");
            if (!statusPath.isEmpty()) {
                try {
                    String text = java.nio.file.Files.readString(java.nio.file.Path.of(statusPath));
                    System.out.println("STATUS_ARMED=" + (text.contains("armed=1") ? 1 : 0));
                    System.out.println("STATUS_PID_OK="
                            + (text.contains("pid=" + ProcessHandle.current().pid()) ? 1 : 0));
                } catch (Throwable t) {
                    System.out.println("STATUS_ARMED=0");
                }
            }
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }

        if (srg) {
            ((FakeSrgMinecraft) mc).m_91152_(normal);
        } else {
            mc.setScreen(normal);
        }
        System.out.println("NORMAL_OK=" + (mc.screen == normal));

        FakeDeathScreen death = new FakeDeathScreen();
        if (srg) {
            ((FakeSrgMinecraft) mc).m_91152_(death);
        } else {
            mc.setScreen(death);
        }

        System.out.println("FINAL_SCREEN="
                + (mc.screen == null ? "null" : mc.screen.getClass().getSimpleName()));
        System.out.println("SET_CALLS=" + mc.setCalls);
        System.out.println("REMOVED=" + death.removedCount);
        System.out.println("GRABS=" + mc.mouseHandler.grabs);
        System.out.println("NATIVE_CALLBACKS=" + Hook.calls);
        System.out.println("FIXTURE_DONE=1");
    }
}

class FakeScreen {
    final String name;
    int removedCount;

    FakeScreen(String name) {
        this.name = name;
    }

    public void removed() {
        removedCount++;
    }
}

final class FakeDeathScreen extends FakeScreen {
    FakeDeathScreen() {
        super("death");
    }
}

final class FakeMouseHandler {
    int grabs;

    public void grabMouse() {
        grabs++;
    }
}

class FakeMinecraft {
    public FakeScreen screen;
    public FakeMouseHandler mouseHandler = new FakeMouseHandler();
    int setCalls;

    public void setScreen(FakeScreen screen) {
        setCalls++;
        this.screen = screen;
    }
}

/** 生产（SRG）命名环境的等价类：Minecraft.setScreen 的方法名是 m_91152_。 */
final class FakeSrgMinecraft extends FakeMinecraft {
    public void m_91152_(FakeScreen screen) {
        setCalls++;
        this.screen = screen;
    }
}

final class Health {
    public static volatile float AUTHORITY_HEALTH = 20.0f;
}

/** 模拟 A3 的 Java 回调：native 命中后应调用一次（fixture 里只计数并打印）。 */
final class Hook {
    static int calls;

    public static void onNativeClose(FakeScreen screen) {
        calls++;
        System.out.println("NATIVE_CALLBACK=" + (screen == null ? "null" : "ok"));
    }
}
