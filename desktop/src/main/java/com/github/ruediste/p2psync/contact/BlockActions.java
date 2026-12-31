package com.github.ruediste.p2psync.contact;

import java.awt.Dimension;
import java.util.List;

import javax.swing.Box;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;

import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.profile.ProfileActions;
import com.github.ruediste.p2psync.ui.Theme;

/** Blocking people, and accepting their messages again. Must be used on the EDT. */
public final class BlockActions {
    private final ProfileActions actions;

    public BlockActions(ProfileActions actions) {
        this.actions = actions;
    }

    /** Asks first. The resulting change event refreshes the pages. */
    public void block(ProfileId profile, ProfileId person, String name) {
        int answer = JOptionPane.showConfirmDialog(actions.frame(),
                "<html><b>Block " + Theme.escape(name) + "?</b><br><br>"
                        + "New messages and invitations of this person do not arrive anymore, on all your devices.<br>"
                        + "The person is not told. Existing messages and shared folders remain.</html>",
                "Block", JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE);
        if (answer != JOptionPane.OK_OPTION)
            return;
        try {
            actions.device.modify(() -> actions.device.profileSyncUnit(profile).blocked.block(person, name));
            actions.status("Blocked " + name);
        } catch (RuntimeException error) {
            actions.reportError("Could not block " + name, error);
        }
    }

    public void unblock(ProfileId profile, ProfileId person, String name) {
        try {
            actions.device.modify(() -> actions.device.profileSyncUnit(profile).blocked.unblock(person));
            actions.status("Unblocked " + name + ". New messages arrive again.");
        } catch (RuntimeException error) {
            actions.reportError("Could not unblock " + name, error);
        }
    }

    /** Shows the blocked people, who do not have to be contacts. */
    public void showList(ProfileId profile) {
        JPanel people = Theme.column();
        people.setName("blockedPeople");
        fill(people, profile);
        JScrollPane scroll = Theme.scroll(people);
        scroll.setPreferredSize(new Dimension(420, 240));
        JOptionPane.showMessageDialog(actions.frame(), scroll, "Blocked people", JOptionPane.PLAIN_MESSAGE);
    }

    private void fill(JPanel people, ProfileId profile) {
        people.removeAll();
        List<BlockedStore.Blocked> blocked = actions.device
                .read(() -> actions.device.profileSyncUnit(profile).blocked.list());
        if (blocked.isEmpty())
            people.add(leftAligned(Theme.muted("You have not blocked anybody.")));
        for (var entry : blocked) {
            JLabel name = new JLabel();
            name.setName("blockedPerson");
            name.setFont(Theme.BODY);
            // the name can have been chosen by the person
            name.putClientProperty("html.disable", true);
            name.setText(entry.name());
            name.setToolTipText(entry.person().hex());
            JButton unblock = Theme.secondaryButton("Unblock");
            unblock.setName("unblockListed");
            unblock.addActionListener(event -> {
                unblock(profile, entry.person(), entry.name());
                fill(people, profile);
            });
            people.add(leftAligned(ProfileActions.row(unblock, name)));
            people.add(Box.createVerticalStrut(6));
        }
        people.revalidate();
        people.repaint();
    }

    private static JComponent leftAligned(JComponent component) {
        component.setAlignmentX(JComponent.LEFT_ALIGNMENT);
        return component;
    }
}
