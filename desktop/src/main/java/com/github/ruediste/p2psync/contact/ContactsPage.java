package com.github.ruediste.p2psync.contact;

import java.awt.BorderLayout;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Function;

import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.DefaultListCellRenderer;
import javax.swing.DefaultListModel;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.ListSelectionModel;
import javax.swing.SwingUtilities;
import javax.swing.border.EmptyBorder;
import javax.swing.text.JTextComponent;

import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.profile.ProfileActions;
import com.github.ruediste.p2psync.profile.ProfileSyncUnit;
import com.github.ruediste.p2psync.proto.Contact.ContactProto;
import com.github.ruediste.p2psync.ui.Page;
import com.github.ruediste.p2psync.ui.Theme;

/**
 * The contact list of the current profile as a master-detail view: the contacts
 * are listed on the left, the selected contact is edited on the right. "New
 * contact" switches the detail to an empty form for adding a contact. Each
 * change is recorded as an operation signed by the current profile. Changes of
 * other devices are shown immediately, but do not replace what has been entered
 * and not saved yet.
 */
public final class ContactsPage extends Page {
    public static final String NAME = "contacts";
    private static final String NEW_HEADING = "New contact";

    private final ProfileActions actions;
    private final JLabel owner = Theme.subheading("");

    private final DefaultListModel<Contact> listModel = new DefaultListModel<>();
    private final JList<Contact> list = new JList<>(listModel);
    private final JLabel emptyList = Theme.muted("No contacts yet.");
    private final JButton newContact = Theme.secondaryButton("New contact");
    private final JPanel masterDetail = new JPanel(new BorderLayout(16, 0));
    private final JLabel unavailable = Theme.muted("<html><div>The contacts of this profile are not available on "
            + "this device yet. They are downloaded once another device hosting the profile is running and can be "
            + "reached, and appear when this has been completed.</div></html>");

    private final JLabel detailHeading = Theme.subheading("");
    private final JLabel detailId = Theme.mono("");
    /** Tells that the contact was deleted while it was edited. */
    private final JLabel deletedNotice = Theme.muted("<html><div>This contact was deleted, probably on another "
            + "device. Add it again to keep what you have entered.</div></html>");
    private final ContactForm form = new ContactForm("contact");
    private final JButton save = Theme.primaryButton("Save");
    private final JButton sendMessage = Theme.secondaryButton("Send message");
    private final JButton delete = Theme.dangerButton("Delete\u2026");

    /** The contact shown in the detail; {@code null} while adding a new contact. */
    private Contact selected;
    /** The profile whose contacts are shown. */
    private ProfileId shownProfile;
    /** Set while the list is rebuilt, to ignore the resulting selection events. */
    private boolean refreshing;

    /** @param composeMessage opens the form for writing a message to a profile */
    public ContactsPage(ProfileActions actions, Consumer<ProfileId> composeMessage) {
        super(NAME, "Contacts", "The contact list of the current profile. Contacts are replicated with the profile, "
                + "not with the device. Link a contact to a profile by entering its profile ID.");
        this.actions = actions;
        sendMessage.setName("sendMessageToContact");
        sendMessage.addActionListener(event -> {
            if (selected != null && selected.profileId() != null)
                composeMessage.accept(selected.profileId());
        });

        owner.setName("contacts-owner");
        newContact.setName("newContact");
        newContact.addActionListener(event -> showNewContact());
        JPanel header = new JPanel(new BorderLayout());
        header.setOpaque(false);
        header.add(owner, BorderLayout.WEST);
        header.add(newContact, BorderLayout.EAST);
        header.setMaximumSize(new Dimension(Integer.MAX_VALUE, header.getPreferredSize().height));
        content.add(left(header));
        content.add(Box.createVerticalStrut(14));

        unavailable.setName("contacts-unavailable");
        content.add(left(unavailable));

        masterDetail.setName("contacts-masterDetail");
        masterDetail.setOpaque(false);
        masterDetail.add(buildMaster(), BorderLayout.WEST);
        masterDetail.add(buildDetail(), BorderLayout.CENTER);
        content.add(left(masterDetail));
    }

