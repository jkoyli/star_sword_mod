import cn.autoforged.star_sword_mod_1785589476.entry.SeatGuardRuntime;
import cn.autoforged.star_sword_mod_1785589476.entry.SeatGuardRuntime.Capture;
import cn.autoforged.star_sword_mod_1785589476.entry.SeatGuardRuntime.ForeignSeat;
import cn.autoforged.star_sword_mod_1785589476.entry.SeatGuardRuntime.ReadResult;
import cn.autoforged.star_sword_mod_1785589476.entry.SeatGuardRuntime.Seat;
import cn.autoforged.star_sword_mod_1785589476.entry.SeatGuardRuntime.SeatBackend;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * I1 席位恢复的离线回归（纯 JDK，不依赖 ModLauncher）。
 *
 * <pre>
 * javac -encoding UTF-8 -cp "build\\classes\\java\\main" -d build\\tools-test ^
 *   tools\\SeatGuardTest.java ^
 *   src\\main\\java\\...\\entry\\SeatGuardRuntime.java
 * java -cp "build\\tools-test;build\\classes\\java\\main" SeatGuardTest
 * </pre>
 */
public final class SeatGuardTest {

    private static final String SELF = "cn.autoforged.star_sword_mod_1785589476.";
    private static final String OWN_ITS = SELF + "entry.EarlyEntryService";
    private static final String OWN_LPS = SELF + "entry.EarlyLaunchPlugin";
    private static final String ITS_KEY = "star_sword_earlyentry";
    private static final String LPS_KEY = "star_sword_earlyplugin";
    private static final String FOREIGN_TARGET = "com.other.ForeignService";
    private static final String FOREIGN_KEEP = "com.other.Unrelated";

    private static final String PROP_TARGETS = "star_sword.seatguard.targets";
    private static final String PROP_PROBE = "star_sword.seatguard.probe";
    private static final String PROP_MODE = "star_sword.seatguard";

    private static int checks;
    private static int failures;

    public static void main(String[] args) {
        String oldTargets = System.getProperty(PROP_TARGETS);
        String oldProbe = System.getProperty(PROP_PROBE);
        String oldMode = System.getProperty(PROP_MODE);
        try {
            readdOwnBackoffAndCurve();
            readdNowImmediate();
            failurePath();
            stripForeign();
            probeOffUnavailable();
            unsafeFieldRestore();
        } catch (Throwable throwable) {
            failures++;
            System.out.println("[FAIL] unexpected exception: " + throwable);
            throwable.printStackTrace(System.out);
        } finally {
            restore(PROP_TARGETS, oldTargets);
            restore(PROP_PROBE, oldProbe);
            restore(PROP_MODE, oldMode);
            SeatGuardRuntime.clearTestOverrides();
        }
        finish();
    }

    // ===================== 1. readd-own + 退避曲线 =====================

