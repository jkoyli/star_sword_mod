package cn.autoforged.star_sword_mod_1785589476.editor;

import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JCheckBox;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JSpinner;
import javax.swing.SpinnerNumberModel;
import java.awt.BorderLayout;
import java.awt.Component;
import java.awt.Container;
import java.awt.Dimension;
import java.awt.Font;

/**
 * 一行开关：左侧控件，右侧两行文字（名字 + 人话说明），整行悬停都显示详细说明。
 *
 * <p>控件按类型分叉：开关是勾选框，数值项（范围半径/投射物溅射）是数字框
 * （{@link JSpinner}，区间与步长来自 {@link SettingsCatalog.Def}）。
 *
 * <p>照搬自 stardome-editor 的 {@code FieldRow} 的三条经验（美术部分不要）：
 * <ul>
 *   <li>两行文字：第一行是技术名字，第二行是给普通玩家的人话说明；详细原理放悬停气泡，
 *       不占版面；</li>
 *   <li>行高由字体算，不写死像素（写死会把汉字下半截裁掉）；</li>
 *   <li>把气泡热区扩到整行（递归给缺 tooltip 的子组件补上），而不是只有那个小圈。</li>
 * </ul>
 */
final class SettingRow extends JPanel {

    private final SettingsCatalog.Def def;
    private final JCheckBox box;
    private final JSpinner spinner;

    SettingRow(SettingsCatalog.Def def, Object value) {
        this.def = def;
        setLayout(new BorderLayout(8, 0));
        setOpaque(false);
        setAlignmentX(Component.LEFT_ALIGNMENT);
        // 子项缩进：父项关掉时子项仍然可以单独勾选（父子是"集"，不是"与"）。
        int indent = def.parent == null ? 6 : 6 + 16;
        setBorder(BorderFactory.createEmptyBorder(4, indent, 4, 6));

        if (def.numeric) {
            this.box = null;
            this.spinner = new JSpinner(new SpinnerNumberModel(
                    SettingsFile.asDouble(value, def.numDefault), def.numMin, def.numMax, def.numStep));
            this.spinner.setEditor(new JSpinner.NumberEditor(this.spinner, "0.##"));
            this.spinner.setPreferredSize(new Dimension(64, 22));
            add(this.spinner, BorderLayout.WEST);
        } else {
            this.spinner = null;
            this.box = new JCheckBox();
            this.box.setOpaque(false);
            this.box.setSelected(SettingsFile.asBoolean(value, def.defaultValue));
            this.box.setFont(this.box.getFont().deriveFont(Font.PLAIN, 12f));
            add(this.box, BorderLayout.WEST);
        }

        JPanel text = new JPanel();
        text.setOpaque(false);
        text.setLayout(new BoxLayout(text, BoxLayout.Y_AXIS));

        JLabel title = new JLabel(def.title + (def.needsOp ? "　（需 op2）" : ""));
        title.setFont(title.getFont().deriveFont(Font.BOLD, 13f));
        title.setAlignmentX(Component.LEFT_ALIGNMENT);
        title.setBorder(BorderFactory.createEmptyBorder(0, 0, 1, 0));

        JLabel plain = new JLabel(def.plain);
        plain.setFont(plain.getFont().deriveFont(Font.PLAIN, 11f));
        plain.setForeground(new java.awt.Color(0x6E6E6E));
        plain.setAlignmentX(Component.LEFT_ALIGNMENT);

        text.add(title);
        text.add(plain);
        text.add(Box.createVerticalStrut(1));
        add(text, BorderLayout.CENTER);

        Dimension size = new Dimension(Integer.MAX_VALUE,
                title.getPreferredSize().height + plain.getPreferredSize().height + 12);
        setMaximumSize(size);
        setPreferredSize(size);

        // 整行热区：把详细说明补到所有还没有 tooltip 的子组件上。
        applyTooltip(this, def.detail);
    }

    private static void applyTooltip(Component component, String html) {
        if (component == null) {
            return;
        }
        if (component instanceof JComponent jc && jc.getToolTipText() == null) {
            jc.setToolTipText(html);
        }
        if (component instanceof Container container) {
            for (Component child : container.getComponents()) {
                applyTooltip(child, html);
            }
        }
    }

    SettingsCatalog.Def def() {
        return def;
    }

    /** 当前值：开关是 Boolean，数值项是 Double。 */
    Object value() {
        if (def.numeric) {
            Object raw = spinner.getValue();
            return raw instanceof Number n ? (Object) n.doubleValue() : (Object) def.numDefault;
        }
        return box.isSelected();
    }

    /** 回填值（读文件 / 切换实例时用）。 */
    void setValue(Object value) {
        if (def.numeric) {
            spinner.setValue(SettingsFile.asDouble(value, def.numDefault));
        } else {
            box.setSelected(SettingsFile.asBoolean(value, def.defaultValue));
        }
    }

    boolean isSelected() {
        return SettingsFile.asBoolean(value(), def.defaultValue);
    }

    void setSelected(boolean value) {
        setValue(value);
    }

    /** 全服项在编辑器里也允许先调（真正的 op 校验在进服后由服务端做）。 */
    @Override
    public void setEnabled(boolean enabled) {
        super.setEnabled(enabled);
        if (box != null) {
            box.setEnabled(enabled);
        }
        if (spinner != null) {
            spinner.setEnabled(enabled);
        }
    }
}
