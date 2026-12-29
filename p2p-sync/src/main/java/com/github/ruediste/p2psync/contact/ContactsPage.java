package com.github.ruediste.p2psync.contact;

import java.awt.BorderLayout;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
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

import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.proto.Sync.ContactProto;
import com.github.ruediste.p2psync.ui.Page;
import com.github.ruediste.p2psync.ui.Theme;
import com.github.ruediste.p2psync.user.UserActions;
import com.github.ruediste.p2psync.user.UserSyncUnit;

/**
 * The contact list of the current user as a master-detail view: the contacts
 * are listed on the left, the selected contact is edited on the right. "New
 * contact" switches the detail to an empty form for adding a contact. Each
 * change is recorded as an operation signed by the current user.
 */
public final class ContactsPage extends Page {
    public static final String NAME = "contacts";
    private static final String NEW_HEADING = "New contact";

    private final UserActions actions;
    private final JLabel owner = Theme.subheading("");

    private final DefaultListModel<Contact> listModel = new DefaultListModel<>();
    private final JList<Contact> list = new JList<>(listModel);
    private final JLabel emptyList = Theme.muted("No contacts yet.");
    private final JButton newContact = Theme.secondaryButton("New contact");
    private final JPanel masterDetail = new JPanel(new BorderLayout(16, 0));
    private final JLabel unavailable = Theme.muted("<html><div>The contacts of this user are not available on "
            + "this node yet. They are downloaded once another node hosting the user is running and can be "
            + "reached, and appear when this has been completed.</div></html>");

    private final JLabel detailHeading = Theme.subheading("");
    private final JLabel detailId = Theme.mono("");
    private final ContactForm form = new ContactForm("contact");
    private final JButton save = Theme.primaryButton("Save");
    private final JButton sendMessage = Theme.secondaryButton("Send message");
    private final JButton delete = Theme.dangerButton("Delete\u2026");

    /** The contact shown in the detail; {@code null} while adding a new contact. */
    private Contact selected;
    /** The user whose contacts are shown. */
    private UserId shownUser;
    /** Set while the list is rebuilt, to ignore the resulting selection events. */
    private boolean refreshing;

