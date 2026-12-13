package s3fixture;

public final class Main {
    public static void main(String[] args) throws Exception {
        Class<?> subject = Class.forName("fixture.Subject");
        Object instance = subject.getDeclaredConstructor().newInstance();
        java.lang.reflect.Method health = subject.getMethod("getHealth");
        java.lang.reflect.Method tag = subject.getMethod("tag");
        System.out.println("[harness] loaded fixture.Subject tag=" + tag.invoke(instance)
                + " getHealth=" + health.invoke(instance));
        long deadline = System.currentTimeMillis() + 25_000L;
        while (System.currentTimeMillis() < deadline) {
            Thread.sleep(500L);
            System.out.println("[harness] t=" + (System.currentTimeMillis() % 100000L)
                    + " getHealth=" + health.invoke(instance)
                    + " tag=" + tag.invoke(instance));
        }
    }
}
