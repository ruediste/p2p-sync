package com.github.ruediste.p2psync.ui;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.awt.Component;
import java.awt.Dimension;
import java.awt.Rectangle;
import java.util.Arrays;

import javax.swing.JPanel;

import org.junit.jupiter.api.Test;

/** Tests the positions of the controls, without showing a window. */
class WrappingRowTest {
    private static Component control(int width, int height) {
        var result = new JPanel();
        result.setPreferredSize(new Dimension(width, height));
        return result;
    }

    private static void layout(WrappingRow row, int width) {
        row.setSize(width, 1);
        row.setSize(row.getWidth(), row.getPreferredSize().height);
        row.doLayout();
    }

    /**
     * Lays out the same controls with different widths. Verifies the preferred size and the
     * positions: on a single line, on two lines, and with a control which is wider than the row.
     */
    @Test
    void linesAreBroken() {
        var row = new WrappingRow(8, control(100, 20), control(100, 30), control(150, 20));
        assertEquals(new Dimension(366, 30), row.getPreferredSize(), "before the width is known");

        layout(row, 366);
        assertEquals(30, row.getHeight());
        assertEquals(new Rectangle(216, 5, 150, 20), row.getComponent(2).getBounds());

        layout(row, 365);
        assertEquals(new Dimension(366, 58), row.getPreferredSize());
        assertEquals(new Rectangle(0, 5, 100, 20), row.getComponent(0).getBounds());
        assertEquals(new Rectangle(108, 0, 100, 30), row.getComponent(1).getBounds());
        assertEquals(new Rectangle(0, 38, 150, 20), row.getComponent(2).getBounds());

        layout(row, 120);
        assertEquals(20 + 8 + 30 + 8 + 20, row.getHeight());
        assertEquals(new Rectangle(0, 66, 120, 20), row.getComponent(2).getBounds());
    }

    /** Hides controls. Verifies that they need neither space nor a gap, and that an empty row has no height. */
    @Test
    void hiddenControlsNeedNoSpace() {
        var row = new WrappingRow(8, control(100, 20), control(100, 50), control(100, 20));
        row.getComponent(1).setVisible(false);
        layout(row, 210);
        assertEquals(new Dimension(208, 20), row.getPreferredSize());
        assertEquals(new Rectangle(108, 0, 100, 20), row.getComponent(2).getBounds());
        Arrays.stream(row.getComponents()).forEach(control -> control.setVisible(false));
        assertEquals(new Dimension(0, 0), row.getPreferredSize());
    }
}
