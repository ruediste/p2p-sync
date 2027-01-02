package com.github.ruediste.p2psync.ui;

import java.awt.Dimension;
import java.awt.Font;

import javax.swing.JTextArea;
import javax.swing.SwingUtilities;

/**
 * A text which continues on the next line if the window is narrow. In contrast to a label, it asks
 * for the height of all lines. The container has to determine the width, as for a {@link WrappingRow}.
 */
public final class WrappingText extends JTextArea {
    private static final long serialVersionUID = 1L;

    public WrappingText(Font font) {
        setFont(font);
        setForeground(Theme.INK);
        setLineWrap(true);
        setWrapStyleWord(true);
        setEditable(false);
        setFocusable(false);
        setOpaque(false);
        setBorder(null);
    }

    @Override
    public Dimension getMinimumSize() {
        return new Dimension(0, getPreferredSize().height);
    }

    @Override
    public Dimension getMaximumSize() {
        return new Dimension(Integer.MAX_VALUE, getPreferredSize().height);
    }

    /** All ways of changing the size end here. */
    @Override
    @SuppressWarnings("deprecation")
    public void reshape(int x, int y, int width, int height) {
        boolean resized = width != getWidth();
        super.reshape(x, y, width, height);
        // the container has asked for the height before the width was known
        if (resized && getPreferredSize().height != height)
            SwingUtilities.invokeLater(this::revalidate);
    }
}
