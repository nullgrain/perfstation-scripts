package com.perfstation.jmeter;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import org.apache.jmeter.gui.GuiPackage;
import org.apache.jmeter.gui.tree.JMeterTreeNode;
import org.apache.jmeter.services.FileServer;
import org.apache.jmeter.util.JMeterUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** The name of the open test plan. The plugin uses it as the scenario when the scenario is empty. */
final class PlanName {

    private static final Logger log = LoggerFactory.getLogger(PlanName.class);

    private PlanName() {
    }

    /** Returns null when the plugin cannot find the name. JMeter does not give the test plan to a listener. */
    static String find() {
        GuiPackage gui = GuiPackage.getInstance();
        if (gui != null) {
            return node(gui).getName();
        }
        String file = FileServer.getFileServer().getScriptName();
        return file == null ? null : read(new File(FileServer.getFileServer().getBaseDir(), file).toPath());
    }

    /** The root of the tree is a test plan too, but it is not visible, and JMeter does not save it. */
    static JMeterTreeNode node(GuiPackage gui) {
        return (JMeterTreeNode) ((JMeterTreeNode) gui.getTreeModel().getRoot()).getChildAt(0);
    }

    static String read(Path file) {
        XMLInputFactory factory = XMLInputFactory.newInstance();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        try (InputStream input = Files.newInputStream(file)) {
            XMLStreamReader xml = factory.createXMLStreamReader(input);
            try {
                return read(xml);
            } finally {
                xml.close();
            }
        } catch (IOException | XMLStreamException e) {
            log.warn("The plugin cannot read the name of the test plan from {}: {}", file, e.toString());
        }
        return null;
    }

    private static String read(XMLStreamReader xml) throws XMLStreamException {
        while (xml.hasNext()) {
            if (xml.next() == XMLStreamReader.START_ELEMENT && xml.getLocalName().equals("TestPlan")) {
                return xml.getAttributeValue(null, "testname");
            }
        }
        return null;
    }

    /** Returns null when the name can be the name of a scenario. */
    static String findProblem(String name) {
        String text = name == null ? "" : name.trim();
        if (text.isEmpty() || text.equals("Test Plan") || text.equals(JMeterUtils.getResString("test_plan"))) {
            // All new plans have this name, so their results would be in the same scenario.
            return "The test plan has no name of its own yet. Change its name, or enter a scenario.";
        }
        if (text.length() > PluginConfig.MAX_NAME_LENGTH) {
            return "The name of the test plan has " + text.length() + " characters. A scenario can have "
                    + PluginConfig.MAX_NAME_LENGTH + ". Enter a scenario.";
        }
        return null;
    }
}
