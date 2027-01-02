package com.github.ruediste.p2psync.profile;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Supplier;

import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JFileChooser;
import javax.swing.JFrame;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JTextField;
import javax.swing.filechooser.FileFilter;
import javax.swing.filechooser.FileNameExtensionFilter;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.device.DeviceHaltedException;
import com.github.ruediste.p2psync.folder.ProfileRemoval;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.proto.Device.DeviceProfileConfigurationProto;
import com.github.ruediste.p2psync.photo.PhotoTexts;
import com.github.ruediste.p2psync.status.StatusTexts;
import com.github.ruediste.p2psync.status.VersionAvailability;
import com.github.ruediste.p2psync.sync.OperationBasedSyncUnit;
import com.github.ruediste.p2psync.sync.Participant;
import com.github.ruediste.p2psync.status.OtherDevices;
import com.github.ruediste.p2psync.status.StatusTexts;
import com.github.ruediste.p2psync.ui.QrCodeComponent;
import com.github.ruediste.p2psync.ui.Theme;

/**
 * The profile management actions of the desktop application: creating profiles,
 * setting names, and exporting and importing access keys. Each action reports
 * its outcome in the status bar and notifies the application when the profiles
 * changed. Also keeps track of the current profile, whose data (such as the
 * contacts) the pages show. Must be used on the EDT.
 */
public final class ProfileActions {
    static final String KEY_FILE_EXTENSION = ".p2pkey";
    private static final FileFilter KEY_FILE_FILTER = new FileNameExtensionFilter("P2P Sync access key (*.p2pkey)",
            "p2pkey");

    public final Device device;
    private final Supplier<JFrame> frame;
    private final Consumer<String> status;
    private final Runnable profilesChanged;
    private Runnable addContact = () -> {
    };
    private Runnable addDevice = () -> {
    };
    /** The selected profile; see {@link #currentProfile()}. */
    private ProfileId currentProfile;

    public ProfileActions(Device device, Supplier<JFrame> frame, Consumer<String> status, Runnable profilesChanged) {
        this.device = Objects.requireNonNull(device);
        this.frame = Objects.requireNonNull(frame);
        this.status = Objects.requireNonNull(status);
        this.profilesChanged = Objects.requireNonNull(profilesChanged);
    }

    public static String displayName(DeviceProfileConfigurationProto config) {
        return config.getProfileName().isBlank() ? "Unnamed profile" : config.getProfileName();
    }

    /**
     * The current profile: the selected profile if it still exists on the device,
     * otherwise the first profile, or {@code null} if the device has no profile.
     */
    public ProfileId currentProfile() {
        var configs = device.profileConfigurations();
        if (configs.stream().noneMatch(config -> DeviceProfileConfigs.profileId(config).equals(currentProfile)))
            currentProfile = configs.isEmpty() ? null : DeviceProfileConfigs.profileId(configs.get(0));
        return currentProfile;
    }

    /** The configuration of the current profile, or {@code null} if there is none. */
    public DeviceProfileConfigurationProto currentProfileConfiguration() {
        ProfileId profileId = currentProfile();
        return device.profileConfigurations().stream()
                .filter(config -> DeviceProfileConfigs.profileId(config).equals(profileId)).findFirst().orElse(null);
    }

    /** Makes the given profile the current profile. */
    public void selectProfile(ProfileId profileId) {
        currentProfile = profileId;
        profilesChanged.run();
        var config = currentProfileConfiguration();
        if (config != null)
            status.accept("Switched to profile \"" + displayName(config) + "\"");
    }

    /** Refreshes all pages after the device state changed. */
    public void changed() {
        profilesChanged.run();
    }

    /** @param addContact opens the form for adding a contact */
    public void onAddContact(Runnable addContact) {
        this.addContact = Objects.requireNonNull(addContact);
    }

    /** Opens the form for adding a contact. */
    public void addContact() {
        addContact.run();
    }

