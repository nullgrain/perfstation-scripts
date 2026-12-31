package com.perfstation.jmeter;

import java.awt.Component;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.Arc2D;
import java.awt.geom.Area;
import java.awt.geom.Path2D;
import java.awt.geom.RoundRectangle2D;
import javax.swing.Icon;

/** The PerfStation sign in the text color of the component, so it is visible in light and in dark themes. */
final class PerfStationIcon implements Icon {

    private static final double GRID = 64;
    private static final Area SIGN = sign();

    private final int size;

    PerfStationIcon(int size) {
        this.size = size;
    }

    private static Area sign() {
        Path2D letter = new Path2D.Double();
        letter.moveTo(12, 7);
        letter.append(new Arc2D.Double(22, 7, 36, 36, 90, -180, Arc2D.OPEN), true);
        letter.lineTo(33, 43);
        letter.lineTo(26, 57);
        letter.lineTo(13, 57);
        letter.lineTo(25, 33);
        letter.append(new Arc2D.Double(30, 18, 15, 15, -90, 180, Arc2D.OPEN), true);
        letter.lineTo(6, 18);
        letter.closePath();
        Area sign = new Area(new RoundRectangle2D.Double(0, 0, GRID, GRID, 26, 26));
        sign.subtract(new Area(letter));
        return sign;
    }

    @Override
    public void paintIcon(Component component, Graphics graphics, int x, int y) {
        Graphics2D copy = (Graphics2D) graphics.create();
        try {
            copy.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            // The other icons of the toolbar have a small empty border too.
            double border = size / 11.0;
            copy.translate(x + border, y + border);
            copy.scale((size - 2 * border) / GRID, (size - 2 * border) / GRID);
            copy.setColor(component.getForeground());
            copy.fill(SIGN);
        } finally {
            copy.dispose();
        }
    }

    @Override
    public int getIconWidth() {
        return size;
    }

    @Override
    public int getIconHeight() {
        return size;
    }
}
