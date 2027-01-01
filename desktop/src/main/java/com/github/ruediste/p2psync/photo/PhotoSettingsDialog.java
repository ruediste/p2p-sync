package com.github.ruediste.p2psync.photo;

import java.awt.event.KeyEvent;
import java.io.IOException;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

import javax.swing.Box;
import javax.swing.ButtonGroup;
import javax.swing.JComboBox;
import javax.swing.JComponent;
import javax.swing.JDialog;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JRadioButton;
import javax.swing.JTextField;
import javax.swing.KeyStroke;
import javax.swing.border.EmptyBorder;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;

import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.photo.PhotoOverviewService.Overview;
import com.github.ruediste.p2psync.profile.ProfileActions;
import com.github.ruediste.p2psync.ui.Background;
import com.github.ruediste.p2psync.ui.Theme;

/** Lets the user choose which photos and previews are stored on this device. */
final class PhotoSettingsDialog extends JDialog {
    private static final long serialVersionUID = 1L;

    private record Choice<T>(T value, String text) {
        @Override
        public String toString() {
            return text;
        }
    }

    private static final List<Choice<PhotoPreviews>> PREVIEWS = List.of(new Choice<>(PhotoPreviews.OFF, "Off"),
            new Choice<>(PhotoPreviews.YEAR, "Photos of the last 12 months"),
            new Choice<>(PhotoPreviews.ALL, "All photos"));
    private static final List<Long> CACHE_SIZES = List.of(100_000_000L, PhotoSourceStore.DEFAULT_CACHE_BYTES,
            1_000_000_000L, 2_000_000_000L, 5_000_000_000L);

    private final transient ProfileActions actions;
    private final transient ProfileId profile;
    private final transient Overview overview;
    private final Map<PhotoKeep, JRadioButton> keep = new EnumMap<>(PhotoKeep.class);
    private final Map<PhotoQuality, JRadioButton> quality = new LinkedHashMap<>();
    private final JRadioButton ownQuality;
    private final JTextField ownTarget = Theme.textField(4);
    private final JComboBox<Choice<PhotoPreviews>> previews = new JComboBox<>();
    private final JComboBox<Choice<Long>> cache = new JComboBox<>();

