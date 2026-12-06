/**
 * 面板布局示意（离线画图，不是游戏内截图）。
 *
 * <p>用途：在不开游戏的情况下确认 2.3.11 的新布局——400 宽卡片、20px 分组标签页、
 * 32px 行高、子项缩进 12px + 左侧竖线、数值行右侧滑杆。所有尺寸/颜色直接照抄
 * {@code MechanicPanelScreen} 的常量，改动那边时这里也要跟着改。
 *
 * <p>运行：javac -d build/tools-test tools/PanelLayoutPreview.java
 * → java -cp build/tools-test PanelLayoutPreview
 */
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.File;

/** 纯 AWT 画布示意。 */
public final class PanelLayoutPreview {

    private static final int VEIL = 0x26;
    private static final Color CARD_BG = new Color(0xFFFFFF);
    private static final Color HEADER_BG = new Color(0xF5F6F8);
    private static final Color BORDER = new Color(0xD8DCE3);
    private static final Color TITLE = new Color(0x2B2F36);
    private static final Color SUBTITLE = new Color(0x8A9099);
    private static final Color LABEL = new Color(0x2B2F36);
    private static final Color DESC = new Color(0x8A9099);
    private static final Color TRACK_ON = new Color(0x2F6FD0);
    private static final Color TRACK_OFF = new Color(0xC9CDD4);
    private static final Color TAB_BG = new Color(0xF7F8FA);
    private static final Color TAB_ACTIVE = new Color(0x2F6FD0);
    private static final Color RESET_BG = new Color(0xF0F2F6);
    private static final Color RESET_TEXT = new Color(0x5A6472);
    private static final Color TAG = new Color(0xB07A2A);
    private static final Color ROW_HOVER = new Color(0xF2F6FF);

    private static final int CARD_W = 400;
    private static final int HEADER_H = 30;
    private static final int TAB_H = 20;
    private static final int ROW_H = 32;
    private static final int NUM_ROW_H = 46;
    private static final int FOOTER_H = 18;
    private static final int SWITCH_W = 26;
    private static final int SWITCH_H = 12;
    private static final int RESET_W = 24;
    private static final int RESET_H = 12;
    private static final int SLIDER_INSET = 12;
    private static final int SLIDER_H = 6;
    private static final int SLIDER_KNOB = 10;
    private static final int CHILD_INDENT = 12;

    private PanelLayoutPreview() {
    }

    public static void main(String[] args) throws Exception {
        int width = 700;
        int height = 470;
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);

        // 背景：假装是游戏画面（这里用渐变代替，示意"只叠一层很淡的纱"）。
        g.setPaint(new java.awt.GradientPaint(0, 0, new Color(0x6C8EBF), 0, height, new Color(0x2B3A55)));
        g.fillRect(0, 0, width, height);
        g.setColor(new Color(0, 0, 0, VEIL));
        g.fillRect(0, 0, width, height);

        // 数值行 46px、布尔行 32px：卡片高度必须按行高累加，不能乘 ROW_H。
        int rows = 6;
        int contentH = 3 * ROW_H + 3 * NUM_ROW_H;
        int cardH = HEADER_H + TAB_H + contentH + FOOTER_H;
        int cardX = (width - CARD_W) / 2;
        int cardY = (height - cardH) / 2;

        // 阴影 + 卡片 + 边框
        g.setColor(new Color(0, 0, 0, 13));
        for (int i = 1; i <= 3; i++) {
            g.fillRoundRect(cardX - i, cardY + i, CARD_W + i * 2, cardH + i, 4, 4);
        }
        g.setColor(CARD_BG);
        g.fillRoundRect(cardX, cardY, CARD_W, cardH, 4, 4);
        g.setColor(BORDER);
        g.drawRoundRect(cardX, cardY, CARD_W, cardH, 4, 4);

        Font base = new Font("Microsoft YaHei", Font.PLAIN, 12);
        Font bold = base.deriveFont(Font.BOLD);

        // 标题栏
        g.setColor(HEADER_BG);
        g.fillRect(cardX + 1, cardY + 1, CARD_W - 2, HEADER_H - 2);
        g.setColor(BORDER);
        g.drawLine(cardX + 1, cardY + HEADER_H - 1, cardX + CARD_W - 1, cardY + HEADER_H - 1);
        g.setFont(bold);
        g.setColor(TITLE);
        g.drawString("机制面板", cardX + 12, cardY + 19);
        g.setFont(base);
        g.setColor(SUBTITLE);
        g.drawString("点击任意一行切换开关，立即生效", cardX + 12, cardY + 27);
        g.setColor(SUBTITLE);
        g.drawString("×", cardX + CARD_W - 26, cardY + 20);

        // 标签页：6 组，当前组为「清场」
        String[] groups = {"防御", "攻击", "清场", "血量", "清零", "校验"};
        int top = cardY + HEADER_H;
        g.setColor(TAB_BG);
        g.fillRect(cardX + 1, top, CARD_W - 2, TAB_H);
        int cursor = cardX + 8;
        for (String group : groups) {
            int tabW = g.getFontMetrics().stringWidth(group) + 12;
            boolean active = "攻击".equals(group);
            if (active) {
                g.setColor(TAB_ACTIVE);
                g.fillRoundRect(cursor, top + 2, tabW, TAB_H - 4, 3, 3);
                g.setColor(Color.WHITE);
            } else {
                g.setColor(SUBTITLE);
            }
            g.drawString(group, cursor + 6, top + 15);
            cursor += tabW + 2;
        }
        g.setColor(BORDER);
        g.drawLine(cardX + 1, top + TAB_H, cardX + CARD_W - 1, top + TAB_H);

