package cn.autoforged.star_sword_mod_1785589476.policyeditor;

import cn.autoforged.star_sword_mod_1785589476.policy.PolicyCatalog;
import cn.autoforged.star_sword_mod_1785589476.policy.PolicyDocument;
import cn.autoforged.star_sword_mod_1785589476.policy.PolicyDocument.PolicyError;
import cn.autoforged.star_sword_mod_1785589476.policy.PolicyResolver;
import cn.autoforged.star_sword_mod_1785589476.policy.PolicyStore;
import cn.autoforged.star_sword_mod_1785589476.policy.PolicySwitch;

import javax.swing.AbstractCellEditor;
import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.ButtonGroup;
import javax.swing.DefaultListModel;
import javax.swing.JButton;
import javax.swing.JComboBox;
import javax.swing.JFileChooser;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JRadioButton;
import javax.swing.JScrollPane;
import javax.swing.JSplitPane;
import javax.swing.JTabbedPane;
import javax.swing.JTable;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.ListSelectionModel;
import javax.swing.SwingUtilities;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import javax.swing.table.AbstractTableModel;
import javax.swing.table.DefaultTableCellRenderer;
import javax.swing.table.TableCellEditor;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.GridLayout;
import java.awt.Toolkit;
import java.awt.datatransfer.StringSelection;
import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 最小但完整的策略编辑器主窗口。
 *
 * <p>六个页签：档位 / 开关总表 / 第三档 / targets / 启动参数 / 诊断。
 * 所有开关行都从 {@link PolicyCatalog} 读取；本类不硬编码第二份默认值或档位。
 * 只读写 {@code <gameDir>/config/star_sword/*}，绝不碰 {@code mods/*.jar}
 * （第三档页只“列目录 + 算哈希”，jar 内容一个字节都不改）。
 */
public final class PolicyEditorFrame extends JFrame {

    public static final String TAB_MODE = "档位";
    public static final String TAB_SWITCHES = "开关总表";
    public static final String TAB_THIRD_TIER = "第三档";
    public static final String TAB_TARGETS = "targets";
    public static final String TAB_STARTUP = "启动参数";
    public static final String TAB_DIAGNOSTICS = "诊断";
    /** 页签顺序（测试直接断言；UI 也按同一顺序构建）。 */
    public static final List<String> TAB_TITLES = List.of(
            TAB_MODE, TAB_SWITCHES, TAB_THIRD_TIER, TAB_TARGETS, TAB_STARTUP, TAB_DIAGNOSTICS);

    /** P3-E 后果段落（逐字固定；与第三档确认框共用同一个常量）。 */
    public static final String THIRD_TIER_CONSEQUENCE = ModsScanner.CONSEQUENCE_TEXT;

    private static final Color BG = Color.WHITE;
    private static final Color MUTED = new Color(0x6E6E6E);
    private static final Color ACCENT = new Color(0x2F6FD0);
    private static final Color WARN = new Color(0x9A6A00);
    private static final Color ERROR = new Color(0xB03A2E);
    private static final String FOLLOW_MODE = "（跟随档位）";

    private Path gameDir;
    /** 非空时策略 JSON 使用该路径（模组目录下的 config/star_sword/policy.json）。 */
    private Path policyFileOverride;
    private PolicyFiles files;
    private PolicyDocument document;
    private PolicyResolver.Result resolved;
    private TrustFile trust;
    private boolean brokenFile;
    private String loadError = "";
    private boolean refreshing;

    private final JTabbedPane tabs = new JTabbedPane();
    private final JLabel status = new JLabel(" ");
    private final JLabel loadNotice = new JLabel(" ");
    private final JButton saveButton = new JButton("保存");

    private final JTextField gameDirField = new JTextField();
    private final ButtonGroup modeGroup = new ButtonGroup();
    private final List<JRadioButton> modeButtons = new ArrayList<>();
    private final JTextArea deltaArea = new JTextArea();
    private JLabel purgeCardWarning;

    private final SwitchTableModel switchModel = new SwitchTableModel();
    private final JTable switchTable = new JTable(switchModel);
    private final JTextArea switchDetail = new JTextArea();

    private final JTextArea targetsArea = new JTextArea();
    private final JLabel targetsStatus = new JLabel(" ");
    private final DefaultListModel<TrustFile.Entry> trustModel = new DefaultListModel<>();
    private final JList<TrustFile.Entry> trustList = new JList<>(trustModel);
    private final JTextField trustPath = new JTextField();
    private final JTextField trustSha = new JTextField();
    private final JTextField trustNote = new JTextField();
    private final JLabel trustStatus = new JLabel(" ");
    private JLabel targetsBlockCard;

    private final ModsTableModel modsModel = new ModsTableModel();
    private final JTable modsTable = new JTable(modsModel);
    private final JLabel modsStatus = new JLabel(" ");
    private final JLabel modsCounts = new JLabel(" ");
    private final JTextArea interceptedArea = new JTextArea();
    private JPanel interceptedCard;
    private JButton cancelBlacklistButton;
    private JButton addBlacklistButton;
    private JButton selectAllUnauthorizedButton;
    private JButton startBlockButton;
    private JButton undoBlockButton;
    private List<ModsScanner.ModJar> modsJars = List.of();
    private boolean thirdTierActive;

    private final JTextArea startupArea = new JTextArea();
    private final JTextField startupOptions = new JTextField();
    private final JLabel startupNotes = new JLabel(" ");
    private final JTextArea diagnosticsArea = new JTextArea();

    public PolicyEditorFrame(Path gameDir) {
        super(PolicyEditorMain.TITLE);
        setDefaultCloseOperation(EXIT_ON_CLOSE);
        getContentPane().setBackground(BG);
        setLayout(new BorderLayout());
        setSize(new Dimension(1060, 760));
        setMinimumSize(new Dimension(860, 620));
        setLocationRelativeTo(null);

        add(buildHeader(), BorderLayout.NORTH);
        add(buildTabs(), BorderLayout.CENTER);
        add(buildFooter(), BorderLayout.SOUTH);

        loadGameDir(gameDir == null ? Path.of(".") : gameDir);
        SwingUtilities.invokeLater(this::warnIfBrokenOnStart);
    }

    public Path gameDir() {
        return gameDir;
    }

    // ===================== 数据 =====================

    private void loadGameDir(Path dir) {
        this.gameDir = (dir == null ? Path.of(".") : dir).toAbsolutePath().normalize();
        if (policyFileOverride == null) {
            Path modsPolicy = PolicyStore.policyFileInModsDir(
                    PolicyEditorMain.modsDirForEditor(gameDir));
            if (Files.isRegularFile(modsPolicy)) {
                policyFileOverride = modsPolicy;
            }
        }
        this.files = policyFileOverride == null
                ? new PolicyFiles(gameDir)
                : new PolicyFiles(gameDir, policyFileOverride);
        this.gameDirField.setText(gameDir.toString());
        EditorPrefs.saveGameDir(gameDir);
        reloadFromDisk(false);
    }

    /**
     * 主界面按钮：在“模组所在目录（mods）”创建 {@code config/star_sword}，并把策略 JSON 定位到
     * {@code <mods>/config/star_sword/policy.json}。已有 policy.json 不覆盖，只切换并加载。
     */
    private void createModsConfigFolder() {
        Path modsDir = PolicyEditorMain.modsDirForEditor(gameDir);
        if (modsDir == null) {
            showError("无法确定模组目录", new IllegalStateException(
                    "找不到编辑器 jar 所在目录；请用 policy-editor.cmd 启动，或设置 -Dstar_sword.mods.dir"));
            return;
        }
        Path targetDir = modsDir.resolve(PolicyFiles.CONFIG_DIR).normalize();
        Path targetFile = targetDir.resolve(PolicyFiles.POLICY_FILE).normalize();
        try {
            Files.createDirectories(targetDir);
        } catch (IOException error) {
            showError("无法创建配置文件夹", error);
            return;
        }
        // 当前游戏目录是系统目录/无效，而 jar 在 <gameDir>/mods 时，顺手把游戏目录纠正为其父目录。
        boolean fixGameDir = (PolicyEditorMain.isWindowsSystemDir(gameDir)
                || !PolicyFiles.checkGameDir(gameDir).ok())
                && modsDir.getFileName() != null
                && "mods".equalsIgnoreCase(modsDir.getFileName().toString())
                && modsDir.getParent() != null
                && !PolicyEditorMain.isWindowsSystemDir(modsDir.getParent())
                && PolicyFiles.checkGameDir(modsDir.getParent()).ok();
        policyFileOverride = targetFile;
        if (fixGameDir) {
            loadGameDir(modsDir.getParent());
        } else {
            this.files = new PolicyFiles(gameDir, policyFileOverride);
            reloadFromDisk(false);
        }
        if (Files.isRegularFile(targetFile)) {
            reloadFromDisk(true);
            loadNotice.setText("策略 JSON 目标：" + targetFile);
            loadNotice.setForeground(MUTED);
            status.setText("已使用现有配置文件夹：" + targetFile);
        } else {
            if (persist(true)) {
                loadNotice.setText("已创建 config/star_sword 并写入 policy.json：" + targetFile);
                loadNotice.setForeground(MUTED);
            }
        }
    }

    private void reloadFromDisk(boolean announce) {
        PolicyFiles.LoadResult loaded = files.load();
        this.document = loaded.document();
        this.resolved = loaded.resolved();
        this.brokenFile = loaded.invalid();
        this.loadError = loaded.error() == null ? "" : loaded.error();
        this.trust = files.readTrust();
        refreshTrustList();
        refreshAll();
        if (brokenFile) {
            loadNotice.setText("policy.json 损坏，已回落 coexist（原文件未覆盖；点保存才会写回）："
                    + loadError);
            loadNotice.setForeground(ERROR);
            status.setText("已回落 coexist，原文件保持不变");
        } else if (loaded.missing()) {
            loadNotice.setText("未找到 policy.json；当前显示代码默认（coexist）。保存后创建。");
            loadNotice.setForeground(MUTED);
            status.setText("策略文件不存在：" + files.policyFile());
        } else {
            loadNotice.setText("已加载：" + files.policyFile());
            loadNotice.setForeground(MUTED);
            status.setText(announce ? "已重新加载：" + files.policyFile() : "就绪");
        }
        PolicyFiles.GameDirCheck check = files.gameDirCheck();
        if (!check.ok()) {
            loadNotice.setText("游戏目录无效（" + check.reason() + "）：" + check.message()
                    + "；实际目标=" + check.target() + "，保存已拒绝");
            loadNotice.setForeground(ERROR);
            status.setText("游戏目录无效，保存被拒绝：" + check.target());
        }
        status.setToolTipText(files.policyFile().toString());
    }

    private void recompute() {
        this.resolved = PolicyResolver.resolve(document);
        this.switchModel.fireTableDataChanged();
        updateModeDelta();
        updateTargetsState();
        refreshStartup();
        updateSwitchDetail();
        updateSaveButton();
        refreshThirdTier();
    }

    private void refreshAll() {
        refreshing = true;
        try {
            for (JRadioButton button : modeButtons) {
                button.setSelected(button.getActionCommand().equals(resolved.mode));
            }
            targetsArea.setText(PolicyEditorModel.targetsText(document.pluginguardTargets));
            switchModel.fireTableDataChanged();
            updateModeDelta();
            updateTargetsState();
            refreshStartup();
            refreshDiagnostics();
            updateSwitchDetail();
            updateSaveButton();
            refreshThirdTier();
        } finally {
            refreshing = false;
        }
    }

    // ===================== 界面 =====================

    private JPanel buildHeader() {
        JPanel panel = new JPanel();
        panel.setLayout(new BoxLayout(panel, BoxLayout.Y_AXIS));
        panel.setBackground(BG);
        panel.setBorder(BorderFactory.createEmptyBorder(12, 16, 6, 16));

        JLabel title = new JLabel("策略编辑器 · 启动时序 / 带档位拦截开关");
        title.setFont(title.getFont().deriveFont(Font.BOLD, 18f));

        JButton createConfigDir = new JButton("创建配置文件夹");
        createConfigDir.setToolTipText(
                "在模组所在目录（mods）创建 config/star_sword，并把策略 JSON 存到那里");
        createConfigDir.addActionListener(e -> createModsConfigFolder());
        JPanel titleRow = new JPanel(new BorderLayout(12, 0));
        titleRow.setBackground(BG);
        titleRow.add(title, BorderLayout.WEST);
        titleRow.add(createConfigDir, BorderLayout.EAST);

        JLabel subtitle = new JLabel(
                "策略 JSON 读写模组目录 <mods>/config/star_sword/policy.json（无则用游戏目录）；不修改 mods/*.jar。");
        subtitle.setFont(subtitle.getFont().deriveFont(Font.PLAIN, 11f));
        subtitle.setForeground(MUTED);

        loadNotice.setFont(loadNotice.getFont().deriveFont(Font.PLAIN, 11f));
        loadNotice.setForeground(MUTED);

        panel.add(titleRow);
        panel.add(Box.createVerticalStrut(3));
        panel.add(subtitle);
        panel.add(Box.createVerticalStrut(3));
        panel.add(loadNotice);
        return panel;
    }

    private JTabbedPane buildTabs() {
        tabs.addTab(TAB_MODE, buildModeTab());
        tabs.addTab(TAB_SWITCHES, buildSwitchTab());
        tabs.addTab(TAB_THIRD_TIER, buildThirdTierTab());
        tabs.addTab(TAB_TARGETS, buildTargetsTab());
        tabs.addTab(TAB_STARTUP, buildStartupTab());
        tabs.addTab(TAB_DIAGNOSTICS, buildDiagnosticsTab());
        return tabs;
    }

    /** 按标题选中页签（不硬编码索引；页签顺序变化时仍然正确）。 */
    private void selectTab(String title) {
        for (int i = 0; i < tabs.getTabCount(); i++) {
            if (title.equals(tabs.getTitleAt(i))) {
                tabs.setSelectedIndex(i);
                return;
            }
        }
    }

    private JPanel buildModeTab() {
        JPanel panel = new JPanel(new BorderLayout(8, 8));
        panel.setBackground(BG);
        panel.setBorder(BorderFactory.createEmptyBorder(10, 14, 10, 14));

        JPanel top = new JPanel();
        top.setLayout(new BoxLayout(top, BoxLayout.Y_AXIS));
        top.setBackground(BG);

        JPanel dirRow = new JPanel(new BorderLayout(8, 0));
        dirRow.setBackground(BG);
        dirRow.add(new JLabel("游戏目录"), BorderLayout.WEST);
        dirRow.add(gameDirField, BorderLayout.CENTER);
        JButton browse = new JButton("选择…");
        browse.addActionListener(e -> chooseGameDir());
        JButton reload = new JButton("重新加载");
        reload.addActionListener(e -> reloadFromDisk(true));
        JPanel dirButtons = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 0));
        dirButtons.setBackground(BG);
        dirButtons.add(browse);
        dirButtons.add(reload);
        dirRow.add(dirButtons, BorderLayout.EAST);
        dirRow.setMaximumSize(new Dimension(Integer.MAX_VALUE, 28));
        top.add(dirRow);

        gameDirField.addActionListener(e -> loadGameDir(Path.of(gameDirField.getText().trim())));

        top.add(Box.createVerticalStrut(10));
        JLabel modeLabel = new JLabel("总档位");
        modeLabel.setFont(modeLabel.getFont().deriveFont(Font.BOLD, 13f));
        top.add(modeLabel);
        top.add(Box.createVerticalStrut(4));

        JPanel modes = new JPanel(new GridLayout(3, 1, 0, 6));
        modes.setBackground(BG);
        for (String mode : PolicyCatalog.MODES) {
            modes.add(buildModeCard(mode));
        }
        top.add(modes);
        panel.add(top, BorderLayout.NORTH);

        deltaArea.setEditable(false);
        deltaArea.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        deltaArea.setBackground(new Color(0xFAFBFC));
        deltaArea.setBorder(BorderFactory.createEmptyBorder(8, 8, 8, 8));
        JPanel deltaCard = new JPanel(new BorderLayout());
        deltaCard.setBackground(BG);
        deltaCard.setBorder(BorderFactory.createTitledBorder(
                BorderFactory.createLineBorder(new Color(0xD8DCE3)),
                "该档会改变哪些开关（读 PolicyCatalog.modeDelta，实时）"));
        deltaCard.add(new JScrollPane(deltaArea), BorderLayout.CENTER);
        panel.add(deltaCard, BorderLayout.CENTER);

        JLabel hint = new JLabel("说明：档位只是 mode 映射；override 永远优先于档位。"
                + "purge 必须有 targets，且只对本次进程生效。");
        hint.setForeground(MUTED);
        hint.setFont(hint.getFont().deriveFont(Font.PLAIN, 11f));
        panel.add(hint, BorderLayout.SOUTH);
        return panel;
    }

    /** 三张模式卡片：RadioButton + modeDocs 全文；purge 卡片带 targets 红字提示。 */
    private JPanel buildModeCard(String mode) {
        JPanel card = new JPanel(new BorderLayout(4, 2));
        card.setBackground(BG);
        card.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(new Color(0xD8DCE3)),
                BorderFactory.createEmptyBorder(4, 8, 4, 8)));

        JRadioButton button = new JRadioButton(mode + "  —  " + modeTitle(mode));
        button.setBackground(BG);
        button.setFont(button.getFont().deriveFont(Font.BOLD, 12f));
        button.setActionCommand(mode);
        button.addActionListener(e -> {
            if (refreshing) {
                return;
            }
            document.mode = mode;
            document.updatedAt = PolicyDocument.now();
            document.by = "PolicyEditor";
            recompute();
            status.setText("档位已切换为 " + mode
                    + "（点保存写盘；policy.mode 是 hot，写盘后 200ms 内生效）");
        });
        modeGroup.add(button);
        modeButtons.add(button);
        card.add(button, BorderLayout.NORTH);

        JTextArea docs = new JTextArea(String.join("\n", PolicyCatalog.modeDocs(mode)));
        docs.setEditable(false);
        docs.setLineWrap(true);
        docs.setWrapStyleWord(true);
        docs.setRows(4);
        docs.setFont(docs.getFont().deriveFont(Font.PLAIN, 11f));
        docs.setForeground(MUTED);
        docs.setBackground(new Color(0xFAFBFC));
        docs.setBorder(BorderFactory.createEmptyBorder(2, 18, 2, 2));
        card.add(docs, BorderLayout.CENTER);

        if ("purge".equals(mode)) {
            purgeCardWarning = new JLabel("需要至少 1 个 targets（当前 0 个），保存已禁用");
            purgeCardWarning.setForeground(ERROR);
            purgeCardWarning.setFont(purgeCardWarning.getFont().deriveFont(Font.BOLD, 11f));
            purgeCardWarning.setVisible(false);
            card.add(purgeCardWarning, BorderLayout.SOUTH);
        }
        return card;
    }

    private static String modeTitle(String mode) {
        return switch (mode) {
            case "coexist" -> "只记录（默认）";
            case "defend" -> "武装拦截";
            case "purge" -> "点名清除";
            default -> "";
        };
    }

    private JPanel buildSwitchTab() {
        JPanel panel = new JPanel(new BorderLayout(8, 8));
        panel.setBackground(BG);
        panel.setBorder(BorderFactory.createEmptyBorder(10, 14, 10, 14));

        switchTable.setRowHeight(24);
        switchTable.setAutoResizeMode(JTable.AUTO_RESIZE_SUBSEQUENT_COLUMNS);
        switchTable.setFillsViewportHeight(true);
        switchTable.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        switchTable.getColumnModel().getColumn(0).setPreferredWidth(150);
        switchTable.getColumnModel().getColumn(1).setPreferredWidth(90);
        switchTable.getColumnModel().getColumn(2).setPreferredWidth(70);
        switchTable.getColumnModel().getColumn(3).setPreferredWidth(80);
        switchTable.getColumnModel().getColumn(4).setPreferredWidth(110);
        switchTable.getColumnModel().getColumn(5).setPreferredWidth(380);
        switchTable.getColumnModel().getColumn(6).setPreferredWidth(130);
        switchTable.getColumnModel().getColumn(6).setCellEditor(new OverrideCellEditor());
        switchTable.setDefaultRenderer(Object.class, new SwitchRenderer());
        switchTable.getTableHeader().setReorderingAllowed(false);

        JPanel card = new JPanel(new BorderLayout());
        card.setBackground(BG);
        card.setBorder(BorderFactory.createTitledBorder(
                BorderFactory.createLineBorder(new Color(0xD8DCE3)),
                PolicyEditorModel.tableRowCount()
                        + " 项总表（顺序/默认值/档位全部来自 PolicyCatalog；灰底=需要重启）"));
        card.add(new JScrollPane(switchTable), BorderLayout.CENTER);

        switchDetail.setEditable(false);
        switchDetail.setLineWrap(true);
        switchDetail.setWrapStyleWord(true);
        switchDetail.setRows(5);
        switchDetail.setFont(switchDetail.getFont().deriveFont(Font.PLAIN, 11f));
        switchDetail.setBackground(new Color(0xFAFBFC));
        switchDetail.setBorder(BorderFactory.createEmptyBorder(6, 8, 6, 8));
        JPanel detailCard = new JPanel(new BorderLayout());
        detailCard.setBackground(BG);
        detailCard.setBorder(BorderFactory.createTitledBorder(
                BorderFactory.createLineBorder(new Color(0xD8DCE3)),
                "选中行详情（作用范围 + 当前档位说明）"));
        detailCard.add(new JScrollPane(switchDetail), BorderLayout.CENTER);
        card.add(detailCard, BorderLayout.SOUTH);
        switchTable.getSelectionModel().addListSelectionListener(e -> {
            if (!e.getValueIsAdjusting()) {
                updateSwitchDetail();
            }
        });

        panel.add(card, BorderLayout.CENTER);

        JLabel hint = new JLabel("绿色列“覆盖”可编辑：选“跟随档位”清除 override；hot 项改动立即原子写 policy.json，"
                + "restart 项写盘后需重启。dispatch 只展示不可编辑。");
        hint.setForeground(MUTED);
        hint.setFont(hint.getFont().deriveFont(Font.PLAIN, 11f));
        panel.add(hint, BorderLayout.SOUTH);
        return panel;
    }

    private JPanel buildThirdTierTab() {
        JPanel panel = new JPanel(new BorderLayout(8, 8));
        panel.setBackground(BG);
        panel.setBorder(BorderFactory.createEmptyBorder(10, 14, 10, 14));

        JPanel scanCard = new JPanel(new BorderLayout(4, 4));
        scanCard.setBackground(BG);
        scanCard.setBorder(BorderFactory.createTitledBorder(
                BorderFactory.createLineBorder(new Color(0xD8DCE3)),
                "第三档准入制：扫描 mods/ 与 run/mods（只列目录 + 算 SHA-12，不修改任何 jar）"));

        JPanel info = new JPanel();
        info.setLayout(new BoxLayout(info, BoxLayout.Y_AXIS));
        info.setBackground(BG);
        modsCounts.setFont(modsCounts.getFont().deriveFont(Font.BOLD, 12f));
        modsStatus.setFont(modsStatus.getFont().deriveFont(Font.PLAIN, 11f));
        modsStatus.setForeground(MUTED);
        info.add(modsCounts);
        info.add(Box.createVerticalStrut(2));
        info.add(modsStatus);
        scanCard.add(info, BorderLayout.NORTH);

        modsTable.setRowHeight(24);
        modsTable.setFillsViewportHeight(true);
        modsTable.setSelectionMode(ListSelectionModel.MULTIPLE_INTERVAL_SELECTION);
        modsTable.getColumnModel().getColumn(0).setPreferredWidth(330);
        modsTable.getColumnModel().getColumn(1).setPreferredWidth(120);
        modsTable.getColumnModel().getColumn(2).setPreferredWidth(110);
        modsTable.getColumnModel().getColumn(3).setPreferredWidth(430);
        modsTable.setDefaultRenderer(Object.class, new ModsRenderer());
        modsTable.getTableHeader().setReorderingAllowed(false);
        modsTable.getSelectionModel().addListSelectionListener(e -> {
            if (!e.getValueIsAdjusting()) {
                updateThirdTierButtons();
            }
        });
        scanCard.add(new JScrollPane(modsTable), BorderLayout.CENTER);

        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
        buttons.setBackground(BG);
        JButton rescan = new JButton("重新扫描");
        rescan.addActionListener(e -> rescanMods());
        cancelBlacklistButton = new JButton("取消黑名单（加入白名单）");
        cancelBlacklistButton.addActionListener(e -> cancelBlacklistSelected());
        addBlacklistButton = new JButton("加入黑名单（移出白名单）");
        addBlacklistButton.addActionListener(e -> addBlacklistSelected());
        selectAllUnauthorizedButton = new JButton("全选未授权");
        selectAllUnauthorizedButton.addActionListener(e -> selectAllUnauthorized());
        startBlockButton = new JButton("开始拦截");
        startBlockButton.setFont(startBlockButton.getFont().deriveFont(Font.BOLD, 12f));
        startBlockButton.addActionListener(e -> startThirdTier());
        undoBlockButton = new JButton("撤销（V1 不可还原）");
        undoBlockButton.addActionListener(e -> undoThirdTier());
        undoBlockButton.setVisible(false);
        buttons.add(rescan);
        buttons.add(cancelBlacklistButton);
        buttons.add(addBlacklistButton);
        buttons.add(selectAllUnauthorizedButton);
        buttons.add(startBlockButton);
        buttons.add(undoBlockButton);
        scanCard.add(buttons, BorderLayout.SOUTH);
        panel.add(scanCard, BorderLayout.CENTER);

        interceptedCard = new JPanel(new BorderLayout(4, 4));
        interceptedCard.setBackground(BG);
        interceptedCard.setBorder(BorderFactory.createTitledBorder(
                BorderFactory.createLineBorder(ERROR),
                "已拦截（V1 不可还原：已打空的类在本次进程内无法还原；重启进程完全恢复）"));
        interceptedArea.setEditable(false);
        interceptedArea.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 11));
        interceptedArea.setBackground(new Color(0xFFF4F2));
        interceptedArea.setForeground(ERROR);
        interceptedArea.setRows(4);
        interceptedCard.add(new JScrollPane(interceptedArea), BorderLayout.CENTER);
        interceptedCard.setVisible(false);

        JLabel hint = new JLabel("<html>白名单/黑名单：本系统没有独立的持久化黑名单——第三档下不在 W1 平台 / W2 本模组 / W3 trust 的 jar 即未授权（黑名单）。"
                + "“取消黑名单（加入白名单）”= 往 trust.jsonl 写入完整 SHA-256 + 路径（W3）；"
                + "“加入黑名单（移出白名单）”= 从 trust.jsonl 删除该 jar 条目，变回未授权。"
                + "W1/W2 受保护，不能加入黑名单。tier=1/2 时也可编辑 trust.jsonl，但只有 tier=3 才执行拦截（只有 tier=3 才显示“已拦截”）。"
                + "“开始拦截”只写 pluginguard.tier=3（运行时热加载），本页不直接控制游戏进程；已拦截列表是编辑器 UI 状态。</html>");
        hint.setForeground(MUTED);
        hint.setFont(hint.getFont().deriveFont(Font.PLAIN, 11f));
        JPanel bottom = new JPanel(new BorderLayout());
        bottom.setBackground(BG);
        bottom.add(interceptedCard, BorderLayout.CENTER);
        bottom.add(hint, BorderLayout.SOUTH);
        panel.add(bottom, BorderLayout.SOUTH);
        return panel;
    }

    private JPanel buildTargetsTab() {
        JPanel panel = new JPanel(new BorderLayout(8, 8));
        panel.setBackground(BG);
        panel.setBorder(BorderFactory.createEmptyBorder(10, 14, 10, 14));

        targetsArea.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        targetsArea.setLineWrap(false);
        targetsArea.getDocument().addDocumentListener(new DocumentListener() {
            @Override
            public void insertUpdate(DocumentEvent e) {
                targetsEdited();
            }

            @Override
            public void removeUpdate(DocumentEvent e) {
                targetsEdited();
            }

            @Override
            public void changedUpdate(DocumentEvent e) {
                targetsEdited();
            }
        });
        JPanel targetsCard = new JPanel(new BorderLayout(4, 4));
        targetsCard.setBackground(BG);
        targetsCard.setBorder(BorderFactory.createTitledBorder(
                BorderFactory.createLineBorder(new Color(0xD8DCE3)),
                "pluginguardTargets（一行一个 64 hex SHA-256；# 开头为注释）"));
        targetsCard.add(new JScrollPane(targetsArea), BorderLayout.CENTER);
        targetsBlockCard = new JLabel(" ");
        targetsBlockCard.setOpaque(true);
        targetsBlockCard.setBackground(new Color(0xFFF4F2));
        targetsBlockCard.setForeground(ERROR);
        targetsBlockCard.setFont(targetsBlockCard.getFont().deriveFont(Font.BOLD, 11f));
        targetsBlockCard.setBorder(BorderFactory.createEmptyBorder(4, 8, 4, 8));
        targetsBlockCard.setVisible(false);
        targetsCard.add(targetsBlockCard, BorderLayout.NORTH);
        targetsStatus.setFont(targetsStatus.getFont().deriveFont(Font.PLAIN, 11f));
        targetsCard.add(targetsStatus, BorderLayout.SOUTH);

        JPanel trustPanel = new JPanel(new BorderLayout(4, 4));
        trustPanel.setBackground(BG);
        trustPanel.setBorder(BorderFactory.createTitledBorder(
                BorderFactory.createLineBorder(new Color(0xD8DCE3)),
                "trust.jsonl（运营 allowlist；只增删与校验，绝不 TOFU）"));
        trustList.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 11));
        trustList.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        trustPanel.add(new JScrollPane(trustList), BorderLayout.CENTER);

        JPanel trustEdit = new JPanel();
        trustEdit.setLayout(new BoxLayout(trustEdit, BoxLayout.Y_AXIS));
        trustEdit.setBackground(BG);
        JPanel rowPath = new JPanel(new BorderLayout(4, 0));
        rowPath.setBackground(BG);
        rowPath.add(new JLabel("path"), BorderLayout.WEST);
        rowPath.add(trustPath, BorderLayout.CENTER);
        JPanel rowSha = new JPanel(new BorderLayout(4, 0));
        rowSha.setBackground(BG);
        rowSha.add(new JLabel("sha256"), BorderLayout.WEST);
        rowSha.add(trustSha, BorderLayout.CENTER);
        JPanel rowNote = new JPanel(new BorderLayout(4, 0));
        rowNote.setBackground(BG);
        rowNote.add(new JLabel("note  "), BorderLayout.WEST);
        rowNote.add(trustNote, BorderLayout.CENTER);
        trustEdit.add(rowPath);
        trustEdit.add(rowSha);
        trustEdit.add(rowNote);

        JPanel trustButtons = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
        trustButtons.setBackground(BG);
        JButton addTrust = new JButton("加入");
        addTrust.addActionListener(e -> addTrustEntry());
        JButton removeTrust = new JButton("移除选中");
        removeTrust.addActionListener(e -> removeTrustEntry());
        JButton saveTrust = new JButton("保存 trust.jsonl");
        saveTrust.addActionListener(e -> saveTrustFile());
        trustButtons.add(addTrust);
        trustButtons.add(removeTrust);
        trustButtons.add(saveTrust);
        trustEdit.add(trustButtons);
        trustStatus.setFont(trustStatus.getFont().deriveFont(Font.PLAIN, 11f));
        trustEdit.add(trustStatus);
        trustPanel.add(trustEdit, BorderLayout.SOUTH);

        // target 列表随档位变化会禁用保存；trust 文件独立保存。
        JSplitPane split = new JSplitPane(JSplitPane.VERTICAL_SPLIT,
                targetsCard, trustPanel);
        split.setResizeWeight(0.42);
        split.setBackground(BG);
        panel.add(split, BorderLayout.CENTER);
        return panel;
    }

    private JPanel buildStartupTab() {
        JPanel panel = new JPanel(new BorderLayout(8, 8));
        panel.setBackground(BG);
        panel.setBorder(BorderFactory.createEmptyBorder(10, 14, 10, 14));

        startupArea.setEditable(false);
        startupArea.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        startupArea.setLineWrap(true);
        startupArea.setWrapStyleWord(false);
        startupArea.setBackground(new Color(0xFAFBFC));

        JPanel card = new JPanel(new BorderLayout(4, 4));
        card.setBackground(BG);
        card.setBorder(BorderFactory.createTitledBorder(
                BorderFactory.createLineBorder(new Color(0xD8DCE3)),
                "premain 优先启动参数（-agentpath 第一行；复制到 JVM 参数）"));
        card.add(new JScrollPane(startupArea), BorderLayout.CENTER);

        JPanel optionsRow = new JPanel(new BorderLayout(6, 0));
        optionsRow.setBackground(BG);
        optionsRow.add(new JLabel("-agentpath 选项串"), BorderLayout.WEST);
        startupOptions.setEditable(false);
        startupOptions.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 11));
        startupOptions.setBackground(new Color(0xFAFBFC));
        startupOptions.setToolTipText("首个 -agentpath 参数里 “=之后” 的选项串，可单独复制");
        optionsRow.add(startupOptions, BorderLayout.CENTER);
        JButton copyOptions = new JButton("复制选项串");
        copyOptions.addActionListener(e -> copyText(startupOptions.getText(), "选项串已复制"));
        optionsRow.add(copyOptions, BorderLayout.EAST);
        card.add(optionsRow, BorderLayout.NORTH);

        JPanel bottom = new JPanel(new BorderLayout(8, 4));
        bottom.setBackground(BG);
        JLabel criterion = new JLabel("<html>" + escapeHtml(StartupArgs.orderCriterion()) + "</html>");
        criterion.setFont(criterion.getFont().deriveFont(Font.PLAIN, 11f));
        criterion.setForeground(MUTED);
        bottom.add(criterion, BorderLayout.NORTH);
        startupNotes.setFont(startupNotes.getFont().deriveFont(Font.PLAIN, 11f));
        startupNotes.setForeground(WARN);
        bottom.add(startupNotes, BorderLayout.CENTER);
        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 0));
        buttons.setBackground(BG);
        JButton copy = new JButton("复制参数");
        copy.addActionListener(e -> copyStartupArgs());
        JButton refresh = new JButton("重新生成");
        refresh.addActionListener(e -> refreshStartup());
        buttons.add(refresh);
        buttons.add(copy);
        bottom.add(buttons, BorderLayout.EAST);
        card.add(bottom, BorderLayout.SOUTH);
        panel.add(card, BorderLayout.CENTER);
        return panel;
    }

    private JPanel buildDiagnosticsTab() {
        JPanel panel = new JPanel(new BorderLayout(8, 8));
        panel.setBackground(BG);
        panel.setBorder(BorderFactory.createEmptyBorder(10, 14, 10, 14));

        diagnosticsArea.setEditable(false);
        diagnosticsArea.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 11));
        diagnosticsArea.setBackground(new Color(0xFAFBFC));
        JPanel card = new JPanel(new BorderLayout(4, 4));
        card.setBackground(BG);
        card.setBorder(BorderFactory.createTitledBorder(
                BorderFactory.createLineBorder(new Color(0xD8DCE3)),
                "只读诊断：policy/state/persist/active/marker/heartbeat 的 mtime+摘要、"
                        + "order.premain、插件 jar 数"));
        card.add(new JScrollPane(diagnosticsArea), BorderLayout.CENTER);
        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 0));
        buttons.setBackground(BG);
        JButton refresh = new JButton("刷新");
        refresh.addActionListener(e -> refreshDiagnostics());
        JButton copy = new JButton("复制");
        copy.addActionListener(e -> copyText(diagnosticsArea.getText(), "诊断信息已复制"));
        buttons.add(refresh);
        buttons.add(copy);
        card.add(buttons, BorderLayout.SOUTH);
        panel.add(card, BorderLayout.CENTER);
        return panel;
    }

    private JPanel buildFooter() {
        JPanel panel = new JPanel(new BorderLayout(8, 6));
        panel.setBackground(BG);
        panel.setBorder(BorderFactory.createEmptyBorder(6, 16, 12, 16));

        status.setFont(status.getFont().deriveFont(Font.PLAIN, 11f));
        status.setForeground(MUTED);
        panel.add(status, BorderLayout.CENTER);

        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        buttons.setBackground(BG);
        JButton reload = new JButton("重新加载");
        reload.addActionListener(e -> reloadFromDisk(true));
        buttons.add(reload);
        saveButton.setFont(saveButton.getFont().deriveFont(Font.BOLD, 12f));
        saveButton.addActionListener(e -> saveInteractive());
        buttons.add(saveButton);
        panel.add(buttons, BorderLayout.EAST);
        return panel;
    }

    // ===================== 编辑动作 =====================

    private void chooseGameDir() {
        JFileChooser chooser = new JFileChooser();
        chooser.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
        chooser.setDialogTitle("选择游戏目录（其下有 config/ 与 mods/）");
        Path current = gameDir;
        if (current != null && Files.isDirectory(current)) {
            chooser.setCurrentDirectory(current.toFile());
        }
        if (chooser.showOpenDialog(this) == JFileChooser.APPROVE_OPTION) {
            loadGameDir(chooser.getSelectedFile().toPath());
        }
    }

    private void targetsEdited() {
        if (refreshing) {
            return;
        }
        PolicyEditorModel.Targets parsed = PolicyEditorModel.parseTargets(targetsArea.getText());
        if (!parsed.ok()) {
            targetsStatus.setForeground(ERROR);
            targetsStatus.setText("有 " + parsed.errors().size() + " 个非法 target："
                    + parsed.errors().get(0));
        } else {
            targetsStatus.setForeground(new Color(0x1E7B34));
            targetsStatus.setText("合法 target 数：" + parsed.values().size()
                    + (document != null && "purge".equals(document.mode) && parsed.values().isEmpty()
                    ? " · purge 档至少需要 1 个，保存已禁用" : ""));
        }
        updateTargetsBlockCard(parsed);
        updateSaveButton();
    }

    private void updateTargetsState() {
        if (document == null) {
            return;
        }
        PolicyEditorModel.Targets parsed = PolicyEditorModel.parseTargets(targetsArea.getText());
        if (!parsed.ok()) {
            targetsStatus.setForeground(ERROR);
            targetsStatus.setText("有 " + parsed.errors().size() + " 个非法 target："
                    + parsed.errors().get(0));
        } else {
            targetsStatus.setForeground(new Color(0x1E7B34));
            targetsStatus.setText("合法 target 数：" + parsed.values().size());
        }
        updateTargetsBlockCard(parsed);
        updateSaveButton();
    }

    /** targets 页内的红卡片：违规/空 targets 时内联显示，绝不弹模态框。 */
    private void updateTargetsBlockCard(PolicyEditorModel.Targets parsed) {
        if (targetsBlockCard == null) {
            return;
        }
        String block = parsed.ok()
                ? saveBlockText(selectedMode(), parsed.values())
                : "targets 有 " + parsed.errors().size() + " 行不是 64 位十六进制";
        if (block.isEmpty()) {
            targetsBlockCard.setText(" ");
            targetsBlockCard.setVisible(false);
            return;
        }
        targetsBlockCard.setText("保存已禁用：" + block + "（修好后保存按钮自动恢复；不会弹窗）");
        targetsBlockCard.setVisible(true);
    }

    private void addTrustEntry() {
        try {
            TrustFile.Entry entry = trust.add(trustPath.getText(), trustSha.getText(),
                    trustNote.getText());
            trustModel.addElement(entry);
            trustPath.setText("");
            trustSha.setText("");
            trustNote.setText("");
            trustStatus.setForeground(new Color(0x1E7B34));
            trustStatus.setText("已加入（记得点“保存 trust.jsonl”）：" + TrustFile.shortSha(entry.sha256()));
        } catch (IllegalArgumentException error) {
            trustStatus.setForeground(ERROR);
            trustStatus.setText(error.getMessage());
        }
    }

    private void removeTrustEntry() {
        TrustFile.Entry selected = trustList.getSelectedValue();
        if (selected == null) {
            trustStatus.setForeground(WARN);
            trustStatus.setText("先选中一条");
            return;
        }
        if (!selected.valid()) {
            trustStatus.setForeground(WARN);
            trustStatus.setText("坏行会在保存时自动丢弃；无需逐条移除。");
            return;
        }
        trust.remove(selected);
        trustModel.removeElement(selected);
        trustStatus.setForeground(MUTED);
        trustStatus.setText("已在内存移除（点“保存 trust.jsonl”写回合法行）");
    }

    /** trust.jsonl 与 policy.json 共用同一个 gameDir 校验；错误目录一律不写盘。 */
    private boolean gameDirAllowsTrustWrite() {
        if (files == null) {
            return false;
        }
        PolicyFiles.GameDirCheck check = files.gameDirCheck();
        if (check.ok() && PolicyFiles.isExpectedTrustFile(files.gameDir(), files.trustFile())) {
            return true;
        }
        String message = "游戏目录无效（" + check.reason() + "）：" + check.message()
                + "；拒绝写入 trust.jsonl（实际目标=" + files.trustFile() + "）";
        trustStatus.setForeground(ERROR);
        trustStatus.setText(message);
        status.setText(message);
        return false;
    }

    private void saveTrustFile() {
        if (!gameDirAllowsTrustWrite()) {
            return;
        }
        try {
            this.trust = trust.save();
            refreshTrustList();
            refreshThirdTier();
            trustStatus.setForeground(new Color(0x1E7B34));
            trustStatus.setText("已原子写回合法行：" + trust.file());
        } catch (RuntimeException error) {
            // 失败时从磁盘重读，保持内存与磁盘一致，不留半写文件。
            this.trust = files.readTrust();
            refreshTrustList();
            refreshThirdTier();
            trustStatus.setForeground(ERROR);
            trustStatus.setText("保存 trust.jsonl 失败（未写盘，内存已回滚到磁盘状态）："
                    + saveFailureReason(error, files.trustFile()));
            JOptionPane.showMessageDialog(this,
                    "保存 trust.jsonl 失败（未写盘）。\n\n原因："
                            + saveFailureReason(error, files.trustFile())
                            + "\n\n修复：" + saveFailureRepair(error),
                    "保存 trust.jsonl 失败", JOptionPane.ERROR_MESSAGE);
        }
    }

    private void refreshTrustList() {
        trustModel.clear();
        if (trust == null) {
            return;
        }
        for (TrustFile.Entry entry : trust.entries()) {
            trustModel.addElement(entry);
        }
        if (trust.invalidCount() > 0) {
            trustStatus.setForeground(WARN);
            trustStatus.setText("发现 " + trust.invalidCount() + " 个坏行；保存时只写回合法行。");
        } else {
            trustStatus.setForeground(MUTED);
            trustStatus.setText("合法条目：" + trust.validEntries().size());
        }
    }

    /** 表格“覆盖”列变化。hot 项立即写盘；restart 项只改内存，等保存/重启。 */
    private void onOverrideChanged(String id, String value) {
        PolicySwitch item = PolicyCatalog.get(id);
        if (item == null) {
            return;
        }
        String selected = FOLLOW_MODE.equals(value) ? "" : value;
        this.document = PolicyEditorModel.setOverride(document, id, selected);
        this.resolved = PolicyResolver.resolve(document);
        if (item.apply().isHot()) {
            status.setText("hot 项 " + id + "=" + (selected.isEmpty() ? "（跟随档位）" : selected)
                    + "，正在实时写 policy.json…");
            persist(false);
        } else {
            status.setText("restart 项 " + id + "=" + selected
                    + " 已记录；保存后需重启游戏才生效。");
            switchModel.fireTableDataChanged();
            updateModeDelta();
            updateSaveButton();
        }
    }

    private void updateSwitchDetail() {
        if (switchDetail == null) {
            return;
        }
        int row = switchTable.getSelectedRow();
        if (row < 0 || row >= PolicyEditorModel.tableRowCount()) {
            switchDetail.setText("选中总表任意一行，这里显示它“管什么/不管什么”以及当前档位的中文说明。");
            return;
        }
        PolicySwitch item = PolicyEditorModel.tableRows().get(row);
        String current = resolved == null ? item.defaultValue() : resolved.value(item.id());
        String currentDoc = PolicyCatalog.valueDoc(item.id(), current);
        if (currentDoc.isEmpty()) {
            currentDoc = "（该档位暂无说明）";
        }
        StringBuilder text = new StringBuilder();
        text.append(item.id()).append("  当前值：").append(current).append('\n');
        text.append("作用范围：").append(PolicyCatalog.scopeDoc(item.id())).append('\n');
        text.append("当前档位：").append(currentDoc).append('\n');
        text.append("可选档位：");
        for (String value : item.values()) {
            text.append('\n').append("  - ").append(value).append("：")
                    .append(PolicyCatalog.valueDoc(item.id(), value));
        }
        switchDetail.setText(text.toString());
        switchDetail.setCaretPosition(0);
    }

    private void updateModeDelta() {
        if (resolved == null) {
            return;
        }
        String selected = selectedMode();
        deltaArea.setText(PolicyEditorModel.modeDeltaText(selected)
                + "\n当前有效档位（resolver）：" + resolved.mode
                + (resolved.forcedCoexist ? "（存在强制回落）" : ""));
        deltaArea.setCaretPosition(0);
    }

    private String selectedMode() {
        for (JRadioButton button : modeButtons) {
            if (button.isSelected()) {
                return button.getActionCommand();
            }
        }
        return document == null ? PolicyCatalog.DEFAULT_MODE : document.mode;
    }

    private void updateSaveButton() {
        if (document == null) {
            saveButton.setEnabled(false);
            return;
        }
        PolicyEditorModel.Targets parsed = PolicyEditorModel.parseTargets(targetsArea.getText());
        String block = parsed.ok()
                ? saveBlockText(selectedMode(), parsed.values())
                : "targets 有 " + parsed.errors().size() + " 行不是 64 位十六进制";
        if (block.isEmpty()) {
            block = gameDirBlock();
        }
        boolean purgeNeedsTargets = isPurgeWithoutTargets(selectedMode(), parsed.values());
        if (purgeCardWarning != null) {
            purgeCardWarning.setVisible(purgeNeedsTargets);
        }
        updateTargetsBlockCard(parsed);
        saveButton.setEnabled(block.isEmpty());
        saveButton.setToolTipText(block.isEmpty() ? "确认后原子写 policy.json"
                : "不可保存：" + block);
        if (!block.isEmpty()) {
            status.setText("保存禁用：" + block);
        }
    }

    private static boolean isPurgeWithoutTargets(String mode, List<String> targets) {
        return "purge".equals(mode) && (targets == null || targets.isEmpty());
    }

    /**
     * 保存按钮禁用原因（纯函数，自测直接调用）。
     * 只返回中文；空串 = 允许保存。
     */
    public static String saveBlockText(String mode, List<String> targets) {
        if (!PolicyCatalog.isMode(mode)) {
            return "未知档位：" + (mode == null ? "" : mode) + "，请改为 coexist / defend / purge";
        }
        if (isPurgeWithoutTargets(mode, targets)) {
            return "purge 档需要至少 1 个 targets（当前 0 个）";
        }
        return "";
    }

    /** 当前游戏目录是否允许保存；空串 = 允许。 */
    private String gameDirBlock() {
        if (files == null) {
            return "尚未选择游戏目录";
        }
        PolicyFiles.GameDirCheck check = files.gameDirCheck();
        return check.ok() ? "" : "游戏目录无效（" + check.reason() + "）：" + check.message();
    }

    private boolean collectTargetsIntoDocument() {
        PolicyEditorModel.Targets parsed = PolicyEditorModel.parseTargets(targetsArea.getText());
        if (!parsed.ok()) {
            showError("targets 不合法", new IllegalArgumentException(String.join("\n",
                    parsed.errors())));
            return false;
        }
        document.pluginguardTargets.clear();
        document.pluginguardTargets.addAll(parsed.values());
        return true;
    }

    private void saveInteractive() {
        if (document == null) {
            return;
        }
        // 保存被禁用时（targets 非法 / purge 空 targets）只做内联提示，绝不弹模态框。
        PolicyEditorModel.Targets pre = PolicyEditorModel.parseTargets(targetsArea.getText());
        String preBlock = pre.ok()
                ? saveBlockText(selectedMode(), pre.values())
                : "targets 有 " + pre.errors().size() + " 行不是 64 位十六进制";
        if (preBlock.isEmpty()) {
            preBlock = gameDirBlock();
        }
        if (!preBlock.isEmpty()) {
            status.setText("未保存：" + preBlock);
            selectTab(pre.ok() ? (isPurgeWithoutTargets(selectedMode(), pre.values())
                    ? TAB_TARGETS : TAB_MODE) : TAB_TARGETS);
            return;
        }
        if (!collectTargetsIntoDocument()) {
            return;
        }
        document.mode = selectedMode();
        PolicyEditorModel.Targets parsed = PolicyEditorModel.parseTargets(targetsArea.getText());
        String block = saveBlockText(document.mode, parsed.values());
        if (!block.isEmpty()) {
            status.setText("未保存：" + block);
            selectTab(TAB_MODE);
            return;
        }
        List<PolicyError> errors = structuredErrors(document);
        if (!errors.isEmpty()) {
            handleSaveChoice(showSaveErrors(errors));
            return;
        }
        if ("on".equalsIgnoreCase(document.override.getOrDefault("deathtrap.closeall", "off"))) {
            int closeAll = JOptionPane.showConfirmDialog(this,
                    "deathtrap.closeall=on 会每个 client tick 无条件关掉所有界面：\n"
                            + "背包 / 暂停 / 聊天 / 标题都打不开，HUD 常驻提示。\n\n"
                            + "它不属于任何 mode 默认集合；关掉开关立即恢复，重启完全复位。\n\n"
                            + "确认保存 closeall=on？",
                    "无条件关屏确认", JOptionPane.YES_NO_OPTION,
                    JOptionPane.WARNING_MESSAGE);
            if (closeAll != JOptionPane.YES_OPTION) {
                status.setText("已取消 closeall=on 保存");
                return;
            }
        }
        if ("purge".equals(document.mode)) {
            int again = JOptionPane.showConfirmDialog(this,
                    "purge 档会主动清除点名的目标。\n\n"
                            + "清除目标全部功能、只对本次进程生效、重启恢复。\n"
                            + "不会修改/加锁/改名 mods/*.jar；只改内存字节。\n\n确认保存 purge？",
                    "purge 二次确认", JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE);
            if (again != JOptionPane.YES_OPTION) {
                status.setText("已取消 purge 保存");
                return;
            }
        }
        int confirm = JOptionPane.showConfirmDialog(this,
                "保存到：\n" + files.policyFile() + "\n\n"
                        + "档位=" + document.mode
                        + "，targets=" + document.pluginguardTargets.size()
                        + "，override=" + document.override.size() + " 项。\n"
                        + "restart 项写盘后需要重启才生效。",
                "确认保存", JOptionPane.YES_NO_OPTION);
        if (confirm != JOptionPane.YES_OPTION) {
            status.setText("已取消保存");
            return;
        }
        persist(true);
    }

    /** 结构化校验（对 normalized 后的文档；编辑器/自测共用）。 */
    public static List<PolicyError> structuredErrors(PolicyDocument document) {
        if (document == null) {
            return List.of(new PolicyError("document_null", Map.of()));
        }
        return document.normalized().validateStructured();
    }

    /** “改为 defend 并保存”路径的纯函数：复制文档并只改 mode/by/updatedAt。 */
    public static PolicyDocument forceDefend(PolicyDocument document) {
        PolicyDocument copy = document == null ? PolicyDocument.defaults() : document.copy();
        copy.mode = "defend";
        copy.by = "PolicyEditor";
        copy.updatedAt = PolicyDocument.now();
        return copy;
    }

    /** 中文错误说明（不把英文原串丢给用户）。 */
    public static String errorMessage(PolicyError error) {
        if (error == null) {
            return "未知校验错误";
        }
        return switch (error.code()) {
            case "document_null" -> "策略文档为空，无法保存。";
            case "version_not_positive" -> "策略版本号无效：当前为 "
                    + error.param("version") + "（必须为正整数）。";
            case "unknown_mode" -> "未知总档位：" + error.param("mode") + "。";
            case "unknown_switch" -> "未知开关 id：" + error.param("id") + "。";
            case "bad_value" -> "开关 " + error.param("id") + " 的档位值 "
                    + error.param("value") + " 无效。";
            case "bad_target_sha" -> "第 " + error.param("index")
                    + " 个 target 不是 64 位十六进制：" + error.param("value") + "。";
            case "purge_requires_targets" -> "purge 档必须先指定至少一个 pluginguard 目标"
                    + "（SHA-256）；当前 " + error.param("targets") + " 个。";
            default -> "校验失败（错误码 " + error.code() + "）。";
        };
    }

    /** 中文修复建议（与错误逐条配对）。 */
    public static String errorRepair(PolicyError error) {
        if (error == null) {
            return "请检查 policy.json 后重试。";
        }
        return switch (error.code()) {
            case "document_null" -> "重新加载 policy.json，或点“重新加载”后再保存。";
            case "version_not_positive" -> "把 version 改为 1（或删除 version 字段）后重新保存。";
            case "unknown_mode" -> "把 mode 改成 coexist / defend / purge 之一。";
            case "unknown_switch" -> "在开关总表里把这一项改为“跟随档位”，或从 override 删除。";
            case "bad_value" -> "在开关总表里重新选择合法档位，或改为“跟随档位”。";
            case "bad_target_sha" -> "去 targets 页改成 64 位十六进制，或删除这一行。";
            case "purge_requires_targets" -> "去 targets 页添加至少 1 个 64 hex，"
                    + "或点“改为 defend 并保存”。";
            default -> "检查 policy.json 对应字段后重试。";
        };
    }

    /**
     * 保存异常 → 中文原因（纯函数；绝不把英文异常原串丢给用户）。
     * 只描述“为什么没写盘”，技术细节由调用方决定是否写日志。
     */
    public static String saveFailureReason(Throwable error) {
        return saveFailureReason(error, null);
    }

    /**
     * 同 {@link #saveFailureReason(Throwable)}，并在已知目标文件时追加“目标：<完整路径>”，
     * 避免把“目录选错”误判成权限问题。fallbackTarget 仅在异常本身未携带路径时使用。
     */
    public static String saveFailureReason(Throwable error, Path fallbackTarget) {
        String reason = saveFailureReasonText(error);
        String target = null;
        if (error instanceof PolicyStore.PolicyStoreException storeError) {
            target = storeError.targetPath();
        }
        if ((target == null || target.isBlank()) && fallbackTarget != null) {
            target = fallbackTarget.toAbsolutePath().normalize().toString();
        }
        if (target == null || target.isBlank()) {
            return reason;
        }
        return reason + "（目标：" + target + "）";
    }

    private static String saveFailureReasonText(Throwable error) {
        if (error == null) {
            return "未知错误，本次没有写盘。";
        }
        Throwable cause = error.getCause();
        if (error instanceof AccessDeniedException || cause instanceof AccessDeniedException) {
            return "没有写入权限（policy.json 或 config/star_sword 目录只读/被占用）。";
        }
        String message = error.getMessage() == null ? "" : error.getMessage();
        if (error instanceof PolicyStore.PolicyStoreException) {
            if (message.startsWith("invalid policy:")) {
                return "策略内容未通过校验（含未知开关、非法档位或非法 target）。";
            }
            if (message.contains("unknown switch")) {
                return "策略里存在未知开关 id，已拒绝写盘。";
            }
            if (message.startsWith("cannot write")) {
                return "无法写入 policy.json（目录只读、磁盘空间不足或被其它程序占用）。";
            }
            if (message.startsWith("read-back")) {
                return "写入后读回校验未通过（文件可能被游戏或看门狗同时改写）。";
            }
            if (message.startsWith("document is null")) {
                return "没有可保存的策略文档。";
            }
            return "保存 policy.json 失败（校验或文件系统错误）。";
        }
        if (error instanceof SecurityException) {
            return "没有写入权限（安全策略拒绝访问该文件）。";
        }
        if (error instanceof IOException) {
            return "读写 policy.json 失败（磁盘或路径异常）。";
        }
        return "保存 policy.json 失败（未知错误，本次没有写盘）。";
    }

    /** 与 {@link #saveFailureReason(Throwable)} 配对的中文修复建议。 */
    public static String saveFailureRepair(Throwable error) {
        String message = error == null || error.getMessage() == null ? "" : error.getMessage();
        Throwable cause = error == null ? null : error.getCause();
        if (error instanceof AccessDeniedException || cause instanceof AccessDeniedException) {
            return "关闭占用文件的程序，去掉 policy.json 的只读属性，或换到有写权限的游戏目录后重试。";
        }
        if (message.startsWith("read-back")) {
            return "先关闭正在写该文件的游戏/看门狗，点“重新加载”后再保存。";
        }
        if (message.startsWith("invalid policy:") || message.contains("unknown switch")) {
            return "在开关总表把未知/非法项改为“跟随档位”，或恢复默认后重新保存。";
        }
        return "检查 policy.json 内容与 config/star_sword 目录权限，点“重新加载”后重试。";
    }

    /** 保存失败三件套的统一处理：去 targets / 改为 defend 并保存 / 取消。 */
    private void handleSaveChoice(int choice) {
        if (choice == 0) {
            selectTab(TAB_TARGETS);
            status.setText("请先在 targets 页修正 64 位十六进制 SHA-256，再保存");
        } else if (choice == 1) {
            this.document = forceDefend(document);
            refreshAll();
            status.setText("已改为 defend 并重新保存…");
            if (persist(false)) {
                status.setText("已改为 defend 并保存成功（原子写 + 读回校验） | "
                        + PolicyFiles.auditLine("policy.save", files.gameDir(), files.policyFile(),
                        true, ""));
            } else {
                status.setText("改为 defend 后仍未保存（未写盘） | "
                        + PolicyFiles.auditLine("policy.save", files.gameDir(), files.policyFile(),
                        false, "save-failed"));
            }
        } else {
            status.setText("已取消保存（未写盘）");
        }
    }

    /**
     * 可操作的保存失败对话框：每条原因一行中文 + 一行修复建议；按钮固定三件套。
     *
     * @return 0=去 targets 页，1=改为 defend 并保存，2=取消
     */
    private int showSaveErrors(List<PolicyError> errors) {
        StringBuilder body = new StringBuilder("以下原因导致本次没有写盘：\n\n");
        for (PolicyError error : errors) {
            body.append("• ").append(errorMessage(error)).append('\n');
            body.append("  修复：").append(errorRepair(error)).append('\n');
        }
        Object[] options = {"去 targets 页", "改为 defend 并保存", "取消"};
        return JOptionPane.showOptionDialog(this, body.toString(), "无法保存（未写盘）",
                JOptionPane.DEFAULT_OPTION, JOptionPane.ERROR_MESSAGE, null,
                options, options[2]);
    }

    /** IO/校验异常的可操作对话框（同样三件套中文按钮，绝不展示英文原串）。 */
    private void showSaveFailure(Throwable error) {
        String reason = saveFailureReason(error, files.policyFile());
        String repair = saveFailureRepair(error);
        String body = "以下原因导致本次没有写盘：\n\n"
                + "• " + reason + "\n"
                + "  修复：" + repair + "\n";
        Object[] options = {"去 targets 页", "改为 defend 并保存", "取消"};
        int choice = JOptionPane.showOptionDialog(this, body, "无法保存（未写盘）",
                JOptionPane.DEFAULT_OPTION, JOptionPane.ERROR_MESSAGE, null,
                options, options[2]);
        handleSaveChoice(choice);
    }

    /** 原子写 + 读回校验。interactive=false 时用于 hot 实时写，不弹确认框。 */
    private boolean persist(boolean interactive) {
        if (document == null) {
            return false;
        }
        PolicyFiles.GameDirCheck check = files.gameDirCheck();
        if (!check.ok()) {
            String audit = PolicyFiles.auditLine("policy.save", files.gameDir(), files.policyFile(),
                    false, check.reason());
            loadNotice.setText("游戏目录无效（" + check.reason() + "）：" + check.message()
                    + "；实际目标=" + check.target() + "，未写盘");
            loadNotice.setForeground(ERROR);
            status.setText("未保存：" + check.message() + " | " + audit);
            return false;
        }
        List<PolicyError> errors = structuredErrors(document);
        if (!errors.isEmpty()) {
            status.setText("保存失败（未写盘）：" + errorMessage(errors.get(0)));
            if (interactive) {
                handleSaveChoice(showSaveErrors(errors));
            }
            return false;
        }
        document.updatedAt = PolicyDocument.now();
        document.by = "PolicyEditor";
        try {
            this.document = files.save(document);
            this.resolved = PolicyResolver.resolve(document);
            this.brokenFile = false;
            this.loadError = "";
            String audit = PolicyFiles.auditLine("policy.save", files.gameDir(),
                    files.policyFile(), true, "");
            loadNotice.setText("已保存并读回校验（已同步 " + files.stateFile().getFileName()
                    + "），实际生效路径：" + files.policyFile());
            loadNotice.setForeground(MUTED);
            status.setText((interactive ? "保存成功（原子写 + 读回校验）"
                    : "hot 项已实时保存（原子写 + 读回校验）") + " | " + audit);
            refreshAll();
            return true;
        } catch (RuntimeException error) {
            String reason = saveFailureReason(error, files.policyFile());
            status.setText("保存失败（未写盘）：" + reason + " | "
                    + PolicyFiles.auditLine("policy.save", files.gameDir(), files.policyFile(),
                    false, reason));
            if (interactive) {
                showSaveFailure(error);
            }
            return false;
        }
    }

    // ===================== 第三档 =====================

    private void rescanMods() {
        if (files == null) {
            return;
        }
        this.trust = files.readTrust();
        refreshTrustList();
        refreshThirdTier();
        status.setText("已重新扫描 mods/ 与 run/mods（只读；SHA-12 为整文件哈希前 12 位）");
    }

    private void refreshThirdTier() {
        if (files == null || modsModel == null) {
            return;
        }
        if (trust == null) {
            trust = files.readTrust();
        }
        String tier = resolved == null ? "1" : resolved.value("pluginguard.tier");
        this.thirdTierActive = "3".equals(tier);
        modsStatus.setForeground(MUTED);
        this.modsJars = ModsScanner.scan(gameDir, trust);
        modsModel.fireTableDataChanged();
        int blocked = blockedJars().size();
        int allowed = modsJars.size() - blocked;
        modsCounts.setText("扫描：" + ModsScanner.dirsText(gameDir)
                + " · 共 " + modsJars.size() + " 个 jar · 放行 " + allowed
                + " · " + (thirdTierActive ? "已拦截 " : "未授权（tier=3 才拦）") + blocked);
        modsStatus.setText(thirdTierActive
                ? "第三档已开启（pluginguard.tier=3）：未授权 jar 由运行时准入制拦截；可在此对选中行取消黑名单/加入黑名单。"
                : "第三档未开启（pluginguard.tier=" + (tier.isBlank() ? "—" : tier)
                + "）：当前 tier 不执行拦截，只有 tier=3 才会拦；仍可在此编辑白名单/黑名单（写 trust.jsonl）。");
        updateThirdTierButtons();
        updateInterceptedCard();
    }

    private List<ModsScanner.ModJar> blockedJars() {
        List<ModsScanner.ModJar> blocked = new ArrayList<>();
        for (ModsScanner.ModJar jar : modsJars) {
            if (jar.blocked()) {
                blocked.add(jar);
            }
        }
        return blocked;
    }

    private void updateThirdTierButtons() {
        if (cancelBlacklistButton == null) {
            return;
        }
        List<ModsScanner.ModJar> blocked = blockedJars();
        List<Integer> selectedRows = new ArrayList<>();
        for (int row : modsTable.getSelectedRows()) {
            if (row >= 0 && row < modsJars.size()) {
                selectedRows.add(row);
            }
        }
        List<ModsScanner.ModJar> selectedJars = new ArrayList<>();
        for (int row : selectedRows) {
            selectedJars.add(modsJars.get(row));
        }
        // 白名单/黑名单操作与 tier 无关：tier=1/2 也允许编辑 trust.jsonl，
        // 只是 UI 明确说明“当前 tier 不执行拦截，只有 tier=3 才会拦”。
        List<ModsScanner.ModJar> whitelistReady = ThirdTierActions.applicable(
                selectedJars, ThirdTierActions.Action.WHITELIST);
        List<ModsScanner.ModJar> blacklistReady = ThirdTierActions.applicable(
                selectedJars, ThirdTierActions.Action.BLACKLIST);
        cancelBlacklistButton.setEnabled(ThirdTierActions.actionEnabled(
                selectedJars, ThirdTierActions.Action.WHITELIST, thirdTierActive));
        cancelBlacklistButton.setToolTipText(!whitelistReady.isEmpty()
                ? "取消黑名单（加入白名单）：把选中的 " + whitelistReady.size()
                    + " 个未授权 jar 写入 trust.jsonl（完整 SHA-256 + 路径，W3）。" + tierTip()
                    + "写盘前会确认；运行中的游戏下一轮准入扫描会撤销已执行的 V2–V9/V11，V1 不可逆。"
                : "不可用：只对选中的“未授权/已拦截”行生效。W1 平台/W2 本模组已在白名单（受保护），"
                    + "W3 已在白名单；未授权行已是黑名单，可点此取消黑名单。");
        addBlacklistButton.setEnabled(ThirdTierActions.actionEnabled(
                selectedJars, ThirdTierActions.Action.BLACKLIST, thirdTierActive));
        addBlacklistButton.setToolTipText(!blacklistReady.isEmpty()
                ? "加入黑名单（移出白名单）：从 trust.jsonl 移除选中的 " + blacklistReady.size()
                    + " 个 W3 jar 条目，使其变回未授权。" + tierTip()
                    + "写盘前会确认；tier=3 下已加载类可能开始被处置，V1 不可逆，重启进程才能完全恢复。"
                : "不可用：只对选中的 W3 trust 行生效。W1 平台/W2 本模组受保护，不能加入黑名单；"
                    + "未授权行已在黑名单/未授权，不能重复加入。");
        boolean hasUnauthorized = !ThirdTierActions.unauthorizedRows(modsJars).isEmpty();
        if (selectAllUnauthorizedButton != null) {
            selectAllUnauthorizedButton.setEnabled(hasUnauthorized);
            selectAllUnauthorizedButton.setToolTipText(hasUnauthorized
                    ? "全选所有未授权（黑名单）行，之后点“取消黑名单（加入白名单）”"
                    : "当前没有未授权 jar");
        }
        // 开启第三档是运行期开关（pluginguard.tier=3 + 200ms 热加载），不依赖本页扫描结果。
        // 扫描只用于"预览将拦哪些 jar"；即使目录没选对、扫出 0 个，也必须能开启。
        startBlockButton.setEnabled(!thirdTierActive);
        startBlockButton.setToolTipText(blocked.isEmpty()
                ? "把 pluginguard.tier 设为 3（运行时会持续扫描 mods/ 并默认拦截所有非白名单 jar；"
                    + "本页扫描仅预览）"
                : "把 pluginguard.tier 设为 3（预览：将拦 " + blocked.size() + " 个 jar；附 P3-E 后果）");
        undoBlockButton.setVisible(thirdTierActive);
        undoBlockButton.setEnabled(thirdTierActive);
    }

    private String tierTip() {
        return thirdTierActive
                ? "当前 tier=3。"
                : "当前 tier 不执行拦截，只有 tier=3 才会拦。";
    }

    private void updateInterceptedCard() {
        if (interceptedCard == null || interceptedArea == null) {
            return;
        }
        if (!thirdTierActive) {
            interceptedCard.setVisible(false);
            interceptedArea.setText("");
            return;
        }
        List<ModsScanner.ModJar> blocked = blockedJars();
        StringBuilder text = new StringBuilder();
        text.append("第三档已生效：以下 ").append(blocked.size())
                .append(" 个未授权 jar 被标记为“已拦截”。\n")
                .append("V1 不可还原：已经 hollow（打空）的类在本次进程内无法恢复；重启游戏进程完全恢复。\n\n");
        for (ModsScanner.ModJar jar : blocked) {
            text.append("  - ").append(jar.fileName()).append("  ").append(jar.sha12())
                    .append("  [").append(jar.relativePath()).append("]\n");
        }
        if (blocked.isEmpty()) {
            text.append("（当前没有未授权 jar；第三档仍然开启。）\n");
        }
        interceptedArea.setText(text.toString());
        interceptedArea.setCaretPosition(0);
        interceptedCard.setVisible(true);
    }

    private List<ModsScanner.ModJar> selectedMods() {
        List<ModsScanner.ModJar> selected = new ArrayList<>();
        for (int row : modsTable.getSelectedRows()) {
            if (row >= 0 && row < modsJars.size()) {
                selected.add(modsJars.get(row));
            }
        }
        return selected;
    }

    private void selectAllUnauthorized() {
        List<Integer> rows = ThirdTierActions.unauthorizedRows(modsJars);
        if (rows.isEmpty()) {
            modsStatus.setForeground(MUTED);
            modsStatus.setText("当前没有未授权（黑名单）jar 可选。");
            return;
        }
        modsTable.clearSelection();
        for (int row : rows) {
            modsTable.addRowSelectionInterval(row, row);
        }
        modsStatus.setForeground(MUTED);
        modsStatus.setText("已全选 " + rows.size() + " 个未授权（黑名单）jar；点“取消黑名单（加入白名单）”写入 trust.jsonl。");
        updateThirdTierButtons();
    }

    private void cancelBlacklistSelected() {
        List<ModsScanner.ModJar> selected = selectedMods();
        List<ModsScanner.ModJar> applicable = ThirdTierActions.applicable(
                selected, ThirdTierActions.Action.WHITELIST);
        if (applicable.isEmpty()) {
            modsStatus.setForeground(WARN);
            modsStatus.setText(selected.isEmpty()
                    ? "先在表格里选中至少 1 个“未授权/已拦截”jar。"
                    : "选中的行里没有可取消黑名单的未授权 jar：W1/W2/W3 已在白名单（W1/W2 受保护）。");
            return;
        }
        int confirm = JOptionPane.showConfirmDialog(this,
                ThirdTierActions.confirmMessage(ThirdTierActions.Action.WHITELIST,
                        applicable, thirdTierActive)
                        + (selected.size() > applicable.size()
                        ? "\n（另有 " + (selected.size() - applicable.size())
                            + " 个非未授权行会被忽略）" : ""),
                "取消黑名单（加入白名单）", JOptionPane.YES_NO_OPTION,
                JOptionPane.WARNING_MESSAGE);
        if (confirm != JOptionPane.YES_OPTION) {
            modsStatus.setForeground(MUTED);
            modsStatus.setText("已取消：没有写 trust.jsonl。");
            return;
        }
        applyThirdTierAction(ThirdTierActions.Action.WHITELIST, applicable);
    }

    private void addBlacklistSelected() {
        List<ModsScanner.ModJar> selected = selectedMods();
        List<ModsScanner.ModJar> applicable = ThirdTierActions.applicable(
                selected, ThirdTierActions.Action.BLACKLIST);
        if (applicable.isEmpty()) {
            modsStatus.setForeground(WARN);
            if (selected.isEmpty()) {
                modsStatus.setText("先在表格里选中至少 1 个 W3 trust 行。");
            } else {
                // 优先说明受保护/已在黑名单的原因。
                String reason = "";
                for (ModsScanner.ModJar jar : selected) {
                    String candidate = ThirdTierActions.rejectReason(
                            jar, ThirdTierActions.Action.BLACKLIST);
                    if (!candidate.isBlank()) {
                        reason = candidate;
                        break;
                    }
                }
                modsStatus.setText(reason.isBlank()
                        ? "选中的行里没有可加入黑名单的 W3 trust 行。"
                        : reason);
            }
            return;
        }
        int confirm = JOptionPane.showConfirmDialog(this,
                ThirdTierActions.confirmMessage(ThirdTierActions.Action.BLACKLIST,
                        applicable, thirdTierActive)
                        + (selected.size() > applicable.size()
                        ? "\n（另有 " + (selected.size() - applicable.size())
                            + " 个非 W3 行会被忽略：平台/本模组受保护，未授权行已在黑名单）" : ""),
                "加入黑名单（移出白名单）", JOptionPane.YES_NO_OPTION,
                JOptionPane.WARNING_MESSAGE);
        if (confirm != JOptionPane.YES_OPTION) {
            modsStatus.setForeground(MUTED);
            modsStatus.setText("已取消：没有写 trust.jsonl。");
            return;
        }
        applyThirdTierAction(ThirdTierActions.Action.BLACKLIST, applicable);
    }

    /**
     * 对选中的合法行执行白名单/黑名单操作并立即原子保存；失败时从磁盘重读，
     * 保持内存与磁盘一致，不留半写文件。
     */
    private void applyThirdTierAction(ThirdTierActions.Action action,
                                      List<ModsScanner.ModJar> applicable) {
        if (!gameDirAllowsTrustWrite()) {
            modsStatus.setForeground(ERROR);
            modsStatus.setText("游戏目录无效，拒绝写入 trust.jsonl（实际目标=" + files.trustFile() + "）");
            return;
        }
        if (trust == null) {
            trust = files.readTrust();
        }
        ThirdTierActions.Result result = ThirdTierActions.apply(applicable, action, trust);
        if (result.applied() == 0) {
            refreshTrustList();
            modsStatus.setForeground(WARN);
            modsStatus.setText(action.label() + "：没有可写条目"
                    + (result.firstSkipReason().isBlank() ? "" : "（" + result.firstSkipReason() + "）"));
            return;
        }
        try {
            this.trust = trust.save();
        } catch (RuntimeException error) {
            this.trust = files.readTrust();
            refreshTrustList();
            refreshThirdTier();
            modsStatus.setForeground(ERROR);
            modsStatus.setText("写入 trust.jsonl 失败（未写盘，内存已回滚到磁盘状态）："
                    + saveFailureReason(error, files.trustFile()));
            return;
        }
        refreshTrustList();
        refreshThirdTier();
        modsStatus.setForeground(new Color(0x1E7B34));
        String skipped = result.skipped() > 0
                ? "（跳过 " + result.skipped() + " 个：" + result.firstSkipReason() + "）" : "";
        if (action == ThirdTierActions.Action.WHITELIST) {
            modsStatus.setText("已取消黑名单（加入白名单）：" + result.applied()
                    + " 个 jar 写入 trust.jsonl 并原子保存、读回校验；行已变 W3" + skipped + "。"
                    + (thirdTierActive
                    ? "运行中的游戏在下一轮准入扫描会撤销其已执行的 V2–V9/V11；V1 不可逆。"
                    : "当前 tier 不执行拦截，只有 tier=3 才会拦。"));
        } else {
            modsStatus.setText("已加入黑名单（移出白名单）：" + result.applied()
                    + " 个 jar 的 trust 条目已移除并原子保存、读回校验；行已变回未授权" + skipped + "。"
                    + (thirdTierActive
                    ? "tier=3 下已加载类可能开始被处置；V1 不可逆，重启进程才能完全恢复。"
                    : "当前 tier 不执行拦截，只有 tier=3 才会拦。"));
        }
        status.setText("trust.jsonl 已更新并读回校验：" + files.trustFile());
    }

    private void startThirdTier() {
        List<ModsScanner.ModJar> blocked = blockedJars();
        // 不再因为"扫描为空"拒绝开启：第三档是运行期准入制（运行时每 60s 扫描 mods/），
        // 本页扫描只是预览；游戏目录没选对时扫出 0 个属正常现象，不应阻塞开关。
        PolicyEditorModel.Targets parsed = PolicyEditorModel.parseTargets(targetsArea.getText());
        if (!parsed.ok()) {
            status.setText("未开启：targets 有非法行，请先修正（不会弹模态框）。");
            selectTab(TAB_TARGETS);
            return;
        }
        String mode = selectedMode();
        String block = saveBlockText(mode, parsed.values());
        if (!block.isEmpty()) {
            status.setText("未开启：" + block);
            selectTab("purge".equals(mode) ? TAB_TARGETS : TAB_MODE);
            return;
        }

        StringBuilder body = new StringBuilder();
        body.append("即将把 pluginguard.tier 设为 3（第三档准入制）。\n\n");
        if (blocked.isEmpty()) {
            body.append("本页扫描未发现未授权 jar（游戏目录可能没选对，或 mods/ 为空）。\n");
            body.append("这不影响开启：运行时会自己持续扫描 mods/，并默认拦截所有非白名单 jar。\n\n");
        } else {
            body.append("预览：将被拦的 jar（").append(blocked.size()).append(" 个）：\n");
            for (ModsScanner.ModJar jar : blocked) {
                body.append("  - ").append(jar.fileName()).append("  ").append(jar.sha12()).append('\n');
            }
            body.append('\n');
        }
        body.append(THIRD_TIER_CONSEQUENCE).append("\n\n确认开启第三档？");
        int confirm = JOptionPane.showConfirmDialog(this, body.toString(),
                "第三档确认（P3-E）", JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE);
        if (confirm != JOptionPane.YES_OPTION) {
            status.setText("已取消：pluginguard.tier 未改变。");
            return;
        }

        // 点确认后才把 targets/档位落到文档，再写 tier=3（避免取消时改了内存文档）。
        document.pluginguardTargets.clear();
        document.pluginguardTargets.addAll(parsed.values());
        document.mode = mode;
        PolicyDocument before = document.copy();
        PolicyResolver.Result beforeResolved = resolved;
        this.document = PolicyEditorModel.setOverride(document, "pluginguard.tier", "3");
        this.resolved = PolicyResolver.resolve(document);
        status.setText("正在写入 pluginguard.tier=3…");
        if (!persist(false)) {
            this.document = before;
            this.resolved = beforeResolved;
            refreshAll();
            status.setText("开启失败（未写盘）：pluginguard.tier 保持原值。");
            return;
        }
        ArrayList<String> names = new ArrayList<>();
        for (ModsScanner.ModJar jar : blocked) {
            names.add(jar.fileName());
        }
        status.setText("第三档已开启（只对本次进程生效）：" + blocked.size()
                + " 个 jar 将被拦；V1 已打空的类重启前不可还原。");
        modsStatus.setForeground(ERROR);
        modsStatus.setText("已拦截 " + blocked.size() + " 个 jar：" + String.join("、", names));
    }

    private void undoThirdTier() {
        int confirm = JOptionPane.showConfirmDialog(this,
                "撤销第三档：把 pluginguard.tier 改回 1，并停止新的准入处置。\n\n"
                        + "V1 不可还原：已经 hollow（打空）的类在本次进程内无法恢复；\n"
                        + "只有重启游戏进程才会完全恢复。撤销不会修改任何 jar 文件。\n\n确认撤销？",
                "撤销第三档（V1 不可还原）", JOptionPane.YES_NO_OPTION,
                JOptionPane.WARNING_MESSAGE);
        if (confirm != JOptionPane.YES_OPTION) {
            status.setText("已取消撤销。");
            return;
        }
        PolicyDocument before = document.copy();
        PolicyResolver.Result beforeResolved = resolved;
        this.document = PolicyEditorModel.setOverride(document, "pluginguard.tier", "1");
        this.resolved = PolicyResolver.resolve(document);
        if (!persist(false)) {
            this.document = before;
            this.resolved = beforeResolved;
            refreshAll();
            status.setText("撤销失败（未写盘）：pluginguard.tier 保持 3。");
            return;
        }
        status.setText("已撤销第三档（tier=1）：停止新的准入处置；已 hollow 的类仍需重启才能还原。");
        modsStatus.setForeground(MUTED);
        modsStatus.setText("第三档已撤销（V1：本次进程内已 hollow 的类不可还原）。");
    }

    // ===================== 启动参数 / 诊断 =====================

    private void refreshStartup() {
        PolicyFiles.GameDirCheck check = files == null ? null : files.gameDirCheck();
        if (check != null && !check.ok()) {
            startupArea.setText("# 游戏目录无效，拒绝生成启动参数\n"
                    + "# reason: " + check.reason() + "\n"
                    + "# gameDir: " + check.gameDir() + "\n"
                    + "# target: " + check.target() + "\n");
            startupArea.setCaretPosition(0);
            startupOptions.setText("");
            startupNotes.setText("游戏目录无效：" + check.message());
            return;
        }
        StartupArgs.Plan plan = StartupArgs.build(gameDir, resolved);
        StringBuilder text = new StringBuilder();
        // 有可用 DLL 时第一行就是 -agentpath；没有 DLL 时只输出 -javaagent，避免 JVM 初始化失败。
        text.append(plan.text());
        text.append("\n# jar: ").append(plan.agentJar())
                .append(plan.agentJarExists() ? "" : "（缺失）").append('\n');
        text.append("# dll: ").append(plan.nativeLib())
                .append(plan.nativeLibExists() ? "" : "（缺失，-javaagent fallback）").append('\n');
        startupArea.setText(text.toString());
        startupArea.setCaretPosition(0);
        startupOptions.setText(plan.agentPathOptions());
        startupNotes.setText(plan.notes().isEmpty() ? " " : String.join("；", plan.notes()));
    }

    private void copyStartupArgs() {
        PolicyFiles.GameDirCheck check = files == null ? null : files.gameDirCheck();
        if (check != null && !check.ok()) {
            status.setText("无法复制启动参数：游戏目录无效（" + check.reason() + "）");
            return;
        }
        StartupArgs.Plan plan = StartupArgs.build(gameDir, resolved);
        copyText(plan.text(), plan.first().startsWith("-agentpath:")
                ? "启动参数已复制（-agentpath 在最前）"
                : "启动参数已复制（未找到 native DLL，仅 -javaagent）");
    }

    private void refreshDiagnostics() {
        diagnosticsArea.setText(Diagnostics.render(gameDir));
        diagnosticsArea.setCaretPosition(0);
    }

    private void copyText(String text, String message) {
        try {
            Toolkit.getDefaultToolkit().getSystemClipboard()
                    .setContents(new StringSelection(text == null ? "" : text), null);
            status.setText(message);
        } catch (RuntimeException error) {
            status.setText("复制失败：" + error.getMessage());
        }
    }

    private void warnIfBrokenOnStart() {
        if (!brokenFile) {
            return;
        }
        JOptionPane.showMessageDialog(this,
                "policy.json 无法解析，已回落为 coexist 默认值。\n\n"
                        + "原因：" + loadError + "\n\n"
                        + "原文件保持原样，没有覆盖。只有你点“保存”才会写回；\n"
                        + "建议先修正/备份原文件。",
                "策略文件损坏", JOptionPane.WARNING_MESSAGE);
    }

    private void showError(String title, Throwable error) {
        String detail = error == null || error.getMessage() == null ? "" : error.getMessage();
        JOptionPane.showMessageDialog(this,
                title + "\n\n" + (detail.isEmpty() ? "没有更多信息。" : "技术细节（用于排查）：" + detail),
                title, JOptionPane.ERROR_MESSAGE);
    }

    private static String escapeHtml(String text) {
        return text == null ? "" : text.replace("&", "&amp;")
                .replace("<", "&lt;").replace(">", "&gt;");
    }

    // ===================== 表格模型 =====================

    private final class SwitchTableModel extends AbstractTableModel {
        private final String[] columns = {"id", "当前有效值", "来源", "默认值",
                "生效方式", "风险", "覆盖"};

        @Override
        public int getRowCount() {
            return PolicyEditorModel.tableRowCount();
        }

        @Override
        public int getColumnCount() {
            return columns.length;
        }

        @Override
        public String getColumnName(int column) {
            return columns[column];
        }

        @Override
        public Object getValueAt(int row, int column) {
            PolicySwitch item = PolicyEditorModel.tableRows().get(row);
            if (resolved == null) {
                return "";
            }
            return switch (column) {
                case 0 -> item.id();
                case 1 -> resolved.value(item.id());
                case 2 -> PolicyEditorModel.sourceText(resolved.source(item.id()));
                case 3 -> item.defaultValue();
                case 4 -> item.apply().wire
                        + (item.apply().isHot() ? "" : " · 需要重启");
                case 5 -> item.risk();
                case 6 -> document != null && document.override.containsKey(item.id())
                        ? document.override.get(item.id()) : FOLLOW_MODE;
                default -> "";
            };
        }

        @Override
        public boolean isCellEditable(int row, int column) {
            return column == 6 && PolicyEditorModel.editable(
                    PolicyEditorModel.tableRows().get(row));
        }

        @Override
        public void setValueAt(Object value, int row, int column) {
            if (column != 6 || refreshing) {
                return;
            }
            PolicySwitch item = PolicyEditorModel.tableRows().get(row);
            onOverrideChanged(item.id(), value == null ? FOLLOW_MODE : String.valueOf(value));
        }
    }

    /** 每行按该开关自己的档位集生成下拉框。 */
    private final class OverrideCellEditor extends AbstractCellEditor implements TableCellEditor {
        private JComboBox<String> combo;
        private int editingRow = -1;

        @Override
        public Component getTableCellEditorComponent(JTable table, Object value,
                                                     boolean isSelected, int row, int column) {
            this.editingRow = row;
            PolicySwitch item = PolicyEditorModel.tableRows().get(row);
            combo = new JComboBox<>();
            combo.addItem(FOLLOW_MODE);
            for (String option : item.selectableValues()) {
                combo.addItem(option);
            }
            combo.setSelectedItem(value == null ? FOLLOW_MODE : String.valueOf(value));
            combo.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
            updateComboTooltip(combo, item);
            combo.addActionListener(e -> updateComboTooltip(combo, item));
            SwingUtilities.invokeLater(() -> {
                if (combo != null && !combo.isPopupVisible()) {
                    combo.showPopup();
                }
            });
            return combo;
        }

        @Override
        public Object getCellEditorValue() {
            return combo == null || combo.getSelectedItem() == null
                    ? FOLLOW_MODE : combo.getSelectedItem();
        }

        private void updateComboTooltip(JComboBox<String> box, PolicySwitch item) {
            if (box == null) {
                return;
            }
            Object selected = box.getSelectedItem();
            String value = selected == null ? FOLLOW_MODE : String.valueOf(selected);
            if (FOLLOW_MODE.equals(value)) {
                box.setToolTipText("跟随档位：不写 override，按当前 mode 映射生效");
                return;
            }
            String doc = PolicyCatalog.valueDoc(item.id(), value);
            box.setToolTipText(doc.isEmpty() ? value : value + "：" + doc);
        }
    }

    private final class SwitchRenderer extends DefaultTableCellRenderer {
        @Override
        public Component getTableCellRendererComponent(JTable table, Object value,
                                                       boolean isSelected, boolean hasFocus,
                                                       int row, int column) {
            Component component = super.getTableCellRendererComponent(table, value,
                    isSelected, hasFocus, row, column);
            PolicySwitch item = PolicyEditorModel.tableRows().get(row);
            if (!isSelected) {
                component.setBackground(item.apply().isHot() ? Color.WHITE
                        : new Color(0xF0F1F3));
                component.setForeground(item.apply().isHot() ? Color.BLACK : new Color(0x555555));
            }
            // P2：closeall=on 是“全屏都打不开”的高风险档，整行红字常驻。
            if ("deathtrap.closeall".equals(item.id())
                    && "on".equals(String.valueOf(value))) {
                component.setForeground(PolicyEditorFrame.ERROR);
                if (component instanceof JLabel label) {
                    label.setText(String.valueOf(value) + "（高风险：所有界面都会关）");
                }
            }
            if (component instanceof JLabel label) {
                if (column == 1) {
                    String doc = PolicyCatalog.valueDoc(item.id(), String.valueOf(value));
                    label.setToolTipText(doc.isEmpty() ? String.valueOf(value)
                            : value + "：" + doc);
                } else if (column == 5) {
                    label.setToolTipText(String.valueOf(value));
                } else if (column == 0) {
                    label.setToolTipText(PolicyCatalog.scopeDoc(item.id()));
                } else if (column == 6) {
                    String selected = String.valueOf(value);
                    if (FOLLOW_MODE.equals(selected)) {
                        label.setToolTipText("跟随档位：不写 override，按当前 mode 映射生效");
                    } else {
                        String doc = PolicyCatalog.valueDoc(item.id(), selected);
                        label.setToolTipText(doc.isEmpty() ? selected : selected + "：" + doc);
                    }
                } else {
                    label.setToolTipText(null);
                }
            }
            return component;
        }
    }

    private final class ModsTableModel extends AbstractTableModel {
        private final String[] columns = {"jar", "SHA-12", "判定", "说明"};

        @Override
        public int getRowCount() {
            return modsJars.size();
        }

        @Override
        public int getColumnCount() {
            return columns.length;
        }

        @Override
        public String getColumnName(int column) {
            return columns[column];
        }

        @Override
        public Object getValueAt(int row, int column) {
            if (row < 0 || row >= modsJars.size()) {
                return "";
            }
            ModsScanner.ModJar jar = modsJars.get(row);
            return switch (column) {
                case 0 -> jar.fileName();
                case 1 -> jar.sha12();
                case 2 -> jar.verdict(thirdTierActive);
                case 3 -> jar.reason();
                default -> "";
            };
        }
    }

    /** 未授权行红字；已拦截行加粗红底；W1/W2/W3 绿字。 */
    private final class ModsRenderer extends DefaultTableCellRenderer {
        @Override
        public Component getTableCellRendererComponent(JTable table, Object value,
                                                       boolean isSelected, boolean hasFocus,
                                                       int row, int column) {
            Component component = super.getTableCellRendererComponent(table, value,
                    isSelected, hasFocus, row, column);
            if (row < 0 || row >= modsJars.size()) {
                return component;
            }
            ModsScanner.ModJar jar = modsJars.get(row);
            if (!isSelected) {
                if (jar.blocked()) {
                    component.setBackground(thirdTierActive ? new Color(0xFFE5E1)
                            : new Color(0xFFF4F2));
                    component.setForeground(PolicyEditorFrame.ERROR);
                } else {
                    component.setBackground(Color.WHITE);
                    component.setForeground(new Color(0x1E7B34));
                }
            }
            if (component instanceof JLabel label) {
                label.setToolTipText(jar.path().toString() + "  " + jar.sha256());
                if (column == 2) {
                    label.setFont(label.getFont().deriveFont(
                            jar.blocked() ? Font.BOLD : Font.PLAIN));
                }
            }
            return component;
        }
    }
}