    /** @param addDevice opens the form for adding a device */
    public void onAddDevice(Runnable addDevice) {
        this.addDevice = Objects.requireNonNull(addDevice);
    }

    /** Opens the form for adding a device to the current profile. */
    public void addDevice() {
        addDevice.run();
    }

    /** The application window, or {@code null} before it has been created. */
    public JFrame frame() {
        return frame.get();
    }

    /** Shows a message in the status bar. */
    public void status(String message) {
        status.accept(message);
    }

    public void createProfile(String name) {
        try {
            ProfileId profileId = device.createProfile(name);
            profilesChanged.run();
            status.accept("Created profile " + (name.isEmpty() ? profileId.hex() : "\"" + name + "\""));
        } catch (RuntimeException error) {
            reportError("Could not create the profile", error);
        }
    }

    public void setProfileName(ProfileId profileId, String name) {
        try {
            device.setProfileName(profileId, name);
            profilesChanged.run();
            status.accept(name.isEmpty() ? "Removed the profile name" : "Set the profile name to \"" + name + "\"");
        } catch (RuntimeException error) {
            reportError("Could not set the profile name", error);
        }
    }

    public void removeProfile(ProfileId profileId, DeviceProfileConfigurationProto config) {
        String name = displayName(config);
        String photos = PhotoTexts.consequence(device.photoOverview.withoutThisDevice(profileId), "this computer");
        if (photos != null && showRemovalDialog("<html><b>Some photos are not on enough other devices</b><br><br>" + photos
                + "<br><br>Cancel, and wait until the page \"Photos\" shows that all photos are backed up, or<br>"
                + "that another device stores them.</html>", "Continue anyway", "Cancel") != 0)
            return;
        ProfileRemoval removal = device.folders.removal(profileId);
        String title = "<html><b>Remove profile \"" + Theme.escape(name) + "\" from this computer?</b><br><br>";
        String lostFiles = removal.losesFiles()
                ? "<br><br><b>No other device has some of the shared folders. Their files are lost.</b>"
                : "";
        switch (removal.copies()) {
            case OTHER_DEVICES -> {
                if (isReachable(profileId))
                    confirmRemoval(profileId, name, title
                            + "The profile remains available on the other devices. The latest changes<br>"
                            + "are passed on to them before the data is deleted from this computer."
                            + lostFiles + "</html>", "Remove", true);
                else
                    chooseRemoval(profileId, name, title
                            + "None of your other devices can be reached at the moment.<br><br>"
                            + "<b>Wait:</b> the profile is removed as soon as another device has received the<br>"
                            + "latest changes.<br>"
                            + "<b>Remove now:</b> changes no other device has received are lost. This computer<br>"
                            + "has to be removed on one of the others as well." + lostFiles + "</html>");
            }
            case NONE -> {
                String warning = title + "<b>This is your only device. Your messages and your profile will be lost.</b>"
                        + "<br><br>Add another device first to keep them. If you have exported the access key, you<br>"
                        + "can restore the profile, but not the messages, contacts and files." + lostFiles;
                if (removal.passOn())
                    chooseRemoval(profileId, name, warning + "<br><br>"
                            + "You share folders or albums with other people.<br>"
                            + "<b>Wait:</b> the profile is removed as soon as one of their devices has received your<br>"
                            + "latest changes.<br>"
                            + "<b>Remove now:</b> changes nobody has received are lost.</html>");
                else
                    confirmRemoval(profileId, name, warning + "</html>", "Remove and lose the data", false);
            }
            case UNKNOWN -> confirmRemoval(profileId, name, title
                    + "The data of the profile has not been received yet. If you neither have another<br>"
                    + "device with the profile nor the exported access key, the profile will be lost."
                    + lostFiles + "</html>", "Remove", false);
        }
    }

