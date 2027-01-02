package com.github.ruediste.p2psync.photo;

import java.awt.BorderLayout;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.util.function.Consumer;

import javax.swing.JButton;
import javax.swing.JDialog;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;
import javax.swing.border.EmptyBorder;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.profile.ProfileActions;
import com.github.ruediste.p2psync.sharing.SharedUnitMembersPanel;
import com.github.ruediste.p2psync.sharing.SharedUnitType;
import com.github.ruediste.p2psync.ui.Theme;

/** Shows and changes the members of an album. */
final class AlbumMembersDialog extends JDialog {
    private static final long serialVersionUID = 1L;

    private final transient ProfileActions actions;
    private final transient ProfileId profile;
    private final SharedUnitMembersPanel members;
    private final transient Consumer<Device> changedListener = ignored -> SwingUtilities.invokeLater(this::refresh);

    AlbumMembersDialog(ProfileActions actions, AlbumActions albumActions, ProfileId profile, FullGuid album) {
        super(actions.frame(), "Members", true);
        this.actions = actions;
        this.profile = profile;
        setName("albumMembersDialog");
        setDefaultCloseOperation(DISPOSE_ON_CLOSE);
        members = new SharedUnitMembersPanel(actions, SharedUnitType.ALBUM, albumActions::removeMember, () -> {
            dispose();
            actions.addContact();
        });
        members.show(album);
        JButton close = Theme.secondaryButton("Close");
        close.setName("closeAlbumMembers");
        close.addActionListener(event -> dispose());
        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.RIGHT, 0, 0));
        buttons.setOpaque(false);
        buttons.add(close);
        JPanel aligned = new JPanel(new BorderLayout());
        aligned.setOpaque(false);
        aligned.add(members, BorderLayout.NORTH);
        JPanel panel = new JPanel(new BorderLayout(0, 12));
        panel.setBackground(Theme.PAPER);
        panel.setBorder(new EmptyBorder(16, 16, 16, 16));
        panel.add(Theme.scroll(aligned), BorderLayout.CENTER);
        panel.add(PhotoActions.plain("Members see the photos of this album, but not your other photos. What they have "
                + "saved cannot be taken back."), BorderLayout.NORTH);
        panel.add(buttons, BorderLayout.SOUTH);
        setContentPane(panel);
        refresh();
        pack();
        setSize(new Dimension(Math.max(680, getWidth()), Math.max(420, Math.min(700, getHeight()))));
        setLocationRelativeTo(actions.frame());
        actions.device.changed.addListener(changedListener);
    }

    @Override
    public void dispose() {
        actions.device.changed.removeListener(changedListener);
        super.dispose();
    }

    private void refresh() {
        if (actions.device.haltedBy() != null || actions.device.isClosed())
            return;
        members.refresh(profile, actions.device.albums.list(profile));
        if (!members.isVisible())
            dispose(); // the album is not available anymore
    }
}
