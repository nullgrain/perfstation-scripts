package com.perfstation.jmeter;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import javax.swing.JOptionPane;
import org.apache.jmeter.gui.GuiPackage;
import org.apache.jmeter.gui.tree.JMeterTreeNode;
import org.apache.jmeter.testelement.TestPlan;
import org.apache.jmeter.visualizers.backend.BackendListener;
import org.apache.jmeter.visualizers.backend.BackendListenerGui;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Shows the settings and saves them in the open test plan and on this computer. Use it on the event thread. */
final class SettingsDialog {

    private static final Logger log = LoggerFactory.getLogger(SettingsDialog.class);
    private static final String TITLE = "PerfStation";
    private static final String[] SETTINGS = {PluginConfig.PROJECT, PluginConfig.SCENARIO, PluginConfig.ENVIRONMENT,
        PluginConfig.URL, PluginConfig.LISTENER_URL, PluginConfig.API_TOKEN, PluginConfig.CA_CERT,
        PluginConfig.CLI_PATH};

    private SettingsDialog() {
    }

    static void open() {
        GuiPackage gui = GuiPackage.getInstance();
        // The open element can have changes that are not in the test plan yet.
        gui.updateCurrentNode();
        List<JMeterTreeNode> listeners = listeners(gui);
        if (listeners.size() > 1) {
            showError(gui, "The test plan has " + listeners.size() + " PerfStation listeners. Keep only one of them.");
            return;
        }
        SettingsPanel panel = new SettingsPanel(settings(gui, listeners), System::getenv);
        while (JOptionPane.showConfirmDialog(gui.getMainFrame(), panel, TITLE, JOptionPane.OK_CANCEL_OPTION,
                JOptionPane.PLAIN_MESSAGE) == JOptionPane.OK_OPTION) {
            if (panel.check()) {
                save(gui, panel);
                return;
            }
        }
    }

    private static List<JMeterTreeNode> listeners(GuiPackage gui) {
        return gui.getTreeModel().getNodesOfType(BackendListener.class).stream()
                .filter(node -> PlanSettings.isPerfStation((BackendListener) node.getTestElement()))
                .collect(Collectors.toList());
    }

    private static PlanSettings settings(GuiPackage gui, List<JMeterTreeNode> listeners) {
        return new PlanSettings((TestPlan) PlanName.node(gui).getTestElement(),
                listeners.isEmpty() ? null : (BackendListener) listeners.get(0).getTestElement());
    }

    static void save(GuiPackage gui, SettingsPanel panel) {
        try {
            List<JMeterTreeNode> listeners = listeners(gui);
            boolean sends = panel.sendMode() != SendMode.OFF;
            if (listeners.isEmpty() && sends) {
                gui.getTreeModel().addComponent(newListener(gui), PlanName.node(gui));
                listeners = listeners(gui);
            }
            PlanSettings plan = settings(gui, listeners);
            Map<String, String> onThisComputer = savePlan(plan, panel);
            plan.setSendMode(panel.sendMode());
            if (!listeners.isEmpty()) {
                listeners.get(0).setEnabled(sends);
            }
            // Without this, JMeter writes the old values of the open element back to the test plan.
            gui.refreshCurrentGui();
            gui.getMainFrame().repaint();
            UserSettings.save(onThisComputer);
        } catch (IOException e) {
            log.error("The plugin cannot change the file user.properties", e);
            showError(gui, "The settings are valid until you close JMeter, because the plugin cannot change the file "
                    + UserSettings.file() + ".");
        } catch (Exception e) {
            log.error("The plugin cannot change the test plan", e);
            showError(gui, "The plugin cannot change the test plan. The reason is in the JMeter log.");
        }
    }

    /** Returns the changed values that are not a part of the test plan. */
    static Map<String, String> savePlan(PlanSettings plan, SettingsPanel panel) {
        Map<String, String> onThisComputer = new LinkedHashMap<>();
        for (String name : SETTINGS) {
            String value = panel.value(name);
            // A value from the command line is only for this start of JMeter, so do not save it without a change.
            boolean changed = !value.equals(plan.get(name));
            if (!plan.set(name, value) && changed) {
                onThisComputer.put(name, value);
            }
        }
        return onThisComputer;
    }

    private static BackendListener newListener(GuiPackage gui) {
        BackendListener listener =
                (BackendListener) gui.createTestElement(BackendListenerGui.class, BackendListener.class);
        listener.setName(TITLE);
        listener.setClassname(PerfStationBackendListenerClient.class.getName());
        listener.setArguments(new PerfStationBackendListenerClient().getDefaultParameters());
        return listener;
    }

    private static void showError(GuiPackage gui, String message) {
        JOptionPane.showMessageDialog(gui.getMainFrame(), message, TITLE, JOptionPane.ERROR_MESSAGE);
    }
}