    private JPanel buildMaster() {
        list.setName("contactList");
        list.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        list.setFont(Theme.BODY);
        list.setForeground(Theme.INK);
        list.setSelectionBackground(Theme.GREEN_SOFT);
        list.setSelectionForeground(Theme.INK);
        list.setCellRenderer(new DefaultListCellRenderer() {
            @Override
            public Component getListCellRendererComponent(JList<?> list, Object value, int index,
                    boolean isSelected, boolean cellHasFocus) {
                Contact contact = (Contact) value;
                String secondary = contact.data().getEmail().isEmpty() ? contact.data().getPhone()
                        : contact.data().getEmail();
                String text = "<html><b>" + Theme.escape(contact.displayName()) + "</b>"
                        + (secondary.isEmpty() || secondary.equals(contact.displayName()) ? ""
                                : "<br><span style='color:#667577'>" + Theme.escape(secondary) + "</span>")
                        + "</html>";
                super.getListCellRendererComponent(list, text, index, isSelected, false);
                setBorder(BorderFactory.createCompoundBorder(
                        BorderFactory.createMatteBorder(0, 0, 1, 0, Theme.LINE), new EmptyBorder(8, 12, 8, 12)));
                return this;
            }
        });
        list.addListSelectionListener(event -> {
            if (!event.getValueIsAdjusting() && !refreshing && list.getSelectedValue() != null)
                showContact(list.getSelectedValue());
        });

        JScrollPane scroll = Theme.scroll(list);
        scroll.getViewport().setBackground(Theme.CARD);
        scroll.setPreferredSize(new Dimension(230, 0));

        emptyList.setName("contacts-empty");
        emptyList.setBorder(new EmptyBorder(12, 12, 12, 12));

        JPanel master = new JPanel(new BorderLayout());
        master.setOpaque(false);
        master.add(scroll, BorderLayout.CENTER);
        master.add(emptyList, BorderLayout.NORTH);
        return master;
    }

    private JPanel buildDetail() {
        Theme.RoundedPanel card = Theme.card();
        card.setName("contactDetail");
        detailHeading.setName("contactHeading");
        card.add(detailHeading);
        card.add(Box.createVerticalStrut(4));
        detailId.setName("contactId");
        card.add(detailId);
        card.add(Box.createVerticalStrut(12));
        deletedNotice.setName("contactDeletedNotice");
        deletedNotice.setForeground(Theme.DANGER);
        deletedNotice.setVisible(false);
        card.add(deletedNotice);
        card.add(form.panel);
        card.add(Box.createVerticalStrut(12));

        save.setName("saveContact");
        save.addActionListener(event -> save());
        delete.setName("deleteContact");
        delete.addActionListener(event -> deleteSelected());
        card.add(ProfileActions.row(save, sendMessage, delete));
        return card;
    }

    @Override
    public void refresh() {
        if (actions.device.blockedBy() != null)
            return; // keep the content of the form visible
        var config = actions.currentProfileConfiguration();
        owner.setText(config == null ? "No current profile"
                : "<html>Contacts of " + Theme.escape(ProfileActions.displayName(config)) + "</html>");
        boolean available = config != null && actions.device.hasProfileSyncUnit(actions.currentProfile());
        unavailable.setVisible(config != null && !available);
        masterDetail.setVisible(available);
        newContact.setVisible(available);
        if (!available) {
            listModel.clear();
            selected = null;
            shownProfile = null;
            return;
        }
        List<Contact> contacts = read(unit -> unit.contacts.list());

        if (!contacts.equals(Collections.list(listModel.elements()))) {
            refreshing = true;
            try {
                listModel.clear();
                listModel.addAll(contacts);
            } finally {
                refreshing = false;
            }
        }
        emptyList.setVisible(contacts.isEmpty());

        ProfileId profile = actions.currentProfile();
        boolean profileChanged = !Objects.equals(profile, shownProfile);
        shownProfile = profile;
        if (!profileChanged && selected == null && detailHeading.getText().equals(NEW_HEADING)) {
            // adding a new contact: keep the entered values
            return;
        }
        if (!profileChanged && selected != null) {
            Contact current = contacts.stream().filter(c -> c.id().equals(selected.id())).findFirst().orElse(null);
            if (current != null) {
                form.merge(current.data());
                showHeader(current);
                return;
            }
            if (form.isChanged()) {
                showDeleted();
                return;
            }
        }
        if (contacts.isEmpty())
            showNewContact();
        else
            showContact(contacts.get(0));
    }

    /**
     * Offers to add the contact in the form again, after it was deleted by another
     * device.
     */
    private void showDeleted() {
        selected = null;
        showNewHeader();
        deletedNotice.setVisible(true);
    }

