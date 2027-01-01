package com.github.ruediste.p2psync.contact;

import java.awt.Dimension;
import java.util.List;

import javax.swing.Box;
import javax.swing.ButtonGroup;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JRadioButton;
import javax.swing.JScrollPane;
import javax.swing.border.EmptyBorder;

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
        Boolean informSender = choose(name, "<html><b>Block " + Theme.escape(name) + "?</b><br><br>"
                + "Messages and invitations this person sends from now on do not arrive, on all your devices.<br>"
                + "They are lost, also if you unblock the person later. Existing messages, shared folders and albums remain."
                + "</html>", "Block", false);
        if (informSender == null)
            return;
        try {
            actions.device.modify(
                    () -> actions.device.profileSyncUnit(profile).blocked.block(person, name, informSender));
            actions.status("Blocked " + name);
        } catch (RuntimeException error) {
            actions.reportError("Could not block " + name, error);
        }
    }

    /** Lets the user change whether a blocked person is told. */
    public void change(ProfileId profile, ProfileId person, String name) {
        try {
            var blocked = actions.device.read(() -> actions.device.profileSyncUnit(profile).blocked.get(person));
            if (blocked == null)
                return;
            Boolean informSender = choose(name, "<html><b>" + Theme.escape(name) + " is blocked</b><br><br>"
                    + "The choice applies to the messages sent from now on.</html>", "Change", blocked.informSender());
            if (informSender != null)
                actions.device.modify(
                        () -> actions.device.profileSyncUnit(profile).blocked.setInformSender(person, informSender));
        } catch (RuntimeException error) {
            actions.reportError("Could not change the choice for " + name, error);
        }
    }

    /** Asks whether to inform the person, {@code null} if the user cancels. */
    private Boolean choose(String name, String text, String title, boolean informSender) {
        String plain = Theme.escape(name);
        var silent = option("blockSilently", "<html>Do not inform " + plain + "</html>", !informSender);
        var inform = option("blockAndInform", "<html>Inform " + plain + " when they send a message</html>",
                informSender);
        var group = new ButtonGroup();
        group.add(silent);
        group.add(inform);
        JPanel panel = Theme.column();
        panel.add(leftAligned(new JLabel(text)));
        panel.add(Box.createVerticalStrut(10));
        panel.add(leftAligned(silent));
        panel.add(leftAligned(explanation("Messages look delivered to them.")));
        panel.add(Box.createVerticalStrut(6));
        panel.add(leftAligned(inform));
        panel.add(leftAligned(explanation("They see that the message was not delivered, as you have blocked them.")));
        int answer = JOptionPane.showConfirmDialog(actions.frame(), panel, title, JOptionPane.OK_CANCEL_OPTION,
                JOptionPane.WARNING_MESSAGE);
        return answer == JOptionPane.OK_OPTION ? inform.isSelected() : null;
    }

    private static JRadioButton option(String name, String text, boolean selected) {
        var button = new JRadioButton(text, selected);
        button.setName(name);
        button.setFont(Theme.BODY);
        button.setOpaque(false);
        return button;
    }

    private static JLabel explanation(String text) {
        JLabel label = Theme.muted(text);
        label.setBorder(new EmptyBorder(0, 24, 0, 0));
        return label;
    }

    /** What happens with the messages of a blocked person. */
    public static String describe(boolean informSender) {
        return informSender ? "Is informed when sending a message" : "Is not informed";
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
            JButton change = Theme.ghostButton("Change\u2026");
            change.setName("changeListed");
            change.addActionListener(event -> {
                change(profile, entry.person(), entry.name());
                fill(people, profile);
            });
            JLabel choice = Theme.muted(describe(entry.informSender()));
            choice.setName("blockedChoice");
            people.add(leftAligned(ProfileActions.row(unblock, name)));
            people.add(leftAligned(ProfileActions.row(choice, change)));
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
