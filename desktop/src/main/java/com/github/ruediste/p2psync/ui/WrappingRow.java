package com.github.ruediste.p2psync.ui;

import java.awt.Component;
import java.awt.Container;
import java.awt.Dimension;
import java.awt.LayoutManager;

import javax.swing.JPanel;
import javax.swing.SwingUtilities;

/**
 * A row of controls, such as buttons. Those which do not fit are moved to further lines, and
 * the preferred height includes all lines, so nothing is cut off if the window is narrow. A
 * {@link java.awt.FlowLayout} also breaks lines, but only asks for the height of a single one.
 * <p>
 * The controls keep their preferred size, are aligned to the left, and centered vertically within
 * their line. A control wider than the row is made as narrow as the row. There is no space
 * around the controls, only between them.
 * <p>
 * The height depends on the width, so the container has to determine the width, and use the
 * preferred height, such as the north of a {@link java.awt.BorderLayout} or a
 * {@link Theme#column()}. The preferred width is always the one of a single line. So a window
 * which is packed becomes wide enough, if the size is not limited.
 */
public final class WrappingRow extends JPanel {
    private static final long serialVersionUID = 1L;

    /** @param gap the space between the controls and between the lines, in pixels */
    public WrappingRow(int gap, Component... controls) {
        super(new Layout(gap));
        setOpaque(false);
        for (var control : controls)
            add(control);
    }

    /** As wide as possible, but not higher than needed. */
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
        // The container has asked for the height before the width was known. It is being laid out at the moment,
        // so this has to wait.
        if (resized && getPreferredSize().height != height)
            SwingUtilities.invokeLater(this::revalidate);
    }

    private record Layout(int gap) implements LayoutManager {
        @Override
        public void addLayoutComponent(String name, Component component) {
            // the components of the container are used
        }

        @Override
        public void removeLayoutComponent(Component component) {
            // the components of the container are used
        }

        @Override
        public Dimension preferredLayoutSize(Container row) {
            synchronized (row.getTreeLock()) {
                var insets = row.getInsets();
                int width = 0;
                for (var control : row.getComponents()) {
                    if (control.isVisible())
                        width += (width == 0 ? 0 : gap) + control.getPreferredSize().width;
                }
                // not laid out yet
                int available = row.getWidth() == 0 ? Integer.MAX_VALUE : innerWidth(row);
                return new Dimension(insets.left + width + insets.right,
                        insets.top + arrange(row, available, false) + insets.bottom);
            }
        }

        @Override
        public Dimension minimumLayoutSize(Container row) {
            return new Dimension(0, preferredLayoutSize(row).height);
        }

        @Override
        public void layoutContainer(Container row) {
            synchronized (row.getTreeLock()) {
                arrange(row, innerWidth(row), true);
            }
        }

        private static int innerWidth(Container row) {
            var insets = row.getInsets();
            return Math.max(0, row.getWidth() - insets.left - insets.right);
        }

        /**
         * @param move whether to place the controls, otherwise only the height is determined
         * @return the height of all lines
         */
        private int arrange(Container row, int available, boolean move) {
            var controls = row.getComponents();
            int top = 0;
            int start = 0;
            while (start < controls.length) {
                int end = start;
                int width = 0;
                int height = 0;
                for (; end < controls.length; end++) {
                    if (!controls[end].isVisible())
                        continue;
                    var size = controls[end].getPreferredSize();
                    int next = width + (width == 0 ? 0 : gap) + Math.min(size.width, available);
                    if (width > 0 && next > available)
                        break;
                    width = next;
                    height = Math.max(height, size.height);
                }
                if (height > 0 && top > 0)
                    top += gap;
                if (move)
                    place(row, start, end, top, height, available);
                top += height;
                start = end;
            }
            return top;
        }

        private void place(Container row, int start, int end, int top, int height, int available) {
            var insets = row.getInsets();
            int x = insets.left;
            for (int i = start; i < end; i++) {
                var control = row.getComponent(i);
                if (!control.isVisible())
                    continue;
                var size = control.getPreferredSize();
                int width = Math.min(size.width, available);
                control.setBounds(x, insets.top + top + (height - size.height) / 2, width, size.height);
                x += width + gap;
            }
        }
    }
}
