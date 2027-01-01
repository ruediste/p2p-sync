package com.github.ruediste.p2psync.message;

import java.awt.BorderLayout;
import java.awt.CardLayout;
import java.awt.Component;
import java.awt.Dimension;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Function;

import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.DefaultListCellRenderer;
import javax.swing.DefaultListModel;
import javax.swing.JButton;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.ListSelectionModel;
import javax.swing.SwingUtilities;
import javax.swing.border.EmptyBorder;

import com.github.ruediste.p2psync.contact.Contact;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.message.Draft.DraftAttachment;
import com.github.ruediste.p2psync.profile.PersonNames;
import com.github.ruediste.p2psync.profile.ProfileActions;
import com.github.ruediste.p2psync.profile.ProfileSyncUnit;
import com.github.ruediste.p2psync.ui.Page;
import com.github.ruediste.p2psync.ui.Theme;

/**
 * The start page: the conversations of the current profile on the left, the one with
 * the latest message first, and the selected one on the right. As long as there is no
 * conversation, the next steps are suggested instead.
 */
public final class MessagesPage extends Page {
    public static final String NAME = "messages";

    private static final String CARD_EMPTY = "empty";
    private static final String CARD_CONVERSATION = "conversation";
    private static final String CARD_RECIPIENTS = "recipients";
    private static final int PAGE_SIZE = 50;

    /** A conversation as shown in the list. */
    private record Row(Conversation conversation, String name, String snippet) {
    }

    /** A person offered for a new message. */
    private record Recipient(ProfileId profileId, String label) {
        @Override
        public String toString() {
            return label;
        }
    }

    private final ProfileActions actions;
    /** Called with the number of unread messages when it might have changed. */
    private final Consumer<Integer> unreadChanged;

    private final JButton newMessage = Theme.primaryButton("New message");
    private final JLabel unavailable = Theme.muted("<html><div>Your messages are not available on this computer yet. "
            + "They are downloaded once another one of your devices is running and can be reached, and appear when "
            + "this has been completed.</div></html>");
    private final JPanel masterDetail = new JPanel(new BorderLayout(16, 0));
    private final Theme.RoundedPanel nextSteps = Theme.card();

    private final DefaultListModel<Row> listModel = new DefaultListModel<>();
    private final JList<Row> list = new JList<>(listModel);
    private final JButton newer = Theme.ghostButton("Newer");
    private final JButton older = Theme.ghostButton("Older");
    private final JPanel pageButtons = ProfileActions.row(newer, older);

    private final CardLayout detailLayout = new CardLayout();
    private final JPanel detail = new JPanel(detailLayout);
    private final ConversationPanel conversation;
    private final DefaultListModel<Recipient> recipients = new DefaultListModel<>();
    private final JList<Recipient> recipientList = new JList<>(recipients);

    /** The conversations before which the pages up to the shown one start. */
    private final Deque<Conversation> pageStarts = new ArrayDeque<>();
    private ProfileId shownProfile;
    /** Set while a list is rebuilt, to ignore the resulting selection events. */
    private boolean refreshing;

    /**
     * @param addContact opens the form for adding a contact
     * @param addDevice  opens the form for adding a device
     */
    public MessagesPage(ProfileActions actions, Consumer<Integer> unreadChanged, Runnable addContact,
            Runnable addDevice) {
        super(NAME, "Messages", "", true);
        this.actions = actions;
        this.unreadChanged = unreadChanged;
        conversation = new ConversationPanel(actions);
        actions.device.messages.messageRejected
                .addListener(message -> SwingUtilities.invokeLater(() -> rejected(message)));

        newMessage.setName("newMessage");
        newMessage.addActionListener(event -> chooseRecipient());
        unavailable.setName("messages-unavailable");
        content.add(left(unavailable));

        nextSteps.setName("nextSteps");
        nextSteps.add(Theme.subheading("Next steps"));
        nextSteps.add(Box.createVerticalStrut(6));
        nextSteps.add(Theme.muted("<html><div>Exchange the contact code with somebody to write messages and share "
                + "folders. Add another device, so nothing is lost if this one breaks.</div></html>"));
        nextSteps.add(Box.createVerticalStrut(10));
        JButton contact = Theme.primaryButton("Add contact");
        contact.setName("nextSteps-addContact");
        contact.addActionListener(event -> addContact.run());
        JButton device = Theme.secondaryButton("Add a device");
        device.setName("nextSteps-addDevice");
        device.addActionListener(event -> addDevice.run());
        nextSteps.add(ProfileActions.row(contact, device));
        content.add(left(nextSteps));
        content.add(Box.createVerticalStrut(12));

        masterDetail.setName("messages-masterDetail");
        masterDetail.setOpaque(false);
        masterDetail.add(buildMaster(), BorderLayout.WEST);
        masterDetail.add(buildDetail(), BorderLayout.CENTER);
        content.add(left(masterDetail));
    }

