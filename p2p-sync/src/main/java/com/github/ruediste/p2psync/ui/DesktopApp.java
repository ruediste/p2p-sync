package com.github.ruediste.p2psync.ui;

import java.awt.AWTException;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.Image;
import java.awt.MenuItem;
import java.awt.PopupMenu;
import java.awt.RenderingHints;
import java.awt.SystemTray;
import java.awt.TrayIcon;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.awt.image.BufferedImage;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JButton;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;
import javax.swing.border.EmptyBorder;

/**
 * Single-window desktop application. The backend functionality has not been
 * wired in yet; this class only provides the application shell.
 */
public final class DesktopApp implements AutoCloseable {
    private final Runnable shutdown;
    private final AtomicBoolean closed = new AtomicBoolean();

    private final JLabel statusLabel = Theme.muted("Ready");

    private volatile JFrame frame;
    private volatile TrayIcon trayIcon;

    public DesktopApp(Runnable shutdown) {
        this.shutdown = Objects.requireNonNull(shutdown);
        statusLabel.setName("status");
    }

    public void showWindow() {
        SwingUtilities.invokeLater(this::createWindow);
    }

    /** The live application window, or {@code null} before it has been created. */
    public JFrame frame() {
        return frame;
    }

    private void createWindow() {
        if (closed.get() || frame != null)
            return;
        frame = new JFrame("p2p-sync");
        frame.setDefaultCloseOperation(JFrame.DO_NOTHING_ON_CLOSE);
        frame.addWindowListener(new WindowAdapter() {
            @Override
            public void windowClosing(WindowEvent event) {
                if (trayIcon != null)
                    frame.setVisible(false);
                else
                    close();
            }
        });
        frame.setMinimumSize(new Dimension(720, 480));
        frame.setSize(960, 640);
        frame.setLocationByPlatform(true);
        frame.setContentPane(buildContent());
        addTrayIcon();
        frame.setVisible(true);
    }

    private JPanel buildContent() {
        JPanel root = new JPanel(new BorderLayout());
        root.setBackground(Theme.PAPER);
        root.add(buildSidebar(), BorderLayout.WEST);
        root.add(buildMainArea(), BorderLayout.CENTER);
        return root;
    }

    private JPanel buildSidebar() {
        JPanel sidebar = new JPanel(new BorderLayout());
        sidebar.setBackground(Theme.SIDEBAR);
        sidebar.setPreferredSize(new Dimension(240, 0));
        sidebar.add(buildBrand(), BorderLayout.NORTH);
        sidebar.add(buildSidebarBottom(), BorderLayout.SOUTH);
        return sidebar;
    }

    private JPanel buildBrand() {
        JPanel top = new JPanel();
        top.setBackground(Theme.SIDEBAR);
        top.setLayout(new BoxLayout(top, BoxLayout.Y_AXIS));
        top.setBorder(new EmptyBorder(22, 18, 8, 18));

        JLabel brand = new JLabel("p2p-sync");
        brand.setFont(new Font(Font.SERIF, Font.BOLD, 25));
        brand.setForeground(Color.WHITE);
        brand.setAlignmentX(Component.LEFT_ALIGNMENT);
        top.add(brand);

        JLabel caption = new JLabel("UI skeleton");
        caption.setFont(Theme.SMALL);
        caption.setForeground(Theme.MUTED_LIGHT);
        caption.setAlignmentX(Component.LEFT_ALIGNMENT);
        top.add(caption);
        return top;
    }

    private JPanel buildSidebarBottom() {
        JPanel bottom = new JPanel();
        bottom.setBackground(Theme.SIDEBAR);
        bottom.setLayout(new BoxLayout(bottom, BoxLayout.Y_AXIS));
        bottom.setBorder(new EmptyBorder(10, 18, 18, 18));

        JButton quit = new JButton("Quit p2p-sync");
        quit.setFont(Theme.SMALL.deriveFont(Font.BOLD));
        quit.setForeground(Color.WHITE);
        quit.setBackground(Theme.SIDEBAR_ACTIVE);
        quit.setFocusPainted(false);
        quit.setBorder(new EmptyBorder(8, 10, 8, 10));
        quit.setAlignmentX(Component.LEFT_ALIGNMENT);
        quit.setMaximumSize(new Dimension(Integer.MAX_VALUE, 36));
        quit.addActionListener(event -> close());
        bottom.add(quit);
        return bottom;
    }

