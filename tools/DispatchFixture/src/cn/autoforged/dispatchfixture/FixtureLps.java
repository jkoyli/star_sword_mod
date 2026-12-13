package cn.autoforged.dispatchfixture;

import cpw.mods.modlauncher.serviceapi.ILaunchPluginService;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;

import java.util.EnumSet;

/**
 * 自注册 LPS：用于证明"打空后 LPS 即使还活着也不再改类"。
 *
 * <p>通过 {@code META-INF/services/cpw.mods.modlauncher.serviceapi.ILaunchPluginService}
 * 注册（ModLauncher 10 的包名是 {@code serviceapi}，不是旧的 {@code api}）。
 * 当前不做任何转换，因此被 hollow 后行为差只能从"自愈是否停止"观察。
 */
public final class FixtureLps implements ILaunchPluginService {
    @Override
    public String name() {
        return "dispatchfixture-lps";
    }

    @Override
    public EnumSet<Phase> handlesClass(Type cls, boolean isEmpty) {
        return EnumSet.noneOf(Phase.class);
    }

    @Override
    public boolean processClass(Phase phase, ClassNode classNode, Type cls) {
        return false;
    }
}
