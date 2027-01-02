package com.github.ruediste.p2psync.ui;

import java.awt.BasicStroke;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;

import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JPasswordField;
import javax.swing.JScrollPane;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.ScrollPaneConstants;
import javax.swing.border.EmptyBorder;

/**
 * Shared colors, typography, and small component factories for the desktop UI.
 */
public final class Theme {
    public static final Color INK = new Color(28, 38, 42);
    public static final Color SIDEBAR = new Color(23, 32, 36);
    public static final Color SIDEBAR_ACTIVE = new Color(47, 67, 72);
    public static final Color PAPER = new Color(244, 247, 244);
    public static final Color CARD = Color.WHITE;
    public static final Color LINE = new Color(214, 223, 219);
    public static final Color GREEN = new Color(36, 124, 91);
    public static final Color GREEN_DARK = new Color(27, 99, 72);
    public static final Color GREEN_SOFT = new Color(216, 236, 226);
    public static final Color MUTED = new Color(102, 117, 119);
    public static final Color MUTED_LIGHT = new Color(164, 179, 181);
    public static final Color DANGER = new Color(166, 58, 58);

    public static final Font TITLE = new Font(Font.SERIF, Font.BOLD, 27);
    public static final Font HEADING = new Font(Font.SANS_SERIF, Font.BOLD, 18);
    public static final Font SUBHEADING = new Font(Font.SANS_SERIF, Font.BOLD, 14);
    public static final Font BODY = new Font(Font.SANS_SERIF, Font.PLAIN, 14);
    public static final Font SMALL = new Font(Font.SANS_SERIF, Font.PLAIN, 12);
    public static final Font MONO = new Font(Font.MONOSPACED, Font.PLAIN, 12);

    private Theme() {
    }

    public static JLabel title(String text) {
        JLabel label = new JLabel(text);
        label.setFont(TITLE);
        label.setForeground(INK);
        return label;
    }

    public static JLabel heading(String text) {
        JLabel label = new JLabel(text);
        label.setFont(HEADING);
        label.setForeground(INK);
        return label;
    }

    public static JLabel subheading(String text) {
        JLabel label = new JLabel(text);
        label.setFont(SUBHEADING);
        label.setForeground(INK);
        return label;
    }

    public static JLabel muted(String text) {
        JLabel label = new JLabel(text);
        label.setFont(SMALL);
        label.setForeground(MUTED);
        return label;
    }

    /** A text for a label, which is wrapped. Each line is a separate one. */
    public static String html(String text) {
        return "<html><div>" + escape(text).replace("\n", "<br>") + "</div></html>";
    }

    public static JLabel mono(String text) {
        JLabel label = new JLabel(text);
        label.setFont(MONO);
        label.setForeground(MUTED);
        return label;
    }

    public static JButton primaryButton(String text) {
        return button(text, GREEN, Color.WHITE, GREEN_DARK);
    }

