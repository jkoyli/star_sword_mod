package cn.autoforged.star_sword_mod_1785589476.policyeditor;

import cn.autoforged.star_sword_mod_1785589476.policy.PolicyCatalog;
import cn.autoforged.star_sword_mod_1785589476.policy.PolicyDocument;
import cn.autoforged.star_sword_mod_1785589476.policy.PolicyResolver;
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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 最小但完整的策略编辑器主窗口。
 *
 * <p>五个页签对应 docs/policy.md §6：档位 / 开关总表 / targets / 启动参数 / 诊断。
 * 所有开关行都从 {@link PolicyCatalog} 读取；本类不硬编码第二份默认值或档位。
 * 只读写 {@code <gameDir>/config/star_sword/*}，绝不碰 {@code mods/*.jar}。
 */
public final class PolicyEditorFrame extends JFrame {

    private static final Color BG = Color.WHITE;
    private static final Color MUTED = new Color(0x6E6E6E);
    private static final Color ACCENT = new Color(0x2F6FD0);
    private static final Color WARN = new Color(0x9A6A00);
    private static final Color ERROR = new Color(0xB03A2E);
    private static final String FOLLOW_MODE = "（跟随档位）";

    private Path gameDir;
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

    private final SwitchTableModel switchModel = new SwitchTableModel();
    private final JTable switchTable = new JTable(switchModel);

    private final JTextArea targetsArea = new JTextArea();
    private final JLabel targetsStatus = new JLabel(" ");
    private final DefaultListModel<TrustFile.Entry> trustModel = new DefaultListModel<>();
    private final JList<TrustFile.Entry> trustList = new JList<>(trustModel);
    private final JTextField trustPath = new JTextField();
    private final JTextField trustSha = new JTextField();
    private final JTextField trustNote = new JTextField();
    private final JLabel trustStatus = new JLabel(" ");

    private final JTextArea startupArea = new JTextArea();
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
        this.files = new PolicyFiles(gameDir);
        this.gameDirField.setText(gameDir.toString());
        EditorPrefs.saveGameDir(gameDir);
        reloadFromDisk(false);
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
        status.setToolTipText(files.policyFile().toString());
    }

    private void recompute() {
        this.resolved = PolicyResolver.resolve(document);
        this.switchModel.fireTableDataChanged();
        updateModeDelta();
        updateTargetsState();
        refreshStartup();
        updateSaveButton();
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
            updateSaveButton();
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

        JLabel subtitle = new JLabel(
                "默认 coexist（只记录，不主动清除）；只读写 config/star_sword/*，不修改 mods/*.jar。");
        subtitle.setFont(subtitle.getFont().deriveFont(Font.PLAIN, 11f));
        subtitle.setForeground(MUTED);

        loadNotice.setFont(loadNotice.getFont().deriveFont(Font.PLAIN, 11f));
        loadNotice.setForeground(MUTED);

        panel.add(title);
        panel.add(Box.createVerticalStrut(3));
        panel.add(subtitle);
        panel.add(Box.createVerticalStrut(3));
        panel.add(loadNotice);
        return panel;
    }

    private JTabbedPane buildTabs() {
        tabs.addTab("档位", buildModeTab());
        tabs.addTab("开关总表", buildSwitchTab());
        tabs.addTab("targets", buildTargetsTab());
        tabs.addTab("启动参数", buildStartupTab());
        tabs.addTab("诊断", buildDiagnosticsTab());
        return tabs;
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

        JPanel modes = new JPanel(new GridLayout(3, 1, 0, 2));
        modes.setBackground(BG);
        for (String mode : PolicyCatalog.MODES) {
            JRadioButton button = new JRadioButton(mode + "  —  " + modeExplanation(mode));
            button.setBackground(BG);
            button.setFont(button.getFont().deriveFont(Font.PLAIN, 12f));
            button.setActionCommand(mode);
            button.addActionListener(e -> {
                if (refreshing) {
                    return;
                }
                document.mode = mode;
                document.updatedAt = PolicyDocument.now();
                document.by = "PolicyEditor";
                recompute();
                status.setText("档位已切换为 " + mode + "（点保存写盘；policy.mode 是 hot，写盘后 200ms 内生效）");
            });
            modeGroup.add(button);
            modeButtons.add(button);
            modes.add(button);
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

    private static String modeExplanation(String mode) {
        return switch (mode) {
            case "coexist" -> "只记录，不主动清除；主动清除档会被强制回落";
            case "defend" -> "武装拦截（attachguard/exitblock=block），但仍不改写目标";
            case "purge" -> "点名清除 targets；必须填 64 hex，只对本次进程生效";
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
                "10 项总表（顺序/默认值/档位全部来自 PolicyCatalog；灰底=需要重启）"));
        card.add(new JScrollPane(switchTable), BorderLayout.CENTER);
        panel.add(card, BorderLayout.CENTER);

        JLabel hint = new JLabel("绿色列“覆盖”可编辑：选“跟随档位”清除 override；hot 项改动立即原子写 policy.json，"
                + "restart 项写盘后需重启。dispatch 只展示不可编辑。");
        hint.setForeground(MUTED);
        hint.setFont(hint.getFont().deriveFont(Font.PLAIN, 11f));
        panel.add(hint, BorderLayout.SOUTH);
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
                "只读诊断：文件 / mtime / 摘要 / 进程 / order.premain"));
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
        updateSaveButton();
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

    private void saveTrustFile() {
        try {
            this.trust = trust.save();
            refreshTrustList();
            trustStatus.setForeground(new Color(0x1E7B34));
            trustStatus.setText("已原子写回合法行：" + trust.file());
        } catch (RuntimeException error) {
            trustStatus.setForeground(ERROR);
            trustStatus.setText("保存失败：" + error.getMessage());
            showError("保存 trust.jsonl 失败", error);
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
                ? PolicyEditorModel.saveBlockReason(selectedMode(), parsed.values())
                : "targets 有非法行";
        saveButton.setEnabled(block.isEmpty());
        saveButton.setToolTipText(block.isEmpty() ? "确认后原子写 policy.json"
                : "不可保存：" + block);
        if (!block.isEmpty()) {
            status.setText("保存禁用：" + block);
        }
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
        if (!collectTargetsIntoDocument()) {
            return;
        }
        document.mode = selectedMode();
        PolicyEditorModel.Targets parsed = PolicyEditorModel.parseTargets(targetsArea.getText());
        String block = PolicyEditorModel.saveBlockReason(document.mode, parsed.values());
        if (!block.isEmpty()) {
            showError("不能保存", new IllegalArgumentException(block));
            return;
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

    /** 原子写 + 读回校验。interactive=false 时用于 hot 实时写，不弹确认框。 */
    private boolean persist(boolean interactive) {
        if (document == null) {
            return false;
        }
        List<String> errors = PolicyFiles.validateForSave(document);
        if (!errors.isEmpty()) {
            showError("策略校验失败，未写盘", new IllegalArgumentException(String.join("\n", errors)));
            return false;
        }
        document.updatedAt = PolicyDocument.now();
        document.by = "PolicyEditor";
        try {
            this.document = files.save(document);
            this.resolved = PolicyResolver.resolve(document);
            this.brokenFile = false;
            this.loadError = "";
            loadNotice.setText("已保存并读回校验：" + files.policyFile());
            loadNotice.setForeground(MUTED);
            status.setText(interactive ? "保存成功（原子写 + 读回校验）"
                    : "hot 项已实时保存（原子写 + 读回校验）");
            refreshAll();
            return true;
        } catch (RuntimeException error) {
            status.setText("保存失败：" + error.getMessage());
            showError("保存 policy.json 失败", error);
            return false;
        }
    }

    private void refreshStartup() {
        StartupArgs.Plan plan = StartupArgs.build(gameDir, resolved);
        StringBuilder text = new StringBuilder();
        text.append("# ").append(StartupArgs.orderCriterion()).append("\n\n");
        text.append(plan.text());
        text.append("\n# jar: ").append(plan.agentJar())
                .append(plan.agentJarExists() ? "" : "（缺失）").append('\n');
        text.append("# dll: ").append(plan.nativeLib())
                .append(plan.nativeLibExists() ? "" : "（缺失，-javaagent fallback）").append('\n');
        startupArea.setText(text.toString());
        startupArea.setCaretPosition(0);
        startupNotes.setText(plan.notes().isEmpty() ? " " : String.join("；", plan.notes()));
    }

    private void copyStartupArgs() {
        StartupArgs.Plan plan = StartupArgs.build(gameDir, resolved);
        copyText(plan.text(), "启动参数已复制（-agentpath 在最前）");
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
        JOptionPane.showMessageDialog(this,
                title + "：\n" + (error == null ? "" : error.getMessage()),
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
            if (component instanceof JLabel label) {
                label.setToolTipText(column == 5 ? String.valueOf(value) : null);
            }
            return component;
        }
    }
}