    PhotoSettingsDialog(ProfileActions actions, ProfileId profile, Overview overview) {
        super(actions.frame(), "Photo settings");
        this.actions = actions;
        this.profile = profile;
        this.overview = overview;
        setName("photoSettings");
        setDefaultCloseOperation(DISPOSE_ON_CLOSE);

        var contents = actions.device.photoContents;
        JPanel panel = Theme.column();
        panel.setBackground(Theme.PAPER);
        panel.setOpaque(true);
        panel.setBorder(new EmptyBorder(20, 24, 20, 24));
        panel.add(left(Theme.subheading("This computer keeps")));
        var group = new ButtonGroup();
        addKeep(panel, group, PhotoKeep.ALL, "All photos", "From all your devices, about "
                + Theme.size(overview.bytes()) + ". " + Theme.size(contents.availableBytes()) + " are free here.");
        addKeep(panel, group, PhotoKeep.IMPORTED, "Photos added here", "Those of other devices are only shown.");
        addKeep(panel, group, PhotoKeep.NONE, "None",
                "Photos added here are passed on, and removed once two other devices have them.");
        keep.get(overview.keep()).setSelected(true);

        panel.add(Box.createVerticalStrut(16));
        panel.add(left(Theme.subheading("Quality of new photos, on all devices")));
        var qualities = new ButtonGroup();
        PhotoQuality.CHOICES.forEach(value -> quality.put(value, addOption(panel, qualities, "quality"
                + value.targetScore(), PhotoTexts.quality(value), PhotoTexts.explanation(value))));
        ownQuality = addOption(panel, qualities, "qualityOwn", "Own target", "<html>" + PhotoTexts.OWN_TARGET + "</html>");
        ownTarget.setName("ownTarget");
        ownTarget.getDocument().addDocumentListener(new DocumentListener() {
            @Override
            public void insertUpdate(DocumentEvent event) {
                ownQuality.setSelected(true);
            }

            @Override
            public void removeUpdate(DocumentEvent event) {
                insertUpdate(event);
            }

            @Override
            public void changedUpdate(DocumentEvent event) {
                // the text remains the same
            }
        });
        JPanel ownRow = Theme.row(0);
        ownRow.setBorder(new EmptyBorder(4, 24, 0, 0));
        ownRow.add(ownTarget);
        panel.add(left(ownRow));
        select(overview.quality());
        panel.add(Box.createVerticalStrut(8));
        panel.add(left(Theme.muted("<html>" + PhotoTexts.QUALITY_NOTE + "</html>")));
        var source = contents.source();
        // the encoder is not available for all computers
        if (source != null && source.reduction().isPresent()) {
            var compare = Theme.secondaryButton("Compare with your own photos …");
            compare.setName("comparePhotos");
            compare.addActionListener(event -> compare(source));
            panel.add(Box.createVerticalStrut(8));
            panel.add(left(compare));
        }

        panel.add(Box.createVerticalStrut(16));
        panel.add(left(Theme.subheading("Viewing without connection")));
        panel.add(Box.createVerticalStrut(8));
        PREVIEWS.forEach(previews::addItem);
        PREVIEWS.stream().filter(choice -> choice.value == overview.settings().previews())
                .forEach(previews::setSelectedItem);
        previews.setName("photoPreviews");
        panel.add(left(Theme.formField("Download previews", previews)));
        long cacheBytes = contents.cacheBytes();
        Stream.concat(CACHE_SIZES.stream(), Stream.of(cacheBytes)).distinct()
                .sorted().map(size -> new Choice<>(size, cacheSize(size))).forEach(choice -> {
                    cache.addItem(choice);
                    if (choice.value == cacheBytes)
                        cache.setSelectedItem(choice);
                });
        cache.setName("photoCache");
        panel.add(Box.createVerticalStrut(8));
        panel.add(left(Theme.formField("Space for viewed photos", cache)));

        panel.add(Box.createVerticalStrut(20));
        JPanel buttons = Theme.row(8);
        var save = Theme.primaryButton("Save");
        save.setName("savePhotoSettings");
        save.addActionListener(event -> confirm());
        var cancel = Theme.secondaryButton("Cancel");
        cancel.addActionListener(event -> dispose());
        buttons.add(save);
        buttons.add(cancel);
        panel.add(left(buttons));
        setContentPane(panel);
        getRootPane().setDefaultButton(save);
        getRootPane().registerKeyboardAction(event -> dispose(), KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0),
                JComponent.WHEN_IN_FOCUSED_WINDOW);
        pack();
        setLocationRelativeTo(actions.frame());
    }

    /** The choices are round decimal numbers. */
    private static String cacheSize(long bytes) {
        return bytes < 1_000_000_000 ? bytes / 1_000_000 + " MB" : bytes / 1_000_000_000 + " GB";
    }

    private static <T extends JComponent> T left(T component) {
        component.setAlignmentX(LEFT_ALIGNMENT);
        return component;
    }

    private void addKeep(JPanel panel, ButtonGroup group, PhotoKeep value, String text, String explanation) {
        keep.put(value, addOption(panel, group, "keep" + value, text, explanation));
    }

    private static JRadioButton addOption(JPanel panel, ButtonGroup group, String name, String text, String explanation) {
        var button = new JRadioButton(text);
        button.setName(name);
        button.setFont(Theme.BODY);
        button.setOpaque(false);
        group.add(button);
        JLabel label = Theme.muted(explanation);
        label.setBorder(new EmptyBorder(0, 24, 0, 0));
        panel.add(Box.createVerticalStrut(8));
        panel.add(left(button));
        panel.add(left(label));
        return button;
    }

    private void select(PhotoQuality value) {
        if (value.isOwnTarget()) {
            ownTarget.setText(Integer.toString(value.targetScore()));
            ownQuality.setSelected(true);
        } else
            quality.get(value).setSelected(true);
    }

    /** Empty if the own target is not valid. */
    private Optional<PhotoQuality> selectedQuality() {
        return ownQuality.isSelected() ? PhotoQuality.parseTarget(ownTarget.getText())
                : quality.entrySet().stream().filter(entry -> entry.getValue().isSelected()).map(Map.Entry::getKey)
                        .findFirst();
    }

    private void compare(PhotoSource source) {
        try {
            new PhotoComparisonDialog(this, source, selectedQuality().orElse(overview.quality()), this::select)
                    .setVisible(true);
        } catch (IOException error) {
            actions.reportError("Could not compare photos", error);
        }
    }

    private PhotoKeep selectedKeep() {
        return keep.entrySet().stream().filter(entry -> entry.getValue().isSelected()).findFirst().orElseThrow()
                .getKey();
    }

    private void confirm() {
        if (selectedQuality().isEmpty()) {
            JOptionPane.showMessageDialog(this, "The own target has to be a number from " + PhotoQuality.MIN_SCORE
                    + " to " + PhotoQuality.MAX_SCORE + ".", "Photo settings", JOptionPane.WARNING_MESSAGE);
            return;
        }
        var selected = selectedKeep();
        var contents = actions.device.photoContents;
        if (selected == PhotoKeep.ALL && overview.keep() != PhotoKeep.ALL
                && overview.missingBytes() > contents.availableBytes()
                && !isConfirmed("There is not enough space for all photos",
                        Theme.size(overview.missingBytes()) + " have to be downloaded, but only "
                                + Theme.size(contents.availableBytes()) + " are free. As many photos as<br>"
                                + "possible are stored.",
                        "Continue"))
            return;
        if (selected == PhotoKeep.ALL || overview.keep() != PhotoKeep.ALL) {
            save(selected);
            return;
        }
        // counting takes a moment
        Background.run(() -> java.util.Optional.ofNullable(actions.device.photoOverview.withoutKeeping(profile)),
                count -> {
                    if (count.isEmpty() || isConfirmed("No other device keeps all photos",
                            "New photos of your phone cannot be passed on anymore. " + PhotoTexts.photos(count.get())
                                    + " would not be<br>backed up without this computer. They remain here until two "
                                    + "other devices keep them.",
                            "Change anyway"))
                        save(selected);
                }, error -> actions.reportError("Could not change the settings", error));
    }

    private boolean isConfirmed(String title, String text, String confirm) {
        Object[] options = { confirm, "Cancel" };
        return JOptionPane.showOptionDialog(this, "<html><b>" + title + "</b><br><br>" + text + "</html>",
                "Photo settings", JOptionPane.DEFAULT_OPTION, JOptionPane.WARNING_MESSAGE, null, options,
                options[1]) == 0;
    }

    private void save(PhotoKeep selected) {
        try {
            var photos = actions.device.photos;
            var preview = previews.getItemAt(previews.getSelectedIndex()).value;
            photos.setSettings(profile, settings -> settings.withPreviews(preview));
            selectedQuality().filter(value -> !value.equals(overview.quality()))
                    .ifPresent(value -> photos.setQuality(profile, value));
            if (selected != overview.keep())
                photos.setKeep(profile, selected);
            long bytes = cache.getItemAt(cache.getSelectedIndex()).value;
            if (bytes != actions.device.photoContents.cacheBytes())
                actions.device.photoContents.setCacheBytes(bytes);
            dispose();
        } catch (RuntimeException error) {
            actions.reportError("Could not change the settings", error);
        }
    }
}
