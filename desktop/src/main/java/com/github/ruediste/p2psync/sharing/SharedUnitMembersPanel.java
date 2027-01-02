package com.github.ruediste.p2psync.sharing;

import java.awt.Component;
import java.awt.Dimension;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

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

import com.github.ruediste.p2psync.contact.PersonChoice;
import com.github.ruediste.p2psync.contact.PersonChoice.Person;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.profile.ProfileActions;
import com.github.ruediste.p2psync.ui.PersonList;
import com.github.ruediste.p2psync.ui.Theme;

/**
 * Shows the members of a shared folder with their devices. Managers can invite
 * contacts, change the roles and remove members. Not visible if no folder is
 * shown. Must be used on the EDT.
 */
public final class SharedUnitMembersPanel extends JPanel {
    private static final long serialVersionUID = 1L;

    /** What is shown, to find out whether something has changed. */
    private record Shown(ProfileId profile, String label, List<SharedUnitMember> members, boolean canManage,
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
    private final JPanel members = Theme.column();
    /** Not rebuilt with the members, to keep what the user has entered. */
    private final JPanel invitation = Theme.column();
    private final PersonList<Person> invitees;
    private final JComboBox<SharedUnitRole> inviteRole;
    private final JButton invite = Theme.primaryButton("Invite");
    /** {@code null} if none is shown. */
    private transient FullGuid folder;
    private transient Shown shown;

    /** Shows the members of folders. */
    public SharedUnitMembersPanel(ProfileActions actions) {
        this(actions, SharedUnitType.FOLDER, (profile, folder, member, name, remove) -> confirmRemoval(actions, name,
                remove), actions::addContact);
    }

    /**
     * @param type       of what is shared
     * @param addContact opens the form for adding a contact
     */
    public SharedUnitMembersPanel(ProfileActions actions, SharedUnitType type,
            RemovalConfirmation removalConfirmation, Runnable addContact) {
        this.actions = actions;
        this.type = type;
        this.removalConfirmation = removalConfirmation;
        service = actions.device.sharedUnits(type);
        setOpaque(false);
        setLayout(new BoxLayout(this, BoxLayout.Y_AXIS));
        setName("folderMembers");
        setVisible(false);
        inviteRole = roles(SharedUnitRole.EDITOR);
        invitees = new PersonList<>("invitees", Person::profileId, Person::name,
                "To invite somebody, add their contact code to your contacts first.", addContact);
        add(left(members));
        buildInvitation();
        add(left(invitation));
    }

    /** Shows the members of a folder or album, or hides them if they are shown already. */
    public void show(FullGuid folder) {
        this.folder = folder.equals(this.folder) ? null : folder;
        shown = null;
        invitees.reset();
        inviteRole.setSelectedItem(SharedUnitRole.EDITOR);
    }

    /** @param folders those of the profile */
    public void refresh(ProfileId profile, List<SharedUnitInfo> folders) {
        var info = folders.stream().filter(existing -> existing.id().equals(folder)
                && existing.state() == SharedUnitInfo.State.AVAILABLE).findFirst();
        setVisible(info.isPresent());
        if (info.isEmpty()) {
            folder = null;
            shown = null;
            return;
        }
        var current = new Shown(profile, info.get().label(), service.members(profile, folder),
                service.canManage(profile, folder), names(profile));
        invitation.setVisible(current.canManage);
        if (current.canManage) {
            var excluded = current.members.stream().map(SharedUnitMember::profile).collect(Collectors.toSet());
            invitees.setPeople(actions.device
                    .read(() -> PersonChoice.invitees(actions.device.profileSyncUnit(profile), excluded)));
            invitationChanged();
        }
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
        members.removeAll();
        members.add(Box.createVerticalStrut(20));
        members.add(left(plain(Theme.subheading(""), "Members of " + shown.label)));
        for (int i = 0; i < shown.members.size(); i++) {
            members.add(Box.createVerticalStrut(10));
            addMember(i, shown.members.get(i));
        }
        revalidate();
        repaint();
    }

    private void addMember(int index, SharedUnitMember member) {
        var name = plain(Theme.subheading(""), name(member.profile()));
        name.setName("member-" + index);
        boolean self = member.profile().equals(shown.profile);
        if (shown.canManage && !self) {
            var role = roles(member.role());
            role.setName("memberRole-" + index);
            role.addActionListener(event -> {
                if (role.getSelectedItem() != member.role())
                    run("Could not change the role", () -> service.setRole(shown.profile, folder,
                            member.profile(), (SharedUnitRole) role.getSelectedItem()));
            });
            JButton remove = Theme.dangerButton("Remove\u2026");
            remove.setName("removeMember-" + index);
            remove.addActionListener(event -> remove(member));
            members.add(left(ProfileActions.row(name, role, remove)));
        } else {
            var role = Theme.muted(member.role().label(type));
            role.setName("memberRole-" + index);
            members.add(left(ProfileActions.row(name, role)));
        }
        var devices = plain(Theme.muted(""), member.devices().isEmpty() ? "Has not accepted the invitation yet"
                : "Devices: " + String.join(", ", member.devices()));
        devices.setName("memberDevices-" + index);
        members.add(left(devices));
    }

    private JComboBox<SharedUnitRole> roles(SharedUnitRole selected) {
        var result = new JComboBox<>(SharedUnitRole.values());
        result.setRenderer(new DefaultListCellRenderer() {
            private static final long serialVersionUID = 1L;

            @Override
            public Component getListCellRendererComponent(JList<?> list, Object value, int index, boolean isSelected,
                    boolean focused) {
                return super.getListCellRendererComponent(list, ((SharedUnitRole) value).label(type), index, isSelected,
                        focused);
            }
        });
        result.setSelectedItem(selected);
        result.setMaximumSize(result.getPreferredSize());
        return result;
    }

    private void buildInvitation() {
        invitees.selectFirstFound();
        invitees.onSelected(person -> invitationChanged());
        invitees.setPreferredSize(new Dimension(420, 200));
        invitees.setMaximumSize(invitees.getPreferredSize());
        inviteRole.setName("inviteRole");
        invite.setName("inviteMember");
        invite.addActionListener(event -> invite());
        invitation.add(Box.createVerticalStrut(16));
        invitation.add(left(Theme.muted("Invite a contact")));
        invitation.add(Box.createVerticalStrut(4));
        invitation.add(left(invitees));
        invitation.add(Box.createVerticalStrut(8));
        invitation.add(left(ProfileActions.row(inviteRole, invite)));
    }

    private void invitationChanged() {
        invite.setEnabled(invitees.selected() != null);
    }

    private void invite() {
        Person person = invitees.selected();
        if (person == null)
            return;
        String label = shown.label;
        if (run("Could not invite " + person.name(), () -> service.invite(shown.profile, folder,
                person.profileId(), (SharedUnitRole) inviteRole.getSelectedItem(),
                "I would like to share the " + noun() + " \"" + label + "\" with you."))) {
            invitees.reset();
            invitationChanged();
            actions.status("Invited " + person.name() + " to the " + noun() + " \"" + label + "\"");
        }
    }

    private void remove(SharedUnitMember member) {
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
        if (actions.device.haltedBy() == null)
            refresh(profile, service.list(profile));
        actions.changed();
        return successful;
    }
}
