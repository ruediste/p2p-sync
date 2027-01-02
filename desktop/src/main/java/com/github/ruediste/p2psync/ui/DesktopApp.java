package com.github.ruediste.p2psync.ui;

import java.awt.AWTException;
import java.awt.BorderLayout;
import java.awt.CardLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Container;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.Image;
import java.awt.MenuItem;
import java.awt.PopupMenu;
import java.awt.RenderingHints;
import java.awt.SystemTray;
import java.awt.TrayIcon;
import java.awt.event.ComponentAdapter;
import java.awt.event.ComponentEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.awt.image.BufferedImage;
import java.lang.reflect.InvocationTargetException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import javax.swing.AbstractButton;
import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JButton;
import javax.swing.JComboBox;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JPanel;
import javax.swing.JScrollBar;
import javax.swing.SwingConstants;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import javax.swing.border.EmptyBorder;

import com.github.ruediste.p2psync.adddevice.AddDevicePage;
import com.github.ruediste.p2psync.adddevice.UseExistingPage;
import com.github.ruediste.p2psync.contact.ContactsPage;
import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.folder.SharedFolderMountAppCtrl;
import com.github.ruediste.p2psync.folder.SharedFoldersPage;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.message.MessagesPage;
import com.github.ruediste.p2psync.profile.DeviceProfileConfigs;
import com.github.ruediste.p2psync.photo.PhotosPage;
import com.github.ruediste.p2psync.profile.ProfileActions;
import com.github.ruediste.p2psync.profile.ProfilesPage;
import com.github.ruediste.p2psync.status.DevicesPage;
import com.github.ruediste.p2psync.status.StatusHint;
import com.github.ruediste.p2psync.status.StatusLine;
import com.github.ruediste.p2psync.terms.TermsPage;

/**
 * Single-window desktop application: a sidebar with the current profile and the
 * navigation on the left and the selected page on the right. While the device has
 * no profile, the setup page asks to create or import one and the navigation is
 * disabled.
 */
public final class DesktopApp implements AutoCloseable {
    /** The pages everybody uses, with the status line. */
    private static final Set<String> MAIN_PAGES = Set.of(MessagesPage.NAME, ContactsPage.NAME,
            SharedFoldersPage.NAME, PhotosPage.NAME);

    private final Runnable shutdown;
    private final Device device;
    /** Mounting the shared folders as a file system. */
    public final SharedFolderMountAppCtrl folderMount;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean refreshPending = new AtomicBoolean();

    private final JLabel haltedBanner = new JLabel();
    private final JLabel statusLabel = Theme.muted("Ready");
    /** Whether there is a network the other devices can be reached by. */
    private final BooleanSupplier connected;
    private final StatusLine statusLine = new StatusLine(() -> showPage(AddDevicePage.NAME),
            () -> showPage(DevicesPage.NAME));
    private final Timer statusLineTimer = new Timer(5000, event -> refreshStatusLine());
    private final CardLayout pageLayout = new CardLayout();
    private final JPanel pagePanel = new JPanel(pageLayout);
    private final Map<String, Page> pages = new LinkedHashMap<>();
    private final Map<String, JButton> navButtons = new LinkedHashMap<>();
    private final JButton currentProfileButton = new JButton();
    private ProfileActions actions;
    private String currentPage;
    /** The profiles at the time of the last {@link #profilesChanged()}. */
    private List<ProfileId> shownProfiles = List.of();

    private volatile JFrame frame;
    private volatile TrayIcon trayIcon;

    public DesktopApp(Device device, Runnable shutdown) {
        this(device, shutdown, () -> true);
    }

    /**
     * @param connected whether there is a network the other devices can be reached by.
     *                  Called regularly on the EDT
     */
    public DesktopApp(Device device, Runnable shutdown, BooleanSupplier connected) {
        this.connected = Objects.requireNonNull(connected);
        this.device = Objects.requireNonNull(device);
        this.shutdown = Objects.requireNonNull(shutdown);
        folderMount = new SharedFolderMountAppCtrl(device);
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
        frame = new JFrame("P2P Sync");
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
        // some pages are only refreshed while they are visible
        frame.addComponentListener(new ComponentAdapter() {
            @Override
            public void componentShown(ComponentEvent event) {
                if (!closed.get() && device.haltedBy() == null)
                    pages.get(currentPage).refresh();
            }
        });
        frame.setMinimumSize(new Dimension(720, 480));
        frame.setSize(960, 640);
        frame.setLocationByPlatform(true);
        frame.setContentPane(buildContent());
        profilesChanged();
        addTrayIcon();
        frame.setVisible(true);
        statusLineTimer.start();
    }