    private static void readdOwnBackoffAndCurve() {
        System.out.println("== readd-own / backoff ==");
        List<String> logs = new ArrayList<>();
        long[] now = {1_000_000L};
        FakeBackend fake = new FakeBackend(true);
        SeatGuardRuntime.resetForTest(fake, () -> now[0], logs::add,
                "readd-own", 2_000L);

        SeatGuardRuntime.tick();
        check("初始捕获后 seatState=ok", "ok".equals(SeatGuardRuntime.seatState()));
        check("初始 status=readd(0)", "seatguard=readd(0)".equals(SeatGuardRuntime.statusLine()));
        check("初始 heartbeat=ok", "ok".equals(SeatGuardRuntime.heartbeatSeat()));

        long readdAtSix = -1L;
        long readdAtTwenty = -1L;
        for (int t = 2; t <= 30; t += 2) {
            now[0] = 1_000_000L + (t * 1_000L);
            fake.stripOwn();
            SeatGuardRuntime.tick();
            if (t == 6) {
                readdAtSix = SeatGuardRuntime.readdCount();
            }
            if (t == 20) {
                readdAtTwenty = SeatGuardRuntime.readdCount();
            }
            if (t == 8) {
                String status = SeatGuardRuntime.statusLine();
                check("第 3 次被摘后 status=contested", status.contains("contested"));
                check("contested 状态不显示 ok", !status.contains("=ok"));
                check("contested 退避 level1=15000",
                        status.contains("backoffMs=15000"));
            }
        }

        check("30s 内恢复次数 >= 3", SeatGuardRuntime.readdCount() >= 3);
        check("第 3 次后（t=6）已重加 4 次（2 席位 x2）", readdAtSix == 4L);
        check("退避期内（t=8..20）不再重加", readdAtTwenty == readdAtSix);
        check("退避结束后（t=22）允许一次恢复", SeatGuardRuntime.readdCount() == 6L);
        check("日志含 seatguard.missing", hasLog(logs, "seatguard.missing"));
        check("日志含 readd ok=1", hasLog(logs, "seatguard.readd ok=1"));
        check("日志含 contested level=1 backoffMs=15000",
                hasLog(logs, "seatguard.contested")
                        && hasLog(logs, "level=1 backoffMs=15000"));
        check("日志含 contested level=2 backoffMs=60000",
                hasLog(logs, "level=2 backoffMs=60000"));
        check("30s 末 status 仍为 contested", SeatGuardRuntime.statusLine().contains("contested"));

        // 继续推进到 level3：level2 的 60s 退避在 t=24+60=84 结束。
        now[0] = 1_000_000L + 84_000L;
        SeatGuardRuntime.tick();
        check("level2 退避结束后恢复", SeatGuardRuntime.readdCount() == 8L);
        fake.stripOwn();
        now[0] = 1_000_000L + 86_000L;
        SeatGuardRuntime.tick();
        check("第 5 次被摘后 level3 退避 300000",
                SeatGuardRuntime.statusLine().contains("backoffMs=300000"));
        check("日志含 contested level=3 backoffMs=300000",
                hasLog(logs, "level=3 backoffMs=300000"));
    }

    // ===================== 2. readdNow 立即尝试 =====================

    private static void readdNowImmediate() {
        System.out.println("== readdNow ==");
        List<String> logs = new ArrayList<>();
        long[] now = {2_000_000L};
        FakeBackend fake = new FakeBackend(true);
        SeatGuardRuntime.resetForTest(fake, () -> now[0], logs::add,
                "readd-own", 5_000L);
        SeatGuardRuntime.tick();
        fake.stripOwn();
        check("摘除后 heartbeat=missing",
                "missing".equals(SeatGuardRuntime.heartbeatSeat()));
        ReadResult result = SeatGuardRuntime.readdNow();
        check("readdNow 成功", result.ok());
        check("readdNow 恢复两条席位", SeatGuardRuntime.readdCount() == 2L);
        check("readdNow 后可心跳", "ok".equals(SeatGuardRuntime.heartbeatSeat()));
        check("readdNow 写 readd ok 日志", hasLog(logs, "seatguard.readd ok=1"));
        SeatGuardRuntime.readdNowV();
        check("readdNowV 空转不报错", true);
    }

    // ===================== 3. 失败路径 =====================

    private static void failurePath() {
        System.out.println("== failure ==");
        List<String> logs = new ArrayList<>();
        long[] now = {3_000_000L};
        FailingBackend failing = new FailingBackend();
        SeatGuardRuntime.resetForTest(failing, () -> now[0], logs::add,
                "readd-own", 2_000L);
        SeatGuardRuntime.tick();
        check("失败路径不误报恢复", SeatGuardRuntime.readdCount() == 0L);
        check("失败路径 status 为 missing/contested",
                "missing".equals(SeatGuardRuntime.seatState())
                        || SeatGuardRuntime.statusLine().contains("contested"));
        check("失败路径写 seatguard.readd.fail",
                hasLog(logs, "seatguard.readd.fail"));
        check("失败原因可见", !SeatGuardRuntime.lastReadResult().reason().isEmpty());
        ReadResult again = SeatGuardRuntime.readdNow();
        check("readdNow 失败返回 ok=0", !again.ok());
    }

    // ===================== 4. strip-foreign =====================

