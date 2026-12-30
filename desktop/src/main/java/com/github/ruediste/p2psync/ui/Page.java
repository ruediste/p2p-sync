package com.github.ruediste.p2psync.ui;

import java.awt.BorderLayout;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.Rectangle;

import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.ScrollPaneConstants;
import javax.swing.Scrollable;
import javax.swing.SwingConstants;
import javax.swing.border.EmptyBorder;

/**
 * A page of the main area: a title, a description and vertically stacked
 * content, scrolling vertically when it does not fit.
 */
public abstract class Page extends JPanel {

    /** The content column; subclasses add their components here. */
    protected final JPanel content = Theme.column();

    protected Page(String name, String title, String description) {
        super(new BorderLayout());
        setName(name);
        setBackground(Theme.PAPER);

        JPanel column = Theme.column();
        column.setBorder(new EmptyBorder(32, 40, 32, 40));
        column.add(left(Theme.title(title)));
        column.add(Box.createVerticalStrut(6));
        column.add(left(Theme.muted("<html><div>" + Theme.escape(description) + "</div></html>")));
        column.add(Box.createVerticalStrut(18));
        column.add(left(content));

        JPanel view = new ViewportWidthPanel();
        view.setBackground(Theme.PAPER);
        view.add(column, BorderLayout.NORTH);
        JScrollPane scroll = new JScrollPane(view);
        scroll.setBorder(BorderFactory.createEmptyBorder());
        scroll.getViewport().setBackground(Theme.PAPER);
        scroll.setHorizontalScrollBarPolicy(ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
        add(scroll, BorderLayout.CENTER);
    }

    /** Rebuilds the page from the current device state. Called on the EDT. */
    public abstract void refresh();

    /**
     * Called when another page is shown or the application is closed, to save
     * unsaved input.
     */
    protected void saveInput() {
    }

    protected static <T extends JComponent> T left(T component) {
        component.setAlignmentX(Component.LEFT_ALIGNMENT);
        return component;
    }

    protected static JLabel section(String text) {
        return left(Theme.heading(text));
    }

    /** Scroll view that follows the viewport width, so long text wraps. */
    private static final class ViewportWidthPanel extends JPanel implements Scrollable {
        ViewportWidthPanel() {
            super(new BorderLayout());
        }

        @Override
        public Dimension getPreferredScrollableViewportSize() {
            return getPreferredSize();
        }

        @Override
        public int getScrollableUnitIncrement(Rectangle visibleRect, int orientation, int direction) {
            return 16;
        }

        @Override
        public int getScrollableBlockIncrement(Rectangle visibleRect, int orientation, int direction) {
            return orientation == SwingConstants.VERTICAL ? visibleRect.height : visibleRect.width;
        }

        @Override
        public boolean getScrollableTracksViewportWidth() {
            return true;
        }

        @Override
        public boolean getScrollableTracksViewportHeight() {
            return false;
        }
    }
}
