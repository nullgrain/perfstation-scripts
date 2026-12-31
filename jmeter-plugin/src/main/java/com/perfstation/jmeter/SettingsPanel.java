package com.perfstation.jmeter;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.awt.RenderingHints;
import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JComponent;
import javax.swing.JFileChooser;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JPasswordField;
import javax.swing.JTextField;
import javax.swing.UIManager;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;

/** The fields of the settings dialog. */
final class SettingsPanel extends JPanel {

    private static final int COLUMNS = 32;
    private static final String FIXED = "The PerfStation listener of the test plan has an expression. Change it there.";
    /** The fields that must have a value, and their names in a message. Some are required only to send the results. */
    private static final Map<String, String> REQUIRED = new LinkedHashMap<>();

    static {
        REQUIRED.put(PluginConfig.PROJECT, "the project");
        REQUIRED.put(PluginConfig.SCENARIO, "the scenario");
        REQUIRED.put(PluginConfig.ENVIRONMENT, "the environment");
        REQUIRED.put(PluginConfig.URL, "the server address");
        REQUIRED.put(PluginConfig.API_TOKEN, "the API token");
    }

    private final PlanSettings plan;
    private final UnaryOperator<String> environmentVariables;
    private final Map<String, JTextField> fields = new LinkedHashMap<>();
    final JComboBox<SendMode> sendResults;
    final JCheckBox usePlanName = new Option("Use the test plan name");
    private String ownScenario = "";
    private final JLabel problem = new TextLabel(" ");
    private final JLabel connectionNote = note(" ");
    private final List<RowTitle> rowTitles = new ArrayList<>();
    /** The names of the red fields. */
    private final Set<String> fieldsWithProblem = new LinkedHashSet<>();

    SettingsPanel(PlanSettings plan, UnaryOperator<String> environmentVariables) {
        this.plan = plan;
        this.environmentVariables = environmentVariables;
        setLayout(new BoxLayout(this, BoxLayout.Y_AXIS));

        JPanel planGroup = group("Test plan");
        addRow(planGroup, "Project: *", field(PluginConfig.PROJECT, new TextField()), null);
        addRow(planGroup, "Scenario:", field(PluginConfig.SCENARIO, new TextField()), usePlanName);
        addRow(planGroup, "Environment: *", field(PluginConfig.ENVIRONMENT, new TextField()), null);
        sendResults = new JComboBox<>(plan.sendModes());
        sendResults.setSelectedItem(plan.sendMode());
        if (sendResults.getItemAt(sendResults.getItemCount() - 1) == SendMode.IN_LISTENER) {
            sendResults.setToolTipText(FIXED);
        }
        sendResults.addItemListener(event -> showSendMode());
        addRow(planGroup, "Send the results:", sendResults, null);
        addNote(planGroup, "* Required. These settings are a part of the test plan. Save the test plan to keep them.");
        usePlanName.setEnabled(!plan.isFixed(PluginConfig.SCENARIO));
        usePlanName.setSelected(plan.get(PluginConfig.SCENARIO).isEmpty());
        usePlanName.addItemListener(event -> showScenario());
        showScenario();

        JPanel connectionGroup = group("Connection");
        addRow(connectionGroup, "Server address:", field(PluginConfig.URL, new TextField("https://perfstation.example.com")), null);
        addRow(connectionGroup, "Listener address:",
                field(PluginConfig.LISTENER_URL, new TextField("The same as the server address")), null);
        addNote(connectionGroup, "Only to send during the test, if the listener has a different address or port.");
        addRow(connectionGroup, "API token:", field(PluginConfig.API_TOKEN, new PasswordField()), null);
        connectionGroup.add(connectionNote, notePosition(connectionGroup));
        showSendMode();
        JTextField certificate = field(PluginConfig.CA_CERT, new TextField());
        addRow(connectionGroup, "CA certificate:", certificate, browseButton(certificate));
        addNote(connectionGroup, "Only for a server with its own certificate authority or a self-signed certificate.");
        addNote(connectionGroup, plan.isInListener(PluginConfig.API_TOKEN)
                ? "The plugin saves the token in the test plan. The token is plain text there."
                : "These settings are only on this computer, in user.properties. The token is plain text there.");

        JPanel cliGroup = group("PerfStation CLI");
        JTextField cli = field(PluginConfig.CLI_PATH, new TextField());
        addRow(cliGroup, "CLI path:", cli, browseButton(cli));
        addNote(cliGroup, "Necessary to send the results after the test, and to analyze them in Feather Wand.");

        problem.setForeground(errorColor());
        problem.setAlignmentX(Component.LEFT_ALIGNMENT);
        problem.setBorder(BorderFactory.createEmptyBorder(0, 8, 0, 0));
        add(planGroup);
        add(Box.createVerticalStrut(8));
        add(connectionGroup);
        add(Box.createVerticalStrut(8));
        add(cliGroup);
        add(Box.createVerticalStrut(8));
        add(problem);
    }

