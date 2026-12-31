package com.perfstation.jmeter;

import java.awt.Component;
import java.util.Arrays;
import javax.swing.AbstractButton;
import javax.swing.JButton;
import javax.swing.JMenu;
import javax.swing.JMenuItem;
import javax.swing.JToolBar;
import javax.swing.MenuElement;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import org.apache.jmeter.gui.GuiPackage;
import org.apache.jmeter.gui.action.ActionNames;
import org.apache.jmeter.gui.plugin.MenuCreator;
import org.apache.jmeter.util.JMeterUtils;

/** Adds the PerfStation settings to the Options menu and to the toolbar. JMeter creates it only with a window. */
public final class PerfStationMenu implements MenuCreator {

    private static final String BUTTON = "perfstation-settings";
    private static final int WAIT_MS = 200;
    private static final int MAX_WAITS = 300;

    /** JMeter creates the menu before the toolbar. */
    public PerfStationMenu() {
        SwingUtilities.invokeLater(PerfStationMenu::addButtonWhenReady);
    }

    @Override
    public JMenuItem[] getMenuItemsAtLocation(MENU_LOCATION location) {
        if (location != MENU_LOCATION.OPTIONS) {
            return new JMenuItem[0];
        }
        JMenuItem item = new JMenuItem("PerfStation…");
        item.addActionListener(event -> SettingsDialog.open());
        return new JMenuItem[] {item};
    }

    @Override
    public JMenu[] getTopLevelMenus() {
        return new JMenu[0];
    }

    @Override
    public boolean localeChanged(MenuElement menu) {
        return false;
    }

    /** JMeter creates all buttons of the toolbar again when somebody selects a different language. */
    @Override
    public void localeChanged() {
        SwingUtilities.invokeLater(PerfStationMenu::addButtonWhenReady);
    }

    private static void addButtonWhenReady() {
        int[] waits = {0};
        Timer timer = new Timer(WAIT_MS, null);
        timer.setInitialDelay(0);
        timer.addActionListener(event -> {
            GuiPackage gui = GuiPackage.getInstance();
            JToolBar toolbar = gui == null ? null : gui.getMainToolbar();
            if (toolbar != null) {
                addButton(toolbar);
            }
            if (toolbar != null || ++waits[0] > MAX_WAITS) {
                timer.stop();
            }
        });
        timer.start();
    }

    static void addButton(JToolBar toolbar) {
        Component[] components = toolbar.getComponents();
        if (Arrays.stream(components).anyMatch(component -> BUTTON.equals(component.getName()))) {
            return;
        }
        JButton button = new JButton(new PerfStationIcon(iconSize()));
        button.setName(BUTTON);
        button.setToolTipText("PerfStation settings");
        button.getAccessibleContext().setAccessibleName("PerfStation settings");
        button.setFocusable(false);
        button.addActionListener(event -> SettingsDialog.open());
        toolbar.add(button, positionAfterHelp(components));
        toolbar.revalidate();
        toolbar.repaint();
    }

    /** After the Help button, JMeter has the time of the test and the number of errors. */
    private static int positionAfterHelp(Component[] components) {
        for (int i = 0; i < components.length; i++) {
            if (components[i] instanceof AbstractButton
                    && ActionNames.HELP.equals(((AbstractButton) components[i]).getActionCommand())) {
                return i + 1;
            }
        }
        return components.length;
    }

    /** The value is, for example, {@code 22x22}. */
    private static int iconSize() {
        String size = JMeterUtils.getPropDefault("jmeter.toolbar.icons.size", "22x22");
        try {
            return Integer.parseInt(size.split("x")[0].trim());
        } catch (NumberFormatException e) {
            return 22;
        }
    }
}