    private JPanel buildContent() {
        actions = new ProfileActions(device, this::frame, this::status, this::profilesChanged);
        addPage(new TermsPage(actions, this::profilesChanged));
        addPage(new SetupPage(actions, () -> showPage(UseExistingPage.NAME)));
        // the pages open each other
        var messagesPage = new AtomicReference<MessagesPage>();
        var contacts = new ContactsPage(actions, profileId -> {
            showPage(MessagesPage.NAME);
            messagesPage.get().open(profileId);
        });
        actions.onAddContact(() -> {
            showPage(ContactsPage.NAME);
            contacts.showCodes();
        });
        actions.onAddDevice(() -> showPage(AddDevicePage.NAME));
        var messages = new MessagesPage(actions, this::unreadChanged, () -> showPage(SharedFoldersPage.NAME),
                () -> showPage(PhotosPage.NAME));
        messagesPage.set(messages);
        addPage(contacts);
        addPage(messages);
        var folders = new SharedFoldersPage(actions, folderMount);
        addPage(folders);
        var photos = new PhotosPage(actions);
        addPage(photos);
        var devices = new DevicesPage(actions, () -> showPage(AddDevicePage.NAME),
                () -> showPage(ProfilesPage.NAME));
        device.changed.addListener(ignored -> {
            // several changes in a row only cause a single refresh
            if (refreshPending.compareAndSet(false, true))
                SwingUtilities.invokeLater(() -> {
                    refreshPending.set(false);
                    if (closed.get())
                        return;
                    // a profile is removed in the background after leaving its unit
                    if (!shownProfiles.equals(profiles()))
                        profilesChanged();
                    else {
                        messages.refresh();
                        contacts.refresh();
                        folders.refresh();
                        photos.refresh();
                        devices.refresh();
                        refreshStatusLine();
                    }
                });
        });
        addPage(new ProfilesPage(actions, () -> showPage(UseExistingPage.NAME)));
        addPage(devices);
        addPage(new AddDevicePage(actions, () -> showPage(DevicesPage.NAME)));
        addPage(new UseExistingPage(actions, profile -> {
            actions.selectProfile(profile);
            showPage(MessagesPage.NAME);
            status("This computer now uses your profile. Your data is being downloaded.");
        }, () -> showPage(device.profileConfigurations().isEmpty() ? SetupPage.NAME : DevicesPage.NAME)));
        device.halted.addListener(ignored -> SwingUtilities.invokeLater(this::showHalted));

        JPanel root = new JPanel(new BorderLayout());
        root.setBackground(Theme.PAPER);
        root.add(buildSidebar(), BorderLayout.WEST);
        JPanel main = new JPanel(new BorderLayout());
        main.setBackground(Theme.PAPER);
        pagePanel.setBackground(Theme.PAPER);
        JPanel banners = new JPanel(new BorderLayout());
        banners.add(buildHaltedBanner(), BorderLayout.NORTH);
        banners.add(statusLine, BorderLayout.SOUTH);
        main.add(banners, BorderLayout.NORTH);
        main.add(pagePanel, BorderLayout.CENTER);
        main.add(buildStatusBar(), BorderLayout.SOUTH);
        root.add(main, BorderLayout.CENTER);
        return root;
    }

    private JLabel buildHaltedBanner() {
        haltedBanner.setName("deviceHalted");
        haltedBanner.setOpaque(true);
        haltedBanner.setBackground(Theme.DANGER);
        haltedBanner.setForeground(Color.WHITE);
        haltedBanner.setFont(Theme.BODY);
        haltedBanner.setBorder(new EmptyBorder(12, 18, 12, 18));
        haltedBanner.setVisible(false);
        return haltedBanner;
    }

    /**
     * Tells the user to restart the application. The shown page remains visible, so
     * unsaved input can be copied, but nothing else can be done with it.
     */
    private void showHalted() {
        Throwable error = device.haltedBy();
        String detail = error.getMessage() == null ? error.toString() : error.getMessage();
        haltedBanner.setText("<html><b>An error occurred, please restart P2P Sync.</b><br>"
                + "Nothing can be changed or saved until then. Copy text you have not saved yet.<br>"
                + Theme.escape(detail) + "</html>");
        haltedBanner.setVisible(true);
        navButtons.values().forEach(button -> button.setEnabled(false));
        currentProfileButton.setEnabled(false);
        disableActions(pagePanel);
    }

    private static void disableActions(Container container) {
        for (Component component : container.getComponents()) {
            if (component instanceof AbstractButton || component instanceof JList || component instanceof JComboBox)
                component.setEnabled(false);
            else if (component instanceof Container child && !(component instanceof JScrollBar))
                disableActions(child);
        }
    }

    private void addPage(Page page) {
        pages.put(page.getName(), page);
        pagePanel.add(page, page.getName());
    }