    /** Shows the given contact in the detail and selects it in the list. */
    private void showContact(Contact contact) {
        form.fill(contact.data());
        showHeader(contact);
        list.ensureIndexIsVisible(list.getSelectedIndex());
    }

    /** Shows everything but the values in the form. */
    private void showHeader(Contact contact) {
        selected = contact;
        refreshing = true;
        try {
            // a refresh must not scroll
            list.setSelectedValue(contact, false);
        } finally {
            refreshing = false;
        }
        deletedNotice.setVisible(false);
        detailHeading.setText(contact.displayName());
        detailId.setText("Contact ID " + contact.id().hex());
        detailId.setToolTipText(contact.id().hex());
        detailId.setVisible(true);
        save.setText("Save");
        sendMessage.setVisible(contact.profileId() != null);
        delete.setVisible(true);
        revalidate();
        repaint();
    }

    /** Clears the detail for entering a new contact. */
    private void showNewContact() {
        selected = null;
        form.fill(ContactProto.getDefaultInstance());
        deletedNotice.setVisible(false);
        showNewHeader();
        SwingUtilities.invokeLater(form.firstName::requestFocusInWindow);
    }

    private void showNewHeader() {
        list.clearSelection();
        detailHeading.setText(NEW_HEADING);
        detailId.setVisible(false);
        save.setText("Add contact");
        save.setEnabled(actions.currentProfile() != null);
        sendMessage.setVisible(false);
        delete.setVisible(false);
        revalidate();
        repaint();
    }

    private void save() {
        if (selected == null)
            createContact();
        else
            updateContact(selected);
    }

    private void createContact() {
        ProfileId profile = actions.currentProfile();
        if (profile == null)
            return;
        try {
            ContactProto values = form.read();
            Contact created = modify(unit -> unit.contacts.get(unit.contacts.create(values)));
            saved(created);
            actions.status("Added contact " + created.displayName());
        } catch (RuntimeException error) {
            actions.reportError("Could not add the contact", error);
        }
    }

    private void updateContact(Contact contact) {
        try {
            ContactProto values = form.read();
            Contact updated = modify(unit -> {
                unit.contacts.update(contact.id(), form.shown(), values);
                return unit.contacts.get(contact.id());
            });
            saved(updated);
            actions.status("Saved contact " + updated.displayName());
        } catch (RuntimeException error) {
            actions.reportError("Could not save the contact", error);
        }
    }

    /** Shows the values as they have been stored. */
    private void saved(Contact contact) {
        form.fill(contact.data());
        selected = contact;
        actions.changed();
        list.ensureIndexIsVisible(list.getSelectedIndex());
    }

    private void deleteSelected() {
        Contact contact = selected;
        if (contact == null)
            return;
        int answer = JOptionPane.showConfirmDialog(actions.frame(),
                "Delete contact \"" + contact.displayName() + "\"?", "Delete contact",
                JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE);
        if (answer != JOptionPane.OK_OPTION)
            return;
        try {
            modify(unit -> {
                // it could have been deleted by another device while the question was shown
                if (unit.contacts.get(contact.id()) != null)
                    unit.contacts.delete(contact.id());
                return null;
            });
            // the user does not want to keep unsaved changes either
            if (selected != null && selected.id().equals(contact.id()))
                form.fill(contact.data());
            actions.changed();
            actions.status("Deleted contact " + contact.displayName());
        } catch (RuntimeException error) {
            actions.reportError("Could not delete the contact", error);
        }
    }

    /**
     * Reads from the PROFILE sync unit of the current profile while holding the device
     * lock.
     */
    private <T> T read(Function<ProfileSyncUnit, T> reader) {
        ProfileId profile = actions.currentProfile();
        return actions.device.read(() -> reader.apply(actions.device.profileSyncUnit(profile)));
    }

    /**
     * Modifies the PROFILE sync unit of the current profile while holding the device lock,
     * then saves the device.
     */
    private <T> T modify(Function<ProfileSyncUnit, T> modification) {
        ProfileId profile = actions.currentProfile();
        return actions.device.modify(() -> modification.apply(actions.device.profileSyncUnit(profile)));
    }

