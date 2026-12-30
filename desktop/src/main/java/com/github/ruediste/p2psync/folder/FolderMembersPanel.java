package com.github.ruediste.p2psync.folder;

import java.awt.Component;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.DefaultListCellRenderer;
import javax.swing.JButton;
import javax.swing.JComboBox;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JOptionPane;
import javax.swing.JPanel;

import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.ui.Theme;
import com.github.ruediste.p2psync.user.UserActions;

/**
 * Shows the members of a shared folder with their devices. Managers can invite
 * contacts, change the roles and remove members. Not visible if no folder is
 * shown. Must be used on the EDT.
 */
final class FolderMembersPanel extends JPanel {
    private static final long serialVersionUID = 1L;

    /** A contact which can be invited. */
    private record Invitee(UserId user, String name) {
        @Override
        public String toString() {
            return name;
        }
    }

    /** What is shown, to find out whether something has changed. */
    private record Shown(UserId user, String label, List<FolderMember> members, boolean canManage,
            Map<UserId, String> names) {
    }

    private final transient UserActions actions;
    /** {@code null} if none is shown. */
    private transient FullGuid folder;
    private transient Shown shown;

    FolderMembersPanel(UserActions actions) {
        this.actions = actions;
        setOpaque(false);
        setLayout(new BoxLayout(this, BoxLayout.Y_AXIS));
        setName("folderMembers");
        setVisible(false);
    }

    /** Shows the members of a folder, or hides them if they are shown already. */
    void show(FullGuid folder) {
        this.folder = folder.equals(this.folder) ? null : folder;
        shown = null;
    }

    /** @param folders those of the user */
    void refresh(UserId user, List<FolderInfo> folders) {
        var info = folders.stream().filter(existing -> existing.id().equals(folder)
                && existing.state() == FolderInfo.State.AVAILABLE).findFirst();
        setVisible(info.isPresent());
        if (info.isEmpty()) {
            folder = null;
            shown = null;
            return;
        }
        var current = new Shown(user, info.get().label(), actions.device.folders.members(user, folder),
                actions.device.folders.canManage(user, folder), names(user));
        // keep the components while the user might be using them
        if (current.equals(shown))
            return;
        shown = current;
        rebuild();
    }

    /** The names of the users known to the current one. */
    private Map<UserId, String> names(UserId user) {
        var result = new LinkedHashMap<UserId, String>();
        actions.device.read(() -> actions.device.userSyncUnit(user).contacts.list()).forEach(contact -> {
            if (contact.userId() != null)
                result.putIfAbsent(contact.userId(), contact.displayName());
        });
        result.put(user, "You");
        return result;
    }

    private String name(UserId user) {
        return shown.names.getOrDefault(user, "User " + user.hex().substring(0, 8));
    }

    private static <T extends JComponent> T left(T component) {
        component.setAlignmentX(Component.LEFT_ALIGNMENT);
        return component;
    }

    private static JLabel plain(JLabel label, String text) {
        // names can come from other users
        label.putClientProperty("html.disable", true);
        label.setText(text);
        return label;
    }

    private void rebuild() {
        removeAll();
        add(Box.createVerticalStrut(20));
        add(left(plain(Theme.subheading(""), "Members of " + shown.label)));
        for (int i = 0; i < shown.members.size(); i++) {
            add(Box.createVerticalStrut(10));
            addMember(i, shown.members.get(i));
        }
        if (shown.canManage) {
            add(Box.createVerticalStrut(16));
            addInvite();
        }
        revalidate();
        repaint();
    }

    private void addMember(int index, FolderMember member) {
        var name = plain(Theme.subheading(""), name(member.user()));
        name.setName("member-" + index);
        boolean self = member.user().equals(shown.user);
        if (shown.canManage && !self) {
            var role = roles(member.role());
            role.setName("memberRole-" + index);
            role.addActionListener(event -> {
                if (role.getSelectedItem() != member.role())
                    run("Could not change the role", () -> actions.device.folders.setRole(shown.user, folder,
                            member.user(), (FolderRole) role.getSelectedItem()));
            });
            JButton remove = Theme.dangerButton("Remove\u2026");
            remove.setName("removeMember-" + index);
            remove.addActionListener(event -> remove(member));
            add(left(UserActions.row(name, role, remove)));
        } else {
            var role = Theme.muted(member.role().label());
            role.setName("memberRole-" + index);
            add(left(UserActions.row(name, role)));
        }
        var devices = plain(Theme.muted(""), member.devices().isEmpty() ? "Has not accepted the invitation yet"
                : "Devices: " + String.join(", ", member.devices()));
        devices.setName("memberDevices-" + index);
        add(left(devices));
    }

    private static JComboBox<FolderRole> roles(FolderRole selected) {
        var result = new JComboBox<>(FolderRole.values());
        result.setRenderer(new DefaultListCellRenderer() {
            private static final long serialVersionUID = 1L;

            @Override
            public Component getListCellRendererComponent(JList<?> list, Object value, int index, boolean isSelected,
                    boolean focused) {
                return super.getListCellRendererComponent(list, ((FolderRole) value).label(), index, isSelected,
                        focused);
            }
        });
        result.setSelectedItem(selected);
        result.setMaximumSize(result.getPreferredSize());
        return result;
    }

    private void addInvite() {
        var invitees = shown.names.entrySet().stream()
                .filter(entry -> shown.members.stream().noneMatch(member -> member.user().equals(entry.getKey())))
                .map(entry -> new Invitee(entry.getKey(), entry.getValue())).toArray(Invitee[]::new);
        if (invitees.length == 0) {
            add(left(Theme.muted("To invite somebody, add the user to your contacts first.")));
            return;
        }
        var contact = new JComboBox<>(invitees);
        contact.setName("inviteContact");
        contact.setMaximumSize(contact.getPreferredSize());
        var role = roles(FolderRole.WRITER);
        role.setName("inviteRole");
        JButton invite = Theme.primaryButton("Invite");
        invite.setName("inviteMember");
        invite.addActionListener(event -> {
            var invitee = (Invitee) contact.getSelectedItem();
            if (run("Could not invite " + invitee.name, () -> actions.device.folders.invite(shown.user, folder,
                    invitee.user, (FolderRole) role.getSelectedItem(),
                    "I would like to share the folder \"" + shown.label + "\" with you.")))
                actions.status("Invited " + invitee.name + " to the folder \"" + shown.label + "\"");
        });
        add(left(Theme.formField("Invite a contact", UserActions.row(contact, role, invite))));
    }

    private void remove(FolderMember member) {
        String name = name(member.user());
        if (JOptionPane.showConfirmDialog(actions.frame(),
                "<html><b>Remove " + Theme.escape(name) + " from the folder?</b><br><br>"
                        + "The files already on the devices of this member remain there, but further changes<br>"
                        + "are not exchanged anymore.</html>",
                "Remove member", JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE) == JOptionPane.OK_OPTION)
            run("Could not remove the member",
                    () -> actions.device.folders.removeMember(shown.user, folder, member.user()));
    }

    private boolean run(String failure, Runnable action) {
        boolean successful = false;
        try {
            action.run();
            successful = true;
        } catch (IllegalArgumentException error) {
            actions.reportRejection(failure, error.getMessage());
        } catch (RuntimeException error) {
            actions.reportError(failure, error);
        }
        // restores the components if it failed
        shown = null;
        actions.changed();
        return successful;
    }
}
