package starsword.selftest;

/**
 * E6 字段写闸门自测主程序（中性夹具，不依赖游戏）。
 *
 * <p>验证目标：
 * <ol>
 *   <li>写"受保护对象"的 watched 字段 → native guard 线程在 ~ms 级把值写回 null；</li>
 *   <li>写"未受保护对象"的同名字段 → <b>不</b>被回写（不误伤）；</li>
 *   <li>native 侧 fieldreport 回调被调用（Java 计数增长）。</li>
 * </ol>
 *
 * <p>说明：JVMTI FieldModification 事件在字节码 store 落地<b>之前</b>触发（实测，-Xint 同样），
 * 所以 native 侧不能在回调里同步写回（会被原始 store 覆盖）；实现是"回调标记 + guard 线程轮询回写"，
 * 因此这里按"写入后轮询至多 {@link #RESTORE_TIMEOUT_MS}ms"断言，并统计回写延迟。
 */
public final class FWTargetMain {

    private static final int WARMUP_MS = 10000;
    private static final int CHECK_MS = 6000;
    private static final int RESTORE_TIMEOUT_MS = 100;

    public static void main(String[] args) throws Exception {
        FWTarget guarded = new FWTarget("guarded");
        FWTarget plain = new FWTarget("plain");
        FWTarget.register(guarded);

        Object attack = new Object();

        // 1) 等 native 线程完成 arm（周期同步；写几次直到观察到 restore）
        long warmupDeadline = System.currentTimeMillis() + WARMUP_MS;
        int warmupWrites = 0;
        while (System.currentTimeMillis() < warmupDeadline && FWTarget.restores() == 0) {
            guarded.writePayload(attack);
            warmupWrites++;
            Thread.sleep(10);
        }
        if (FWTarget.restores() == 0) {
            System.out.println("FAIL native 未回写受保护字段（warmupWrites=" + warmupWrites + "）");
            System.out.println("SS_JYMTI FIELDWATCH SELFTEST FAILED");
            System.exit(1);
        }
        System.out.println("WARMUP restores=" + FWTarget.restores() + " writes=" + warmupWrites);

        // 1.5) E6-A 抗篡改：清空 Java 侧受保护集合（模拟对手清表），
        //      期望 native 的 fieldbackup 周期把实例灌回来（grace 期内继续回写）。
        FWTarget.clearRegistry();
        long backupDeadline = System.currentTimeMillis() + 12000;
        while ((FWTarget.backups() == 0 || FWTarget.watchedEntities().length == 0)
                && System.currentTimeMillis() < backupDeadline) {
            Thread.sleep(20);
        }
        if (FWTarget.backups() == 0 || FWTarget.watchedEntities().length == 0) {
            System.out.println("FAIL native 备份回灌未把受保护实例灌回 Java（backups=" + FWTarget.backups()
                    + " registry=" + FWTarget.watchedEntities().length + "）");
            System.out.println("SS_JYMTI FIELDWATCH SELFTEST FAILED");
            System.exit(1);
        }
        System.out.println("BACKUP ok backups=" + FWTarget.backups()
                + " registry=" + FWTarget.watchedEntities().length);

        // 2) 正式断言：受保护对象每次写完都应在超时内回到 null；未受保护对象保持不变
        int failures = 0;
        int checks = 0;
        long maxRestoreNanos = 0;
        long sumRestoreNanos = 0;
        int restoredSamples = 0;
        long deadline = System.currentTimeMillis() + CHECK_MS;
        while (System.currentTimeMillis() < deadline) {
            long t0 = System.nanoTime();
            guarded.writePayload(attack);
            checks++;
            Object got = guarded.readPayload();
            long pollDeadline = System.nanoTime() + RESTORE_TIMEOUT_MS * 1_000_000L;
            /* 忙等测量真实回写延迟（Thread.sleep(1) 在 Windows 上是 ~15ms 粒度，会把测量值放大）。 */
            while (got != null && System.nanoTime() < pollDeadline) {
                got = guarded.readPayload();
            }
            if (got != null) {
                long restoresNow = FWTarget.restores();
                Object later = got;
                for (int w = 0; w < 200 && later != null; w++) {
                    Thread.sleep(5);
                    later = guarded.readPayload();
                }
                if (++failures <= 5) {
                    System.out.println("FAIL 受保护对象字段未在 " + RESTORE_TIMEOUT_MS + "ms 内回写（got=" + got
                            + " restoresDelta=" + (restoresNow - FWTarget.restores())
                            + " 1s后=" + later + "）");
                }
            } else {
                long took = System.nanoTime() - t0;
                restoredSamples++;
                sumRestoreNanos += took;
                if (took > maxRestoreNanos) {
                    maxRestoreNanos = took;
                }
            }
            plain.writePayload(attack);
            checks++;
            if (plain.readPayload() != attack) {
                if (++failures <= 5) {
                    System.out.println("FAIL 未受保护对象被误回写（got=" + plain.readPayload() + "）");
                }
            }
            if (failures > 0 && checks > 40) {
                break; // 已证明不工作，别空转
            }
            Thread.sleep(10);
        }
        long avgUs = restoredSamples == 0 ? 0 : (sumRestoreNanos / restoredSamples) / 1000;
        System.out.println("RESTORE latency avgUs=" + avgUs + " maxUs=" + (maxRestoreNanos / 1000));
        // 最后再给 guard 线程一个回写窗口（最后一次写入可能还没被处理）
        long settleDeadline = System.nanoTime() + RESTORE_TIMEOUT_MS * 1_000_000L;
        while (guarded.readPayload() != null && System.nanoTime() < settleDeadline) {
            Thread.sleep(1);
        }
        if (guarded.readPayload() != null) {
            failures++;
            System.out.println("FAIL 收尾时受保护字段仍非 null");
        }
        if (plain.readPayload() != attack) {
            failures++;
            System.out.println("FAIL 收尾时未受保护字段被改动");
        }
        boolean ok = failures == 0 && FWTarget.restores() > 0;
        System.out.println((ok ? "RESULT OK" : "RESULT FAIL")
                + " checks=" + checks + " failures=" + failures
                + " restores=" + FWTarget.restores());
        System.out.println(ok ? "SS_JYMTI FIELDWATCH SELFTEST OK" : "SS_JYMTI FIELDWATCH SELFTEST FAILED");
        System.exit(ok ? 0 : 1);
    }
}
