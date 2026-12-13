package cn.autoforged.star_sword_mod_1785589476.dispatch;

import cn.autoforged.star_sword_mod_1785589476.helper.ModLog;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * {@code /starsword dispatch ...}：管理员定向处置入口。
 *
 * <p>权限：OP level 4。所有执行路径默认关闭：没有 {@code --confirm} 的命令只打印计划，
 * 不打字节、不入队。计划与执行都必须能回答"打了哪个 jar / 哪些类 / 多少方法 / 哪些失败"。
 */
public final class DispatchCommand {

    private DispatchCommand() {
    }

    /** 生产环境不注册的测试后门开关：只有显式 -Dstar_sword.dispatch.testload=true 才开。 */
    public static final String PROP_TEST_LOAD = "star_sword.dispatch.testload";

    public static LiteralArgumentBuilder<CommandSourceStack> build() {
        LiteralArgumentBuilder<CommandSourceStack> root = Commands.literal("dispatch")
                .requires(source -> source.hasPermission(4))
                .executes(context -> help(context.getSource()))
                .then(Commands.literal("list")
                        .executes(context -> list(context.getSource(), ""))
                        .then(Commands.argument("filter", StringArgumentType.greedyString())
                                .executes(context -> list(context.getSource(),
                                        StringArgumentType.getString(context, "filter")))))
                .then(Commands.literal("status")
                        .executes(context -> status(context.getSource())))
                .then(Commands.literal("hollow")
                        .then(Commands.argument("args", StringArgumentType.greedyString())
                                .executes(context -> hollow(context.getSource(),
                                        StringArgumentType.getString(context, "args")))))
                .then(Commands.literal("swapcontainer")
                        .then(Commands.argument("args", StringArgumentType.greedyString())
                                .executes(context -> swapContainer(context.getSource(),
                                        StringArgumentType.getString(context, "args")))));
        if (testLoadEnabled()) {
            // 默认不注册：任意 Class.forName + 静态方法反射是测试后门，生产命令面不提供。
            // 只有验收专用服显式 -Dstar_sword.dispatch.testload=true 时才挂上，help 也不显示。
            root.then(Commands.literal("loadclass")
                    .then(Commands.argument("args", StringArgumentType.greedyString())
                            .executes(context -> loadClass(context.getSource(),
                                    StringArgumentType.getString(context, "args")))));
        }
        return root;
    }

    /** 测试后门是否开启（默认 false）。 */
    public static boolean testLoadEnabled() {
        return Boolean.getBoolean(PROP_TEST_LOAD);
    }

    private static int help(CommandSourceStack source) {
        java.util.List<String> lines = new java.util.ArrayList<>(List.of(
                "dispatch 管理员定向处置（默认关；无 --confirm 只出计划；只对本次进程生效）",
                "/starsword dispatch list [--jar <sha|path>]",
                "/starsword dispatch hollow <jar-sha|jar-path> [--prefix p] [--dryrun] [--confirm] [--force]",
                "/starsword dispatch hollow --classes a,b,c [--dryrun] [--confirm] [--force]",
                "/starsword dispatch swapcontainer <--entities|--sections> [--dryrun] [--confirm]",
                "/starsword dispatch status"));
        if (testLoadEnabled()) {
            lines.add("/starsword dispatch loadclass <binary-class> [static-method]"
                    + "（仅 -D" + PROP_TEST_LOAD + "=true 时注册）");
        }
        for (String line : lines) {
            send(source, line);
            ModLog.log(ModLog.AGENT, "dispatch.help | " + line);
        }
        return 1;
    }

    private static int list(CommandSourceStack source, String filter) {
        List<TargetPicker.JarGroup> groups = TargetPicker.groups();
        String needle = stripFlag(filter, "--jar");
        if (needle != null && !needle.isBlank()) {
            TargetPicker.JarGroup picked = TargetPicker.pickJar(needle);
            if (picked == null) {
                send(source, "dispatch.list 无匹配来源：--jar " + needle);
                return 0;
            }
            groups = List.of(picked);
        }
        send(source, "dispatch.list 候选来源=" + groups.size()
                + "（已排除平台类/我方类；路径 + SHA-256）");
        for (TargetPicker.JarGroup group : groups) {
            String line = group.displayPath()
                    + " sha256=" + DispatchPolicy.shortSha(group.sha256)
                    + " 类数=" + (group.totalClasses < 0 ? "?" : group.totalClasses)
                    + " 已加载=" + group.classes.size();
            send(source, line);
            ModLog.log(ModLog.AGENT, "dispatch.list " + line);
        }
        return groups.isEmpty() ? 0 : 1;
    }