    private JTextField field(String name, JTextField field) {
        field.setText(plan.get(name));
        field.setEnabled(!plan.isFixed(name));
        if (plan.isFixed(name)) {
            field.setToolTipText(FIXED);
        } else if (plan.isInListener(name)) {
            field.setToolTipText("This value is in the PerfStation listener of the test plan.");
        }
        field.getDocument().addDocumentListener(new ClearProblem(name));
        fields.put(name, field);
        return field;
    }

    JTextField field(String name) {
        return fields.get(name);
    }

    /** The scenario is empty when the plugin uses the name of the test plan. */
    String value(String name) {
        if (PluginConfig.SCENARIO.equals(name) && usePlanName.isSelected()) {
            return "";
        }
        JTextField field = fields.get(name);
        return (field instanceof JPasswordField ? new String(((JPasswordField) field).getPassword()) : field.getText())
                .trim();
    }

    /** The field shows the name of the test plan, but the plugin reads the name again at the start of each test. */
    private void showScenario() {
        JTextField field = fields.get(PluginConfig.SCENARIO);
        if (usePlanName.isSelected()) {
            ownScenario = field.getText();
            field.setText(plan.planName());
        } else {
            field.setText(ownScenario.isEmpty() ? field.getText() : ownScenario);
        }
        field.setEnabled(!usePlanName.isSelected() && !plan.isFixed(PluginConfig.SCENARIO));
        clearProblem(PluginConfig.SCENARIO);
    }

    /** The CLI can have its own address and its own token. The plugin itself has only the environment variable. */
    private void showSendMode() {
        connectionNote.setText(sendMode() == SendMode.AFTER_TEST
                ? "Without an address or a token, the CLI uses its own (" + PerfStationCli.TOKEN_VARIABLE + ")."
                : "Without a token, the plugin uses the environment variable " + PluginConfig.API_TOKEN_VARIABLE + ".");
        clearProblems();
    }

    /** Makes the fields with a problem red and shows the message. Returns true when the settings are correct. */
    boolean check() {
        clearProblems();
        fieldsWithProblem.addAll(missingFields());
        if (!fieldsWithProblem.isEmpty()) {
            showMissingFields();
            return false;
        }
        for (String name : fields.keySet()) {
            String message = findWrongValue(name);
            if (message != null) {
                fieldsWithProblem.add(name);
                problem.setText(message);
                repaint();
                return false;
            }
        }
        return true;
    }

    private void showMissingFields() {
        List<String> titles = fieldsWithProblem.stream().map(REQUIRED::get).collect(Collectors.toList());
        int last = titles.size() - 1;
        problem.setText("Enter " + (last == 0 ? "" : String.join(", ", titles.subList(0, last)) + " and ")
                + titles.get(last) + ".");
        repaint();
    }

    private void clearProblems() {
        fieldsWithProblem.clear();
        problem.setText(" ");
        repaint();
    }

    /** After a change of a value, its message is possibly not correct any more. */
    private void clearProblem(String name) {
        if (!fieldsWithProblem.remove(name)) {
            return;
        }
        // Only missing values can have more than one red field.
        if (fieldsWithProblem.isEmpty()) {
            clearProblems();
        } else {
            showMissingFields();
        }
    }

    boolean hasProblem(String name) {
        return fieldsWithProblem.contains(name);
    }

    String shownProblem() {
        return problem.getText().trim();
    }

