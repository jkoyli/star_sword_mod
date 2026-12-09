package starsword.attach;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Properties;

/**
 * {@code com.sun.tools.attach.VirtualMachine} 的反射封装。
 *
 * <h2>为什么用反射而不是直接 import</h2>
 * <p>attach API 在 {@code jdk.attach} 模块里。mod 环境（以及某些启动器自带的裁剪运行时）
 * 可能没有这个模块；直接 {@code import com.sun.tools.attach.*} 会在类加载期抛
 * {@link NoClassDefFoundError}，连"为什么失败"都报不出来。反射可以在缺模块时返回
 * {@link AttachException} 并带上可读原因——这与 {@code agent/} 里的
 * {@code Attacher} 是同一套做法。
 *
 * <h2>线程/生命周期</h2>
 * <p>一个 {@link Handle} 对应一次 {@code VirtualMachine.attach(pid)}；用完必须
 * {@code detach()}（实现 {@link AutoCloseable}），否则目标侧会一直留一个 attach 监听连接。
 *
 * <p>纯 JDK，无第三方依赖。
 */
public final class AttachApi {

    /** 与 JDK 的 attach API 全限定名保持一致；改这里就等于换 API 入口。 */
    private static final String VM_CLASS = "com.sun.tools.attach.VirtualMachine";

    /** 候选描述符的公开类型（其 {@code id()} 就是 pid；实现类是非公开内部类，必须从这个公开类反射）。 */
    private static final String DESCRIPTOR_CLASS = "com.sun.tools.attach.VirtualMachineDescriptor";

    private final Class<?> vmClass;
    private final Class<?> descriptorClass;

    private AttachApi(Class<?> vmClass, Class<?> descriptorClass) {
        this.vmClass = vmClass;
        this.descriptorClass = descriptorClass;
    }

    /**
     * 加载 attach API。
     *
     * @throws AttachException {@link Stage#API_UNAVAILABLE}：当前运行时没有
     *                         {@code jdk.attach} 模块（或没有 HotSpot 的 attach 实现）
     */
    public static AttachApi load() throws AttachException {
        try {
            Class<?> vmClass = Class.forName(VM_CLASS);
            Class<?> descriptorClass;
            try {
                descriptorClass = Class.forName(DESCRIPTOR_CLASS);
            } catch (ClassNotFoundException e) {
                descriptorClass = null;
            }
            return new AttachApi(vmClass, descriptorClass);
        } catch (ClassNotFoundException | LinkageError e) {
            throw new AttachException(Stage.API_UNAVAILABLE,
                    "当前运行时没有 " + VM_CLASS + "（jdk.attach 模块缺失），无法做进程外 attach",
                    e);
        }
    }