    private JPanel buildMainArea() {
        JPanel main = new JPanel(new BorderLayout());
        main.setBackground(Theme.PAPER);

        JPanel outer = new JPanel(new BorderLayout());
        outer.setBackground(Theme.PAPER);
        outer.setBorder(new EmptyBorder(40, 50, 40, 50));
        Theme.RoundedPanel card = new Theme.RoundedPanel(Theme.CARD, 18);
        card.setLayout(new BoxLayout(card, BoxLayout.Y_AXIS));
        card.setBorder(new EmptyBorder(34, 40, 34, 40));

        JLabel title = Theme.title("p2p-sync");
        title.setAlignmentX(Component.LEFT_ALIGNMENT);
        card.add(title);
        card.add(Box.createVerticalStrut(8));
        JLabel text = Theme.muted("<html><div>The desktop shell is ready. "
                + "The previous workspace, mail, contact, sync-unit and file views were removed with "
                + "their backend.</div></html>");
        text.setAlignmentX(Component.LEFT_ALIGNMENT);
        card.add(text);

        outer.add(card, BorderLayout.NORTH);
        main.add(outer, BorderLayout.CENTER);
        main.add(buildStatusBar(), BorderLayout.SOUTH);
        return main;
    }

    private JPanel buildStatusBar() {
        JPanel statusBar = new JPanel(new BorderLayout());
        statusBar.setBackground(Theme.CARD);
        statusBar.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(1, 0, 0, 0, Theme.LINE),
                new EmptyBorder(7, 18, 7, 18)));
        statusLabel.setFont(Theme.SMALL);
        statusLabel.setForeground(Theme.MUTED);
        statusBar.add(statusLabel, BorderLayout.WEST);
        return statusBar;
    }

    private void addTrayIcon() {
        if (!SystemTray.isSupported()) {
            System.err.println("System tray unavailable: the desktop does not expose an AWT-compatible tray. "
                    + "The single-window dashboard remains available.");
            return;
        }
        PopupMenu menu = new PopupMenu();
        MenuItem open = new MenuItem("Open p2p-sync");
        open.addActionListener(event -> showFromTray());
        menu.add(open);
        menu.addSeparator();
        MenuItem quit = new MenuItem("Quit p2p-sync");
        quit.addActionListener(event -> close());
        menu.add(quit);
        trayIcon = new TrayIcon(createTrayImage(), "p2p-sync", menu);
        trayIcon.setImageAutoSize(true);
        trayIcon.addActionListener(event -> showFromTray());
        try {
            SystemTray.getSystemTray().add(trayIcon);
        } catch (AWTException error) {
            trayIcon = null;
            System.err.println("Could not add the p2p-sync system tray icon: " + error.getMessage());
        }
    }

    private void showFromTray() {
        SwingUtilities.invokeLater(() -> {
            JFrame current = frame;
            if (current != null) {
                current.setVisible(true);
                current.toFront();
            }
        });
    }

    private static Image createTrayImage() {
        BufferedImage image = new BufferedImage(32, 32, BufferedImage.TYPE_INT_ARGB);
        Graphics2D graphics = image.createGraphics();
        graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        graphics.setColor(Theme.INK);
        graphics.fillRoundRect(1, 1, 30, 30, 8, 8);
        graphics.setColor(new Color(111, 201, 151));
        graphics.fillOval(8, 8, 16, 16);
        graphics.setColor(Theme.INK);
        graphics.fillRect(15, 8, 3, 16);
        graphics.dispose();
        return image;
    }

    private void status(String message) {
        SwingUtilities.invokeLater(() -> statusLabel.setText(message));
    }

    /** Shows a non-modal message in the status bar. */
    public void reportStatus(String message) {
        status(message);
    }

    /** Disposes the window and tray icon without invoking the shutdown callback. */
    void dispose() {
        TrayIcon icon = trayIcon;
        trayIcon = null;
        if (icon != null)
            SystemTray.getSystemTray().remove(icon);
        JFrame current = frame;
        if (current != null)
            current.dispose();
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true))
            return;
        dispose();
        shutdown.run();
    }
}
