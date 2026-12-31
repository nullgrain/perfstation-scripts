package com.perfstation.jmeter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.Component;
import java.awt.Container;
import java.awt.Graphics;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JTextField;
import javax.swing.JPasswordField;
import javax.swing.JToolBar;
import org.apache.jmeter.config.Arguments;
import org.apache.jmeter.gui.action.ActionNames;
import org.apache.jmeter.testelement.TestPlan;
import org.apache.jmeter.util.JMeterUtils;
import org.apache.jmeter.visualizers.backend.BackendListener;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class SettingsPanelTest {

    private final TestPlan plan = new TestPlan("Checkout");
    private final Map<String, String> variables = new HashMap<>();

    @BeforeEach
    void start() throws IOException {
        JMeterProperties.reset();
        plan.setUserDefinedVariables(new Arguments());
        variables.put(PluginConfig.API_TOKEN_VARIABLE, "at-variable");
    }

    @AfterEach
    void stop() throws IOException {
        JMeterProperties.reset();
    }

    private SettingsPanel panel() {
        return new SettingsPanel(new PlanSettings(plan, null), variables::get);
    }

    private static BackendListener listener(String name, String value) {
        BackendListener listener = new BackendListener();
        listener.setClassname(PerfStationBackendListenerClient.class.getName());
        Arguments arguments = new Arguments();
        arguments.addArgument(name, value);
        listener.setArguments(arguments);
        return listener;
    }

    private SettingsPanel completePanel() {
        SettingsPanel panel = panel();
        panel.sendResults.setSelectedItem(SendMode.DURING_TEST);
        panel.field(PluginConfig.PROJECT).setText(" shop ");
        panel.usePlanName.setSelected(false);
        panel.field(PluginConfig.SCENARIO).setText("checkout");
        panel.field(PluginConfig.URL).setText("https://perfstation.example.com");
        panel.field(PluginConfig.ENVIRONMENT).setText("staging");
        return panel;
    }

    /** Returns null when the settings are correct. */
    private static String problem(SettingsPanel panel) {
        return panel.check() ? null : panel.shownProblem();
    }

    @Test
    void acceptsCompleteSettings() {
        SettingsPanel panel = completePanel();
        assertNull(problem(panel));
        assertEquals("shop", panel.value(PluginConfig.PROJECT));
    }

    @Test
    void alwaysNeedsTheProjectAndTheEnvironment() {
        SettingsPanel panel = panel();
        assertEquals(SendMode.OFF, panel.sendMode());
        assertEquals("Enter the project and the environment.", problem(panel));

        panel.field(PluginConfig.PROJECT).setText("shop");
        assertEquals("Enter the environment.", problem(panel));

        panel.field(PluginConfig.ENVIRONMENT).setText("staging");
        assertNull(problem(panel));

        panel.usePlanName.setSelected(false);
        panel.field(PluginConfig.SCENARIO).setText(" ");
        assertEquals("Enter the scenario.", problem(panel));
    }

    @Test
    void needsTheAddressOnlyToSendResultsDuringTheTest() {
        SettingsPanel panel = completePanel();
        panel.field(PluginConfig.URL).setText("");
        assertEquals("Enter the server address.", problem(panel));

        panel.sendResults.setSelectedItem(SendMode.AFTER_TEST);
        assertNull(problem(panel));

        panel.sendResults.setSelectedItem(SendMode.OFF);
        assertNull(problem(panel));
    }

    @Test
    void needsAToken() {
        variables.clear();
        SettingsPanel panel = completePanel();
        assertEquals("Enter the API token.", problem(panel));

        panel.field(PluginConfig.API_TOKEN).setText("at-field");
        assertNull(problem(panel));
    }

    @Test
    void acceptsTheTokenVariableOfTheCliForAnUpload() {
        variables.clear();
        variables.put(PerfStationCli.TOKEN_VARIABLE, "at-cli");
        SettingsPanel panel = completePanel();
        assertEquals("Enter the API token.", problem(panel));

        panel.sendResults.setSelectedItem(SendMode.AFTER_TEST);
        assertNull(problem(panel));
    }

    @Test
    void hidesTheToken() {
        JMeterUtils.setProperty(PluginConfig.API_TOKEN, "at-saved");
        SettingsPanel panel = panel();
        assertTrue(panel.field(PluginConfig.API_TOKEN) instanceof JPasswordField);
        assertEquals("at-saved", panel.value(PluginConfig.API_TOKEN));
    }

    @Test
    void refusesALongName() {
        SettingsPanel panel = completePanel();
        panel.field(PluginConfig.SCENARIO).setText(String.join("", Collections.nCopies(51, "s")));
        assertEquals("The name of the scenario can have 50 characters. It has 51.", problem(panel));
    }

    @Test
    void refusesAWrongAddress() {
        SettingsPanel panel = completePanel();
        panel.field(PluginConfig.URL).setText("perfstation.example.com");
        assertTrue(problem(panel).startsWith("The server address must be an HTTP or HTTPS address"));
    }

    @Test
    void acceptsAnExpressionOnlyInTheTestPlan() {
        SettingsPanel panel = completePanel();
        panel.field(PluginConfig.SCENARIO).setText("${__P(a.long.name.of.a.property.for.the.scenario,checkout)}");
        assertNull(problem(panel));

        panel.field(PluginConfig.URL).setText("${__P(address)}");
        assertEquals("Expressions are possible only in the settings of the test plan.", problem(panel));
    }

    @ParameterizedTest
    @ValueSource(strings = {"${host}", "eu-${host}", "${__P(environment,${host})}"})
    void refusesAVariableThatJMeterDoesNotReplace(String value) {
        SettingsPanel panel = completePanel();
        panel.field(PluginConfig.ENVIRONMENT).setText(value);
        assertEquals("JMeter does not replace a variable here. Use a property, for example ${__P(environment)}.",
                problem(panel));
        assertTrue(panel.hasProblem(PluginConfig.ENVIRONMENT));
    }

    @Test
    void acceptsAVariableInTheListener() {
        SettingsPanel panel = new SettingsPanel(new PlanSettings(plan, listener(PluginConfig.ENVIRONMENT, "${host}")),
                variables::get);
        panel.field(PluginConfig.PROJECT).setText("shop");
        panel.sendResults.setSelectedItem(SendMode.OFF);
        assertNull(problem(panel));
    }

    @Test
    void doesNotShowAModeForAnExpression() {
        SettingsPanel panel = new SettingsPanel(new PlanSettings(plan,
                listener(PluginConfig.SEND, "${__P(my.mode,after-test)}")), variables::get);
        assertEquals(SendMode.IN_LISTENER, panel.sendMode());
        assertEquals(2, panel.sendResults.getItemCount());

        panel.field(PluginConfig.PROJECT).setText("shop");
        panel.field(PluginConfig.ENVIRONMENT).setText("staging");
        assertNull(problem(panel), "The mode possibly needs no server address");
    }

    /** For example, {@code -Jperfstation.url} is only for this start of JMeter. */
    @Test
    void savesOnlyTheChangedValuesOnThisComputer() {
        JMeterUtils.setProperty(PluginConfig.URL, "https://temporary.example.com");
        JMeterUtils.setProperty(PluginConfig.CLI_PATH, "perfstation");
        PlanSettings settings = new PlanSettings(plan, listener(PluginConfig.URL, ""));
        SettingsPanel panel = new SettingsPanel(settings, variables::get);
        panel.field(PluginConfig.PROJECT).setText("shop");
        panel.field(PluginConfig.LISTENER_URL).setText("http://localhost:6000");
        panel.field(PluginConfig.CLI_PATH).setText("");

        Map<String, String> expected = new HashMap<>();
        expected.put(PluginConfig.LISTENER_URL, "http://localhost:6000");
        expected.put(PluginConfig.CLI_PATH, "");
        assertEquals(expected, SettingsDialog.savePlan(settings, panel));
        assertEquals("shop", settings.get(PluginConfig.PROJECT));
    }

    @Test
    void needsAnExistingCertificate(@TempDir Path directory) throws IOException {
        SettingsPanel panel = completePanel();
        panel.field(PluginConfig.CA_CERT).setText(directory.resolve("ca.pem").toString());
        assertEquals("The CA certificate is not a file.", problem(panel));

        Files.createFile(directory.resolve("ca.pem"));
        assertNull(problem(panel));
    }

    @Test
    void acceptsACommandOrAFileForTheCli(@TempDir Path directory) throws IOException {
        SettingsPanel panel = completePanel();
        panel.field(PluginConfig.CLI_PATH).setText("perfstation");
        assertNull(problem(panel));

        panel.field(PluginConfig.CLI_PATH).setText(directory.resolve("perfstation").toString());
        assertEquals("The CLI path is not a file.", problem(panel));

        Files.createFile(directory.resolve("perfstation"));
        assertNull(problem(panel));
    }

    @Test
    void usesTheNameOfTheTestPlanForAnEmptyScenario() {
        SettingsPanel panel = completePanel();
        panel.usePlanName.setSelected(true);

        assertEquals("Checkout", panel.field(PluginConfig.SCENARIO).getText());
        assertFalse(panel.field(PluginConfig.SCENARIO).isEnabled());
        assertEquals("", panel.value(PluginConfig.SCENARIO));
        assertNull(problem(panel));
        assertTrue(panel().usePlanName.isSelected(), "The option is not selected for a new test plan");
    }

    @Test
    void keepsTheOwnScenario() {
        SettingsPanel panel = completePanel();
        panel.usePlanName.setSelected(true);
        panel.usePlanName.setSelected(false);

        assertEquals("checkout", panel.value(PluginConfig.SCENARIO));
        assertTrue(panel.field(PluginConfig.SCENARIO).isEnabled());

        plan.getArguments().addArgument(PluginConfig.SCENARIO, "saved");
        assertFalse(panel().usePlanName.isSelected());
        assertEquals("saved", panel().value(PluginConfig.SCENARIO));
    }

    @Test
    void doesNotUseTheDefaultNameOfATestPlan() {
        plan.setName("Test Plan");
        SettingsPanel panel = completePanel();
        panel.usePlanName.setSelected(true);
        assertTrue(problem(panel).startsWith("The test plan has no name of its own yet."));
    }

    @Test
    void tellsWhereTheTokenIs() {
        assertTrue(texts(panel()).contains("These settings are only on this computer"));

        SettingsPanel panel = new SettingsPanel(
                new PlanSettings(plan, listener(PluginConfig.URL, "https://old.example.com")), variables::get);
        assertFalse(texts(panel).contains("These settings are only on this computer"));
        assertTrue(texts(panel).contains("The plugin saves the token in the test plan."));
        panel.setSize(panel.getPreferredSize());
        checkTexts(panel);
    }

    private static String texts(SettingsPanel panel) {
        return labels(panel).stream().map(JLabel::getText).collect(Collectors.joining("\n"));
    }

    /** Java painted some texts up to 4 % wider than their space. */
    @Test
    void hasMoreSpaceThanTheTextsNeed() {
        SettingsPanel panel = panel();
        panel.setSize(panel.getPreferredSize());
        checkTexts(panel);
        // The size of the window does not change with the text.
        panel.sendResults.setSelectedItem(SendMode.AFTER_TEST);
        checkTexts(panel);
    }

    private static void checkTexts(SettingsPanel panel) {
        layOut(panel);
        List<JLabel> labels = labels(panel);
        assertTrue(labels.size() > 10);
        for (JLabel label : labels) {
            int text = label.getFontMetrics(label.getFont()).stringWidth(label.getText());
            assertTrue(label.getWidth() >= text * 1.08, label.getText() + " " + text + " in " + label.getWidth());
        }
        assertTrue(panel.usePlanName.getWidth()
                >= new JCheckBox(panel.usePlanName.getText()).getPreferredSize().width * 1.08);
    }

    private static void layOut(Container container) {
        container.doLayout();
        for (Component component : container.getComponents()) {
            if (component instanceof Container) {
                layOut((Container) component);
            }
        }
    }

    private static List<JLabel> labels(Container container) {
        List<JLabel> labels = new ArrayList<>();
        for (Component component : container.getComponents()) {
            if (component instanceof JLabel) {
                labels.add((JLabel) component);
            } else if (component instanceof JPanel) {
                labels.addAll(labels((Container) component));
            }
        }
        return labels;
    }

    @Test
    void marksAllMissingValuesUntilTheUserEntersThem() {
        variables.clear();
        SettingsPanel panel = panel();
        panel.sendResults.setSelectedItem(SendMode.DURING_TEST);
        assertFalse(panel.hasProblem(PluginConfig.PROJECT));

        assertEquals("Enter the project, the environment, the server address and the API token.", problem(panel));
        assertTrue(panel.hasProblem(PluginConfig.PROJECT));
        assertTrue(panel.hasProblem(PluginConfig.API_TOKEN));
        assertFalse(panel.hasProblem(PluginConfig.SCENARIO));
        assertFalse(panel.hasProblem(PluginConfig.CA_CERT));

        panel.field(PluginConfig.PROJECT).setText("shop");
        assertFalse(panel.hasProblem(PluginConfig.PROJECT));
        assertTrue(panel.hasProblem(PluginConfig.ENVIRONMENT));
        assertEquals("Enter the environment, the server address and the API token.", panel.shownProblem());

        panel.sendResults.setSelectedItem(SendMode.OFF);
        assertFalse(panel.hasProblem(PluginConfig.ENVIRONMENT));
        assertEquals("", panel.shownProblem());
    }

    @Test
    void acceptsADifferentAddressOfTheListener() {
        SettingsPanel panel = completePanel();
        panel.field(PluginConfig.LISTENER_URL).setText("localhost:6000");
        assertTrue(problem(panel).startsWith("The listener address must be an HTTP or HTTPS address"));
        assertTrue(panel.hasProblem(PluginConfig.LISTENER_URL));

        panel.field(PluginConfig.LISTENER_URL).setText("http://localhost:6000");
        assertNull(problem(panel));
        assertEquals("http://localhost:6000", panel.value(PluginConfig.LISTENER_URL));
    }

    @Test
    void marksAWrongValueUntilTheUserChangesIt() {
        SettingsPanel panel = completePanel();
        panel.field(PluginConfig.CLI_PATH).setText("/no/such/file");
        assertEquals("The CLI path is not a file.", problem(panel));
        assertTrue(panel.hasProblem(PluginConfig.CLI_PATH));
        assertFalse(panel.hasProblem(PluginConfig.PROJECT));

        panel.field(PluginConfig.CLI_PATH).setText("perfstation");
        assertFalse(panel.hasProblem(PluginConfig.CLI_PATH));
        assertEquals("", panel.shownProblem());
    }

    @Test
    void paintsARedLineAroundAFieldWithAProblem() {
        SettingsPanel panel = panel();
        JTextField field = panel.field(PluginConfig.PROJECT);
        int before = topLine(field);
        panel.check();
        int red = topLine(field);
        assertTrue((red >> 16 & 0xFF) > 2 * (red & 0xFF), Integer.toHexString(red));

        field.setText("shop");
        assertEquals(before, topLine(field));
    }

    private static int topLine(JTextField field) {
        field.setSize(200, 24);
        BufferedImage image = new BufferedImage(200, 24, BufferedImage.TYPE_INT_RGB);
        Graphics graphics = image.createGraphics();
        field.paint(graphics);
        graphics.dispose();
        return image.getRGB(100, 1) & 0xFFFFFF;
    }

    @Test
    void doesNotChangeAnExpression() {
        SettingsPanel panel = new SettingsPanel(new PlanSettings(plan,
                listener(PluginConfig.SCENARIO, "${__P(scenario)}")), variables::get);

        assertEquals("${__P(scenario)}", panel.value(PluginConfig.SCENARIO));
        assertFalse(panel.field(PluginConfig.SCENARIO).isEnabled());
        assertFalse(panel.usePlanName.isEnabled());
        assertTrue(panel.field(PluginConfig.PROJECT).isEnabled());
    }

    @Test
    void addsOneToolbarButtonAfterTheHelpButton() {
        JToolBar toolbar = new JToolBar();
        toolbar.add(new JButton(ActionNames.HELP));
        toolbar.add(new JButton("warnings"));
        PerfStationMenu.addButton(toolbar);
        PerfStationMenu.addButton(toolbar);

        assertEquals(3, toolbar.getComponentCount());
        assertEquals("PerfStation settings",
                toolbar.getComponent(1).getAccessibleContext().getAccessibleName());
    }
}
