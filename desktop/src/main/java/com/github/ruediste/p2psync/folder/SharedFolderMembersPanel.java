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
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.profile.ProfileActions;
import com.github.ruediste.p2psync.ui.Theme;

/**
 * Shows the members of a shared folder with their devices. Managers can invite
 * contacts, change the roles and remove members. Not visible if no folder is
 * shown. Must be used on the EDT.
 */
public final class SharedFolderMembersPanel extends JPanel {
    private static final long serialVersionUID = 1L;

    /** A contact which can be invited. */
    private record Invitee(ProfileId profile, String name) {
        @Override
        public String toString() {
            return name;
        }
    }

    /** What is shown, to find out whether something has changed. */
    private record Shown(ProfileId profile, String label, List<SharedFolderMember> members, boolean canManage,
            Map<ProfileId, String> names) {
    }

    /** Asks the user before removing a member. */
    public interface RemovalConfirmation {
        /**
         * @param name   of the member
         * @param remove removes the member, has to be called on the EDT
         */
        void ask(ProfileId profile, FullGuid unit, ProfileId member, String name, Runnable remove);
    }

    private final transient ProfileActions actions;
    private final SharedUnitType type;
    private final transient RemovalConfirmation removalConfirmation;
    private final transient SharedUnitService<?> service;
    /** {@code null} if none is shown. */
    private transient FullGuid folder;
    private transient Shown shown;

    /** Shows the members of folders. */
    public SharedFolderMembersPanel(ProfileActions actions) {
        this(actions, SharedUnitType.FOLDER, (profile, folder, member, name, remove) -> confirmRemoval(actions, name,
                remove));
    }

    /** @param type of what is shared */
    public SharedFolderMembersPanel(ProfileActions actions, SharedUnitType type,
            RemovalConfirmation removalConfirmation) {
        this.actions = actions;
        this.type = type;
        this.removalConfirmation = removalConfirmation;
        service = actions.device.sharedUnits(type);
        setOpaque(false);
        setLayout(new BoxLayout(this, BoxLayout.Y_AXIS));
        setName("folderMembers");
        setVisible(false);
    }

    /** Shows the members of a folder or album, or hides them if they are shown already. */
    public void show(FullGuid folder) {
        this.folder = folder.equals(this.folder) ? null : folder;
        shown = null;
    }

    /** @param folders those of the profile */
    public void refresh(ProfileId profile, List<SharedFolderInfo> folders) {
        var info = folders.stream().filter(existing -> existing.id().equals(folder)
                && existing.state() == SharedFolderInfo.State.AVAILABLE).findFirst();
        setVisible(info.isPresent());
        if (info.isEmpty()) {
            folder = null;
            shown = null;
            return;
        }
        var current = new Shown(profile, info.get().label(), service.members(profile, folder),
                service.canManage(profile, folder), names(profile));
        // keep the components while the user might be using them
        if (current.equals(shown))
            return;
        shown = current;
        rebuild();
    }

    /** The names of the profiles known to the current one. */
    private Map<ProfileId, String> names(ProfileId profile) {
        var result = new LinkedHashMap<ProfileId, String>();
        actions.device.read(() -> actions.device.profileSyncUnit(profile).contacts.list()).forEach(contact -> {
            if (contact.profileId() != null)
                result.putIfAbsent(contact.profileId(), contact.displayName());
        });
        result.put(profile, "You");
        return result;
    }

    private String name(ProfileId profile) {
        return shown.names.getOrDefault(profile, "Profile " + profile.hex().substring(0, 8));
    }

    private static <T extends JComponent> T left(T component) {
        component.setAlignmentX(Component.LEFT_ALIGNMENT);
        return component;
    }

    private static JLabel plain(JLabel label, String text) {
        // names can come from other profiles
        label.putClientProperty("html.disable", true);
        label.setText(text);
        return label;
    }

