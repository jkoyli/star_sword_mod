package cn.autoforged.star_sword_mod_1785589476.sever;

/**
 * 断根模块的日志出口（<b>纯 JDK 接口</b>，不引用任何 Minecraft / 模组类型）。
 *
 * <p>为什么单独抽一层：{@link SeverScan} / {@link SeverSurgery} 要能脱离游戏做离线自测，
 * 不能直接依赖模组的 {@code ModLog}（那会拉进 log4j / Minecraft 类型）。运行时由
 * {@code SeverEngine} 注入一个写 {@code ModLog} 的实现；离线自测注入捕获实现。
 *
 * <p>日志分级沿用 agent 版断根工具的口径：{@code INFO / WARN / ERROR / HIT}。
 * 所有方法都必须<b>吞异常</b>：日志写失败不能反过来炸掉攻击主流程。
 */
public interface SeverLog {

    void info(String message);

    void warn(String message);

    void error(String message);

    /** 命中（能到达目标实体的静态容器）专用级别，便于 grep。 */
    void hit(String message);

    /** 什么都不做的实现（单测 / 不需要日志时使用）。 */
    SeverLog NONE = new SeverLog() {
        @Override
        public void info(String message) {
        }

        @Override
        public void warn(String message) {
        }

        @Override
        public void error(String message) {
        }

        @Override
        public void hit(String message) {
        }
    };
}