    /** Whether another device having the profile is available. */
    private boolean isReachable(ProfileId profileId) {
        return device.status.otherDevices(profileId).state() == OtherDevices.State.CONNECTED;
    }

    /** @param passOn whether other devices have to receive the latest changes first */
    private void confirmRemoval(ProfileId profileId, String name, String text, String confirm, boolean passOn) {
        if (showRemovalDialog(text, confirm, "Cancel") != 0)
            return;
        if (passOn)
            passOnAndRemoveProfile(profileId, name);
        else
            removeProfileConfirmed(profileId, name);
    }

    /** Lets the user decide whether to wait for another device. */
    private void chooseRemoval(ProfileId profileId, String name, String text) {
        switch (showRemovalDialog(text, "Wait", "Remove now", "Cancel")) {
            case 0 -> passOnAndRemoveProfile(profileId, name);
            case 1 -> removeProfileConfirmed(profileId, name);
            default -> {
                // cancelled
            }
        }
    }

    private int showRemovalDialog(String text, String... options) {
        return JOptionPane.showOptionDialog(frame.get(), text, "Remove profile", JOptionPane.DEFAULT_OPTION,
                JOptionPane.WARNING_MESSAGE, null, options, "Cancel");
    }

    private void passOnAndRemoveProfile(ProfileId profileId, String name) {
        try {
            device.folders.startRemovingProfile(profileId);
            profilesChanged.run();
            status.accept("Passing on the latest changes of profile \"" + name + "\"");
        } catch (RuntimeException error) {
            reportError("Could not remove the profile", error);
        }
    }

    private void removeProfileConfirmed(ProfileId profileId, String name) {
        try {
            device.removeProfile(profileId);
            profilesChanged.run();
            status.accept("Removed profile \"" + name + "\"");
        } catch (RuntimeException error) {
            reportError("Could not remove the profile", error);
        }
    }

    /** Asks for a new name of a device taking part in a unit. */
    public void renameDevice(FullGuid unitId, Participant unitDevice) {
        Object name = JOptionPane.showInputDialog(frame.get(), "Name of the device", "Rename device",
                JOptionPane.PLAIN_MESSAGE, null, null, unitDevice.name());
        if (name == null || name.toString().strip().equals(unitDevice.name()))
            return;
        changeDevices("Could not rename the device", "Renamed the device to \"" + name.toString().strip() + "\"",
                unitId, unit -> unit.renameParticipant(unitDevice.id(), name.toString().strip(), currentProfile()));
    }

    /**
     * Removes a device which has been lost from a unit.
     *
     * @param type of the data of the unit, such as "profile"
     */
    public void removeDevice(FullGuid unitId, String type, Participant unitDevice) {
        String photos = PhotoTexts.consequence(device.photoOverview.withoutDevice(unitId, unitDevice.id()),
                "the removed one");
        int answer = JOptionPane.showConfirmDialog(frame.get(),
                "<html><b>Remove the device \"" + Theme.escape(unitDevice.name()) + "\"?</b><br><br>"
                        + "Only do this if the device is lost or not used anymore. Changes it has not passed<br>"
                        + "on to another device are lost, even if it returns.<br><br>"
                        + (photos == null ? "" : photos + "<br><br>")
                        + "If the device is still available, remove the " + type + " there instead.</html>",
                "Remove device", JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE);
        if (answer == JOptionPane.OK_OPTION)
            changeDevices("Could not remove the device", "Removed the device \"" + unitDevice.name() + "\"", unitId,
                    unit -> unit.removeParticipant(unitDevice.id(), currentProfile()));
    }

