import cn.autoforged.star_sword_mod_1785589476.agent.ClassStructure;

/**
 * {@code ClassStructure}（redefineClasses 的结构前置检查）的纯 JDK 离线回归。
 *
 * <p>为什么测它：修复路径的回退分支会用 {@code redefineClasses}；一旦"补丁顺手改了结构"
 * （增删方法/字段、改签名、改修饰符、改继承），redefine 会抛
 * {@code UnsupportedOperationException}/{@code UnmodifiableClassException}，修复会静默失效。
 * 这里用 JDK 自带的 JavaCompiler 现场编译几组只差结构的测试类，断言：
 * <ul>
 *   <li>方法体不同、结构相同 → {@code sameStructure=true}（这正是我们的改法）；</li>
 *   <li>多一个方法 / 多一个字段 / 改修饰符 / 多实现一个接口 → {@code false}（必须拒绝 redefine）；</li>
 *   <li>坏字节 / 非 class 字节 → {@code fingerprint=null}、{@code sameStructure=false}（无法证明安全就不许 redefine）。</li>
 * </ul>
 *
 * <pre>
 * javac -encoding UTF-8 -d build/tools-test ^
 *   agent/src/main/java/cn/autoforged/star_sword_mod_1785589476/agent/ClassStructure.java ^
 *   tools/ClassStructureTest.java
 * java -cp build/tools-test ClassStructureTest
 * </pre>
 */
public final class ClassStructureTest {

    private static int checks;
    private static int failures;

    private ClassStructureTest() {
    }

    public static void main(String[] args) throws Exception {
        String base = """
                public class Fixture {
                    public int getHealth() { return 1; }
                    public void hurt(float amount) { }
                    public static int counter = 0;
                }
                """;
        String differentBody = """
                public class Fixture {
                    public int getHealth() { return 42; }
                    public void hurt(float amount) { counter = counter + 1; }
                    public static int counter = 0;
                }
                """;
        String extraMethod = """
                public class Fixture {
                    public int getHealth() { return 1; }
                    public void hurt(float amount) { }
                    public void extra() { }
                    public static int counter = 0;
                }
                """;
        String extraField = """
                public class Fixture {
                    public int getHealth() { return 1; }
                    public void hurt(float amount) { }
                    public static int counter = 0;
                    public long extra;
                }
                """;
        String changedModifier = """
                public class Fixture {
                    public static int getHealth() { return 1; }
                    public void hurt(float amount) { }
                    public static int counter = 0;
                }
                """;
        String extraInterface = """
                public class Fixture implements java.io.Serializable {
                    public int getHealth() { return 1; }
                    public void hurt(float amount) { }
                    public static int counter = 0;
                }
                """;

        byte[] original = compile("Fixture", base);
        byte[] bodyOnly = compile("Fixture", differentBody);
        byte[] withExtraMethod = compile("Fixture", extraMethod);
        byte[] withExtraField = compile("Fixture", extraField);
        byte[] modifierChanged = compile("Fixture", changedModifier);
        byte[] interfaceAdded = compile("Fixture", extraInterface);

        check("method-body-only change keeps the same structure",
                ClassStructure.sameStructure(original, bodyOnly));
        check("adding a method is detected",
                !ClassStructure.sameStructure(original, withExtraMethod));
        check("adding a field is detected",
                !ClassStructure.sameStructure(original, withExtraField));
        check("changing a method modifier is detected",
                !ClassStructure.sameStructure(original, modifierChanged));
        check("adding an interface is detected",
                !ClassStructure.sameStructure(original, interfaceAdded));
        check("malformed bytes are not accepted",
                !ClassStructure.sameStructure(original, new byte[]{1, 2, 3}));
        check("fingerprint of garbage is null",
                ClassStructure.fingerprint(new byte[0]) == null);

        System.out.println("ClassStructureTest: " + checks + " checks, " + failures + " failure(s)");
        if (failures > 0) {
            System.exit(1);
        }
        System.out.println("CLASS STRUCTURE TEST OK (" + checks + " checks)");
    }

    private static void check(String label, boolean condition) {
        checks++;
        if (condition) {
            System.out.println("  [PASS] " + label);
            return;
        }
        failures++;
        System.out.println("  [FAIL] " + label);
    }

    /** 用 JDK 自带编译器把源码编到临时目录，读回 class 字节。 */
    private static byte[] compile(String className, String source) throws Exception {
        java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("ss-structure-");
        java.nio.file.Path javaFile = dir.resolve(className + ".java");
        java.nio.file.Files.writeString(javaFile, source);
        int rc = javax.tools.ToolProvider.getSystemJavaCompiler().run(
                null, null, null, "-d", dir.toString(), javaFile.toString());
        if (rc != 0) {
            throw new IllegalStateException("fixture compilation failed: " + className);
        }
        return java.nio.file.Files.readAllBytes(dir.resolve(className + ".class"));
    }
}
