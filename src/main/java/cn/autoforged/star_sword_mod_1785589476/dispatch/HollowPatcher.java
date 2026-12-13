package cn.autoforged.star_sword_mod_1785589476.dispatch;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * 打空一个类的方法体：<b>整类、所有方法</b>（构造器/类初始化器/abstract/native/synthetic-bridge 除外）。
 *
 * <p>规则与“那把武器”一致：不改字段、不改签名、不改继承，只把方法体换成按返回类型的默认值。
 * 产出后必须过 {@link HollowStructure#sameStructure}，不通过就拒绝执行——redefine 不允许增删方法，
 * 结构变了会被 JVM 直接拒绝，甚至把目标类留在半坏状态。
 *
 * <p>纯 ASM + JDK；不加载目标类、不执行目标代码。
 */
public final class HollowPatcher {

    private HollowPatcher() {
    }

    /** 一次打空的结果。 */
    public static final class PatchResult {
        public final boolean ok;
        public final byte[] bytes;
        public final int methods;
        public final String reason;

        private PatchResult(boolean ok, byte[] bytes, int methods, String reason) {
            this.ok = ok;
            this.bytes = bytes;
            this.methods = methods;
            this.reason = reason;
        }

        static PatchResult ok(byte[] bytes, int methods) {
            return new PatchResult(true, bytes, methods, "ok");
        }

        static PatchResult fail(String reason) {
            return new PatchResult(false, null, 0, reason);
        }
    }

    /** 只统计可打空的方法数（dryrun 用），不产出字节。 */
    public static int countMethods(byte[] original) {
        if (original == null) {
            return 0;
        }
        try {
            ClassNode node = read(original);
            int count = 0;
            for (MethodNode method : node.methods) {
                if (hollowable(method)) {
                    count++;
                }
            }
            return count;
        } catch (Throwable throwable) {
            return 0;
        }
    }

    /** 生成打空字节；任何失败都返回 {@link PatchResult#ok} 为 false 的结果，绝不抛异常。 */
    public static PatchResult patch(Class<?> target, byte[] original) {
        if (target == null) {
            return PatchResult.fail("target-null");
        }
        return patch(target.getClassLoader(), original);
    }

    /**
     * 只按字节生成打空结果（B3 预生成用：目标类可能尚未加载，没有 {@code Class}）。
     *
     * <p>方法体被换成"返回默认值"后没有分支/合并点，{@code COMPUTE_FRAMES} 很少需要解析
     * 其它类型；解析失败时按 {@code java/lang/Object} 兜底，因此 {@code loader} 允许为 null
     * （bootstrap）。产出仍必须过 {@link HollowStructure#sameStructure}。
     */
    public static PatchResult patch(ClassLoader loader, byte[] original) {
        if (original == null || original.length < 10) {
            return PatchResult.fail("no-class-bytes");
        }
        try {
            ClassNode node = read(original);
            int methods = 0;
            for (MethodNode method : node.methods) {
                if (!hollowable(method)) {
                    continue;
                }
                hollow(method);
                methods++;
            }
            if (methods == 0) {
                return PatchResult.fail("no-methods");
            }
            ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS) {
                @Override
                protected String getCommonSuperClass(String type1, String type2) {
                    try {
                        Class<?> left = Class.forName(type1.replace('/', '.'), false, loader);
                        Class<?> right = Class.forName(type2.replace('/', '.'), false, loader);
                        if (left.isAssignableFrom(right)) {
                            return type1;
                        }
                        if (right.isAssignableFrom(left)) {
                            return type2;
                        }
                        if (left.isInterface() || right.isInterface()) {
                            return "java/lang/Object";
                        }
                        do {
                            left = left.getSuperclass();
                        } while (left != null && !left.isAssignableFrom(right));
                        return left == null ? "java/lang/Object" : left.getName().replace('.', '/');
                    } catch (Throwable throwable) {
                        return "java/lang/Object";
                    }
                }
            };
            node.accept(writer);
            byte[] patched = writer.toByteArray();
            if (!HollowStructure.sameStructure(original, patched)) {
                return PatchResult.fail("structure-changed");
            }
            return PatchResult.ok(patched, methods);
        } catch (Throwable throwable) {
            return PatchResult.fail("patch-exception:" + throwable.getClass().getSimpleName()
                    + (throwable.getMessage() == null ? "" : ":" + throwable.getMessage()));
        }
    }

    private static ClassNode read(byte[] bytes) {
        ClassNode node = new ClassNode(Opcodes.ASM9);
        new ClassReader(bytes).accept(node, 0);
        return node;
    }

    /** `<init>`/`<clinit>`、abstract/native、synthetic/bridge 一律不动。 */
    private static boolean hollowable(MethodNode method) {
        if (method == null || method.name == null) {
            return false;
        }
        if ("<init>".equals(method.name) || "<clinit>".equals(method.name)) {
            return false;
        }
        int access = method.access;
        if ((access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0) {
            return false;
        }
        if ((access & Opcodes.ACC_SYNTHETIC) != 0 || (access & Opcodes.ACC_BRIDGE) != 0) {
            return false;
        }
        return true;
    }

    /** 方法体 → 返回类型默认值。 */
    private static void hollow(MethodNode method) {
        InsnList instructions = new InsnList();
        Type returnType = Type.getReturnType(method.desc);
        switch (returnType.getSort()) {
            case Type.VOID -> instructions.add(new InsnNode(Opcodes.RETURN));
            case Type.BOOLEAN, Type.BYTE, Type.CHAR, Type.SHORT, Type.INT -> {
                instructions.add(new InsnNode(Opcodes.ICONST_0));
                instructions.add(new InsnNode(Opcodes.IRETURN));
            }
            case Type.FLOAT -> {
                instructions.add(new InsnNode(Opcodes.FCONST_0));
                instructions.add(new InsnNode(Opcodes.FRETURN));
            }
            case Type.LONG -> {
                instructions.add(new InsnNode(Opcodes.LCONST_0));
                instructions.add(new InsnNode(Opcodes.LRETURN));
            }
            case Type.DOUBLE -> {
                instructions.add(new InsnNode(Opcodes.DCONST_0));
                instructions.add(new InsnNode(Opcodes.DRETURN));
            }
            default -> {
                instructions.add(new InsnNode(Opcodes.ACONST_NULL));
                instructions.add(new InsnNode(Opcodes.ARETURN));
            }
        }
        method.instructions = instructions;
        method.tryCatchBlocks = new java.util.ArrayList<>();
        method.localVariables = null;
        method.visibleLocalVariableAnnotations = null;
        method.invisibleLocalVariableAnnotations = null;
        method.maxStack = 0;
        method.maxLocals = 0;
    }
}
