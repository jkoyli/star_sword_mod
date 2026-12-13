import cn.autoforged.star_sword_mod_1785589476.dispatch.HollowStructure;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * B3 native 打空生成器的加载期验证：
 *  - 生成类与原始类的结构指纹一致（复用 Java 的 HollowStructure 判据）；
 *  - 构造器仍然执行（base=5、state=7）；
 *  - int/String/void/long/float/double/boolean 方法与 static 方法返回默认值；
 *  - void 方法不再改状态（bump/staticBump 无效）。
 *
 * 用法：java -cp "<verify>;<generated>" HollowGenVerify <orig.class> <generated.class>
 */
public final class HollowGenVerify {

    private static int checks;
    private static int failures;

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.err.println("usage: HollowGenVerify <orig.class> <generated.class>");
            System.exit(2);
        }
        byte[] original = Files.readAllBytes(Path.of(args[0]));
        byte[] generated = Files.readAllBytes(Path.of(args[1]));

        check(HollowStructure.sameStructure(original, generated),
                "structure fingerprint unchanged");

        Class<?> fixture = Class.forName("Fixture");
        Object instance = fixture.getConstructor(int.class).newInstance(5);

        Field base = fixture.getDeclaredField("base");
        base.setAccessible(true);
        check(base.getInt(instance) == 5, "constructor still assigns base=5");

        Field state = fixture.getDeclaredField("state");
        state.setAccessible(true);
        check(state.getInt(null) == 7, "constructor still executes (state=7)");

        check(Integer.valueOf(0).equals(call(fixture, instance, "intValue")),
                "int method returns 0");
        check(call(fixture, instance, "text") == null, "String method returns null");
        check(Long.valueOf(0L).equals(call(fixture, instance, "longValue")),
                "long method returns 0");
        check(Float.valueOf(0.0f).equals(call(fixture, instance, "floatValue")),
                "float method returns 0.0f");
        check(Double.valueOf(0.0d).equals(call(fixture, instance, "doubleValue")),
                "double method returns 0.0d");
        check(Boolean.FALSE.equals(call(fixture, instance, "flag")),
                "boolean method returns false");

        call(fixture, instance, "bump");
        check(state.getInt(null) == 7, "void method no longer mutates state");
        check(Integer.valueOf(0).equals(callStatic(fixture, "staticValue")),
                "static int method returns 0");
        callStatic(fixture, "staticBump");
        check(state.getInt(null) == 7, "static void method no longer mutates state");

        System.out.println("HOLLOWGEN VERIFY: " + checks + " checks, "
                + failures + " failure(s)");
        if (failures > 0) {
            System.exit(1);
        }
        System.out.println("HOLLOWGEN VERIFY OK");
    }

    private static Object call(Class<?> type, Object target, String name) throws Exception {
        Method method = type.getMethod(name);
        return method.invoke(target);
    }

    private static Object callStatic(Class<?> type, String name) throws Exception {
        Method method = type.getMethod(name);
        return method.invoke(null);
    }

    private static void check(boolean ok, String what) {
        checks++;
        if (ok) {
            System.out.println("[ ok ] " + what);
        } else {
            failures++;
            System.out.println("[FAIL] " + what);
        }
    }
}
