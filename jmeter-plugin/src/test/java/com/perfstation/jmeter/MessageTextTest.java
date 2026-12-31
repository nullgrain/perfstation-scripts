package com.perfstation.jmeter;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Collections;
import javax.swing.JOptionPane;
import javax.swing.JTextArea;
import org.junit.jupiter.api.Test;

class MessageTextTest {

    /** A window with the preferred size must show all lines. Swing calculates this size before it shows the text. */
    @Test
    void hasSpaceForAllLines() {
        String path = "/private/var/folders/x1/" + String.join("", Collections.nCopies(12, "abcdefghi/")) + "results.csv";
        JTextArea text = PerfStationBackendListenerClient.messageText("PerfStation: The upload failed. "
                + "The results are in the file " + path + ". To upload them, use this command: perfstation publish --file="
                + path + " " + String.join(" ", Collections.nCopies(10, "--environment=staging")));
        int before = text.getPreferredSize().height;

        // The size of the message in the window
        JOptionPane pane = new JOptionPane(text, JOptionPane.ERROR_MESSAGE);
        pane.setSize(pane.getPreferredSize());
        layOut(pane);

        int line = text.getFontMetrics(text.getFont()).getHeight();
        assertTrue(before >= 4 * line, "The text has space for only " + before / line + " lines");
        assertTrue(text.getHeight() >= text.getPreferredSize().height,
                "The window has " + text.getHeight() + " px for a text with " + text.getPreferredSize().height + " px");
    }

    private static void layOut(java.awt.Container container) {
        container.doLayout();
        for (java.awt.Component child : container.getComponents()) {
            if (child instanceof java.awt.Container) {
                layOut((java.awt.Container) child);
            }
        }
    }
}