    private static void stripForeign() {
        System.out.println("== strip-foreign ==");
        List<String> logs = new ArrayList<>();
        long[] now = {4_000_000L};
        FakeBackend fake = new FakeBackend(true);
        fake.addForeign("its", "foreign.service", FOREIGN_TARGET);
        fake.addForeign("lps", "foreign.other", FOREIGN_KEEP);
        SeatGuardRuntime.resetForTest(fake, () -> now[0], logs::add,
                "strip-foreign", 2_000L);

        System.setProperty(PROP_TARGETS, "");
        SeatGuardRuntime.tick();
        check("无 targets 时不摘外来", fake.hasForeignEntire());
        check("无 targets 时无 strip 日志",
                !hasLog(logs, "seatguard.strip.foreign"));
        check("无 targets 时 strippedCount=0", SeatGuardRuntime.strippedCount() == 0L);

        System.setProperty(PROP_TARGETS, OWN_ITS + "," + FOREIGN_TARGET);
        now[0] += 2_000L;
        SeatGuardRuntime.tick();
        check("有 targets 时只摘精确匹配的外来", fake.hasForeignTargetRemoved());
        check("非目标外来保留", fake.hasForeignKeep());
        check("永不摘自己（targets 含自己也不摘）", fake.hasOwnEntire());
        check("strippedCount=1", SeatGuardRuntime.strippedCount() == 1L);
        check("strip 日志含 service/provider",
                hasLog(logs, "seatguard.strip.foreign")
                        && hasLog(logs, "service=foreign.service")
                        && hasLog(logs, "provider=" + FOREIGN_TARGET));
        check("strip 日志没有自己的条目",
                !hasLog(logs, "seatguard.strip.foreign service=" + ITS_KEY));
    }

    // ===================== 5. probe=off / 离线 =====================

    private static void probeOffUnavailable() {
        System.out.println("== probe=off ==");
        List<String> logs = new ArrayList<>();
        System.setProperty(PROP_PROBE, "off");
        SeatGuardRuntime.resetForTest(null, () -> 5_000_000L, logs::add,
                "readd-own", 2_000L);
        SeatGuardRuntime.tick();
        check("probe=off status=unavailable",
                "seatguard=unavailable".equals(SeatGuardRuntime.statusLine()));
        check("probe=off seatState=unknown",
                "unknown".equals(SeatGuardRuntime.seatState()));
        check("probe=off heartbeat=missing",
                "missing".equals(SeatGuardRuntime.heartbeatSeat()));
        ReadResult result = SeatGuardRuntime.readdNow();
        check("probe=off readdNow 不误报成功", !result.ok());
        check("probe=off 原因是 probe-off 或 unavailable",
                result.reason().contains("probe-off") || result.reason().contains("unavailable"));
        check("probe=off 不抛异常", true);
        System.clearProperty(PROP_PROBE);
    }

    // ===================== 6. Unsafe 字段被换掉 =====================

    private static void unsafeFieldRestore() throws Exception {
        System.out.println("== unsafe field restore ==");
        List<String> logs = new ArrayList<>();
        long[] now = {6_000_000L};
        Holder holder = new Holder();
        holder.seats = new LinkedHashMap<>(); // 字段被换成另一个空 Map
        Map<Object, Object> saved = new LinkedHashMap<>();
        final Object key = "self.service";
        final Object value = OWN_LPS;
        saved.put(key, value);
        Field field = Holder.class.getDeclaredField("seats");
        field.setAccessible(true);
        Seat seat = new Seat("lps", String.valueOf(key), (String) value,
                saved, key, value, field, holder);
        FieldBackend backend = new FieldBackend(seat);
        SeatGuardRuntime.resetForTest(backend, () -> now[0], logs::add,
                "readd-own", 2_000L);

        ReadResult result = SeatGuardRuntime.readdNow();
        if (!result.ok() && result.reason().startsWith("unsafe-unavailable")) {
            System.out.println("[skip] sun.misc.Unsafe 不可用：" + result.reason());
            return;
        }
        check("Unsafe 兜底恢复字段", result.ok());
        check("字段被写回保存的 Map", holder.seats == saved);
        check("Map 内只有自己那一条", holder.seats.size() == 1
                && value.equals(holder.seats.get(key)));
        check("Unsafe 路径写 readd ok 日志", hasLog(logs, "seatguard.readd ok=1"));
    }