    /** @param composeMessage opens the form for writing a message to a user */
    public ContactsPage(UserActions actions, Consumer<UserId> composeMessage) {
        super(NAME, "Contacts", "The contact list of the current user. Contacts are replicated with the user, "
                + "not with the node. Link a contact to a user by entering its user ID.");
        this.actions = actions;
        sendMessage.setName("sendMessageToContact");
        sendMessage.addActionListener(event -> {
            if (selected != null && selected.userId() != null)
                composeMessage.accept(selected.userId());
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
        card.add(form.panel);
        card.add(Box.createVerticalStrut(12));

        save.setName("saveContact");
        save.addActionListener(event -> save());
        delete.setName("deleteContact");
        delete.addActionListener(event -> deleteSelected());
        card.add(UserActions.row(save, sendMessage, delete));
        return card;
    }

    /** Shows the contacts once they have been downloaded after importing the user. */
    public void refreshIfUnavailable() {
        if (unavailable.isVisible() && actions.node.blockedBy() == null)
            refresh();
    }

    @Override
    public void refresh() {
        var config = actions.currentUserConfiguration();
        owner.setText(config == null ? "No current user"
                : "<html>Contacts of " + Theme.escape(UserActions.displayName(config)) + "</html>");
        boolean available = config != null && actions.node.hasUserSyncUnit(actions.currentUser());
        unavailable.setVisible(config != null && !available);
        masterDetail.setVisible(available);
        newContact.setVisible(available);
        if (!available) {
            listModel.clear();
            selected = null;
            shownUser = null;
            return;
        }
        List<Contact> contacts = read(unit -> unit.contacts.list());

        refreshing = true;
        try {
            listModel.clear();
            listModel.addAll(contacts);
        } finally {
            refreshing = false;
        }
        emptyList.setVisible(contacts.isEmpty());

        UserId user = actions.currentUser();
        boolean userChanged = !Objects.equals(user, shownUser);
        shownUser = user;
        if (!userChanged && selected == null && detailHeading.getText().equals(NEW_HEADING)) {
            // adding a new contact: keep the entered values
            return;
        }
        // keep the selected contact (with its current values) if it still exists, otherwise show the first one
        Contact toShow = userChanged || selected == null ? null
                : contacts.stream().filter(c -> c.id().equals(selected.id())).findFirst().orElse(null);
        if (toShow == null && !contacts.isEmpty())
            toShow = contacts.get(0);
        if (toShow != null)
            showContact(toShow);
        else
            showNewContact();
    }

    /** Shows the given contact in the detail and selects it in the list. */
    private void showContact(Contact contact) {
        selected = contact;
        refreshing = true;
        try {
            list.setSelectedValue(contact, true);
        } finally {
            refreshing = false;
        }
        detailHeading.setText(contact.displayName());
        detailId.setText("Contact ID " + contact.id().hex());
        detailId.setToolTipText(contact.id().hex());
        detailId.setVisible(true);
        form.fill(contact.data());
        save.setText("Save");
        sendMessage.setVisible(contact.userId() != null);
        delete.setVisible(true);
        revalidate();
        repaint();
    }

    /** Clears the detail for entering a new contact. */
    private void showNewContact() {
        selected = null;
        list.clearSelection();
        detailHeading.setText(NEW_HEADING);
        detailId.setVisible(false);
        form.fill(ContactProto.getDefaultInstance());
        save.setText("Add contact");
        save.setEnabled(actions.currentUser() != null);
        sendMessage.setVisible(false);
        delete.setVisible(false);
        revalidate();
        repaint();
        SwingUtilities.invokeLater(form.firstName::requestFocusInWindow);
    }

    private void save() {
        if (selected == null)
            createContact();
        else
            updateContact(selected);
    }

    private void createContact() {
        UserId user = actions.currentUser();
        if (user == null)
            return;
        try {
            ContactProto values = form.read();
            selected = modify(unit -> unit.contacts.get(unit.contacts.create(values)));
            actions.changed();
            actions.status("Added contact " + (selected == null ? "" : selected.displayName()));
        } catch (RuntimeException error) {
            actions.reportError("Could not add the contact", error);
        }
    }

    private void updateContact(Contact contact) {
        try {
            ContactProto values = form.read();
            modify(unit -> {
                unit.contacts.update(contact.id(), values);
                return null;
            });
            actions.changed();
            actions.status("Saved contact " + (selected == null ? contact.displayName() : selected.displayName()));
        } catch (RuntimeException error) {
            actions.reportError("Could not save the contact", error);
        }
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
                unit.contacts.delete(contact.id());
                return null;
            });
            actions.changed();
            actions.status("Deleted contact " + contact.displayName());
        } catch (RuntimeException error) {
            actions.reportError("Could not delete the contact", error);
        }
    }

    /** Reads from the USER sync unit of the current user while holding the node lock. */
    private <T> T read(Function<UserSyncUnit, T> reader) {
        UserId user = actions.currentUser();
        return actions.node.read(() -> reader.apply(actions.node.userSyncUnit(user)));
    }

    /** Modifies the USER sync unit of the current user while holding the node lock, then saves the node. */
    private <T> T modify(Function<UserSyncUnit, T> modification) {
        UserId user = actions.currentUser();
        return actions.node.modify(() -> modification.apply(actions.node.userSyncUnit(user)));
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
        final JTextField userId = Theme.textField(10);
        final JTextArea notes = Theme.textArea(4, 10);
        final JPanel panel = new JPanel(new GridBagLayout());

        ContactForm(String prefix) {
            firstName.setName(prefix + "FirstName");
            lastName.setName(prefix + "LastName");
            email.setName(prefix + "Email");
            phone.setName(prefix + "Phone");
            userId.setName(prefix + "UserId");
            userId.setFont(Theme.MONO);
            notes.setName(prefix + "Notes");

            panel.setOpaque(false);
            add(0, 0, 1, field("First name", firstName));
            add(1, 0, 1, field("Last name", lastName));
            add(0, 1, 1, field("Email", email));
            add(1, 1, 1, field("Phone number", phone));
            add(0, 2, 2, field("User ID (64 hex digits, optional)", userId));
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

        void fill(ContactProto contact) {
            firstName.setText(contact.getFirstName());
            lastName.setText(contact.getLastName());
            email.setText(contact.getEmail());
            phone.setText(contact.getPhone());
            userId.setText(contact.hasUserId() ? HexFormat.of().formatHex(contact.getUserId().getData().toByteArray())
                    : "");
            userId.setCaretPosition(0);
            notes.setText(contact.getNotes());
        }

        /**
         * The entered values.
         *
         * @throws IllegalArgumentException if the user id is not a valid hex
         *                                  encoded user id
         */
        ContactProto read() {
            var builder = ContactProto.newBuilder()
                    .setFirstName(firstName.getText())
                    .setLastName(lastName.getText())
                    .setEmail(email.getText())
                    .setPhone(phone.getText())
                    .setNotes(notes.getText());
            String hex = userId.getText().strip();
            if (!hex.isEmpty()) {
                byte[] bytes;
                try {
                    bytes = HexFormat.of().parseHex(hex);
                } catch (IllegalArgumentException e) {
                    throw new IllegalArgumentException("The user ID must be hex encoded", e);
                }
                if (bytes.length != UserId.LENGTH)
                    throw new IllegalArgumentException(
                            "The user ID must consist of " + 2 * UserId.LENGTH + " hex digits");
                builder.setUserId(UserId.fromBytes(bytes).toProto());
            }
            return builder.build();
        }
    }
}