    public static JButton secondaryButton(String text) {
        JButton button = new JButton(text);
        button.setFont(SUBHEADING);
        button.setForeground(INK);
        button.setBackground(new Color(236, 241, 237));
        button.setFocusPainted(false);
        button.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(LINE),
                new EmptyBorder(7, 12, 7, 12)));
        button.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        return button;
    }

    public static JButton dangerButton(String text) {
        return button(text, new Color(250, 236, 236), DANGER, new Color(240, 214, 214));
    }

    public static JButton ghostButton(String text) {
        JButton button = new JButton(text);
        button.setFont(SMALL);
        button.setForeground(MUTED);
        button.setBackground(PAPER);
        button.setBorder(new EmptyBorder(5, 7, 5, 7));
        button.setFocusPainted(false);
        button.setContentAreaFilled(false);
        button.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        return button;
    }

    private static JButton button(String text, Color background, Color foreground, Color hover) {
        JButton button = new JButton(text);
        button.setFont(SUBHEADING);
        button.setForeground(foreground);
        button.setBackground(background);
        button.setFocusPainted(false);
        button.setBorder(new EmptyBorder(9, 14, 9, 14));
        button.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        button.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseEntered(MouseEvent event) {
                if (button.isEnabled())
                    button.setBackground(hover);
            }

            @Override
            public void mouseExited(MouseEvent event) {
                button.setBackground(background);
            }
        });
        return button;
    }

    public static JTextField textField(int columns) {
        JTextField field = new JTextField(columns);
        field.setFont(BODY);
        field.setForeground(INK);
        field.setBackground(Color.WHITE);
        field.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(LINE),
                new EmptyBorder(7, 9, 7, 9)));
        return field;
    }

    public static JPasswordField passwordField(int columns) {
        JPasswordField field = new JPasswordField(columns);
        field.setFont(BODY);
        field.setForeground(INK);
        field.setBackground(Color.WHITE);
        field.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(LINE),
                new EmptyBorder(7, 9, 7, 9)));
        return field;
    }

    public static JTextArea textArea(int rows, int columns) {
        JTextArea area = new JTextArea(rows, columns);
        area.setFont(BODY);
        area.setForeground(INK);
        area.setBackground(Color.WHITE);
        area.setLineWrap(true);
        area.setWrapStyleWord(true);
        area.setBorder(new EmptyBorder(8, 9, 8, 9));
        return area;
    }

    public static JScrollPane scroll(Component component) {
        JScrollPane scroll = new JScrollPane(component);
        scroll.setBorder(BorderFactory.createLineBorder(LINE));
        scroll.setBackground(PAPER);
        scroll.getViewport().setBackground(PAPER);
        scroll.setHorizontalScrollBarPolicy(ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
        return scroll;
    }

    public static RoundedPanel card() {
        return card(CARD);
    }

    public static RoundedPanel card(Color fill) {
        RoundedPanel panel = new RoundedPanel(fill, 14) {
            @Override
            public Dimension getMaximumSize() {
                return new Dimension(Integer.MAX_VALUE, getPreferredSize().height);
            }

            @Override
            protected void addImpl(Component comp, Object constraints, int index) {
                if (comp instanceof JComponent swing)
                    swing.setAlignmentX(LEFT_ALIGNMENT);
                super.addImpl(comp, constraints, index);
            }
        };
        panel.setLayout(new BoxLayout(panel, BoxLayout.Y_AXIS));
        panel.setBorder(new EmptyBorder(18, 20, 18, 20));
        panel.setAlignmentX(Component.LEFT_ALIGNMENT);
        return panel;
    }

    public static JPanel row(int gap) {
        JPanel row = new JPanel(new FlowLayout(FlowLayout.LEFT, gap, 0));
        row.setOpaque(false);
        return row;
    }

    public static JPanel column() {
        JPanel column = new JPanel();
        column.setOpaque(false);
        column.setLayout(new BoxLayout(column, BoxLayout.Y_AXIS));
        return column;
    }

    public static JPanel emptyState(String title, String message) {
        JPanel panel = new JPanel();
        panel.setOpaque(false);
        panel.setLayout(new BoxLayout(panel, BoxLayout.Y_AXIS));
        JLabel heading = heading(title);
        heading.setAlignmentX(Component.CENTER_ALIGNMENT);
        JLabel text = muted("<html><div style='text-align:center;width:340px'>" + escape(message) + "</div></html>");
        text.setAlignmentX(Component.CENTER_ALIGNMENT);
        panel.add(Box.createVerticalGlue());
        panel.add(heading);
        panel.add(Box.createVerticalStrut(6));
        panel.add(text);
        panel.add(Box.createVerticalGlue());
        return panel;
    }

    public static JPanel formField(String label, JComponent field) {
        JPanel panel = new JPanel(new BorderLayout(0, 4));
        panel.setOpaque(false);
        panel.setAlignmentX(Component.LEFT_ALIGNMENT);
        panel.add(muted(label), BorderLayout.NORTH);
        panel.add(field, BorderLayout.CENTER);
        return panel;
    }

    public static String escape(String text) {
        return text == null ? ""
                : text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                        .replace("\"", "&quot;");
    }

    /** Describes an amount of data using a suitable unit. */
    public static String size(long bytes) {
        if (bytes < 1024)
            return bytes + " bytes";
        String[] units = { "KiB", "MiB", "GiB", "TiB" };
        double value = bytes / 1024.0;
        int unit = 0;
        while (value >= 1024 && unit < units.length - 1) {
            value /= 1024;
            unit++;
        }
        return String.format("%.1f %s", value, units[unit]);
    }

    /** A flat panel with rounded corners and a subtle border. */
    public static class RoundedPanel extends JPanel {
        private final Color fill;
        private final int radius;

        public RoundedPanel(Color fill, int radius) {
            this.fill = fill;
            this.radius = radius;
            setOpaque(false);
        }

        @Override
        protected void paintComponent(Graphics graphics) {
            Graphics2D copy = (Graphics2D) graphics.create();
            copy.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            copy.setColor(fill);
            copy.fillRoundRect(0, 0, getWidth() - 1, getHeight() - 1, radius, radius);
            copy.setColor(LINE);
            copy.setStroke(new BasicStroke(1f));
            copy.drawRoundRect(0, 0, getWidth() - 1, getHeight() - 1, radius, radius);
            copy.dispose();
            super.paintComponent(graphics);
        }
    }
}
