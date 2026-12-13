package cn.autoforged.star_sword_mod_1785589476.client.gui;

import cn.autoforged.star_sword_mod_1785589476.client.ClientMechanicPresets;
import cn.autoforged.star_sword_mod_1785589476.client.ClientMechanicState;
import cn.autoforged.star_sword_mod_1785589476.client.ModKeybinds;
import cn.autoforged.star_sword_mod_1785589476.helper.CtrlPlane;
import cn.autoforged.star_sword_mod_1785589476.helper.MechanicRegistry;
import cn.autoforged.star_sword_mod_1785589476.helper.ModConstants;
import cn.autoforged.star_sword_mod_1785589476.networking.ModMessages;
import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.api.distmarker.OnlyIn;
import org.lwjgl.glfw.GLFW;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 星辉剑机制面板：一张独立的白底小卡片（HMCL 风格）。
 *
 * <p>只有一个模式：<b>游戏内模式</b>，按 M（默认）打开，值来自服务端权威快照
 * （{@link ClientMechanicState}），切换即时生效并可「删除存档项」。
 *
 * <p><b>2.3.11 起改为分组标签页</b>：注册表里 38 项按 {@link MechanicRegistry#groups()}
 * 分成 6 组，顶部用标签页切换，只显示当前组的行；子项按 {@code parent} 缩进显示。
 * 这样卡片高度不随项数增长（之前 25 行一路往下滚，父项与子项挤在一起看不出层级）。
 *
 * <p><b>2.4.0 起</b>：攻击/清场两组底部各多一小节「危险区」（红字标题 + 灰色副标），
 * 三条危险开关的说明在开启时画红、关闭时画灰；非 OP 时整行灰掉不可点，悬停提示「需要管理员权限」。
 */
@OnlyIn(Dist.CLIENT)
public class MechanicPanelScreen extends Screen {

    // ===================== 配色（ARGB） =====================
    private static final int VEIL = 0x26000000;
    private static final int SHADOW = 0x0D000000;
    private static final int CARD_BG = 0xFFFFFFFF;
    private static final int HEADER_BG = 0xFFF5F6F8;
    private static final int BORDER = 0xFFD8DCE3;
    private static final int ROW_HOVER = 0xFFF2F6FF;
    private static final int TITLE = 0xFF2B2F36;
    private static final int SUBTITLE = 0xFF8A9099;
    private static final int LABEL = 0xFF2B2F36;
    private static final int DESC = 0xFF8A9099;
    private static final int DISABLED = 0xFFB0B4BA;
    private static final int TRACK_ON = 0xFF2F6FD0;
    private static final int TRACK_OFF = 0xFFC9CDD4;
    private static final int TRACK_DISABLED = 0xFFE4E6EA;
    private static final int KNOB = 0xFFFFFFFF;
    private static final int TAG = 0xFFB07A2A;
    private static final int CLOSE_HOVER = 0xFFE8ECF2;
    private static final int RESET_BG = 0xFFF0F2F6;
    private static final int RESET_BG_HOVER = 0xFFE2E8F2;
    private static final int RESET_TEXT = 0xFF5A6472;
    private static final int TAB_BG = 0xFFF7F8FA;
    private static final int TAB_ACTIVE = 0xFF2F6FD0;
    private static final int TAB_HOVER = 0xFFE8EEF9;
    // 危险区：标题/打开态说明用红，关闭态说明仍用灰（提示后果）。
    private static final int DANGER_RED = 0xFFC0392B;
    private static final int DANGER_BG = 0xFFFDF1F0;
    private static final int DANGER_RULE = 0xFFE8B4AE;
    private static final int TOOLTIP_BG = 0xFF3A3F47;
    private static final int TOOLTIP_TEXT = 0xFFFFFFFF;

    // ===================== 尺寸 =====================
    private static final int CARD_W = 400;
    private static final int HEADER_H = 30;
    private static final int TAB_H = 20;
    private static final int ROW_H = 32;
    /** 数值行更高：名称+数值 / 说明 / 整宽滑杆 三行。 */
    private static final int NUM_ROW_H = 46;
    private static final int FOOTER_H = 18;
    private static final int SWITCH_W = 26;
    private static final int SWITCH_H = 12;
    private static final int RESET_W = 24;
    private static final int RESET_H = 12;
    /** 数值项滑杆：整行宽 - 左右各 12px。 */
    private static final int SLIDER_INSET = 12;
    private static final int SLIDER_H = 6;
    private static final int SLIDER_KNOB = 10;
    /** 子项左缩进（父项不缩进）。 */
    private static final int CHILD_INDENT = 12;
    /** 「危险区」小节标题行高（标题 + 一行副标）。 */
    private static final int DANGER_HEADER_H = 26;
    /** 危险行更高：名称 + 最多三行红色/灰色警示小字。 */
    private static final int DANGER_ROW_H = 48;
    /** 危险行说明最多折几行（多出来的截断，避免把下一行顶掉）。 */
    private static final int DANGER_DESC_LINES = 3;
    /** 折行宽度上限：面板固定 400 宽，但窄屏（320）下也不能溢出。 */
    private static final int DANGER_WRAP_MAX = 320;

    private final List<String> groups = new ArrayList<>();
    private final List<Row> rows = new ArrayList<>();
    /** 每行顶部相对内容顶端的偏移（长度 rows.size()+1）：数值行比布尔行高，必须累加。 */
    private int[] rowOffsets = new int[]{0};
    private String activeGroup;

    /**
     * 面板里的"一行"：要么是一个真实开关，要么是「危险区」小节标题（{@link #def} 为 {@code null}）。
     *
     * <p>小节标题不是开关，所以单独建一层行模型；用 {@code null} 占位可以避免在界面里再写一套
     * "第几行之后插入标题"的偏移算术——高度累加、命中判定、滚动都只认同一个 {@link #rowOffsets}。
     */
    private static final class Row {
        final MechanicRegistry.Def def;
        /** 标题行属于哪个分组（取副标用）；开关行为 {@code null}。 */
        final String headerGroup;

        private Row(MechanicRegistry.Def def, String headerGroup) {
            this.def = def;
            this.headerGroup = headerGroup;
        }

        static Row of(MechanicRegistry.Def def) {
            return new Row(def, null);
        }

        static Row header(String group) {
            return new Row(null, group);
        }

        boolean isHeader() {
            return this.def == null;
        }
    }

    private int cardX;
    private int cardY;
    private int cardH;
    private int contentTop;
    private int contentBottom;
    private int scrollOffset;
    private int refreshTicks;

    /** 拖拽中的数值项（拖动期间只更新本地预览，松手才发包，避免 80ms 限频把拖拽吞掉）。 */
    private String draggingId;
    private double draggingValue;
    /** 数值项的本地预览值：松手发包后保留到下一次快照回来，避免滑杆回跳一帧。 */
    private final Map<String, Double> numericPreview = new HashMap<>();
    /** 预览的剩余保活 tick（松手后约 1 秒），到点清掉，之后完全以服务端快照为准。 */
    private int previewTicks;

    /** 正在文本输入的数值项（血量/上限这类 0..2048 的值，滑杆调不准）。 */
    private String editingId;
    private final StringBuilder editBuffer = new StringBuilder();

    /** 按 M（默认键）打开。 */
    public MechanicPanelScreen() {
        super(Component.translatable("gui.star_sword_mod_1785589476.mech.title"));
    }

    @Override
    protected void init() {
        this.groups.clear();
        this.groups.addAll(MechanicRegistry.groups());
        if (this.activeGroup == null || !this.groups.contains(this.activeGroup)) {
            this.activeGroup = this.groups.isEmpty() ? null : this.groups.get(0);
        }
        this.rebuildRows();

        int wanted = HEADER_H + TAB_H + contentHeight() + FOOTER_H;
        this.cardH = Math.min(wanted, Math.max(160, this.height - 24));
        this.cardX = (this.width - CARD_W) / 2;
        this.cardY = (this.height - this.cardH) / 2;
        this.contentTop = this.cardY + HEADER_H + TAB_H;
        this.contentBottom = this.cardY + this.cardH - FOOTER_H;
        this.scrollOffset = 0;
        this.refreshTicks = 0;

        // 清掉上一局缓存，再从服务端拉权威值：面板不显示任何本地推断。
        ClientMechanicState.clear();
        // 控制面：打开面板时强制异步 dump 一次（不阻塞渲染线程），并按当前模式标记快照来源。
        CtrlPlane.refresh();
        ClientMechanicState.setOrigin(CtrlPlane.origin());
        if (this.minecraft.getConnection() != null) {
            ModMessages.sendMechanicSnapshotRequest();
        }
    }

    private void rebuildRows() {
        this.rows.clear();
        if (this.activeGroup != null) {
            boolean dangerHeaderAdded = false;
            for (MechanicRegistry.Def def : MechanicRegistry.ofGroup(this.activeGroup)) {
                // 危险区：同组里第一条危险项之前插一行小节标题（注册表里危险项排在组末尾）。
                if (def.isDangerous() && !dangerHeaderAdded) {
                    this.rows.add(Row.header(this.activeGroup));
                    dangerHeaderAdded = true;
                }
                this.rows.add(Row.of(def));
            }
        }
        // 逐行累加高度：数值行 46px（名称+数值 / 说明 / 整宽滑杆），布尔行 32px，危险行 48px，
        // 小节标题 26px。
        this.rowOffsets = new int[this.rows.size() + 1];
        for (int i = 0; i < this.rows.size(); i++) {
            this.rowOffsets[i + 1] = this.rowOffsets[i] + rowHeight(this.rows.get(i));
        }
        this.scrollOffset = 0;
    }

    private static int rowHeight(Row row) {
        if (row == null || row.isHeader()) {
            return DANGER_HEADER_H;
        }
        if (row.def.isDangerous()) {
            return DANGER_ROW_H;
        }
        return row.def.isNumeric() ? NUM_ROW_H : ROW_H;
    }

    /** 当前分组的总内容高度。 */
    private int contentHeight() {
        return this.rowOffsets[this.rowOffsets.length - 1];
    }

    @Override
    public void tick() {
        super.tick();
        // 与命令面板一致：剑不在手上就关闭。
        if (this.minecraft.player == null || !ModConstants.isHoldingSword(this.minecraft.player)) {
            this.onClose();
            return;
        }
        if (++this.refreshTicks >= 20) {
            this.refreshTicks = 0;
            // 控制面顶部行每秒刷新一次（异步 dump；不阻塞渲染线程）。
            CtrlPlane.refresh();
            if (this.minecraft.getConnection() != null) {
                ModMessages.sendMechanicSnapshotRequest();
            }
        }
        if (this.previewTicks > 0 && --this.previewTicks == 0) {
            // 预览过期：从现在起只认服务端快照（万一服务端拒绝了这次取值，界面也会自己纠正过来）。
            this.numericPreview.clear();
        }
    }

    // ===================== 输入 =====================

    /** 进入文本输入：把当前值装进缓冲区（不带宽度的整数部分）。 */
    private void beginEdit(MechanicRegistry.Def def) {
        this.editingId = def.id;
        this.editBuffer.setLength(0);
        this.editBuffer.append(formatPlain(this.numberValue(def)));
    }

    /** 提交文本输入：解析、夹到该声明区间、发包。 */
    private void commitEdit() {
        if (this.editingId == null) {
            return;
        }
        MechanicRegistry.Def def = MechanicRegistry.byId(this.editingId);
        String text = this.editBuffer.toString().trim();
        this.editingId = null;
        this.editBuffer.setLength(0);
        if (def == null || text.isEmpty()) {
            return;
        }
        double parsed;
        try {
            parsed = Double.parseDouble(text);
        } catch (NumberFormatException ignored) {
            return;
        }
        this.numericPreview.put(def.id, Mth.clamp(parsed, def.numMin, def.numMax));
        this.previewTicks = 20;
        ModMessages.sendMechanicSetNumber(def.id, Mth.clamp(parsed, def.numMin, def.numMax));
    }

    @Override
    public boolean charTyped(char codePoint, int modifiers) {
        if (this.editingId != null) {
            if ((codePoint >= (char) 48 && codePoint <= (char) 57) || codePoint == (char) 46) {
                if (this.editBuffer.length() < 8) {
                    this.editBuffer.append(codePoint);
                }
            }
            return true;
        }
        return super.charTyped(codePoint, modifiers);
    }

    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        if (this.editingId != null) {
            if (keyCode == GLFW.GLFW_KEY_BACKSPACE) {
                if (this.editBuffer.length() > 0) {
                    this.editBuffer.setLength(this.editBuffer.length() - 1);
                }
                return true;
            }
            if (keyCode == GLFW.GLFW_KEY_ENTER || keyCode == GLFW.GLFW_KEY_KP_ENTER) {
                this.commitEdit();
                return true;
            }
            if (keyCode == GLFW.GLFW_KEY_ESCAPE) {
                this.editingId = null;
                this.editBuffer.setLength(0);
                return true;
            }
            // 输入中吞掉其它按键（避免 WASD/E 触发游戏动作或关面板）。
            return true;
        }
        if (ModKeybinds.OPEN_MECHANIC_PANEL.getKey().getType() == InputConstants.Type.KEYSYM
                && ModKeybinds.OPEN_MECHANIC_PANEL.getKey().getValue() == keyCode) {
            this.onClose();
            return true;
        }
        return super.keyPressed(keyCode, scanCode, modifiers);
    }

    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        if (button != GLFW.GLFW_MOUSE_BUTTON_LEFT) {
            return super.mouseClicked(mouseX, mouseY, button);
        }
        // 标题栏右侧的关闭按钮。
        if (isInCloseButton(mouseX, mouseY)) {
            this.onClose();
            return true;
        }
        // 分组标签页。
        String tab = tabAt(mouseX, mouseY);
        if (tab != null) {
            this.activeGroup = tab;
            this.rebuildRows();
            return true;
        }
        int index = this.rowAt(mouseX, mouseY);
        if (index < 0) {
            return super.mouseClicked(mouseX, mouseY, button);
        }
        Row row = this.rows.get(index);
        if (row.isHeader()) {
            // 小节标题只是分隔，不响应点击。
            return true;
        }
        MechanicRegistry.Def def = row.def;
        if (isInResetButton(mouseX, mouseY, index)) {
            if (this.canEdit(def)) {
                // 删档同时把本地预设写成默认值：否则「删档回到默认 → 下次启动又被预设推回旧值」。
                applyDefault(def);
                ModMessages.sendMechanicReset(def.id);
            }
            return true;
        }
        if (!this.canEdit(def)) {
            return true;
        }
        if (def.isNumeric()) {
            if (def.isTextInput()) {
                if (isInSlider(mouseX, mouseY, index)) {
                    this.beginEdit(def);
                }
                return true;
            }
            if (isInSlider(mouseX, mouseY, index)) {
                this.draggingId = def.id;
                this.draggingValue = valueFromSlider(def, mouseX);
                this.applyNumber(def, this.draggingValue);
            }
            return true;
        }
        this.applyToggle(def, !this.value(def));
        return true;
    }

    @Override
    public boolean mouseDragged(double mouseX, double mouseY, int button, double dragX, double dragY) {
        if (this.draggingId != null && button == GLFW.GLFW_MOUSE_BUTTON_LEFT) {
            MechanicRegistry.Def def = MechanicRegistry.byId(this.draggingId);
            if (def != null) {
                this.draggingValue = valueFromSlider(def, mouseX);
                this.numericPreview.put(def.id, this.draggingValue);
            }
            return true;
        }
        return super.mouseDragged(mouseX, mouseY, button, dragX, dragY);
    }

    @Override
    public boolean mouseReleased(double mouseX, double mouseY, int button) {
        if (this.draggingId != null && button == GLFW.GLFW_MOUSE_BUTTON_LEFT) {
            MechanicRegistry.Def def = MechanicRegistry.byId(this.draggingId);
            double value = this.draggingValue;
            this.draggingId = null;
            if (def != null) {
                // 松手才发包：拖动期间每帧发包会被服务端的 80ms 写频限制丢掉大半。
                ModMessages.sendMechanicSetNumber(def.id, value);
                this.previewTicks = 20;
            }
            return true;
        }
        return super.mouseReleased(mouseX, mouseY, button);
    }

    /** 把鼠标位置换算成该项的数值（钳到区间并对齐步长）。 */
    private double valueFromSlider(MechanicRegistry.Def def, double mouseX) {
        int sx = this.cardX + SLIDER_INSET;
        int width = CARD_W - SLIDER_INSET * 2;
        double ratio = Mth.clamp((mouseX - sx) / (double) width, 0.0D, 1.0D);
        double raw = def.numMin + ratio * (def.numMax - def.numMin);
        double step = Math.max(def.numStep, 1.0E-6D);
        double snapped = Math.round(raw / step) * step;
        return Mth.clamp(snapped, def.numMin, def.numMax);
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double delta) {
        int maxScroll = Math.max(0, contentHeight() - (this.contentBottom - this.contentTop));
        this.scrollOffset = Mth.clamp(this.scrollOffset - (int) (delta * 12), 0, maxScroll);
        return true;
    }

    /** 改开关：发设值包（幂等，不是取反）。 */
    private void applyToggle(MechanicRegistry.Def def, boolean value) {
        ModMessages.sendMechanicSet(def.id, value);
    }

    /** 数值项：按下/拖动都只改本地预览，松手时才发包。 */
    private void applyNumber(MechanicRegistry.Def def, double value) {
        this.numericPreview.put(def.id, value);
    }

    /** 「删档」：把该项恢复成注册表默认值，同时写回本地预设。 */
    private void applyDefault(MechanicRegistry.Def def) {
        if (def.isNumeric()) {
            this.numericPreview.put(def.id, def.defaultNumber);
            ClientMechanicPresets.setNumber(def.id, def.defaultNumber);
            return;
        }
        ClientMechanicPresets.set(def.id, def.defaultValue);
    }

    /** 当前显示值：只认服务端快照。 */
    private boolean value(MechanicRegistry.Def def) {
        return ClientMechanicState.value(def.id);
    }

    /** 数值项的显示值：本地预览（拖动/刚松手）优先，否则取服务端快照。 */
    private double numberValue(MechanicRegistry.Def def) {
        Double preview = this.numericPreview.get(def.id);
        if (preview != null) {
            return preview;
        }
        return ClientMechanicState.number(def.id);
    }

    /** 数值行滑杆的左端与可见宽度（整行宽，左右各留 12px）。 */
    private int sliderX() {
        return this.cardX + SLIDER_INSET;
    }

    private int sliderWidth() {
        return CARD_W - SLIDER_INSET * 2;
    }

    /**
     * 以服务端下发的 editable 为准（未收到快照时一律灰掉）。
     *
     * <p>危险区三条额外要求 {@link CtrlPlane#gateAllows(String)}：native 模式下快照闸门为 false
     * 时面板也点不动；非 native 模式该闸门恒 true，保持原有权限判定。
     */
    private boolean canEdit(MechanicRegistry.Def def) {
        if (!ClientMechanicState.hasData() || !ClientMechanicState.editable(def.id)) {
            return false;
        }
        return !def.isDangerous() || CtrlPlane.gateAllows(def.id);
    }

    private boolean isInCloseButton(double x, double y) {
        int bx = this.cardX + CARD_W - 22;
        int by = this.cardY + 8;
        return x >= bx - 4 && x <= bx + 12 && y >= by - 4 && y <= by + 12;
    }

    /** 标签页命中：返回被点到的分组键，没点到返回 {@code null}。 */
    private String tabAt(double x, double y) {
        if (y < this.cardY + HEADER_H || y > this.cardY + HEADER_H + TAB_H) {
            return null;
        }
        int cursor = this.cardX + 8;
        for (String group : this.groups) {
            int width = this.font.width(tabTitle(group)) + 12;
            if (x >= cursor && x <= cursor + width) {
                return group;
            }
            cursor += width + 2;
        }
        return null;
    }

    private boolean isInResetButton(double x, double y, int index) {
        Row row = this.rows.get(index);
        if (row.isHeader()) {
            return false;
        }
        int rowY = this.contentTop - this.scrollOffset + this.rowOffsets[index];
        int height = rowHeight(row);
        if (rowY + height <= this.contentTop || rowY >= this.contentBottom) {
            return false;
        }
        int rx = resetX(index);
        int ry = rowY + (row.def.isNumeric() || row.def.isDangerous()
                ? 4 : (ROW_H - RESET_H) / 2);
        return x >= rx && x <= rx + RESET_W && y >= ry && y <= ry + RESET_H;
    }

    /** 数值行的滑杆热区（比可见横条高一些，方便点中）。 */
    private boolean isInSlider(double x, double y, int index) {
        Row row = this.rows.get(index);
        MechanicRegistry.Def def = row.def;
        if (def == null || !def.isNumeric()) {
            return false;
        }
        int rowY = this.contentTop - this.scrollOffset + this.rowOffsets[index];
        int sy = sliderY(rowY);
        return x >= this.cardX + 6 && x <= this.cardX + CARD_W - 6
                && y >= sy - 5 && y <= sy + SLIDER_H + 5;
    }

    /** 删除按钮横坐标：数值行把它放在第一行最右（滑杆在第三行，整行宽）。 */
    private int resetX(int index) {
        Row row = this.rows.get(index);
        MechanicRegistry.Def def = row.def;
        if (def != null && def.isNumeric()) {
            return this.cardX + CARD_W - 12 - RESET_W;
        }
        return this.cardX + CARD_W - 12 - SWITCH_W - 6 - RESET_W;
    }

    /** 数值行滑杆的纵坐标（第三行，行高 46）。 */
    private int sliderY(int rowY) {
        return rowY + NUM_ROW_H - 14;
    }

    private int rowAt(double mouseX, double mouseY) {
        if (mouseX < this.cardX || mouseX > this.cardX + CARD_W
                || mouseY < this.contentTop || mouseY >= this.contentBottom) {
            return -1;
        }
        int offset = (int) (mouseY - this.contentTop + this.scrollOffset);
        for (int i = 0; i < this.rows.size(); i++) {
            if (offset >= this.rowOffsets[i] && offset < this.rowOffsets[i + 1]) {
                return i;
            }
        }
        return -1;
    }

    // ===================== 绘制 =====================

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        graphics.fill(0, 0, this.width, this.height, VEIL);
        this.drawShadow(graphics);

        graphics.fill(this.cardX, this.cardY, this.cardX + CARD_W, this.cardY + this.cardH, CARD_BG);
        this.drawBorder(graphics, this.cardX, this.cardY, CARD_W, this.cardH, BORDER);

        // 标题栏。
        graphics.fill(this.cardX + 1, this.cardY + 1, this.cardX + CARD_W - 1,
                this.cardY + HEADER_H, HEADER_BG);
        graphics.fill(this.cardX + 1, this.cardY + HEADER_H - 1, this.cardX + CARD_W - 1,
                this.cardY + HEADER_H, BORDER);
        graphics.drawString(this.font, this.title, this.cardX + 12, this.cardY + 6, TITLE, false);
        graphics.drawString(this.font,
                Component.translatable("gui.star_sword_mod_1785589476.mech.subtitle"),
                this.cardX + 12, this.cardY + 17, SUBTITLE, false);

        // 控制面状态行（顶部，右对齐）：control=native(pid=…, at=…)|degraded|java-fallback。
        int controlRight = this.cardX + CARD_W - 34;
        int controlMax = Math.max(60, controlRight
                - (this.cardX + 12 + this.font.width(this.title) + 12));
        String control = "control=" + CtrlPlane.describeControl();
        if (this.font.width(control) > controlMax) {
            control = this.font.plainSubstrByWidth(control, Math.max(20, controlMax - 4)) + "…";
        }
        graphics.drawString(this.font, control,
                controlRight - this.font.width(control), this.cardY + 6, SUBTITLE, false);

        int closeX = this.cardX + CARD_W - 22;
        int closeY = this.cardY + 8;
        boolean closeHover = isInCloseButton(mouseX, mouseY);
        if (closeHover) {
            graphics.fill(closeX - 4, closeY - 4, closeX + 12, closeY + 12, CLOSE_HOVER);
        }
        graphics.drawString(this.font, "×", closeX, closeY, closeHover ? TITLE : SUBTITLE, false);

        this.drawTabs(graphics, mouseX, mouseY);
        this.drawRows(graphics, mouseX, mouseY);
        // 危险区：非 OP 悬停在灰掉的三条上时，明确告诉玩家"为什么点不动"。
        if (this.lockedDangerousAt(mouseX, mouseY) != null) {
            this.drawDangerTooltip(graphics, mouseX, mouseY);
        }

        // 底部提示。
        Component hint = Component.translatable("gui.star_sword_mod_1785589476.mech.hint");
        graphics.drawString(this.font, hint,
                this.cardX + (CARD_W - this.font.width(hint)) / 2,
                this.cardY + this.cardH - FOOTER_H + 2, SUBTITLE, false);

        super.render(graphics, mouseX, mouseY, partialTick);
    }

    private void drawTabs(GuiGraphics graphics, int mouseX, int mouseY) {
        int top = this.cardY + HEADER_H;
        graphics.fill(this.cardX + 1, top, this.cardX + CARD_W - 1, top + TAB_H, TAB_BG);
        int cursor = this.cardX + 8;
        for (String group : this.groups) {
            Component title = tabTitle(group);
            int width = this.font.width(title) + 12;
            boolean active = group.equals(this.activeGroup);
            boolean hover = mouseX >= cursor && mouseX <= cursor + width
                    && mouseY >= top && mouseY <= top + TAB_H;
            if (active) {
                graphics.fill(cursor, top + 2, cursor + width, top + TAB_H - 2, TAB_ACTIVE);
                graphics.drawString(this.font, title, cursor + 6, top + 6, 0xFFFFFFFF, false);
            } else {
                if (hover) {
                    graphics.fill(cursor, top + 2, cursor + width, top + TAB_H - 2, TAB_HOVER);
                }
                graphics.drawString(this.font, title, cursor + 6, top + 6, SUBTITLE, false);
            }
            cursor += width + 2;
        }
        graphics.fill(this.cardX + 1, top + TAB_H, this.cardX + CARD_W - 1, top + TAB_H + 1, BORDER);
    }

    private void drawRows(GuiGraphics graphics, int mouseX, int mouseY) {
        int baseY = this.contentTop - this.scrollOffset;
        graphics.enableScissor(this.cardX + 1, this.contentTop,
                this.cardX + CARD_W - 1, this.contentBottom);
        for (int i = 0; i < this.rows.size(); i++) {
            Row row = this.rows.get(i);
            int height = rowHeight(row);
            int y = baseY + this.rowOffsets[i];
            if (y + height > this.contentTop && y < this.contentBottom) {
                if (row.isHeader()) {
                    this.drawDangerHeader(graphics, y, row.headerGroup);
                    continue;
                }
                MechanicRegistry.Def def = row.def;
                boolean hovered = mouseX >= this.cardX + 1 && mouseX <= this.cardX + CARD_W - 1
                        && mouseY >= Math.max(y, this.contentTop)
                        && mouseY < Math.min(y + height, this.contentBottom);
                boolean editable = this.canEdit(def);
                boolean value = this.value(def);
                boolean known = ClientMechanicState.hasData();
                boolean numeric = def.isNumeric();
                boolean dangerous = def.isDangerous();

                if (hovered && editable) {
                    graphics.fill(this.cardX + 1, y, this.cardX + CARD_W - 1, y + height,
                            dangerous ? DANGER_BG : ROW_HOVER);
                }

                boolean child = def.parent != null;
                int textX = this.cardX + 12 + (child ? CHILD_INDENT : 0);
                Component name = Component.translatable(nameKey(def.id));
                int nameColor = known && !editable ? DISABLED
                        : (dangerous && value ? DANGER_RED : LABEL);
                graphics.drawString(this.font, name, textX, y + 4, nameColor, false);

                if (def.kind == MechanicRegistry.Kind.BOOL_GLOBAL) {
                    graphics.drawString(this.font,
                            Component.translatable("gui.star_sword_mod_1785589476.mech.global_tag"),
                            textX + this.font.width(name) + 6, y + 5, TAG, false);
                }
                if (child) {
                    // 子项标记：左侧一小段竖线，表示"它属于上一行的父项"。
                    graphics.fill(this.cardX + 8, y + 4, this.cardX + 9, y + height - 4, BORDER);
                }
                if (dangerous) {
                    // 危险区标记：左侧一条红色竖线（无论开关状态都画，位置一眼可见）。
                    graphics.fill(this.cardX + 8, y + 4, this.cardX + 9, y + height - 4, DANGER_RULE);
                }

                if (dangerous) {
                    // 红色 / 灰色小字：开启时红色（警示后果），关闭时灰色（提示后果）。
                    int descWidth = CARD_W - 24 - RESET_W - 12;
                    List<String> lines = wrapDangerText(
                            Component.translatable(descKey(def.id)).getString(), descWidth);
                    int descColor = known && !editable ? DISABLED : (value ? DANGER_RED : DESC);
                    for (int line = 0; line < lines.size(); line++) {
                        graphics.drawString(this.font, lines.get(line), textX,
                                y + 4 + this.font.lineHeight + 3 + line * this.font.lineHeight,
                                descColor, false);
                    }
                } else {
                    // 说明占第二行；数值行的第三行留给整宽滑杆，所以取值文字放在第一行右侧。
                    int descWidth = CARD_W - 24 - RESET_W - 12 - (child ? CHILD_INDENT : 0);
                    String desc = Component.translatable(descKey(def.id)).getString();
                    graphics.drawString(this.font,
                            this.font.plainSubstrByWidth(desc, descWidth),
                            textX, y + 4 + this.font.lineHeight + 3,
                            known && !editable ? DISABLED : DESC, false);
                }

                this.drawReset(graphics, mouseX, mouseY, i, y, def, editable);

                if (numeric) {
                    if (def.isTextInput()) {
                        // 自由输入型（血量/上限）：第三行画一个输入框，点它进入编辑。
                        this.drawTextInput(graphics, y, def, known, editable);
                    } else {
                        // 取值文字：第一行右端、删档按钮左边，靠右对齐。
                        String valueText = displayNumber(def, this.numberValue(def));
                        int valueX = resetX(i) - 6 - this.font.width(valueText);
                        graphics.drawString(this.font, valueText, valueX, y + 5,
                                known && !editable ? DISABLED : TRACK_ON, false);
                        this.drawSlider(graphics, y, def, this.numberValue(def), known, editable);
                    }
                } else {
                    int switchY = dangerous ? y + 4 : y + (ROW_H - SWITCH_H) / 2;
                    this.drawSwitch(graphics, this.cardX + CARD_W - 12 - SWITCH_W,
                            switchY, value, known, editable);
                }
            }
        }
        graphics.disableScissor();
    }

    /** 「危险区」小节标题：红字标题 + 一行灰色副标（各分组各一句）。 */
    private void drawDangerHeader(GuiGraphics graphics, int y, String group) {
        graphics.fill(this.cardX + 1, y, this.cardX + CARD_W - 1, y + DANGER_HEADER_H, DANGER_BG);
        graphics.fill(this.cardX + 1, y, this.cardX + CARD_W - 1, y + 1, DANGER_RULE);
        Component title = Component.translatable("gui.star_sword_mod_1785589476.mech.danger.section");
        graphics.drawString(this.font, title, this.cardX + 12, y + 4, DANGER_RED, false);
        Component subtitle = Component.translatable(
                "gui.star_sword_mod_1785589476.mech.danger.subtitle." + group);
        graphics.drawString(this.font,
                this.font.plainSubstrByWidth(subtitle.getString(), CARD_W - 24),
                this.cardX + 12, y + 4 + this.font.lineHeight + 2, SUBTITLE, false);

        // 危险区闸门来源：native 模式标 gate=native，其余（含 degraded）标 fallback。
        boolean nativeGate = CtrlPlane.isNative();
        Component gate = Component.literal(nativeGate ? "gate=native" : "fallback");
        graphics.drawString(this.font, gate,
                this.cardX + CARD_W - 12 - this.font.width(gate), y + 4,
                nativeGate ? TAG : SUBTITLE, false);
    }

    /**
     * 危险行说明的折行：与离线断言用的是<b>同一个</b>纯函数
     * （{@code DispatchPolicy.Danger.fitLines}），所以"320px 不溢出"这句话是可验证的。
     *
     * <p>超过 {@link #DANGER_DESC_LINES} 行就截断并在末行加省略号——危险行更高，但也不能无限长。
     */
    private List<String> wrapDangerText(String text, int widthPx) {
        int usable = Math.max(40, Math.min(widthPx, DANGER_WRAP_MAX));
        List<String> lines = cn.autoforged.star_sword_mod_1785589476.dispatch.DispatchPolicy
                .Danger.fitLines(text, usable, ch -> this.font.width(String.valueOf(ch)));
        if (lines.size() > DANGER_DESC_LINES) {
            List<String> shortened = new ArrayList<>(lines.subList(0, DANGER_DESC_LINES));
            int last = DANGER_DESC_LINES - 1;
            shortened.set(last, shortened.get(last) + "…");
            return shortened;
        }
        return lines;
    }

    /** 鼠标悬停的"危险项但不可点"行；没有返回 {@code null}。 */
    private MechanicRegistry.Def lockedDangerousAt(double mouseX, double mouseY) {
        int index = this.rowAt(mouseX, mouseY);
        if (index < 0) {
            return null;
        }
        Row row = this.rows.get(index);
        if (row.isHeader() || !row.def.isDangerous() || !ClientMechanicState.hasData()) {
            return null;
        }
        return this.canEdit(row.def) ? null : row.def;
    }

    /** 非 OP 悬停提示：说明该行为什么灰掉（"需要管理员权限"）。 */
    private void drawDangerTooltip(GuiGraphics graphics, int mouseX, int mouseY) {
        Component text = Component.translatable(
                "gui.star_sword_mod_1785589476.mech.danger.op_needed");
        int width = this.font.width(text);
        int x = Mth.clamp(mouseX + 8, this.cardX + 2, this.cardX + CARD_W - width - 10);
        int y = Mth.clamp(mouseY - 14, this.cardY + 2, this.cardY + this.cardH - 14);
        graphics.fill(x - 3, y - 3, x + width + 3, y + this.font.lineHeight + 3, TOOLTIP_BG);
        graphics.drawString(this.font, text, x, y, TOOLTIP_TEXT, false);
    }

    /** 每行右侧的「删除存档项」小按钮：布尔行竖直居中，数值行贴第一行顶部。 */
    private void drawReset(GuiGraphics graphics, int mouseX, int mouseY, int index, int rowY,
                           MechanicRegistry.Def def, boolean editable) {
        int rx = resetX(index);
        int ry = rowY + (def.isNumeric() || def.isDangerous() ? 4 : (ROW_H - RESET_H) / 2);
        boolean hover = isInResetButton(mouseX, mouseY, index);
        boolean usable = editable;
        graphics.fill(rx, ry, rx + RESET_W, ry + RESET_H,
                usable && hover ? RESET_BG_HOVER : RESET_BG);
        Component label = Component.translatable("gui.star_sword_mod_1785589476.mech.reset");
        graphics.drawString(this.font, label,
                rx + (RESET_W - this.font.width(label)) / 2, ry + 2,
                usable ? RESET_TEXT : DISABLED, false);
    }

    /** 自由输入型数值行：一个带边框的输入框；编辑中显示缓冲区与光标。 */
    private void drawTextInput(GuiGraphics graphics, int rowY, MechanicRegistry.Def def,
                               boolean known, boolean editable) {
        int x = this.cardX + 12;
        int w = CARD_W - 24;
        int y = rowY + NUM_ROW_H - 20;
        int h = 14;
        boolean editing = def.id.equals(this.editingId);
        boolean usable = known && editable;
        graphics.fill(x, y, x + w, y + h, usable ? 0xFFFBFCFE : 0xFFF5F6F8);
        this.drawBorder(graphics, x, y, w, h, editing ? TRACK_ON : BORDER);
        String text = editing ? this.editBuffer + "|" : displayNumber(def, this.numberValue(def));
        int color = !known || !usable ? DISABLED : (editing ? TRACK_ON : LABEL);
        graphics.drawString(this.font, text, x + 6, y + 3, color, false);
    }

    /** 不带单位的整数文本（进入编辑时填进缓冲区）。 */
    private static String formatPlain(double value) {
        if (value == Math.rint(value) && Math.abs(value) < 1.0E9D) {
            return String.valueOf((long) value);
        }
        return String.format(java.util.Locale.ROOT, "%.1f", value);
    }

    /** 数值行滑杆：整行宽轨道 + 蓝色已选段 + 白色圆点；无权时整条灰掉。 */
    private void drawSlider(GuiGraphics graphics, int rowY, MechanicRegistry.Def def,
                            double value, boolean known, boolean editable) {
        int sx = sliderX();
        int width = sliderWidth();
        int sy = sliderY(rowY);
        boolean usable = known && editable;
        double span = Math.max(def.numMax - def.numMin, 1.0E-6D);
        double ratio = Mth.clamp((value - def.numMin) / span, 0.0D, 1.0D);
        int fillWidth = (int) Math.round(ratio * width);

        graphics.fill(sx, sy, sx + width, sy + SLIDER_H, usable ? TRACK_OFF : TRACK_DISABLED);
        if (fillWidth > 0) {
            graphics.fill(sx, sy, sx + fillWidth, sy + SLIDER_H, usable ? TRACK_ON : TRACK_DISABLED);
        }
        if (!usable) {
            return;
        }
        int knobX = sx + Mth.clamp(fillWidth - SLIDER_KNOB / 2, 0, width - SLIDER_KNOB);
        int knobY = sy + (SLIDER_H - SWITCH_H) / 2;
        graphics.fill(knobX + 1, knobY, knobX + SLIDER_KNOB - 1, knobY + SWITCH_H, KNOB);
        graphics.fill(knobX, knobY + 1, knobX + SLIDER_KNOB, knobY + SWITCH_H - 1, KNOB);
    }
    /** HMCL 风格开关：圆角用「上下各缩 1px 的两层矩形」近似。 */
    private void drawSwitch(GuiGraphics graphics, int x, int y, boolean on, boolean known, boolean editable) {
        boolean usable = known && editable;
        int track = !known ? TRACK_DISABLED : (on ? TRACK_ON : TRACK_OFF);
        if (!editable) {
            track = TRACK_DISABLED;
        }
        graphics.fill(x + 1, y, x + SWITCH_W - 1, y + SWITCH_H, track);
        graphics.fill(x, y + 1, x + SWITCH_W, y + SWITCH_H - 1, track);
        if (!usable) {
            return;
        }
        int knobX = on ? x + SWITCH_W - SWITCH_H + 1 : x + 1;
        int knobY = y + 1;
        int knobSize = SWITCH_H - 2;
        graphics.fill(knobX + 1, knobY, knobX + knobSize - 1, knobY + knobSize, KNOB);
        graphics.fill(knobX, knobY + 1, knobX + knobSize, knobY + knobSize - 1, KNOB);
    }

    private void drawShadow(GuiGraphics graphics) {
        for (int i = 1; i <= 3; i++) {
            graphics.fill(this.cardX - i, this.cardY + i, this.cardX + CARD_W + i,
                    this.cardY + this.cardH + i, SHADOW);
        }
    }

    private void drawBorder(GuiGraphics graphics, int x, int y, int w, int h, int color) {
        graphics.fill(x, y, x + w, y + 1, color);
        graphics.fill(x, y + h - 1, x + w, y + h, color);
        graphics.fill(x, y, x + 1, y + h, color);
        graphics.fill(x + w - 1, y, x + w, y + h, color);
    }

    private Component tabTitle(String group) {
        return Component.translatable("gui.star_sword_mod_1785589476.mech.group." + group);
    }

    /** 数值显示：整数值不带小数点；三选一的"档位项"直接显示档名。 */
    private static String displayNumber(MechanicRegistry.Def def, double value) {
        int code = (int) Math.round(value);
        String label = switch (def.id) {
            case "attack_remove_depth" -> switch (code) {
                case 1 -> "hardRemove";
                case 2 -> "清列表";
                default -> "普通remove";
            };
            case "attack_write_layer" -> switch (code) {
                case 1 -> "只写同步键";
                case 2 -> "只调 setHealth";
                default -> "自动三层";
            };
            case "attack_root_sever_mode" -> switch (code) {
                case 0 -> "只报告";
                case 1 -> "执行断根";
                default -> "执行断根";
            };
            case "attack_zeroing_mode" -> switch (code) {
                case 1 -> "只写血量";
                case 2 -> "只清通道";
                default -> "写血+清通道";
            };
            default -> null;
        };
        if (label != null) {
            return label;
        }
        String number = value == Math.rint(value) && Math.abs(value) < 1.0E9D
                ? String.valueOf((long) value)
                : String.format(java.util.Locale.ROOT, "%.1f", value);
        return number + " " + Component.translatable(unitKey(def.id)).getString();
    }

    private static String nameKey(String id) {
        return "gui.star_sword_mod_1785589476.mech." + id;
    }

    private static String descKey(String id) {
        return "gui.star_sword_mod_1785589476.mech." + id + ".desc";
    }

    private static String unitKey(String id) {
        return "gui.star_sword_mod_1785589476.mech." + id + ".unit";
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }
}