    private List<ProfileId> profiles() {
        return device.profileConfigurations().stream().map(DeviceProfileConfigs::profileId).toList();
    }

    /** Refreshes all pages and leaves or enters the setup page as needed. */
    private void profilesChanged() {
        if (device.haltedBy() != null)
            return;
        shownProfiles = profiles();
        pages.values().forEach(Page::refresh);
        var current = actions.currentProfileConfiguration();
        currentProfileButton.setText(current == null ? "No profile" : ProfileActions.displayName(current));
        currentProfileButton.setEnabled(current != null);
        boolean hasProfiles = !device.profileConfigurations().isEmpty();
        if (!device.terms.isAccepted()) {
            navButtons.values().forEach(button -> button.setEnabled(false));
            currentProfileButton.setEnabled(false);
            showPage(TermsPage.NAME);
            return;
        }
        navButtons.values().forEach(button -> button.setEnabled(hasProfiles));
        if (!hasProfiles) {
            if (!UseExistingPage.NAME.equals(currentPage))
                showPage(SetupPage.NAME);
        } else if (currentPage == null || currentPage.equals(SetupPage.NAME)
                || currentPage.equals(TermsPage.NAME))
            showPage(MessagesPage.NAME);
        refreshStatusLine();
    }

    /** Only the main pages show it. */
    private void refreshStatusLine() {
        if (device.haltedBy() != null || closed.get())
            return;
        ProfileId profile = actions.currentProfile();
        Optional<StatusHint> hint = profile == null || !MAIN_PAGES.contains(currentPage) ? Optional.empty()
                : device.status.hint(profile, connected.getAsBoolean(), true, System.currentTimeMillis());
        // the page suggests the same
        if (hint.isPresent() && hint.get() instanceof StatusHint.SingleDevice
                && currentPage.equals(MessagesPage.NAME)
                && ((MessagesPage) pages.get(MessagesPage.NAME)).suggestsDevice())
            hint = Optional.empty();
        statusLine.show(hint);
    }

    /**
     * Shows the number of unread messages of the current profile in the navigation.
     */
    private void unreadChanged(int count) {
        JButton button = navButtons.get(MessagesPage.NAME);
        if (button != null)
            button.setText(count == 0 ? "Messages" : "Messages (" + count + ")");
    }

    private void showPage(String name) {
        String previous = currentPage;
        if (!name.equals(previous))
            saveInput();
        currentPage = name;
        pageLayout.show(pagePanel, name);
        if (!name.equals(previous)) {
            if (previous != null)
                pages.get(previous).hidden();
            pages.get(name).refresh();
            pages.get(name).shown();
            refreshStatusLine();
        }
        navButtons.forEach((page, button) -> {
            boolean active = page.equals(name) || page.equals(DevicesPage.NAME) && !MAIN_PAGES.contains(name)
                    && !device.profileConfigurations().isEmpty();
            button.setBackground(active ? Theme.SIDEBAR_ACTIVE : Theme.SIDEBAR);
            button.setForeground(active ? Color.WHITE : Theme.MUTED_LIGHT);
        });
    }

    private JPanel buildSidebar() {
        JPanel sidebar = new JPanel(new BorderLayout());
        sidebar.setBackground(Theme.SIDEBAR);
        sidebar.setPreferredSize(new Dimension(240, 0));
        JPanel top = new JPanel(new BorderLayout());
        top.setBackground(Theme.SIDEBAR);
        top.add(buildBrand(), BorderLayout.NORTH);
        top.add(buildCurrentProfile(), BorderLayout.CENTER);
        top.add(buildNavigation(), BorderLayout.SOUTH);
        sidebar.add(top, BorderLayout.NORTH);
        sidebar.add(buildSidebarBottom(), BorderLayout.SOUTH);
        return sidebar;
    }

    private JPanel buildNavigation() {
        JPanel nav = new JPanel();
        nav.setName("navigation");
        nav.setBackground(Theme.SIDEBAR);
        nav.setLayout(new BoxLayout(nav, BoxLayout.Y_AXIS));
        nav.setBorder(new EmptyBorder(14, 10, 0, 10));
        nav.add(navButton(MessagesPage.NAME, "Messages"));
        nav.add(Box.createVerticalStrut(2));
        nav.add(navButton(ContactsPage.NAME, "Contacts"));
        nav.add(Box.createVerticalStrut(2));
        nav.add(navButton(SharedFoldersPage.NAME, "Folders"));
        nav.add(Box.createVerticalStrut(2));
        nav.add(navButton(PhotosPage.NAME, "Photos"));
        nav.add(Box.createVerticalStrut(2));
        nav.add(navButton(DevicesPage.NAME, "My devices"));
        return nav;
    }

