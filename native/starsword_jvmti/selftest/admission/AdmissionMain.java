import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 3-4 fixture: write admission.tsv for fixture/LateTarget, wait for native CFLH refresh,
 * then load LateTarget through an isolated URLClassLoader (so it is "后续加载的类").
 */
public final class AdmissionMain {
    public static void main(String[] args) throws Exception {
        Path hollow = Path.of(args[0]);
        Path classes = Path.of(args[1]);
        boolean keepClinit = args.length > 2 && "keep".equals(args[2]);
        Files.createDirectories(hollow);
        String tsv = "version 1\n"
                + "pid " + ProcessHandle.current().pid() + "\n"
                + "keepclinit " + (keepClinit ? "1" : "0") + "\n"
                + "class fixture/LateTarget\n";
        Files.writeString(hollow.resolve("admission.tsv"), tsv, StandardCharsets.UTF_8);
        Thread.sleep(1500L);
        URLClassLoader loader = new URLClassLoader(new URL[]{classes.toUri().toURL()},
                ClassLoader.getPlatformClassLoader());
        Class<?> type = Class.forName("fixture.LateTarget", true, loader);
        Field initRan = type.getField("initRan");
        Method value = type.getMethod("value");
        System.out.println("INIT_RAN=" + initRan.getInt(null));
        System.out.println("VALUE=" + value.invoke(null));
        System.out.println("DONE");
        loader.close();
    }
}