    /**
     * Activates a unit version after a confirmation, although some devices do not support it
     * yet. To be offered next to a function which requires it, if
     * {@link VersionAvailability#canActivate()}.
     */
    public void activateVersion(FullGuid unitId, int version, ProfileId profile) {
        var availability = device.status.versionAvailability(unitId, version, profile);
        if (!availability.canActivate())
            return; // active in the meantime, or not allowed anymore
        int answer = JOptionPane.showConfirmDialog(frame.get(),
                "<html><b>Use the new function now?</b><br><br><div style='width: 300px'>"
                        + Theme.escape(StatusTexts.activationConsequence(availability)) + "</div></html>",
                "Use now", JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE);
        if (answer == JOptionPane.OK_OPTION)
            changeDevices("Could not make the function available", "The function is available now", unitId,
                    unit -> unit.activateVersion(version, profile));
    }

    private void changeDevices(String failure, String success, FullGuid unitId,
            Consumer<OperationBasedSyncUnit<?>> change) {
        try {
            device.modify(() -> {
                var unit = device.findAnyUnit(unitId);
                if (unit == null || unit.isJoining() || unit.hasLeft())
                    throw new IllegalArgumentException("The data is not available on this computer anymore");
                change.accept(unit);
            });
            status.accept(success);
        } catch (IllegalArgumentException error) {
            reportRejection(failure, error.getMessage());
        } catch (RuntimeException error) {
            reportError(failure, error);
        }
    }

    public void exportAccessKey(ProfileId profileId, DeviceProfileConfigurationProto config) {
        JFileChooser chooser = new JFileChooser();
        chooser.setDialogTitle("Export access key of " + displayName(config));
        chooser.setFileFilter(KEY_FILE_FILTER);
        String base = config.getProfileName().isBlank() ? profileId.hex().substring(0, 12)
                : config.getProfileName().replaceAll("[^\\p{L}\\p{N}._-]+", "_");
        chooser.setSelectedFile(new File(base + KEY_FILE_EXTENSION));
        if (chooser.showSaveDialog(frame.get()) != JFileChooser.APPROVE_OPTION)
            return;
        Path path = chooser.getSelectedFile().toPath();
        if (!path.getFileName().toString().contains("."))
            path = path.resolveSibling(path.getFileName() + KEY_FILE_EXTENSION);
        if (Files.exists(path) && JOptionPane.showConfirmDialog(frame.get(), "Overwrite " + path + "?",
                "Export access key", JOptionPane.YES_NO_OPTION) != JOptionPane.YES_OPTION)
            return;
        try {
            Files.write(path, device.exportAccessKey(profileId));
            status.accept("Exported the access key of " + displayName(config) + " to " + path);
        } catch (IOException | RuntimeException error) {
            reportError("Could not export the access key", error);
        }
    }

    /**
     * Shows a QR code which can be scanned by the Android app, to use the same profile
     * there.
     */
    public void showQrCode(ProfileId profileId, DeviceProfileConfigurationProto config) {
        String name = displayName(config);
        if (JOptionPane.showConfirmDialog(frame.get(),
                "<html><b>Show the access key of \"" + Theme.escape(name) + "\" as QR code?</b><br><br>"
                        + "Everybody who sees or photographs the code can act as this profile and read<br>"
                        + "everything. Make sure that nobody is watching and the screen is not shared.</html>",
                "Show QR code", JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE) != JOptionPane.OK_OPTION)
            return;
        try {
            var code = new QrCodeComponent(AccessKeyQrCode.create(device.exportAccessKey(profileId)), 360);
            code.setName("accessKeyQrCode");
            JOptionPane.showMessageDialog(frame.get(),
                    new Object[] { "In the P2P Sync app on the phone, select \"Use my existing profile\", then \"Scan QR code\".", code },
                    "Access key of " + name, JOptionPane.PLAIN_MESSAGE);
        } catch (RuntimeException error) {
            reportError("Could not show the QR code", error);
        }
    }