    private static int status(CommandSourceStack source) {
        for (String line : DispatchEngine.statusLines()) {
            send(source, line);
            ModLog.log(ModLog.AGENT, "dispatch.status | " + line);
        }
        return 1;
    }

    private static int hollow(CommandSourceStack source, String raw) {
        Parsed parsed = Parsed.parse(raw, true);
        if (parsed.error != null) {
            send(source, "dispatch.hollow 参数错误：" + parsed.error);
            return 0;
        }
        String target;
        List<Class<?>> candidates;
        String loadPath = null;
        String loadSha = null;
        if (parsed.classes != null) {
            TargetPicker.ClassPick pick = TargetPicker.pickClasses(parsed.classes);
            candidates = pick.accepted;
            target = "classes:" + parsed.classes;
            for (String rejected : pick.rejected) {
                send(source, "dispatch.hollow reject " + rejected);
            }
        } else if (parsed.target != null) {
            TargetPicker.JarGroup group = TargetPicker.pickJar(parsed.target);
            if (group == null) {
                send(source, "dispatch.hollow 未找到目标来源（需已加载类）：" + parsed.target);
                return 0;
            }
            candidates = group.classes;
            target = group.displayPath() + " sha256=" + DispatchPolicy.shortSha(group.sha256);
            loadPath = group.path;
            loadSha = group.sha256;
            send(source, "dispatch.hollow 目标=" + target + " 候选类=" + candidates.size());
        } else {
            send(source, "dispatch.hollow 缺少 jar 路径/SHA 或 --classes");
            return 0;
        }

        DispatchEngine.Plan plan = DispatchEngine.plan(candidates, parsed.prefix, parsed.force);
        for (String rejected : plan.rejected) {
            send(source, "dispatch.hollow 跳过 " + rejected);
        }
        if (parsed.force) {
            send(source, "dispatch.hollow 警告：--force 允许处置 launch 服务实现，可能破坏启动管线");
            ModLog.log(ModLog.AGENT, "dispatch.hollow warn force=1 launch-service-allowed");
        }
        String planLine = "dispatch.hollow 将打空 " + plan.classes() + " 类 / " + plan.methods
                + " 方法" + (parsed.prefix == null ? "" : " prefix=" + parsed.prefix)
                + (parsed.force ? " force=1" : "");
        send(source, planLine);
        ModLog.log(ModLog.AGENT, "dispatch.hollow plan target=" + DispatchPolicy.describeTarget(target)
                + " classes=" + plan.classes() + " methods=" + plan.methods
                + " skipped=" + plan.rejected.size() + " prefix=" + parsed.prefix
                + " force=" + (parsed.force ? 1 : 0));
        if (!DispatchPolicy.mayExecute(parsed.confirm, parsed.dryRun)) {
            send(source, parsed.dryRun
                    ? "dispatch.hollow dryrun：未写任何字节（--dryrun）"
                    : "dispatch.hollow 未加 --confirm：仅计划，未写任何字节");
            return 1;
        }
        if (plan.classes() == 0) {
            send(source, "dispatch.hollow 计划为空，不执行");
            return 0;
        }
        int job = DispatchEngine.enqueue(target, plan.accepted, parsed.force, loadPath, loadSha);
        send(source, "dispatch.hollow 已入队 job=" + job
                + "；执行后重启服务器可恢复，查看 /starsword dispatch status");
        return 1;
    }

    private static int swapContainer(CommandSourceStack source, String raw) {
        Parsed parsed = Parsed.parse(raw, false);
        if (parsed.error != null) {
            send(source, "dispatch.swapcontainer 参数错误：" + parsed.error);
            return 0;
        }
        boolean entities = parsed.entities;
        boolean sections = parsed.sections;
        if (entities == sections) {
            send(source, "dispatch.swapcontainer 需要且只能指定 --entities 或 --sections");
            return 0;
        }
        String target = entities ? "entities" : "sections";
        String plan = "dispatch.swapcontainer 将重建 " + target
                + "（共享结构；其它模组看到新容器；重启恢复）";
        send(source, plan);
        ModLog.log(ModLog.AGENT, "dispatch.swapcontainer plan target=" + target);
        if (!DispatchPolicy.mayExecute(parsed.confirm, parsed.dryRun)) {
            send(source, parsed.dryRun
                    ? "dispatch.swapcontainer dryrun：未交换（--dryrun）"
                    : "dispatch.swapcontainer 未加 --confirm：仅计划，未交换");
            return 1;
        }
        ContainerSwap.Result result = entities
                ? ContainerSwap.swapEntities(source.getServer())
                : ContainerSwap.swapSections(source.getServer());
        send(source, "dispatch.swapcontainer target=" + target + " ok=" + (result.ok ? 1 : 0)
                + " detail=" + result.detail);
        return result.ok ? 1 : 0;
    }