    /**
     * The input fields of a contact, laid out in a panel whose fields stretch to
     * the available width. Component names are {@code <prefix><Field>}.
     */
    private static final class ContactForm {
        final JTextField firstName = Theme.textField(10);
        final JTextField lastName = Theme.textField(10);
        final JTextField email = Theme.textField(10);
        final JTextField phone = Theme.textField(10);
        final JTextField profileId = Theme.textField(10);
        final JTextArea notes = Theme.textArea(4, 10);
        final JPanel panel = new JPanel(new GridBagLayout());
        private final List<JTextComponent> fields = List.of(firstName, lastName, email, phone, profileId, notes);
        /**
         * The stored values the user has seen, to find out what has been entered since.
         */
        private ContactProto shown = ContactProto.getDefaultInstance();
        /** The text of each field for {@link #shown}. */
        private List<String> shownTexts = texts(shown);

        ContactForm(String prefix) {
            firstName.setName(prefix + "FirstName");
            lastName.setName(prefix + "LastName");
            email.setName(prefix + "Email");
            phone.setName(prefix + "Phone");
            profileId.setName(prefix + "ProfileId");
            profileId.setFont(Theme.MONO);
            notes.setName(prefix + "Notes");

            panel.setOpaque(false);
            add(0, 0, 1, field("First name", firstName));
            add(1, 0, 1, field("Last name", lastName));
            add(0, 1, 1, field("Email", email));
            add(1, 1, 1, field("Phone number", phone));
            add(0, 2, 2, field("Profile ID (64 hex digits, optional)", profileId));
            add(0, 3, 2, field("Notes", Theme.scroll(notes)));
        }

        private void add(int x, int y, int width, JComponent component) {
            var constraints = new GridBagConstraints();
            constraints.gridx = x;
            constraints.gridy = y;
            constraints.gridwidth = width;
            constraints.weightx = 1;
            constraints.fill = GridBagConstraints.HORIZONTAL;
            constraints.insets = new Insets(y == 0 ? 0 : 8, x == 0 ? 0 : 8, 0, 0);
            panel.add(component, constraints);
        }

        private static JPanel field(String label, JComponent component) {
            return Theme.formField(label, component);
        }

        /** The texts of the {@link #fields} for the given values. */
        private static List<String> texts(ContactProto contact) {
            return List.of(contact.getFirstName(), contact.getLastName(), contact.getEmail(), contact.getPhone(),
                    contact.hasProfileId() ? HexFormat.of().formatHex(contact.getProfileId().getData().toByteArray())
                    : "", contact.getNotes());
        }

        private List<String> entered() {
            var result = new ArrayList<String>();
            for (var field : fields)
                result.add(field.getText());
            return result;
        }

        void fill(ContactProto contact) {
            shown = contact;
            shownTexts = texts(contact);
            for (int i = 0; i < fields.size(); i++)
                fields.get(i).setText(shownTexts.get(i));
            profileId.setCaretPosition(0);
        }

        /** Shows the new values, except for the fields changed by the user. */
        void merge(ContactProto contact) {
            List<String> texts = texts(contact);
            for (int i = 0; i < fields.size(); i++) {
                var field = fields.get(i);
                // setting the same text would move the cursor
                if (field.getText().equals(shownTexts.get(i)) && !field.getText().equals(texts.get(i)))
                    field.setText(texts.get(i));
            }
            shown = contact;
            shownTexts = texts;
        }

        ContactProto shown() {
            return shown;
        }

        /** Whether the user has entered something which is not saved yet. */
        boolean isChanged() {
            return !entered().equals(shownTexts);
        }

        /**
         * The entered values.
         *
         * @throws IllegalArgumentException if the profile id is not a valid hex
         *                                  encoded profile id
         */
        ContactProto read() {
            var builder = ContactProto.newBuilder()
                    .setFirstName(firstName.getText())
                    .setLastName(lastName.getText())
                    .setEmail(email.getText())
                    .setPhone(phone.getText())
                    .setNotes(notes.getText());
            String hex = profileId.getText().strip();
            if (!hex.isEmpty()) {
                byte[] bytes;
                try {
                    bytes = HexFormat.of().parseHex(hex);
                } catch (IllegalArgumentException e) {
                    throw new IllegalArgumentException("The profile ID must be hex encoded", e);
                }
                if (bytes.length != ProfileId.LENGTH)
                    throw new IllegalArgumentException(
                            "The profile ID must consist of " + 2 * ProfileId.LENGTH + " hex digits");
                builder.setProfileId(ProfileId.fromBytes(bytes).toProto());
            }
            return builder.build();
        }
    }
}