    /** 当前运行时是否带 attach API（只做能力探测，不抛异常）。 */
    public static boolean available() {
        try {
            Class.forName(VM_CLASS);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 列出当前机器上所有可 attach 的 JVM（即 {@code VirtualMachine.list()}）。 */
    public List<Candidate> list() throws AttachException {
        try {
            Method listMethod = vmClass.getMethod("list");
            Object result = listMethod.invoke(null);
            List<?> descriptors = result instanceof List<?> list ? list : Collections.emptyList();
            List<Candidate> candidates = new ArrayList<>(descriptors.size());
            for (Object descriptor : descriptors) {
                String pid = descriptorPid(descriptor);
                String displayName = descriptorString(descriptor, "displayName");
                if (pid != null && !pid.isBlank()) {
                    candidates.add(new Candidate(pid, displayName == null ? "" : displayName));
                }
            }
            return candidates;
        } catch (ReflectiveOperationException | RuntimeException e) {
            throw new AttachException(Stage.LIST_FAILED,
                    "VirtualMachine.list() 调用失败（attach 子系统不可用？）: " + Diag.describe(Diag.unwrap(e)),
                    Diag.unwrap(e));
        }
    }

    /**
     * attach 到目标 JVM。
     *
     * @throws AttachException {@link Stage#ATTACH_FAILED}：PID 不存在、权限不足、
     *                         self-attach 被拒、目标非 HotSpot 等
     */
    public Handle attach(String pid) throws AttachException {
        try {
            Method attachMethod = vmClass.getMethod("attach", String.class);
            Object vm = attachMethod.invoke(null, pid);
            return new Handle(vmClass, vm, pid);
        } catch (ReflectiveOperationException | RuntimeException e) {
            Throwable cause = Diag.unwrap(e);
            throw new AttachException(Stage.ATTACH_FAILED,
                    "VirtualMachine.attach(" + pid + ") 失败: " + Diag.describe(cause), cause);
        }
    }

    /**
     * 取描述符的 pid。
     *
     * <p>注意 {@code VirtualMachineDescriptor} 的公开 API 是 {@code id()}（不是 {@code getPid()}），
     * 而且 {@code VirtualMachine.list()} 返回的是非公开内部类
     * （{@code HotSpotAttachProvider$HotSpotVirtualMachineDescriptor}），所以在非公开类上
     * {@code getMethod} 会找不到方法 / 拒绝访问。这里统一从公开的
     * {@code VirtualMachineDescriptor} 反射，动态分派仍然落到实现类。
     */
    private String descriptorPid(Object descriptor) throws ReflectiveOperationException {
        for (String methodName : new String[]{"id", "getPid", "pid"}) {
            String value = descriptorString(descriptor, methodName);
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return null;
    }

    /** 从公开的描述符类型反射调用无参方法；方法不存在时返回 null（兼容不同 JDK 实现）。 */
    private String descriptorString(Object descriptor, String methodName) throws ReflectiveOperationException {
        Class<?> type = descriptorClass != null ? descriptorClass : descriptor.getClass();
        Method method;
        try {
            method = type.getMethod(methodName);
        } catch (NoSuchMethodException e) {
            return null;
        }
        Object value = method.invoke(descriptor);
        return value == null ? null : String.valueOf(value);
    }

    /** 一个已 attach 的目标 JVM。所有调用都走反射，行为与 {@code VirtualMachine} 一致。 */
    public static final class Handle implements AutoCloseable {

        private final Class<?> vmClass;
        private final Object vm;
        private final String pid;
        private boolean detached;

        private Handle(Class<?> vmClass, Object vm, String pid) {
            this.vmClass = vmClass;
            this.vm = vm;
            this.pid = pid;
        }

        public String pid() {
            return pid;
        }

        /** 读取目标 JVM 的 {@code System.getProperties()}（运行期 {@code System.setProperty} 设置的值也在这里）。 */
        public Properties getSystemProperties() throws AttachException {
            try {
                Method method = vmClass.getMethod("getSystemProperties");
                Object value = method.invoke(vm);
                if (value instanceof Properties properties) {
                    return properties;
                }
                throw new AttachException(Stage.PROPERTIES_FAILED,
                        "getSystemProperties() 返回了非 java.util.Properties 对象，目标 JVM 实现不符合 attach API 约定",
                        null);
            } catch (ReflectiveOperationException | RuntimeException e) {
                Throwable cause = Diag.unwrap(e);
                throw new AttachException(Stage.PROPERTIES_FAILED,
                        "读取目标系统属性失败 pid=" + pid + ": " + Diag.describe(cause), cause);
            }
        }

        /**
         * 用 JVM 的 native agent 机制、按<b>绝对路径</b>加载平台库（{@code Agent_OnAttach} 入口）。
         *
         * <p><b>Windows 实测</b>：绝对路径必须走本方法（{@code loadAgentPath}）；
         * {@code loadAgentLibrary} 传绝对路径会报 {@code Can't find dependent libraries}，
         * 即使 DLL 本身依赖正常。见 README「native 库加载模式」。
         *
         * <p>运行期 attach + 本方法不会进入 {@code RuntimeMXBean.getInputArguments()}，
         * 也不经过 {@code java.lang.instrument} 的 transformer 链。
         *
         * @param absoluteLibraryPath 绝对路径（Windows {@code .dll} / Linux {@code .so} / macOS {@code .dylib}）
         * @param options             传给 {@code Agent_OnAttach} 的字符串（native 侧 {@code key=value} 逗号分隔协议）
         */
        public void loadAgentPath(String absoluteLibraryPath, String options) throws AttachException {
            invoke("loadAgentPath", Stage.LOAD_FAILED,
                    new Class<?>[]{String.class, String.class},
                    new Object[]{absoluteLibraryPath, options == null ? "" : options},
                    "loadAgentPath(" + absoluteLibraryPath + ") 失败");
        }

        /**
         * 用 JVM 的 native agent 机制按<b>库名</b>加载平台库（走 {@code java.library.path}）。
         *
         * <p>也可以传绝对路径，但 Windows 上可能因依赖解析方式不同而失败（实测），
         * 所以工具优先用 {@link #loadAgentPath}，失败后才尝试本方法。
         *
         * @param libraryPath 库名（如 {@code starsword_jvmti}）或路径
         * @param options     传给 {@code Agent_OnAttach} 的字符串
         */
        public void loadAgentLibrary(String libraryPath, String options) throws AttachException {
            invoke("loadAgentLibrary", Stage.LOAD_FAILED,
                    new Class<?>[]{String.class, String.class},
                    new Object[]{libraryPath, options == null ? "" : options},
                    "loadAgentLibrary(" + libraryPath + ") 失败");
        }

        /**
         * 用 JVM 的 java agent 机制加载 jar（{@code agentmain} 入口）。
         *
         * <p>只在 native 通道不可用时作为降级通道使用；日志里会区分 {@code channel=java}。
         */
        public void loadAgent(String agentJar, String options) throws AttachException {
            invoke("loadAgent", Stage.LOAD_FAILED,
                    new Class<?>[]{String.class, String.class},
                    new Object[]{agentJar, options == null ? "" : options},
                    "loadAgent(" + agentJar + ") 失败");
        }

        /** 断开 attach 连接；重复调用或目标已退出都不抛异常（best effort，与 {@code Attacher} 一致）。 */
        public void detach() {
            if (detached) {
                return;
            }
            detached = true;
            try {
                vmClass.getMethod("detach").invoke(vm);
            } catch (Throwable ignored) {
                // 目标可能已经退出；detach 失败不影响诊断，忽略
            }
        }

        @Override
        public void close() {
            detach();
        }

        private void invoke(String methodName, Stage stage, Class<?>[] parameterTypes, Object[] arguments,
                            String description) throws AttachException {
            try {
                Method method = vmClass.getMethod(methodName, parameterTypes);
                method.invoke(vm, arguments);
            } catch (ReflectiveOperationException | RuntimeException e) {
                Throwable cause = Diag.unwrap(e);
                throw new AttachException(stage, description + ": " + Diag.describe(cause), cause);
            }
        }
    }

    /** attach 失败发生在哪一步。工具用它决定诊断文案，不直接决定退出码。 */
    public enum Stage {
        /** 运行时没有 jdk.attach（或 attach 实现）。 */
        API_UNAVAILABLE,
        /** VirtualMachine.list() 失败。 */
        LIST_FAILED,
        /** VirtualMachine.attach(pid) 失败。 */
        ATTACH_FAILED,
        /** getSystemProperties() 失败（目标多半正在退出）。 */
        PROPERTIES_FAILED,
        /** loadAgentLibrary / loadAgent 失败。 */
        LOAD_FAILED
    }

    /** attach API 调用失败；{@link #getCause()} 里是剥掉反射包装后的真实异常。 */
    public static final class AttachException extends Exception {

        private static final long serialVersionUID = 1L;

        private final Stage stage;

        AttachException(Stage stage, String message, Throwable cause) {
            super(message, cause);
            this.stage = stage;
        }

        public Stage stage() {
            return stage;
        }

        /** 一行式诊断文本（含阶段与真实原因）。 */
        public String describe() {
            return "[" + stage + "] " + getMessage();
        }
    }

    /** {@code VirtualMachine.list()} 里的一项：pid + displayName。 */
    public static final class Candidate {

        private final String pid;
        private final String displayName;

        Candidate(String pid, String displayName) {
            this.pid = pid;
            this.displayName = displayName;
        }

        public String pid() {
            return pid;
        }

        public String displayName() {
            return displayName;
        }

        @Override
        public String toString() {
            return "pid=" + pid + " displayName=" + (displayName == null || displayName.isBlank()
                    ? "<空>" : displayName);
        }
    }
}