    private String noun() {
        return type == SharedUnitType.ALBUM ? "album" : "folder";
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

    private void addMember(int index, SharedFolderMember member) {
        var name = plain(Theme.subheading(""), name(member.profile()));
        name.setName("member-" + index);
        boolean self = member.profile().equals(shown.profile);
        if (shown.canManage && !self) {
            var role = roles(member.role());
            role.setName("memberRole-" + index);
            role.addActionListener(event -> {
                if (role.getSelectedItem() != member.role())
                    run("Could not change the role", () -> service.setRole(shown.profile, folder,
                            member.profile(), (SharedFolderRole) role.getSelectedItem()));
            });
            JButton remove = Theme.dangerButton("Remove\u2026");
            remove.setName("removeMember-" + index);
            remove.addActionListener(event -> remove(member));
            add(left(ProfileActions.row(name, role, remove)));
        } else {
            var role = Theme.muted(member.role().label(type));
            role.setName("memberRole-" + index);
            add(left(ProfileActions.row(name, role)));
        }
        var devices = plain(Theme.muted(""), member.devices().isEmpty() ? "Has not accepted the invitation yet"
                : "Devices: " + String.join(", ", member.devices()));
        devices.setName("memberDevices-" + index);
        add(left(devices));
    }

    private JComboBox<SharedFolderRole> roles(SharedFolderRole selected) {
        var result = new JComboBox<>(SharedFolderRole.values());
        result.setRenderer(new DefaultListCellRenderer() {
            private static final long serialVersionUID = 1L;

            @Override
            public Component getListCellRendererComponent(JList<?> list, Object value, int index, boolean isSelected,
                    boolean focused) {
                return super.getListCellRendererComponent(list, ((SharedFolderRole) value).label(type), index, isSelected,
                        focused);
            }
        });
        result.setSelectedItem(selected);
        result.setMaximumSize(result.getPreferredSize());
        return result;
    }

    private void addInvite() {
        var invitees = shown.names.entrySet().stream()
                .filter(entry -> shown.members.stream().noneMatch(member -> member.profile().equals(entry.getKey())))
                .map(entry -> new Invitee(entry.getKey(), entry.getValue())).toArray(Invitee[]::new);
        if (invitees.length == 0) {
            add(left(Theme.muted("To invite somebody, add their contact code to your contacts first.")));
            return;
        }
        var contact = new JComboBox<>(invitees);
        contact.setName("inviteContact");
        contact.setMaximumSize(contact.getPreferredSize());
        var role = roles(SharedFolderRole.EDITOR);
        role.setName("inviteRole");
        JButton invite = Theme.primaryButton("Invite");
        invite.setName("inviteMember");
        invite.addActionListener(event -> {
            var invitee = (Invitee) contact.getSelectedItem();
            String label = shown.label;
            if (run("Could not invite " + invitee.name, () -> service.invite(shown.profile, folder,
                    invitee.profile, (SharedFolderRole) role.getSelectedItem(),
                    "I would like to share the " + noun() + " \"" + label + "\" with you.")))
                actions.status("Invited " + invitee.name + " to the " + noun() + " \"" + label + "\"");
        });
        add(left(Theme.formField("Invite a contact", ProfileActions.row(contact, role, invite))));
    }

    private void remove(SharedFolderMember member) {
        var profile = shown.profile;
        var unit = folder;
        removalConfirmation.ask(profile, unit, member.profile(), name(member.profile()), () -> {
            // can have become unavailable in the meantime
            if (shown != null)
                run("Could not remove the member", () -> service.removeMember(profile, unit, member.profile()));
        });
    }

    private static void confirmRemoval(ProfileActions actions, String name, Runnable remove) {
        if (JOptionPane.showConfirmDialog(actions.frame(),
                "<html><b>Remove " + Theme.escape(name) + " from the folder?</b><br><br>"
                        + "The files already on the devices of this member remain there, but further changes<br>"
                        + "are not exchanged anymore.</html>",
                "Remove member", JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE) == JOptionPane.OK_OPTION)
            remove.run();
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
        var profile = shown.profile;
        shown = null;
        if (actions.device.blockedBy() == null)
            refresh(profile, service.list(profile));
        actions.changed();
        return successful;
    }
}