    /**
     * Shows the current profile; clicking it opens the details to switch the profile.
     */
    private JPanel buildCurrentProfile() {
        JPanel panel = new JPanel();
        panel.setName("currentProfilePanel");
        panel.setBackground(Theme.SIDEBAR);
        panel.setLayout(new BoxLayout(panel, BoxLayout.Y_AXIS));
        panel.setBorder(new EmptyBorder(14, 10, 0, 10));

        JLabel caption = new JLabel("CURRENT PROFILE");
        caption.setFont(Theme.SMALL.deriveFont(Font.BOLD));
        caption.setForeground(Theme.MUTED_LIGHT);
        caption.setBorder(new EmptyBorder(0, 12, 4, 12));
        caption.setAlignmentX(Component.LEFT_ALIGNMENT);
        panel.add(caption);

        currentProfileButton.setName("currentProfile");
        currentProfileButton.setToolTipText("Switch the current profile");
        currentProfileButton.setFont(Theme.BODY.deriveFont(Font.BOLD));
        currentProfileButton.setForeground(Color.WHITE);
        currentProfileButton.setBackground(Theme.SIDEBAR_ACTIVE);
        currentProfileButton.setHorizontalAlignment(SwingConstants.LEFT);
        currentProfileButton.setFocusPainted(false);
        currentProfileButton.setBorderPainted(false);
        currentProfileButton.setBorder(new EmptyBorder(9, 12, 9, 12));
        currentProfileButton.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        currentProfileButton.setAlignmentX(Component.LEFT_ALIGNMENT);
        currentProfileButton.setMaximumSize(new Dimension(Integer.MAX_VALUE, 38));
        currentProfileButton.addActionListener(event -> showPage(ProfilesPage.NAME));
        panel.add(currentProfileButton);
        return panel;
    }

    private JButton navButton(String page, String text) {
        JButton button = new JButton(text);
        button.setName("nav-" + page);
        button.setFont(Theme.BODY.deriveFont(Font.BOLD));
        button.setForeground(Theme.MUTED_LIGHT);
        button.setBackground(Theme.SIDEBAR);
        button.setHorizontalAlignment(SwingConstants.LEFT);
        button.setFocusPainted(false);
        button.setBorderPainted(false);
        button.setBorder(new EmptyBorder(9, 12, 9, 12));
        button.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        button.setAlignmentX(Component.LEFT_ALIGNMENT);
        button.setMaximumSize(new Dimension(Integer.MAX_VALUE, 38));
        button.addActionListener(event -> showPage(page));
        navButtons.put(page, button);
        return button;
    }

    private JPanel buildBrand() {
        JPanel top = new JPanel();
        top.setBackground(Theme.SIDEBAR);
        top.setLayout(new BoxLayout(top, BoxLayout.Y_AXIS));
        top.setBorder(new EmptyBorder(22, 18, 8, 18));

        JLabel brand = new JLabel("P2P Sync");
        brand.setFont(new Font(Font.SERIF, Font.BOLD, 25));
        brand.setForeground(Color.WHITE);
        brand.setAlignmentX(Component.LEFT_ALIGNMENT);
        top.add(brand);

        JLabel caption = new JLabel("Device");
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

        JButton quit = new JButton("Quit P2P Sync");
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
        MenuItem open = new MenuItem("Open P2P Sync");
        open.addActionListener(event -> showFromTray());
        menu.add(open);
        menu.addSeparator();
        MenuItem quit = new MenuItem("Quit P2P Sync");
        quit.addActionListener(event -> close());
        menu.add(quit);
        trayIcon = new TrayIcon(createTrayImage(), "P2P Sync", menu);
        trayIcon.setImageAutoSize(true);
        trayIcon.addActionListener(event -> showFromTray());
        try {
            SystemTray.getSystemTray().add(trayIcon);
        } catch (AWTException error) {
            trayIcon = null;
            System.err.println("Could not add the P2P Sync system tray icon: " + error.getMessage());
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
        statusLineTimer.stop();
        TrayIcon icon = trayIcon;
        trayIcon = null;
        if (icon != null)
            SystemTray.getSystemTray().remove(icon);
        JFrame current = frame;
        if (current != null)
            current.dispose();
    }

    /**
     * Saves unsaved input of the shown page, such as a draft. Must be called on the
     * EDT.
     */
    public void saveInput() {
        if (currentPage != null)
            pages.get(currentPage).saveInput();
    }

    /** The application can be closed by any thread. */
    private void saveInputOnClose() {
        if (SwingUtilities.isEventDispatchThread())
            saveInput();
        else {
            try {
                SwingUtilities.invokeAndWait(this::saveInput);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (InvocationTargetException e) {
                System.err.println("Could not save the input: " + e.getCause());
            }
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true))
            return;
        saveInputOnClose();
        dispose();
        shutdown.run();
    }
}