    /** Lets the user select the file. Returns the imported profile. */
    public Optional<ProfileId> importAccessKey() {
        JFileChooser chooser = new JFileChooser();
        chooser.setDialogTitle("Use the file with the access key");
        chooser.setFileFilter(KEY_FILE_FILTER);
        if (chooser.showOpenDialog(frame.get()) != JFileChooser.APPROVE_OPTION)
            return Optional.empty();
        Path path = chooser.getSelectedFile().toPath();
        try {
            ProfileId profileId = device.importAccessKey(Files.readAllBytes(path));
            return Optional.of(profileId);
        } catch (IOException | RuntimeException error) {
            reportError("Could not use the access key", error);
            return Optional.empty();
        }
    }

    public void reportError(String message, Exception error) {
        String detail = error.getMessage() == null ? error.toString() : error.getMessage();
        status.accept(message + ": " + detail);
        if (error instanceof DeviceHaltedException)
            return; // the window shows that the application has to be restarted
        showError(message, detail);
    }

    /** Reports an expected outcome which prevents what the user wanted to do. */
    public void reportRejection(String message, String reason) {
        status.accept(message + ": " + reason);
        showError(message, reason);
    }

    private void showError(String message, String detail) {
        JOptionPane.showMessageDialog(frame.get(), message + ":\n" + detail, "P2P Sync",
                JOptionPane.ERROR_MESSAGE);
    }

    /**
     * A card offering to create a new profile or to use the one of another device.
     * Component names start with {@code namePrefix}.
     *
     * @param useExisting opens the page for using the profile of another device
     */
    public Theme.RoundedPanel addProfileCard(String namePrefix, Runnable useExisting) {
        Theme.RoundedPanel card = Theme.card();
        card.setName(namePrefix + "addProfile");

        card.add(Theme.subheading("Start with a new profile"));
        card.add(Box.createVerticalStrut(4));
        card.add(Theme.muted("<html><div>Your name is shown to the people you write to.</div></html>"));
        card.add(Box.createVerticalStrut(10));
        JTextField name = Theme.textField(24);
        name.setName(namePrefix + "newProfileName");
        name.setMaximumSize(name.getPreferredSize());
        JButton create = Theme.primaryButton("Create profile");
        create.setName(namePrefix + "createProfile");
        Runnable doCreate = () -> {
            createProfile(name.getText().strip());
            name.setText("");
        };
        create.addActionListener(event -> doCreate.run());
        name.addActionListener(event -> doCreate.run());
        card.add(Theme.formField("Your name", row(name, create)));

        card.add(Box.createVerticalStrut(20));
        card.add(Theme.subheading("Use my existing profile"));
        card.add(Box.createVerticalStrut(4));
        card.add(Theme.muted("<html><div>You already use P2P Sync on another device, and want to have your messages, "
                + "contacts and folders here as well.</div></html>"));
        card.add(Box.createVerticalStrut(10));
        JButton existing = Theme.secondaryButton("Use my existing profile");
        existing.setName(namePrefix + "useExisting");
        existing.addActionListener(event -> useExisting.run());
        card.add(row(existing));
        return card;
    }

    /** A left-aligned horizontal row of components separated by small gaps. */
    public static JPanel row(JComponent... components) {
        JPanel row = new JPanel();
        row.setOpaque(false);
        row.setLayout(new BoxLayout(row, BoxLayout.X_AXIS));
        for (int i = 0; i < components.length; i++) {
            if (i > 0)
                row.add(Box.createHorizontalStrut(8));
            row.add(components[i]);
        }
        row.add(Box.createHorizontalGlue());
        return row;
    }

    /** Changes after how many days of missing changes a warning is shown, 0 for never. */
    public void setWarningDays(ProfileId profileId, int days) {
        try {
            device.reception.setWarningDays(profileId, days);
            status("Changed on all of your devices");
        } catch (RuntimeException error) {
            reportError("Could not change the setting", error);
        }
    }

    /** Retrieves the changes of all known devices now, and tells the user about it. */
    public void syncNow() {
        if (currentProfile() != null)
            status(StatusTexts.syncNow(device.status.syncNow(currentProfile())));
    }
}