        // 行：清场组，含父项、3 个子项、1 个数值子项、1 个全服子项
        String[][] rowDefs = {
                {"全部伤害类型轮打", "每次挥砍追加 30 种伤害源，破「免疫某类伤害」", "parent", "off"},
                {"死亡锁", "目标被限伤/复活后仍每 tick 补刀，直到真死", "parent", "off"},
                {"星辉伤害", "关掉后不走伤害管道，只剩下面的直写", "parent", "on"},
                {"星辉伤害值", "0 = 满额（一击必杀）；1–2048 = 固定伤害", "child-text", "0"},
                {"剑攻击力", "星辉剑本身的攻击力（物品 ATTRIBUTE），换手即摘除", "parent-text", "2048"},
                {"范围半径", "Shift+右键的作用半径：打多远/扫多远/吸多远", "parent-number", "128"},
        };
        int y = top + TAB_H;
        for (int i = 0; i < rowDefs.length; i++) {
            String name = rowDefs[i][0];
            String desc = rowDefs[i][1];
            String kind = rowDefs[i][2];
            String value = rowDefs[i][3];
            boolean child = kind.startsWith("child");
            boolean numeric = kind.endsWith("number");
            boolean textInput = kind.endsWith("text");
            int rowH = (numeric || textInput) ? NUM_ROW_H : ROW_H;
            int textX = cardX + 12 + (child ? CHILD_INDENT : 0);

            if (i == 1) {
                g.setColor(ROW_HOVER);
                g.fillRect(cardX + 1, y, CARD_W - 2, rowH);
            }
            if (child) {
                g.setColor(BORDER);
                g.fillRect(cardX + 8, y + 4, 1, rowH - 8);
            }
            g.setFont(base);
            g.setColor(LABEL);
            g.drawString(name, textX, y + 13);
            if (kind.endsWith("global")) {
                g.setColor(TAG);
                g.drawString("全服", textX + g.getFontMetrics().stringWidth(name) + 6, y + 13);
            }
            g.setColor(DESC);
            g.setFont(base.deriveFont(11f));
            g.drawString(desc, textX, y + 25);
            g.setFont(base);

            // 删档：布尔行居中（开关左边），数值行贴第一行右端。
            int resetX = (numeric || textInput)
                    ? cardX + CARD_W - 12 - RESET_W
                    : cardX + CARD_W - 12 - SWITCH_W - 6 - RESET_W;
            int resetY = y + ((numeric || textInput) ? 4 : (ROW_H - RESET_H) / 2);
            g.setColor(RESET_BG);
            g.fillRoundRect(resetX, resetY, RESET_W, RESET_H, 3, 3);
            g.setColor(RESET_TEXT);
            g.setFont(base.deriveFont(10f));
            g.drawString("删档", resetX + 3, resetY + 9);
            g.setFont(base);

            if (textInput) {
                int boxX = cardX + 12;
                int boxW = CARD_W - 24;
                int boxY = y + NUM_ROW_H - 20;
                g.setColor(new Color(0xFBFCFE));
                g.fillRoundRect(boxX, boxY, boxW, 14, 3, 3);
                g.setColor(TRACK_ON);
                g.drawRoundRect(boxX, boxY, boxW, 14, 3, 3);
                g.setColor(LABEL);
                g.drawString(value + " 点", boxX + 6, boxY + 10);
            } else if (numeric) {
                // 取值文字：第一行右端、删档左边。
                String valueText = value.matches("\\d+") ? value + " 格" : value;
                g.setColor(TRACK_ON);
                g.drawString(valueText, resetX - 6 - g.getFontMetrics().stringWidth(valueText), y + 13);
                // 第三行：整宽滑杆。
                int sliderX = cardX + SLIDER_INSET;
                int sliderW = CARD_W - SLIDER_INSET * 2;
                int sliderY = y + NUM_ROW_H - 14;
                g.setColor(TRACK_OFF);
                g.fillRoundRect(sliderX, sliderY, sliderW, SLIDER_H, 3, 3);
                g.setColor(TRACK_ON);
                g.fillRoundRect(sliderX, sliderY, 8, SLIDER_H, 3, 3);
                g.setColor(Color.WHITE);
                g.fillOval(sliderX + 3, sliderY - 3, SLIDER_KNOB, SWITCH_H);
                g.setColor(BORDER);
                g.drawOval(sliderX + 3, sliderY - 3, SLIDER_KNOB, SWITCH_H);
            } else {
                int switchX = cardX + CARD_W - 12 - SWITCH_W;
                int switchY = y + (ROW_H - SWITCH_H) / 2;
                boolean on = "on".equals(value);
                g.setColor(on ? TRACK_ON : TRACK_OFF);
                g.fillRoundRect(switchX, switchY, SWITCH_W, SWITCH_H, SWITCH_H, SWITCH_H);
                g.setColor(Color.WHITE);
                int knobX = on ? switchX + SWITCH_W - SWITCH_H + 1 : switchX + 1;
                g.fillOval(knobX, switchY + 1, SWITCH_H - 2, SWITCH_H - 2);
            }
            y += rowH;
        }
        // 底部提示
        g.setColor(SUBTITLE);
        g.setFont(base.deriveFont(11f));
        String hint = "左键切换 · Esc 或按键关闭";
        g.drawString(hint, cardX + (CARD_W - g.getFontMetrics().stringWidth(hint)) / 2,
                cardY + cardH - FOOTER_H + 12);

        g.dispose();
        File out = new File("build/panel-layout-preview.png");
        javax.imageio.ImageIO.write(image, "png", out);
        System.out.println("[preview] " + out.getAbsolutePath() + "  " + width + "x" + height);
    }
}
