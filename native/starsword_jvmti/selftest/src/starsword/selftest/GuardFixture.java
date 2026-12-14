package starsword.selftest;

/** P4 Native Hook v1 离线夹具：真实调用 GetEnv / 注入 API / 第二 JVMTI env。 */
public final class GuardFixture {
    private GuardFixture() {
    }

    public static native int getEnvCall();

    public static native int queueUserApc();

    public static native int unknownQueueUserApc();

    public static native int secondEnvLoadedClasses();

    public static native int selfEnvCall();

    public static native int injectVerdict(String point, String name, String path, String mode);

    public static native int jvlVerdict(String slot, String name, String path, String mode);

    public static native void markSelfThread(boolean on);

    public static native int hookFail();
}