    /** Tells the user that a message was not delivered, unless they see it in the conversation. */
    private void rejected(Message message) {
        if (conversation.isShowing() && message.sender().equals(shownProfile)
                && message.recipient().equals(conversation.person()))
            return;
        try {
            String name = actions.device.read(() -> new PersonNames(
                    actions.device.profileSyncUnit(message.sender())).get(message.recipient()).name());
            actions.status("Message to " + name + ": " + MessageTexts.notDelivered(name));
        } catch (RuntimeException e) {
            // the profile has been removed, or the device was closed
        }
    }

    private JPanel buildMaster() {
        list.setName("conversations");
        list.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        list.setFont(Theme.BODY);
        list.setForeground(Theme.INK);
        list.setSelectionBackground(Theme.GREEN_SOFT);
        list.setSelectionForeground(Theme.INK);
        list.setCellRenderer(new DefaultListCellRenderer() {
            @Override
            public Component getListCellRendererComponent(JList<?> list, Object value, int index,
                    boolean isSelected, boolean cellHasFocus) {
                Row row = (Row) value;
                int unread = row.conversation.unreadCount();
                String name = Theme.escape(MessageTexts.shorten(row.name, 28));
                String snippet = Theme.escape(MessageTexts.shorten(row.snippet, 34));
                String text = "<html>" + (unread > 0 ? "\u25CF <b>" + name + " (" + unread + ")</b>" : name)
                        + " <span style='color:#667577'>" + MessageTexts.shortTime(row.conversation.latestMillis())
                        + "</span><br>"
                        + (unread > 0 ? "<b>" + snippet + "</b>"
                                : "<span style='color:#667577'>" + snippet + "</span>")
                        + "</html>";
                super.getListCellRendererComponent(list, text, index, isSelected, false);
                setBorder(BorderFactory.createCompoundBorder(
                        BorderFactory.createMatteBorder(0, 0, 1, 0, Theme.LINE), new EmptyBorder(8, 12, 8, 12)));
                return this;
            }
        });
        list.addListSelectionListener(event -> {
            if (!event.getValueIsAdjusting() && !refreshing && list.getSelectedValue() != null)
                open(list.getSelectedValue().conversation.person());
        });
        JScrollPane scroll = Theme.scroll(list);
        scroll.getViewport().setBackground(Theme.CARD);
        scroll.setPreferredSize(new Dimension(270, 0));

        newer.setName("newerConversations");
        newer.addActionListener(event -> {
            pageStarts.pop();
            refresh();
        });
        older.setName("olderConversations");
        older.addActionListener(event -> {
            pageStarts.push(listModel.lastElement().conversation);
            refresh();
        });
        JPanel top = Theme.column();
        top.add(left(ProfileActions.row(newMessage)));
        top.add(left(pageButtons));
        JPanel master = new JPanel(new BorderLayout(0, 8));
        master.setOpaque(false);
        master.add(top, BorderLayout.NORTH);
        master.add(scroll, BorderLayout.CENTER);
        return master;
    }

    private JPanel buildDetail() {
        detail.setOpaque(false);
        Theme.RoundedPanel empty = Theme.card();
        empty.add(Theme.muted("Select a conversation, or write a new message."));
        detail.add(empty, CARD_EMPTY);
        detail.add(conversation, CARD_CONVERSATION);

        recipientList.setName("recipients");
        recipientList.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        recipientList.setFont(Theme.BODY);
        // a name must not be interpreted as HTML
        recipientList.setCellRenderer(new DefaultListCellRenderer() {
            {
                putClientProperty("html.disable", true);
                setBorder(new EmptyBorder(8, 12, 8, 12));
            }

            @Override
            public Component getListCellRendererComponent(JList<?> list, Object value, int index,
                    boolean isSelected, boolean cellHasFocus) {
                super.getListCellRendererComponent(list, value, index, isSelected, false);
                setBorder(new EmptyBorder(8, 12, 8, 12));
                return this;
            }
        });
        recipientList.addListSelectionListener(event -> {
            if (!event.getValueIsAdjusting() && !refreshing && recipientList.getSelectedValue() != null)
                open(recipientList.getSelectedValue().profileId);
        });
        JPanel choice = new JPanel(new BorderLayout(0, 8));
        choice.setOpaque(false);
        choice.add(Theme.subheading("Who do you want to write to?"), BorderLayout.NORTH);
        choice.add(Theme.scroll(recipientList), BorderLayout.CENTER);
        choice.add(Theme.muted("<html><div>People appear here once you have added their contact code to your "
                + "contacts.</div></html>"), BorderLayout.SOUTH);
        detail.add(choice, CARD_RECIPIENTS);
        return detail;
    }

