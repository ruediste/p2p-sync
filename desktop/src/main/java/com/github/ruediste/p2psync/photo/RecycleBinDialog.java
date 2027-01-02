package com.github.ruediste.p2psync.photo;

import java.awt.BorderLayout;
import java.awt.FlowLayout;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import javax.swing.JButton;
import javax.swing.JDialog;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;
import javax.swing.border.EmptyBorder;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.photo.PhotoService.DeletedPhoto;
import com.github.ruediste.p2psync.profile.ProfileActions;
import com.github.ruediste.p2psync.ui.Background;
import com.github.ruediste.p2psync.ui.Theme;

/** Shows the deleted photos of the library, to restore them or to remove them for good. */
final class RecycleBinDialog extends JDialog {
    private static final long serialVersionUID = 1L;

    private final transient ProfileActions actions;
    private final transient PhotoCollection collection;
    private final PhotoList list = new PhotoList();
    private final JLabel state = Theme.muted("");
    private final JButton restore = Theme.secondaryButton("Restore");
    private final JButton remove = Theme.secondaryButton("Delete now");
    private transient List<DeletedPhoto> photos = List.of();
    private boolean paused;
    private final transient Consumer<Device> changedListener = ignored -> SwingUtilities.invokeLater(this::refresh);

    RecycleBinDialog(ProfileActions actions, PhotoCollection collection) {
        super(actions.frame(), "Recycle bin", true);
        this.actions = actions;
        this.collection = collection;
        setName("recycleBin");
        setDefaultCloseOperation(DISPOSE_ON_CLOSE);
        list.setName("recycleBinList");
        state.setName("recycleBinState");
        restore.setName("restorePhotos");
        restore.addActionListener(event -> perform("restore", () -> actions.device.photos.restore(collection, selected())));
        remove.setName("purgePhotos");
        remove.addActionListener(event -> purge());
        list.addListSelectionListener(event -> update());
        JButton close = Theme.secondaryButton("Close");
        close.setName("closeRecycleBin");
        close.addActionListener(event -> dispose());
        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        buttons.setOpaque(false);
        buttons.add(restore);
        buttons.add(remove);
        buttons.add(close);
        JPanel panel = new JPanel(new BorderLayout(0, 12));
        panel.setBackground(Theme.PAPER);
        panel.setBorder(new EmptyBorder(16, 16, 16, 16));
        panel.add(state, BorderLayout.NORTH);
        panel.add(Theme.scroll(list), BorderLayout.CENTER);
        panel.add(buttons, BorderLayout.SOUTH);
        setContentPane(panel);
        setSize(720, 520);
        setLocationRelativeTo(actions.frame());
        actions.device.changed.addListener(changedListener);
        refresh();
    }

    @Override
    public void dispose() {
        actions.device.changed.removeListener(changedListener);
        super.dispose();
    }

    private void refresh() {
        Background.run(() -> {
            boolean nowPaused = actions.device.photos.isPaused(collection);
            return Map.entry(nowPaused, actions.device.photos.bin(collection));
        }, entry -> {
            paused = entry.getKey();
            var result = entry.getValue();
            photos = result;
            list.show(collection, PhotoTimeline.ungrouped(result.stream().map(photo -> new PhotoStore.Position(
                    photo.deletedAt(), photo.original())).toList()), photo -> actions.device.photos.thumbnail(collection, photo), Set.of());
            update();
        }, error -> {
            // closed, or shown by the banner
        });
    }

    private List<PhotoHash> selected() {
        return list.getSelectedValuesList().stream().map(PhotoStore.Position::original).toList();
    }

    private void update() {
        var selected = Set.copyOf(selected());
        restore.setEnabled(!selected.isEmpty());
        remove.setEnabled(!selected.isEmpty() && !paused);
        remove.setToolTipText(paused ? "Available after updating the app" : null);
        if (photos.isEmpty())
            state.setText("There are no deleted photos.");
        else if (selected.isEmpty())
            state.setText(PhotoActions.photos(photos.size()) + (paused
                    ? ". They are only removed for good after updating the app."
                    : ". They are removed for good after 30 days."));
        else {
            long next = photos.stream().filter(photo -> selected.contains(photo.original()))
                    .collect(Collectors.summarizingLong(DeletedPhoto::purgeAt)).getMin();
            long days = Math.max(0, TimeUnit.MILLISECONDS.toDays(next - System.currentTimeMillis()
                    + TimeUnit.DAYS.toMillis(1) - 1));
            state.setText(PhotoActions.photos(selected.size()) + " selected. "
                    + (days == 1 ? "1 day" : days + " days") + " left.");
        }
    }

    private void purge() {
        var selected = selected();
        Object[] options = { "Delete now", "Cancel" };
        if (JOptionPane.showOptionDialog(this, "<html><b>Delete " + PhotoActions.photos(selected.size())
                + " for good?</b><br><br>" + (selected.size() == 1 ? "It" : "They")
                + " cannot be restored afterwards.</html>", "Delete now", JOptionPane.DEFAULT_OPTION,
                JOptionPane.WARNING_MESSAGE, null, options, options[1]) == 0)
            perform("delete", () -> actions.device.photos.purge(collection, selected));
    }

    private void perform(String name, Runnable action) {
        Background.run(() -> {
            action.run();
            return null;
        }, ignored -> refresh(), error -> actions.reportError("Could not " + name + " the photos", error));
    }
}
