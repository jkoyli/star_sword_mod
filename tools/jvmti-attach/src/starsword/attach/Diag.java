package starsword.attach;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.UndeclaredThrowableException;

/**
 * 异常诊断小工具：把反射调用链里的包装异常剥开，并输出"类型 + 消息"的可读文本。
 *
 * <h2>为什么单独一个类</h2>
 * <p>attach API 全部走反射，真正的失败原因被塞在
 * {@link InvocationTargetException} 的 cause 里。如果只打外层异常，日志会清一色是
 * {@code InvocationTargetException}，看不出到底是"目标不存在"、"权限不足"还是
 * "jdk.attach 模块缺失"。本工具的所有失败路径都要求"日志说清原因"，所以统一在这里剥包装。
 *
 * <p>纯 JDK，无第三方依赖。
 */
public final class Diag {

    private Diag() {
    }

    /** 剥掉反射/代理引入的包装异常，返回最里层能解释原因的异常（null 安全）。 */
    public static Throwable unwrap(Throwable throwable) {
        Throwable current = throwable;
        int guard = 0;
        while (current != null && guard++ < 16) {
            if (current instanceof InvocationTargetException ite && ite.getCause() != null) {
                current = ite.getCause();
                continue;
            }
            if (current instanceof UndeclaredThrowableException ute && ute.getCause() != null) {
                current = ute.getCause();
                continue;
            }
            break;
        }
        return current;
    }

    /** 异常的全限定类名；null 返回 {@code "null"}。 */
    public static String type(Throwable throwable) {
        return throwable == null ? "null" : throwable.getClass().getName();
    }

    /** 异常消息；没有消息时返回空串。 */
    public static String message(Throwable throwable) {
        if (throwable == null) {
            return "";
        }
        String message = throwable.getMessage();
        return message == null ? "" : message;
    }

    /**
     * 一行式描述：{@code 类型: 消息 | cause=类型: 消息 | ...}，最多 4 层。
     *
     * <p>只用于日志/诊断文本，不做控制流判断。
     */
    public static String describe(Throwable throwable) {
        if (throwable == null) {
            return "null";
        }
        StringBuilder builder = new StringBuilder();
        Throwable current = throwable;
        int depth = 0;
        while (current != null && depth++ < 4) {
            if (builder.length() > 0) {
                builder.append(" | cause=");
            }
            builder.append(type(current));
            String message = message(current);
            if (!message.isBlank()) {
                builder.append(": ").append(message.replace('\r', ' ').replace('\n', ' '));
            }
            Throwable next = current.getCause();
            if (next == current) {
                break;
            }
            current = next;
        }
        return builder.toString();
    }
}