    private List<String> missingFields() {
        boolean sends = sendMode() != SendMode.OFF;
        boolean hasTokenVariable = hasVariable(PluginConfig.API_TOKEN_VARIABLE)
                || sendMode() == SendMode.AFTER_TEST && hasVariable(PerfStationCli.TOKEN_VARIABLE);
        List<String> missing = new ArrayList<>(REQUIRED.keySet());
        missing.removeIf(name -> !value(name).isEmpty());
        if (usePlanName.isSelected()) {
            missing.remove(PluginConfig.SCENARIO);
        }
        if (sendMode() != SendMode.DURING_TEST) {
            missing.remove(PluginConfig.URL);
        }
        if (!sends || hasTokenVariable) {
            missing.remove(PluginConfig.API_TOKEN);
        }
        return missing;
    }

    /** Returns null when the value is correct. */
    private String findWrongValue(String name) {
        String value = value(name);
        if (plan.hasUnusableVariable(name, value)) {
            return "JMeter does not replace a variable here. Use a property, for example ${__P(environment)}.";
        }
        if (PlanSettings.isExpression(value)) {
            return plan.canBeExpression(name) ? null
                    : "Expressions are possible only in the settings of the test plan.";
        }
        switch (name) {
            case PluginConfig.SCENARIO:
                if (usePlanName.isSelected()) {
                    return sendMode() == SendMode.OFF ? null : PlanName.findProblem(plan.planName());
                }
                return findLongName(name, value);
            case PluginConfig.PROJECT:
            case PluginConfig.ENVIRONMENT:
                return findLongName(name, value);
            case PluginConfig.URL:
            case PluginConfig.LISTENER_URL:
                try {
                    if (!value.isEmpty()) {
                        PluginConfig.baseUrl(PluginConfig.URL.equals(name) ? "The server address"
                                : "The listener address", value);
                    }
                    return null;
                } catch (IllegalArgumentException e) {
                    return e.getMessage();
                }
            case PluginConfig.CA_CERT:
                return value.isEmpty() || new File(value).isFile() ? null : "The CA certificate is not a file.";
            case PluginConfig.CLI_PATH:
                // A name without a directory is a command, and the operating system finds it.
                boolean isPath = value.contains("/") || value.contains("\\");
                return isPath && !new File(PluginConfig.expandHome(value)).isFile() ? "The CLI path is not a file." : null;
            default:
                return null;
        }
    }

    private static String findLongName(String name, String value) {
        return value.length() <= PluginConfig.MAX_NAME_LENGTH ? null : "The name of " + REQUIRED.get(name) + " can have "
                + PluginConfig.MAX_NAME_LENGTH + " characters. It has " + value.length() + ".";
    }

    SendMode sendMode() {
        return (SendMode) sendResults.getSelectedItem();
    }

    private boolean hasVariable(String name) {
        String value = environmentVariables.apply(name);
        return value != null && !value.trim().isEmpty();
    }

    private JButton browseButton(JTextField field) {
        JButton browse = new JButton("Browse…");
        browse.setEnabled(field.isEnabled());
        browse.addActionListener(event -> selectFile(field));
        return browse;
    }

    private void selectFile(JTextField field) {
        JFileChooser chooser = new JFileChooser(field.getText().trim());
        if (chooser.showOpenDialog(this) == JFileChooser.APPROVE_OPTION) {
            field.setText(chooser.getSelectedFile().getPath());
        }
    }

    /** A light red in a dark theme, because the text must be easy to read. */
    private static Color errorColor() {
        Color background = UIManager.getColor("Panel.background");
        boolean dark = background != null
                && background.getRed() + background.getGreen() + background.getBlue() < 3 * 128;
        return new Color(dark ? 0xFF7B72 : 0xC62828);
    }

    /** Each theme has its own border, so the red line is on top of it. */
    private void paintProblem(JTextField field, Graphics graphics) {
        if (fieldsWithProblem.stream().noneMatch(name -> fields.get(name) == field)) {
            return;
        }
        Graphics2D line = (Graphics2D) graphics.create();
        line.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        line.setColor(errorColor());
        line.setStroke(new BasicStroke(2));
        line.drawRoundRect(1, 1, field.getWidth() - 2, field.getHeight() - 2, 6, 6);
        line.dispose();
    }