    // ===================== fake backend =====================

    private static final class FakeBackend implements SeatBackend {

        private final Map<Object, Object> itsMap = new LinkedHashMap<>();
        private final Map<Object, Object> lpsMap = new LinkedHashMap<>();
        private final Seat itsSeat;
        private final Seat lpsSeat;
        private final List<ForeignSeat> foreign = new ArrayList<>();

        FakeBackend(boolean withLps) {
            itsMap.put(ITS_KEY, OWN_ITS);
            itsSeat = new Seat("its", ITS_KEY, OWN_ITS,
                    itsMap, ITS_KEY, OWN_ITS, null, null);
            if (withLps) {
                lpsMap.put(LPS_KEY, OWN_LPS);
                lpsSeat = new Seat("lps", LPS_KEY, OWN_LPS,
                        lpsMap, LPS_KEY, OWN_LPS, null, null);
            } else {
                lpsSeat = null;
            }
        }

        void addForeign(String kind, String key, String provider) {
            Map<Object, Object> map = "lps".equals(kind) ? lpsMap : itsMap;
            map.put(key, provider);
            foreign.add(new ForeignSeat(kind, key, provider, map, key));
        }

        void stripOwn() {
            itsMap.remove(ITS_KEY);
            lpsMap.remove(LPS_KEY);
        }

        boolean hasOwnEntire() {
            return OWN_ITS.equals(itsMap.get(ITS_KEY))
                    && (lpsSeat == null || OWN_LPS.equals(lpsMap.get(LPS_KEY)));
        }

        boolean hasForeignEntire() {
            return FOREIGN_TARGET.equals(itsMap.get("foreign.service"))
                    && FOREIGN_KEEP.equals(lpsMap.get("foreign.other"));
        }

        boolean hasForeignTargetRemoved() {
            return !itsMap.containsKey("foreign.service");
        }

        boolean hasForeignKeep() {
            return FOREIGN_KEEP.equals(lpsMap.get("foreign.other"));
        }

        @Override
        public String name() {
            return "fake";
        }

        @Override
        public Capture capture() {
            List<Seat> own = new ArrayList<>();
            own.add(itsSeat);
            if (lpsSeat != null) {
                own.add(lpsSeat);
            }
            return new Capture(true, "", own, foreign);
        }
    }

    private static final class FailingBackend implements SeatBackend {

        private final Map<Object, Object> readonly =
                Collections.unmodifiableMap(new LinkedHashMap<>());
        private final Seat seat = new Seat("its", ITS_KEY, OWN_ITS,
                readonly, ITS_KEY, OWN_ITS, null, null);

        @Override
        public String name() {
            return "failing";
        }

        @Override
        public Capture capture() {
            return new Capture(true, "", List.of(seat), List.of());
        }
    }

    private static final class FieldBackend implements SeatBackend {

        private final Seat seat;

        FieldBackend(Seat seat) {
            this.seat = seat;
        }

        @Override
        public String name() {
            return "field";
        }

        @Override
        public Capture capture() {
            return new Capture(true, "", List.of(seat), List.of());
        }
    }

    /** 模拟承载 Map 的字段（真实场景是 serviceLookup / plugins）。 */
    private static final class Holder {
        volatile Map<Object, Object> seats = new LinkedHashMap<>();
    }

    // ===================== 小工具 =====================

    private static boolean hasLog(List<String> logs, String needle) {
        for (String line : logs) {
            if (line.contains(needle)) {
                return true;
            }
        }
        return false;
    }

    private static void restore(String key, String oldValue) {
        if (oldValue == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, oldValue);
        }
    }

    private static void check(String name, boolean condition) {
        checks++;
        if (condition) {
            System.out.println("[ ok ] " + name);
        } else {
            failures++;
            System.out.println("[FAIL] " + name);
        }
    }

    private static void finish() {
        if (failures > 0) {
            System.out.println("SEATGUARD FAIL (" + failures + "/" + checks + " checks failed)");
            System.exit(1);
        }
        System.out.println("SEATGUARD OK (" + checks + " checks)");
    }
}