    /** Whether the page suggests adding contacts and devices. */
    public boolean showsNextSteps() {
        return nextSteps.isVisible();
    }

    @Override
    public void refresh() {
        if (actions.device.blockedBy() != null)
            return; // keep the content of the form visible
        ProfileId profile = actions.currentProfile();
        boolean available = profile != null && actions.device.hasProfileSyncUnit(profile);
        boolean profileChanged = !Objects.equals(profile, shownProfile);
        if (profileChanged) {
            conversation.leaveProfile();
            if (Objects.equals(profile, shownProfile))
                return; // already refreshed while an error message was shown
            shownProfile = profile;
            pageStarts.clear();
            detailLayout.show(detail, CARD_EMPTY);
        }
        unavailable.setVisible(profile != null && !available);
        masterDetail.setVisible(available);
        if (!available) {
            nextSteps.setVisible(false);
            listModel.clear();
            unreadChanged.accept(0);
            return;
        }
        if (profileChanged && conversation.showUnsaved(profile))
            detailLayout.show(detail, CARD_CONVERSATION);

        unreadChanged.accept(read(unit -> unit.messages.unreadCount()));
        // one more, to find out whether there is another page
        List<Row> rows = read(unit -> rows(unit, pageStarts.peek()));
        while (rows.isEmpty() && !pageStarts.isEmpty()) {
            pageStarts.pop();
            rows = read(unit -> rows(unit, pageStarts.peek()));
        }
        nextSteps.setVisible(rows.isEmpty());
        older.setEnabled(rows.size() > PAGE_SIZE);
        newer.setEnabled(!pageStarts.isEmpty());
        pageButtons.setVisible(older.isEnabled() || newer.isEnabled());

        refreshing = true;
        try {
            listModel.clear();
            listModel.addAll(rows.subList(0, Math.min(rows.size(), PAGE_SIZE)));
            conversation.refresh();
            selectShown();
        } finally {
            refreshing = false;
        }
        revalidate();
        repaint();
    }

    private void selectShown() {
        for (int i = 0; i < listModel.size(); i++) {
            if (listModel.get(i).conversation.person().equals(conversation.person())) {
                list.setSelectedIndex(i);
                return;
            }
        }
        list.clearSelection();
    }

    private static List<Row> rows(ProfileSyncUnit unit, Conversation before) {
        var names = new PersonNames(unit);
        return unit.messages.conversations(before, PAGE_SIZE + 1).stream()
                .map(conversation -> new Row(conversation, names.get(conversation.person()).text(),
                        snippet(conversation)))
                .toList();
    }

    private static String snippet(Conversation conversation) {
        Draft draft = conversation.draft();
        ConversationMessage latest = conversation.latest();
        if (draft != null && (latest == null || draft.changedAtMillis() >= latest.timeMillis()))
            return "Draft: " + MessageTexts.snippet(draft.textPreview(),
                    draft.attachments().stream().map(DraftAttachment::content).toList());
        String text = MessageTexts.snippet(latest.message().textPreview(), latest.message().attachments());
        return switch (latest.state()) {
            case UNREAD, READ -> text;
            case WAITING -> "You (waiting): " + text;
            case NOT_DELIVERED -> "You (not delivered): " + text;
            case DELIVERED -> latest.message().toOneself() ? text : "You: " + text;
        };
    }

    /** Lets the user choose the recipient of a new message. */
    private void chooseRecipient() {
        if (!leave())
            return;
        var offered = new ArrayList<Recipient>();
        for (Contact contact : read(unit -> unit.contacts.list())) {
            if (contact.profileId() != null)
                offered.add(new Recipient(contact.profileId(), contact.displayName()));
        }
        offered.add(new Recipient(shownProfile, "Myself (notes)"));
        refreshing = true;
        try {
            recipients.clear();
            recipients.addAll(offered);
            list.clearSelection();
        } finally {
            refreshing = false;
        }
        detailLayout.show(detail, CARD_RECIPIENTS);
    }

    /** Shows the conversation with a person, who can be new. */
    public void open(ProfileId person) {
        if (person.equals(conversation.person()))
            return;
        if (!leave())
            return;
        conversation.show(shownProfile, person);
        detailLayout.show(detail, CARD_CONVERSATION);
        refresh();
    }

    /** @return false if the draft could not be saved. The conversation stays open. */
    private boolean leave() {
        if (conversation.leave())
            return true;
        // undo the selection
        SwingUtilities.invokeLater(this::refresh);
        return false;
    }

    @Override
    protected void saveInput() {
        // the conversation stays open
        if (conversation.person() != null)
            conversation.form.save();
    }

    private <T> T read(Function<ProfileSyncUnit, T> reader) {
        ProfileId profile = actions.currentProfile();
        return actions.device.read(() -> reader.apply(actions.device.profileSyncUnit(profile)));
    }
}