    private static JPanel group(String title) {
        JPanel group = new JPanel(new GridBagLayout());
        group.setBorder(BorderFactory.createCompoundBorder(BorderFactory.createTitledBorder(title),
                BorderFactory.createEmptyBorder(4, 6, 6, 6)));
        group.setAlignmentX(Component.LEFT_ALIGNMENT);
        return group;
    }

    private void addRow(JPanel group, String title, JComponent component, JComponent button) {
        RowTitle label = new RowTitle(title);
        label.setLabelFor(component);
        rowTitles.add(label);
        // Each row starts with a new number, so the numbers can have gaps.
        int row = group.getComponentCount();
        group.add(label, position(0, row, 1, 0));
        group.add(component, position(1, row, button == null ? 2 : 1, 1));
        if (button != null) {
            group.add(button, position(2, row, 1, 0));
        }
    }

    private static void addNote(JPanel group, String text) {
        group.add(note(text), notePosition(group));
    }

    private static JLabel note(String text) {
        JLabel note = new TextLabel(text);
        note.setFont(note.getFont().deriveFont(note.getFont().getSize2D() * 0.9f));
        return note;
    }

    private static GridBagConstraints notePosition(JPanel group) {
        return position(1, group.getComponentCount(), 2, 1);
    }

    private static GridBagConstraints position(int column, int row, int width, double weight) {
        return new GridBagConstraints(column, row, width, 1, weight, 0, GridBagConstraints.LINE_START,
                GridBagConstraints.HORIZONTAL, new Insets(2, 2, 2, 4), 0, 0);
    }

    /**
     * Some more space than Java calculates. The width of a text depends on the resolution of the monitor and on the
     * font of the theme, and Java can paint a wider text.
     */
    private static Dimension withReserve(Dimension size) {
        return new Dimension(size.width + size.width / 10 + 2, size.height);
    }

    private final class TextField extends JTextField {

        private final String example;

        TextField() {
            this("");
        }

        /** @param example the grey text in the empty field */
        TextField(String example) {
            super(COLUMNS);
            this.example = example;
        }

        @Override
        protected void paintComponent(Graphics graphics) {
            super.paintComponent(graphics);
            if (getDocument().getLength() > 0) {
                return;
            }
            Graphics2D text = (Graphics2D) graphics.create();
            text.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            text.setColor(getDisabledTextColor());
            text.setFont(getFont());
            text.drawString(example, getInsets().left, getBaseline(getWidth(), getHeight()));
            text.dispose();
        }

        @Override
        protected void paintBorder(Graphics graphics) {
            super.paintBorder(graphics);
            paintProblem(this, graphics);
        }
    }

    private final class PasswordField extends JPasswordField {

        PasswordField() {
            super(COLUMNS);
        }

        @Override
        protected void paintBorder(Graphics graphics) {
            super.paintBorder(graphics);
            paintProblem(this, graphics);
        }
    }

    private final class ClearProblem implements DocumentListener {

        private final String name;

        ClearProblem(String name) {
            this.name = name;
        }

        @Override
        public void insertUpdate(DocumentEvent event) {
            clearProblem(name);
        }

        @Override
        public void removeUpdate(DocumentEvent event) {
            clearProblem(name);
        }

        @Override
        public void changedUpdate(DocumentEvent event) {
            clearProblem(name);
        }
    }

    private static final class Option extends JCheckBox {

        Option(String text) {
            super(text);
        }

        @Override
        public Dimension getPreferredSize() {
            return withReserve(super.getPreferredSize());
        }
    }

    private static class TextLabel extends JLabel {

        TextLabel(String text) {
            super(text);
        }

        @Override
        public Dimension getPreferredSize() {
            return withReserve(super.getPreferredSize());
        }

        @Override
        public Dimension getMaximumSize() {
            return new Dimension(Integer.MAX_VALUE, getPreferredSize().height);
        }
    }

    /** The title of a field. All titles have the same width, so the fields of both groups are in one column. */
    private final class RowTitle extends TextLabel {

        RowTitle(String text) {
            super(text);
        }

        private int ownWidth() {
            return super.getPreferredSize().width;
        }

        @Override
        public Dimension getPreferredSize() {
            int width = rowTitles.stream().mapToInt(RowTitle::ownWidth).max().orElse(0);
            return new Dimension(Math.max(width, ownWidth()), super.getPreferredSize().height);
        }
    }
}