    private static int loadClass(CommandSourceStack source, String raw) {
        // 双重门：即使命令被别处手动注册，未开门控也直接拒绝。
        if (!testLoadEnabled()) {
            send(source, "dispatch.loadclass 未启用（需要 -D" + PROP_TEST_LOAD + "=true）");
            return 0;
        }
        String[] tokens = raw == null ? new String[0] : raw.trim().split("\\s+");
        if (tokens.length == 0 || tokens[0].isBlank()) {
            send(source, "dispatch.loadclass 用法：<binary-class> [static-method]");
            return 0;
        }
        String binaryName = tokens[0];
        String methodName = tokens.length > 1 ? tokens[1] : null;
        try {
            ClassLoader loader = DispatchEngine.activeLoader();
            Class<?> type = Class.forName(binaryName, true, loader);
            String codeSource = "?";
            try {
                var domain = type.getProtectionDomain();
                codeSource = domain == null || domain.getCodeSource() == null
                        || domain.getCodeSource().getLocation() == null ? "?" : String.valueOf(
                        domain.getCodeSource().getLocation());
            } catch (Throwable ignored) {
                // 只是诊断字段
            }
            String line = "dispatch.loadclass class=" + binaryName + " loaded=1"
                    + " loader=" + loader.getClass().getName() + " codeSource=" + codeSource;
            ModLog.log(ModLog.AGENT, line);
            send(source, line);
            if (methodName != null) {
                java.lang.reflect.Method method = type.getMethod(methodName);
                Object result = method.invoke(null);
                String resultLine = "dispatch.loadclass invoke=" + methodName
                        + " result=" + result + " (正常应为非空/42；打空后为 0/null)";
                ModLog.log(ModLog.AGENT, resultLine);
                send(source, resultLine);
            }
            return 1;
        } catch (Throwable throwable) {
            String line = "dispatch.loadclass class=" + binaryName + " ok=0 error=" + throwable;
            ModLog.log(ModLog.AGENT, line);
            send(source, line);
            return 0;
        }
    }

    private static String stripFlag(String raw, String flag) {
        if (raw == null) {
            return "";
        }
        String value = raw.trim();
        if (value.startsWith(flag)) {
            return value.substring(flag.length()).trim();
        }
        return value;
    }

    private static void send(CommandSourceStack source, String line) {
        source.sendSuccess(() -> Component.literal(line), false);
    }

    /** hollow/swapcontainer 的极简参数解析：不引入新依赖，也不支持通配符。 */
    private static final class Parsed {
        String target;
        String classes;
        String prefix;
        boolean confirm;
        boolean dryRun;
        boolean force;
        boolean entities;
        boolean sections;
        String error;

        static Parsed parse(String raw, boolean requireTarget) {
            Parsed out = new Parsed();
            if (raw == null || raw.isBlank()) {
                out.error = "空参数";
                return out;
            }
            List<String> tokens = tokenize(raw);
            for (int i = 0; i < tokens.size(); i++) {
                String token = tokens.get(i);
                switch (token) {
                    case "--confirm" -> out.confirm = true;
                    case "--dryrun" -> out.dryRun = true;
                    case "--force" -> out.force = true;
                    case "--entities" -> out.entities = true;
                    case "--sections" -> out.sections = true;
                    case "--classes" -> {
                        if (i + 1 >= tokens.size()) {
                            out.error = "--classes 缺少值";
                            return out;
                        }
                        out.classes = tokens.get(++i);
                    }
                    case "--prefix" -> {
                        if (i + 1 >= tokens.size()) {
                            out.error = "--prefix 缺少值";
                            return out;
                        }
                        out.prefix = tokens.get(++i);
                    }
                    default -> {
                        if (token.startsWith("--")) {
                            out.error = "未知参数 " + token;
                            return out;
                        }
                        if (out.target == null) {
                            out.target = token;
                        } else {
                            out.error = "多余参数 " + token;
                            return out;
                        }
                    }
                }
            }
            if (requireTarget && out.target == null && out.classes == null) {
                out.error = "缺少 jar 路径/SHA 或 --classes";
            }
            return out;
        }

        private static List<String> tokenize(String raw) {
            List<String> out = new ArrayList<>();
            StringBuilder current = new StringBuilder();
            boolean quoted = false;
            for (int i = 0; i < raw.length(); i++) {
                char c = raw.charAt(i);
                if (c == '"') {
                    quoted = !quoted;
                    continue;
                }
                if (!quoted && Character.isWhitespace(c)) {
                    if (current.length() > 0) {
                        out.add(current.toString());
                        current.setLength(0);
                    }
                    continue;
                }
                current.append(c);
            }
            if (current.length() > 0) {
                out.add(current.toString());
            }
            return out;
        }
    }
}
