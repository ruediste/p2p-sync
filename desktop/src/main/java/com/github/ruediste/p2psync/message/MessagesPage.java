package com.github.ruediste.p2psync.message;

import java.awt.BorderLayout;
import java.awt.CardLayout;
import java.awt.Component;
import java.awt.Dimension;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.FormatStyle;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.function.Consumer;
import java.util.function.Function;

import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.DefaultComboBoxModel;
import javax.swing.DefaultListCellRenderer;
import javax.swing.DefaultListModel;
import javax.swing.JButton;
import javax.swing.JComboBox;
import javax.swing.JComponent;
import javax.swing.JFileChooser;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTextArea;
import javax.swing.ListSelectionModel;
import javax.swing.SwingUtilities;
import javax.swing.SwingWorker;
import javax.swing.Timer;
import javax.swing.border.EmptyBorder;

import com.github.ruediste.p2psync.contact.Contact;
import com.github.ruediste.p2psync.folder.FolderInfo;
import com.github.ruediste.p2psync.folder.FolderInvite;
import com.github.ruediste.p2psync.folder.FolderStore;
import com.github.ruediste.p2psync.folder.ReplaceCopyDialog;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.message.Draft.DraftAttachment;
import com.github.ruediste.p2psync.message.Message.Attachment;
import com.github.ruediste.p2psync.message.Message.FileAttachment;
import com.github.ruediste.p2psync.message.Message.InviteAttachment;
import com.github.ruediste.p2psync.ui.Page;
import com.github.ruediste.p2psync.ui.Theme;
import com.github.ruediste.p2psync.user.UserActions;
import com.github.ruediste.p2psync.user.UserSyncUnit;

/**
 * The direct messages of the current user: the inbox, the drafts, the outbox
 * with the messages waiting for delivery, and the sent messages. The messages
 * are listed on the left; the right shows the selected message or the form for
 * writing one. The form edits a draft, which is saved when leaving the form,
 * and regularly while there are changes.
 *
 * <p>
 * Another device can change the draft in the form. The user is told in this case,
 * and text which has not been saved yet is never replaced:
 * <ul>
 * <li>If the text was changed, the new one is shown, unless there is unsaved
 * text. This replaces the other text when it is saved.</li>
 * <li>If the draft was sent or deleted, the form is closed, unless there is
 * unsaved text. This is kept as a new draft, without the attachments.</li>
 * <li>A draft is not sent if such a change has not been shown yet, so the user
 * can have a look at it first.</li>
 * </ul>
 */
public final class MessagesPage extends Page {
    public static final String NAME = "messages";
    private static final String CARD_EMPTY = "empty";
    private static final String CARD_MESSAGE = "message";
    private static final String CARD_COMPOSE = "compose";

    private static final int PAGE_SIZE = 50;
    /** System property to save drafts more often in tests. */
    static final String SAVE_INTERVAL_PROPERTY = "p2psync.draftSaveIntervalMillis";
    private static final int SAVE_INTERVAL_MILLIS = 30_000;
    private static final int MAX_SHOWN_TEXT_BYTES = 1024 * 1024;

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT);
    private static final DateTimeFormatter DATE_TIME = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM,
            FormatStyle.SHORT);

    private enum Folder {
        INBOX("Inbox"), DRAFTS("Drafts"), OUTBOX("Outbox"), SENT("Sent");

        final String label;

        Folder(String label) {
            this.label = label;
        }
    }

    /**
     * A message or draft as shown in the list.
     *
     * @param counterpart the sender or recipient, {@code null} for a draft without
     *                    recipient
     * @param message     {@code null} for a draft
     */
    private record Row(MessageKey key, UserId counterpart, String snippet, long timeMillis, boolean unread,
            String status, Message message) {
        Row(Message message, UserId counterpart, long timeMillis, boolean unread, String status) {
            this(message.key(), counterpart, MessagesPage.snippet(message.textPreview(), message.attachments()),
                    timeMillis, unread, status, message);
        }

        MessageCursor cursor() {
            return new MessageCursor(timeMillis, key);
        }
    }

    /** A recipient offered in the compose form. */
    private record Recipient(UserId userId, String label) {
        @Override
        public String toString() {
            return label;
        }
    }

    /**
     * The content of a form which could not be saved when another user was
     * selected.
     *
     * @param to        as entered
     * @param savedText see {@link MessagesPage#savedText}, also for the following
     */
    private record UnsavedForm(FullGuid draftId, Object to, String text, String savedText, UserId savedRecipient,
            long savedChangedAt) {
    }

    private final UserActions actions;
    /** Called with the number of unread messages when it might have changed. */
    private final Consumer<Integer> unreadChanged;

    private final JLabel owner = Theme.subheading("");
    private final JButton newMessage = Theme.secondaryButton("New message");
    private final JLabel unavailable = Theme.muted("<html><div>The messages of this user are not available on "
            + "this device yet. They are downloaded once another device hosting the user is running and can be "
            + "reached, and appear when this has been completed.</div></html>");
    private final JPanel masterDetail = new JPanel(new BorderLayout(16, 0));

    private final Map<Folder, JButton> folderButtons = new EnumMap<>(Folder.class);
    private final DefaultListModel<Row> listModel = new DefaultListModel<>();
    private final JList<Row> list = new JList<>(listModel);
    private final JButton newer = Theme.ghostButton("Newer");
    private final JButton older = Theme.ghostButton("Older");
    private final JPanel pageButtons = UserActions.row(newer, older);
    private final JLabel emptyList = Theme.muted("");

    private final CardLayout detailLayout = new CardLayout();
    private final JPanel detail = new JPanel(detailLayout);
    private final JLabel messageHeading = Theme.subheading("");
    private final JLabel messageUserId = Theme.mono("");
    private final JLabel messageStatus = Theme.muted("");
    private final JTextArea messageText = Theme.textArea(9, 10);
    private final JPanel messageAttachments = Theme.column();
    private final JButton reply = Theme.primaryButton("Reply");
    private final JButton delete = Theme.dangerButton("Delete\u2026");
    /** Tells what another device has done with the draft in the form. */
    private final JLabel draftNotice = Theme.muted("");
    private final JComboBox<Recipient> recipient = new JComboBox<>();
    private final JTextArea composeText = Theme.textArea(10, 10);
    private final JPanel composeAttachments = Theme.column();
    private final JButton attachFiles = Theme.secondaryButton("Attach files\u2026");
    private final JButton send = Theme.primaryButton("Send");
    private final JButton deleteDraft = Theme.dangerButton("Delete draft\u2026");

    /** Whether the form for writing a message is shown. */
    private boolean composing;
    /** The draft in the form, {@code null} if it has not been stored yet. */
    private FullGuid draftId;
    /**
     * The state of the draft when it was last read or saved, to find out what
     * changed since.
     */
    private String savedText = "";
    private UserId savedRecipient;
    private long savedChangedAt;
    /** Shown again when the user is selected again. */
    private final Map<UserId, UnsavedForm> unsavedForms = new HashMap<>();
    /**
     * Set while files are copied or the draft is sent. The form cannot be changed
     * in the meantime.
     */
    private boolean busy;
    private final Timer saveTimer = new Timer(Integer.getInteger(SAVE_INTERVAL_PROPERTY, SAVE_INTERVAL_MILLIS),
            event -> saveDraft());
    /** The message whose content is shown in the detail. */
    private MessageKey shownContent;

    private Folder folder = Folder.INBOX;
    /**
     * The messages after which the pages up to the shown one start, the shown one
     * first. Empty while the first page is shown.
     */
    private final Deque<MessageCursor> pageStarts = new ArrayDeque<>();
    /**
     * The message shown in the detail, {@code null} if there is none. It can be on
     * another page.
     */
    private Row selected;
    private UserId shownUser;
    /** Display names of the linked contacts of the shown user. */
    private Map<UserId, String> names = Map.of();
    /** Set while the list is rebuilt, to ignore the resulting selection events. */
    private boolean refreshing;

    public MessagesPage(UserActions actions, Consumer<Integer> unreadChanged) {
        super(NAME, "Messages", "Direct messages of the current user. A message waits in the outbox until a device "
                + "of the recipient has been reached.");
        this.actions = actions;
        this.unreadChanged = unreadChanged;

        owner.setName("messages-owner");
        newMessage.setName("newMessage");
        newMessage.addActionListener(event -> compose(null));
        JPanel header = new JPanel(new BorderLayout());
        header.setOpaque(false);
        header.add(owner, BorderLayout.WEST);
        header.add(newMessage, BorderLayout.EAST);
        header.setMaximumSize(new Dimension(Integer.MAX_VALUE, header.getPreferredSize().height));
        content.add(left(header));
        content.add(Box.createVerticalStrut(14));

        unavailable.setName("messages-unavailable");
        content.add(left(unavailable));

        masterDetail.setName("messages-masterDetail");
        masterDetail.setOpaque(false);
        masterDetail.add(buildMaster(), BorderLayout.WEST);
        masterDetail.add(buildDetail(), BorderLayout.CENTER);
        content.add(left(masterDetail));
    }

    @Override
    public void addNotify() {
        super.addNotify();
        saveTimer.start();
    }

    /** Called when the window is disposed. */
    @Override
    public void removeNotify() {
        saveTimer.stop();
        super.removeNotify();
    }

    private JPanel buildMaster() {
        for (Folder value : Folder.values()) {
            JButton button = Theme.ghostButton(value.label);
            button.setName("messages-" + value.name().toLowerCase());
            button.addActionListener(event -> showFolder(value));
            folderButtons.put(value, button);
        }

        list.setName("messageList");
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
                String name = Theme.escape(shorten(name(row.counterpart()), 24));
                String snippet = Theme.escape(shorten(row.snippet(), 32));
                String text = "<html>" + (row.unread() ? "\u25CF <b>" + name + "</b>" : name)
                        + " <span style='color:#667577'>" + shortTime(row.timeMillis()) + "</span><br>"
                        + (row.unread() ? "<b>" + snippet + "</b>"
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
                open(list.getSelectedValue());
        });
        JScrollPane scroll = Theme.scroll(list);
        scroll.getViewport().setBackground(Theme.CARD);
        scroll.setPreferredSize(new Dimension(270, 0));

        emptyList.setName("messages-empty");
        emptyList.setBorder(new EmptyBorder(12, 12, 12, 12));

        JPanel top = Theme.column();
        top.add(left(UserActions.row(folderButtons.values().toArray(new JButton[0]))));
        top.add(left(pageButtons));
        top.add(left(emptyList));
        JPanel master = new JPanel(new BorderLayout(0, 8));
        master.setOpaque(false);
        master.add(top, BorderLayout.NORTH);
        master.add(scroll, BorderLayout.CENTER);
        newer.setName("newerMessages");
        newer.addActionListener(event -> showNewer());
        older.setName("olderMessages");
        older.addActionListener(event -> showOlder());
        return master;
    }

    private JPanel buildDetail() {
        detail.setOpaque(false);

        Theme.RoundedPanel empty = Theme.card();
        empty.add(Theme.muted("Select a message, or write a new one."));
        detail.add(empty, CARD_EMPTY);

        Theme.RoundedPanel message = Theme.card();
        message.setName("messageDetail");
        messageHeading.setName("messageHeading");
        messageHeading.putClientProperty("html.disable", true);
        message.add(messageHeading);
        message.add(Box.createVerticalStrut(4));
        messageUserId.setName("messageUserId");
        message.add(messageUserId);
        message.add(Box.createVerticalStrut(4));
        messageStatus.setName("messageStatus");
        message.add(messageStatus);
        message.add(Box.createVerticalStrut(12));
        messageText.setName("messageText");
        messageText.setEditable(false);
        message.add(left(Theme.scroll(messageText)));
        message.add(Box.createVerticalStrut(12));
        messageAttachments.setName("messageAttachments");
        message.add(left(messageAttachments));
        reply.setName("replyMessage");
        reply.addActionListener(event -> {
            if (selected != null)
                compose(selected.counterpart());
        });
        delete.setName("deleteMessage");
        delete.addActionListener(event -> deleteSelected());
        message.add(UserActions.row(reply, delete));
        detail.add(message, CARD_MESSAGE);

        Theme.RoundedPanel compose = Theme.card();
        compose.setName("composeDetail");
        compose.add(Theme.subheading("Draft"));
        draftNotice.setName("draftNotice");
        draftNotice.setForeground(Theme.DANGER);
        draftNotice.setVisible(false);
        compose.add(draftNotice);
        compose.add(Box.createVerticalStrut(12));
        recipient.setName("messageRecipient");
        recipient.setEditable(true);
        recipient.setFont(Theme.BODY);
        compose.add(Theme.formField("To (a contact with a user ID, or a user ID)", recipient));
        compose.add(Box.createVerticalStrut(8));
        composeText.setName("composeText");
        compose.add(Theme.formField("Message", Theme.scroll(composeText)));
        compose.add(Box.createVerticalStrut(8));
        composeAttachments.setName("composeAttachments");
        compose.add(left(composeAttachments));
        attachFiles.setName("attachFiles");
        attachFiles.addActionListener(event -> attachFiles());
        compose.add(UserActions.row(attachFiles));
        compose.add(Box.createVerticalStrut(12));
        send.setName("sendMessage");
        send.addActionListener(event -> send());
        deleteDraft.setName("deleteDraft");
        deleteDraft.addActionListener(event -> deleteDraft());
        compose.add(UserActions.row(send, deleteDraft));
        detail.add(compose, CARD_COMPOSE);
        return detail;
    }

    @Override
    public void refresh() {
        if (actions.device.blockedBy() != null)
            return; // keep the content of the form visible
        var config = actions.currentUserConfiguration();
        owner.setText(config == null ? "No current user"
                : "<html>Messages of " + Theme.escape(UserActions.displayName(config)) + "</html>");
        UserId user = actions.currentUser();
        boolean available = config != null && actions.device.hasUserSyncUnit(user);
        unavailable.setVisible(config != null && !available);
        masterDetail.setVisible(available);
        newMessage.setVisible(available);
        boolean userChanged = !Objects.equals(user, shownUser);
        if (userChanged) {
            boolean left = leaveForm();
            if (Objects.equals(user, shownUser))
                return; // already refreshed while an error message was shown
            if (!left) {
                unsavedForms.put(shownUser, new UnsavedForm(draftId, recipient.getEditor().getItem(),
                        composeText.getText(), savedText, savedRecipient, savedChangedAt));
                clearForm();
            }
            shownUser = user;
            selected = null;
            pageStarts.clear();
            detailLayout.show(detail, CARD_EMPTY);
        }
        if (!available) {
            listModel.clear();
            unreadChanged.accept(0);
            return;
        }

        int unread = read(unit -> unit.messages.unreadCount());
        unreadChanged.accept(unread);
        refreshNames();
        if (userChanged)
            showUnsavedForm();

        folderButtons.forEach((value, button) -> {
            button.setText(value == Folder.INBOX && unread > 0 ? value.label + " (" + unread + ")" : value.label);
            button.setFont(value == folder ? Theme.SUBHEADING : Theme.BODY);
        });
        // one more, to find out whether there is another page
        List<Row> rows = read(unit -> rows(unit, pageStarts.peek(), PAGE_SIZE + 1));
        while (rows.isEmpty() && !pageStarts.isEmpty()) {
            // all messages of the page have been removed
            pageStarts.pop();
            rows = read(unit -> rows(unit, pageStarts.peek(), PAGE_SIZE + 1));
        }
        older.setEnabled(rows.size() > PAGE_SIZE);
        newer.setEnabled(!pageStarts.isEmpty());
        pageButtons.setVisible(older.isEnabled() || newer.isEnabled());
        rows = rows.subList(0, Math.min(rows.size(), PAGE_SIZE));
        emptyList.setText(switch (folder) {
            case INBOX -> "No messages received.";
            case DRAFTS -> "No drafts.";
            case OUTBOX -> "No messages waiting for delivery.";
            case SENT -> "No messages sent.";
        });
        emptyList.setVisible(rows.isEmpty());

        refreshing = true;
        try {
            listModel.clear();
            listModel.addAll(rows);
            Row row = selected == null ? null : rowOnPage(selected.key());
            if (row != null) {
                selected = row;
                list.setSelectedValue(row, false);
                show(row);
            } else if (selected != null && !read(unit -> isInFolder(unit, selected.key()))) {
                // deleted, or moved from the outbox to the sent messages
                selected = null;
                detailLayout.show(detail, CARD_EMPTY);
            }
            if (composing)
                refreshForm();
            if (composing && folder == Folder.DRAFTS && draftId != null)
                list.setSelectedValue(rowOnPage(new MessageKey(shownUser, draftId)), false);
        } finally {
            refreshing = false;
        }
        revalidate();
        repaint();
    }

    /**
     * Updates the display names and the recipients offered, keeping the entered
     * recipient.
     */
    private void refreshNames() {
        var recipients = new ArrayList<Recipient>();
        var newNames = new HashMap<UserId, String>();
        for (Contact contact : read(unit -> unit.contacts.list())) {
            if (contact.userId() != null) {
                newNames.put(contact.userId(), contact.displayName());
                recipients.add(new Recipient(contact.userId(), contact.displayName()));
            }
        }
        newNames.put(shownUser, "Myself");
        recipients.add(new Recipient(shownUser, "Myself"));
        if (newNames.equals(names))
            return;
        names = newNames;
        Object entered = recipient.getEditor().getItem();
        recipient.setModel(new DefaultComboBoxModel<>(recipients.toArray(new Recipient[0])));
        recipient.setSelectedItem(entered);
    }

    private List<Row> rows(UserSyncUnit unit, MessageCursor before, int limit) {
        return switch (folder) {
            case INBOX -> unit.messages.inbox(before, limit).stream().map(message -> new Row(message.message(),
                    message.message().sender(), message.receivedAtMillis(), !message.read(),
                    "Received " + dateTime(message.receivedAtMillis()) + ", sent "
                            + dateTime(message.message().sentAtMillis())))
                    .toList();
            case DRAFTS -> unit.messages.drafts.list(before, limit).stream().map(draft -> new Row(
                    new MessageKey(shownUser, draft.id()), draft.recipient(),
                    snippet(draft.textPreview(), draft.attachments().stream().map(DraftAttachment::content).toList()),
                    draft.changedAtMillis(), false, "", null)).toList();
            case OUTBOX -> unit.messages.outbox(before, limit).stream()
                    .map(message -> new Row(message, message.recipient(),
                            message.sentAtMillis(), false,
                            "Written " + dateTime(message.sentAtMillis()) + ". " + pendingStatus(message)))
                    .toList();
            case SENT -> unit.messages.sent(before, limit).stream().map(message -> new Row(message.message(),
                    message.message().recipient(), message.message().sentAtMillis(), false,
                    "Sent " + dateTime(message.message().sentAtMillis()) + ", delivered "
                            + dateTime(message.deliveredAtMillis())))
                    .toList();
        };
    }

    private String pendingStatus(Message message) {
        var delivery = actions.device.messageDelivery();
        var status = delivery == null ? null : delivery.status(message);
        if (status == null)
            return "Not delivered yet.";
        return "Not delivered yet: " + status.lastError() + ". Next attempt at "
                + shortTime(status.nextAttempt().toEpochMilli()) + " or when another device is found.";
    }

    /** The given message if it is on the shown page, or {@code null}. */
    private Row rowOnPage(MessageKey key) {
        for (int i = 0; i < listModel.size(); i++) {
            if (listModel.get(i).key().equals(key))
                return listModel.get(i);
        }
        return null;
    }

    /** Whether the message is still in the shown folder, on any page. */
    private boolean isInFolder(UserSyncUnit unit, MessageKey key) {
        return unit.messages.contains(messageBox(), key) && (folder == Folder.INBOX
                || unit.messages.isPending(key) == (folder == Folder.OUTBOX));
    }

    private void showOlder() {
        pageStarts.push(listModel.lastElement().cursor());
        refresh();
        list.ensureIndexIsVisible(0);
    }

    private void showNewer() {
        pageStarts.pop();
        refresh();
        list.ensureIndexIsVisible(0);
    }

    private void showFolder(Folder newFolder) {
        if (!leaveForm())
            return;
        folder = newFolder;
        pageStarts.clear();
        selected = null;
        shownContent = null;
        detailLayout.show(detail, CARD_EMPTY);
        refresh();
    }

    /**
     * Shows a message selected by the user and marks it as read, or edits a draft.
     */
    private void open(Row row) {
        if (row.message() == null) {
            openDraft(row.key().messageId());
            return;
        }
        if (!leaveForm()) {
            // the form is still shown, so undo the selection
            SwingUtilities.invokeLater(this::refresh);
            return;
        }
        selected = row;
        show(row);
        messageText.setCaretPosition(0);
        detailLayout.show(detail, CARD_MESSAGE);
        if (row.unread()) {
            try {
                // the resulting change event refreshes the page
                modify(unit -> {
                    unit.messages.markRead(row.key());
                    return null;
                });
            } catch (RuntimeException error) {
                actions.reportError("Could not mark the message as read", error);
            }
        }
    }

    private void show(Row row) {
        messageHeading.setText((folder == Folder.INBOX ? "From " : "To ") + name(row.counterpart()));
        messageUserId.setText("User ID " + row.counterpart().hex());
        messageStatus.setText("<html><div>" + Theme.escape(row.status()) + "</div></html>");
        // The content does not change. A refresh must not scroll to the top.
        if (!row.key().equals(shownContent))
            showContent(row.message());
        reply.setText(folder == Folder.INBOX ? "Reply" : "Write again");
    }

    // ------------------------------------------------------------------
    // Writing messages
    // ------------------------------------------------------------------

    /**
     * Shows an empty form for writing a message. The draft is stored as soon as
     * something is entered.
     *
     * @param to the recipient to fill in, {@code null} if there is none
     */
    public void compose(UserId to) {
        if (!leaveForm())
            return;
        setRecipient(to);
        // only store the draft if anything else is entered
        savedRecipient = to;
        showForm();
    }

    private void openDraft(FullGuid id) {
        if (composing && id.equals(draftId))
            return;
        if (!leaveForm()) {
            SwingUtilities.invokeLater(this::refresh);
            return;
        }
        try {
            Draft draft = read(unit -> unit.messages.drafts.get(id));
            if (draft == null)
                return; // the resulting change event refreshes the page
            String text = actions.device.drafts.text(shownUser, id);
            draftId = id;
            setRecipient(draft.recipient());
            composeText.setText(text);
            composeText.setCaretPosition(0);
            savedText = text;
            savedRecipient = draft.recipient();
            savedChangedAt = draft.changedAtMillis();
        } catch (RuntimeException error) {
            actions.reportError("Could not open the draft", error);
            return;
        }
        showForm();
    }

    private void showForm() {
        composing = true;
        selected = null;
        if (folder != Folder.DRAFTS || draftId == null)
            list.clearSelection();
        refreshFormAttachments(null);
        detailLayout.show(detail, CARD_COMPOSE);
        SwingUtilities.invokeLater(composeText::requestFocusInWindow);
    }

    private void showUnsavedForm() {
        UnsavedForm form = unsavedForms.remove(shownUser);
        if (form == null)
            return;
        draftId = form.draftId;
        recipient.setSelectedItem(form.to);
        composeText.setText(form.text);
        savedText = form.savedText;
        savedRecipient = form.savedRecipient;
        savedChangedAt = form.savedChangedAt;
        showForm();
    }

    /**
     * Saves the draft and clears the form. A draft without text and attachments is
     * deleted.
     *
     * @return false if the draft could not be saved. The form is still shown in
     *         this case, so the user does not lose the content.
     */
    private boolean leaveForm() {
        if (!composing)
            return true;
        // the user might have been removed
        if (!actions.device.read(() -> actions.device.findUserSyncUnit(shownUser) != null)) {
            clearForm();
            return true;
        }
        if (!saveDraft())
            return false;
        if (draftId != null && !busy && composeText.getText().isBlank()) {
            UserId user = shownUser;
            FullGuid id = draftId;
            try {
                actions.device.modify(() -> {
                    UserSyncUnit unit = actions.device.userSyncUnit(user);
                    Draft draft = unit.messages.drafts.get(id);
                    if (draft != null && draft.attachments().isEmpty())
                        unit.messages.drafts.delete(id);
                });
            } catch (RuntimeException error) {
                actions.reportError("Could not delete the empty draft", error);
            }
        }
        clearForm();
        return true;
    }

    private void clearForm() {
        composing = false;
        draftId = null;
        savedText = "";
        savedRecipient = null;
        savedChangedAt = 0;
        composeText.setText("");
        recipient.setSelectedItem(null);
        draftNotice.setVisible(false);
    }

    private void showDraftNotice(String text) {
        draftNotice.setText("<html><div>" + Theme.escape(text) + "</div></html>");
        draftNotice.setVisible(true);
        // the form could be closed at the same time
        actions.status(text);
    }

    @Override
    protected void saveInput() {
        // the form stays open
        if (composing)
            saveDraft();
    }

    /**
     * Stores the changes made in the form, creating the draft if necessary. A
     * recipient which is not valid (yet) is not stored.
     *
     * @return whether the draft in the form is up to date
     */
    private boolean saveDraft() {
        if (!composing || busy)
            return true;
        UserId to = validRecipient();
        String text = composeText.getText();
        if (text.equals(savedText) && Objects.equals(to, savedRecipient))
            return true;
        if (draftId == null && text.isBlank())
            return true;
        return storeDraft(to, text);
    }

    private boolean storeDraft(UserId to, String text) {
        try {
            if (draftId == null)
                draftId = actions.device.drafts.create(shownUser, to, text);
            else
                actions.device.drafts.update(shownUser, draftId, to, text);
            savedText = text;
            savedRecipient = to;
            // the resulting change event refreshes the page
            return true;
        } catch (NoSuchElementException e) {
            // keep what the user has written
            draftRemoved();
            return storeDraft(to, text);
        } catch (RuntimeException error) {
            actions.reportError("Could not save the draft", error);
            return false;
        }
    }

    /**
     * Turns the content of the form into a new draft after another device has sent or
     * deleted the draft.
     */
    private void draftRemoved() {
        showDraftNotice("This draft was " + removedReason() + " on another device. What you have written since is kept "
                + "as a new draft, without the attachments.");
        draftId = null;
        savedText = "";
        savedRecipient = null;
        savedChangedAt = 0;
        refreshFormAttachments(null);
    }

    private String removedReason() {
        var key = new MessageKey(shownUser, draftId);
        // the current user could have been changed already
        return actions.device.read(() -> actions.device.userSyncUnit(shownUser).messages.contains(MessageBox.OUTGOING, key))
                ? "sent"
                : "deleted";
    }

    /**
     * Updates the form after the draft might have been changed, possibly by another
     * device.
     *
     * @return false if the user should have a look at the form before the draft is
     *         sent
     */
    private boolean refreshForm() {
        if (draftId == null || busy)
            return true;
        Draft draft = read(unit -> unit.messages.drafts.get(draftId));
        if (draft == null) {
            String text = composeText.getText();
            if (text.equals(savedText) || text.isBlank()) {
                String reason = removedReason();
                clearForm();
                detailLayout.show(detail, CARD_EMPTY);
                actions.status("The draft was " + reason + " on another device");
            } else
                draftRemoved();
            return false;
        }
        refreshFormAttachments(draft);
        if (draft.changedAtMillis() == savedChangedAt)
            return true;
        boolean unchanged = true;
        savedChangedAt = draft.changedAtMillis();
        String text = actions.device.drafts.text(shownUser, draftId);
        if (!text.equals(savedText) && !text.equals(composeText.getText())) {
            unchanged = false;
            if (composeText.getText().equals(savedText)) {
                composeText.setText(text);
                showDraftNotice("The text was changed on another device.");
            } else
                // changes in the form win, as they are saved later
                showDraftNotice(
                        "The text was also changed on another device. Yours replaces it when the draft is saved.");
        }
        savedText = text;
        if (!Objects.equals(draft.recipient(), savedRecipient)) {
            if (Objects.equals(validRecipient(), savedRecipient))
                setRecipient(draft.recipient());
            savedRecipient = draft.recipient();
            unchanged = false;
        }
        return unchanged;
    }

    private void setRecipient(UserId to) {
        recipient.setSelectedItem(to == null ? null
                : names.containsKey(to) ? new Recipient(to, names.get(to)) : to.hex());
    }

    /** Shows the text and the attachments of a message. */
    private void showContent(Message message) {
        shownContent = null;
        messageText.setText("");
        messageAttachments.removeAll();
        long length;
        try {
            length = read(unit -> unit.messages.contentLength(messageBox(), message.key(), Message.TEXT_PART));
            byte[] text = read(unit -> unit.messages.readContent(messageBox(), message.key(), Message.TEXT_PART, 0,
                    MAX_SHOWN_TEXT_BYTES));
            messageText.setText(new String(text, StandardCharsets.UTF_8));
            messageText.setCaretPosition(0);
        } catch (RuntimeException error) {
            messageText.setText("Could not read the text: " + error.getMessage());
            return;
        }
        shownContent = message.key();
        if (length > MAX_SHOWN_TEXT_BYTES)
            addAttachment(messageAttachments, "Text shortened (" + Theme.size(length) + ")",
                    saveButton("saveText", message, Message.TEXT_PART, "message.txt"));
        for (Attachment attachment : message.attachments()) {
            switch (attachment) {
                case FileAttachment file -> addAttachment(messageAttachments,
                        file.safeName() + " (" + Theme.size(file.size()) + ")",
                        saveButton("saveAttachment", message, file.part(), file.safeName()),
                        saveToFolderButton(message, file));
                case InviteAttachment(FolderInvite invite) -> {
                    if (messageBox() == MessageBox.INBOX)
                        addAttachment(messageAttachments, describe(invite), acceptButton(invite));
                    else
                        addAttachment(messageAttachments, describe(invite));
                }
            }
        }
        if (messageAttachments.getComponentCount() > 0)
            messageAttachments.add(Box.createVerticalStrut(8));
    }

    private static String describe(FolderInvite invite) {
        return "Invitation to the folder \"" + invite.safeLabel() + "\" as " + invite.role().label();
    }

    private JButton acceptButton(FolderInvite invite) {
        UserId user = actions.currentUser();
        boolean accepted = actions.device.folders.isAccepted(user, invite);
        JButton button = Theme.primaryButton(accepted ? "Accepted" : "Accept");
        button.setName("acceptInvite");
        button.setEnabled(!accepted);
        button.addActionListener(event -> {
            try {
                if (actions.device.folders.needsReplacementConfirmation(invite.folder())) {
                    if (!ReplaceCopyDialog.confirm(actions.frame(), invite.safeLabel()))
                        return;
                    actions.device.folders.replaceCopy(invite.folder());
                }
                actions.device.folders.accept(user, invite);
                button.setText("Accepted");
                button.setEnabled(false);
                actions.status("Joining the folder \"" + invite.safeLabel() + "\"");
            } catch (RuntimeException error) {
                actions.reportError("Could not accept the invitation", error);
            }
        });
        return button;
    }

    private static void addAttachment(JPanel panel, String description, JButton... buttons) {
        JLabel label = new JLabel();
        // the text can come from another user
        label.putClientProperty("html.disable", true);
        label.setText(description);
        label.setFont(Theme.BODY);
        label.setForeground(Theme.INK);
        label.setName("attachment");
        // the label is shortened if there is not enough space
        JPanel row = new JPanel(new BorderLayout(8, 0));
        row.setOpaque(false);
        row.add(label, BorderLayout.CENTER);
        row.add(UserActions.row(buttons), BorderLayout.EAST);
        row.setMaximumSize(new Dimension(Integer.MAX_VALUE, row.getPreferredSize().height));
        panel.add(left(row));
        panel.add(Box.createVerticalStrut(4));
    }

    private JButton saveButton(String name, Message message, int part, String fileName) {
        JButton button = Theme.ghostButton("Save\u2026");
        button.setName(name);
        MessageBox messageBox = messageBox();
        button.addActionListener(event -> saveContent(messageBox, message.key(), part, fileName));
        return button;
    }

    private JButton saveToFolderButton(Message message, FileAttachment file) {
        JButton button = Theme.ghostButton("Save to folder\u2026");
        button.setName("saveToFolder");
        MessageBox messageBox = messageBox();
        button.addActionListener(event -> saveToFolder(messageBox, message.key(), file));
        return button;
    }

    /** Saves an attachment in the root directory of a shared folder. */
    private void saveToFolder(MessageBox messageBox, MessageKey key, FileAttachment file) {
        UserId user = actions.currentUser();
        var folders = actions.device.folders.list(user).stream()
                .filter(FolderInfo::writable).toList();
        if (folders.isEmpty()) {
            actions.reportRejection("Could not save the attachment",
                    "There is no folder on this device which you can change");
            return;
        }
        var labels = folders.stream().map(FolderInfo::label).toArray(String[]::new);
        var choice = new JComboBox<>(labels);
        choice.setName("targetFolder");
        if (JOptionPane.showConfirmDialog(actions.frame(), choice, "Save to folder", JOptionPane.OK_CANCEL_OPTION,
                JOptionPane.PLAIN_MESSAGE) != JOptionPane.OK_OPTION)
            return;
        var folder = folders.get(choice.getSelectedIndex());
        try {
            actions.device.folders.saveAttachment(user, messageBox, key, file, folder.id(), FolderStore.ROOT);
            actions.status("Saved to the folder \"" + folder.label() + "\"");
        } catch (RuntimeException error) {
            actions.reportError("Could not save the attachment", error);
        }
    }

    private void saveContent(MessageBox messageBox, MessageKey key, int part, String fileName) {
        UserId user = actions.currentUser();
        JFileChooser chooser = new JFileChooser();
        chooser.setDialogTitle("Save " + fileName);
        chooser.setSelectedFile(new File(chooser.getCurrentDirectory(), fileName));
        if (chooser.showSaveDialog(actions.frame()) != JFileChooser.APPROVE_OPTION)
            return;
        Path path = chooser.getSelectedFile().toPath();
        if (Files.exists(path) && JOptionPane.showConfirmDialog(actions.frame(), "Overwrite " + path + "?",
                "Save attachment", JOptionPane.YES_NO_OPTION) != JOptionPane.YES_OPTION)
            return;
        actions.status("Saving " + path + "\u2026");
        runInBackground(() -> {
            actions.device.messages.saveContent(user, messageBox, key, part, path);
            return path;
        }, saved -> actions.status("Saved " + saved),
                error -> actions.reportError("Could not save " + path, error));
    }

    /** Runs a task which can take a while, and handles its result on the EDT. */
    private static <T> void runInBackground(Callable<T> task, Consumer<T> onSuccess, Consumer<Exception> onError) {
        new SwingWorker<T, Void>() {
            @Override
            protected T doInBackground() throws Exception {
                return task.call();
            }

            @Override
            protected void done() {
                T result;
                try {
                    result = get();
                } catch (ExecutionException e) {
                    onError.accept(e.getCause() instanceof Exception cause ? cause : e);
                    return;
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                onSuccess.accept(result);
            }
        }.execute();
    }

    private void attachFiles() {
        JFileChooser chooser = new JFileChooser();
        chooser.setDialogTitle("Attach files");
        chooser.setMultiSelectionEnabled(true);
        if (chooser.showOpenDialog(actions.frame()) != JFileChooser.APPROVE_OPTION)
            return;
        List<Path> files = Arrays.stream(chooser.getSelectedFiles()).map(File::toPath).toList();
        if (!prepareAttaching())
            return;
        UserId user = shownUser;
        FullGuid id = draftId;
        actions.status("Copying the attached files\u2026");
        // copying large files takes a while
        runBusy("Copying\u2026", () -> {
            for (Path file : files)
                actions.device.drafts.addFile(user, id, file);
            return null;
        }, ignored -> actions.status("Attached " + files.size() + (files.size() == 1 ? " file" : " files")),
                error -> actions.reportError("Could not attach the files", error));
    }

    /**
     * Makes sure that the draft is stored. Returns false if this is not possible.
     */
    private boolean prepareAttaching() {
        // the form might have been closed while the dialog was open
        if (!composing || busy || !saveDraft())
            return false;
        return draftId != null || storeDraft(validRecipient(), composeText.getText());
    }

    /** @param draft {@code null} to read it */
    private void refreshFormAttachments(Draft draft) {
        if (draft == null && draftId != null)
            draft = read(unit -> unit.messages.drafts.get(draftId));
        composeAttachments.removeAll();
        if (draft != null) {
            for (DraftAttachment attachment : draft.attachments())
                addAttachment(composeAttachments, switch (attachment.content()) {
                    case FileAttachment file -> file.name() + " (" + Theme.size(file.size()) + ")";
                    case InviteAttachment(FolderInvite invite) -> describe(invite);
                }, removeButton(draft.id(), attachment.id()));
        }
        composeAttachments.revalidate();
        composeAttachments.repaint();
    }

    private JButton removeButton(FullGuid draft, FullGuid attachment) {
        JButton button = Theme.ghostButton("Remove");
        button.setName("removeAttachment");
        button.setEnabled(!busy);
        button.addActionListener(event -> {
            try {
                // the resulting change event refreshes the page
                modify(unit -> {
                    unit.messages.drafts.removeAttachment(draft, attachment);
                    return null;
                });
            } catch (RuntimeException error) {
                actions.reportError("Could not remove the attachment", error);
            }
        });
        return button;
    }

    /**
     * Runs a task using the draft in the background, and prevents changes in the
     * form in the meantime.
     */
    private <T> void runBusy(String label, Callable<T> task, Consumer<T> onSuccess, Consumer<Exception> onError) {
        setBusy(true, label);
        runInBackground(task, result -> {
            setBusy(false, "Send");
            onSuccess.accept(result);
            refresh();
        }, error -> {
            setBusy(false, "Send");
            refresh();
            onError.accept(error);
        });
    }

    private void setBusy(boolean busy, String sendLabel) {
        this.busy = busy;
        send.setText(sendLabel);
        for (JComponent component : List.of(send, deleteDraft, composeText, recipient, attachFiles))
            component.setEnabled(!busy);
        refreshFormAttachments(null);
    }

    private void send() {
        // another device could have changed or sent the draft right before
        if (!composing || busy || !refreshForm())
            return;
        UserId to;
        try {
            to = enteredRecipient();
        } catch (RuntimeException error) {
            actions.reportError("Could not send the message", error);
            return;
        }
        String text = composeText.getText().strip();
        if (draftId == null && text.isEmpty()) {
            actions.reportRejection("Could not send the message", SendResult.Reason.EMPTY.text);
            return;
        }
        if (!storeDraft(to, text))
            return;
        composeText.setText(text);
        UserId user = shownUser;
        FullGuid id = draftId;
        // reading large files takes a while
        runBusy("Sending\u2026", () -> actions.device.messages.sendDraft(user, id), result -> sent(user, result),
                error -> actions.reportError("Could not send the message", error));
    }

    private void sent(UserId user, SendResult result) {
        switch (result) {
            case SendResult.Sent(Message message) -> sent(user, message);
            case SendResult.Rejected(SendResult.Reason reason) ->
                actions.reportRejection("Could not send the message", reason.text);
        }
    }

    private void sent(UserId user, Message message) {
        boolean pending = actions.device.read(() -> actions.device.userSyncUnit(user).messages.isPending(message.key()));
        actions.status(pending ? "The message was put into the outbox" : "The message has been delivered");
        // the user might be looking at something else in the meantime
        if (user.equals(shownUser) && composing && message.key().messageId().equals(draftId)) {
            clearForm();
            showFolder(pending ? Folder.OUTBOX : Folder.SENT);
        }
    }

    private void deleteDraft() {
        if (!composing || busy)
            return;
        if (draftId != null || !composeText.getText().isBlank()) {
            if (JOptionPane.showConfirmDialog(actions.frame(), "Delete this draft?", "Delete draft",
                    JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE) != JOptionPane.OK_OPTION)
                return;
        }
        FullGuid id = draftId;
        clearForm();
        detailLayout.show(detail, CARD_EMPTY);
        if (id == null)
            return;
        try {
            modify(unit -> {
                unit.messages.drafts.delete(id);
                return null;
            });
            refresh();
            actions.status("Deleted the draft");
        } catch (RuntimeException error) {
            actions.reportError("Could not delete the draft", error);
        }
    }

    /** The entered recipient, or {@code null} if it is missing or not valid. */
    private UserId validRecipient() {
        try {
            return enteredRecipient();
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private UserId enteredRecipient() {
        Object item = recipient.getEditor().getItem();
        if (item instanceof Recipient entered)
            return entered.userId();
        String text = item == null ? "" : item.toString().strip();
        if (text.isEmpty())
            throw new IllegalArgumentException("Enter a recipient");
        var matches = names.entrySet().stream().filter(entry -> entry.getValue().equals(text)).toList();
        if (matches.size() == 1)
            return matches.get(0).getKey();
        if (matches.size() > 1)
            throw new IllegalArgumentException("There are several contacts named \"" + text
                    + "\": select one of them, or enter the user ID");
        try {
            return UserId.fromBytes(HexFormat.of().parseHex(text));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("\"" + text + "\" is neither a contact with a user ID nor a user ID of "
                    + 2 * UserId.LENGTH + " hex digits", e);
        }
    }

    private void deleteSelected() {
        Row row = selected;
        if (row == null)
            return;
        String question = folder == Folder.OUTBOX
                ? "Delete this message? It has not been delivered yet and will not be sent."
                : "Delete this message?";
        if (JOptionPane.showConfirmDialog(actions.frame(), question, "Delete message", JOptionPane.OK_CANCEL_OPTION,
                JOptionPane.WARNING_MESSAGE) != JOptionPane.OK_OPTION)
            return;
        try {
            modify(unit -> {
                if (folder == Folder.INBOX)
                    unit.messages.deleteInboxMessage(row.key());
                else
                    unit.messages.deleteOutgoingMessage(row.key().messageId());
                return null;
            });
            refresh();
            actions.status("Deleted the message");
        } catch (RuntimeException error) {
            actions.reportError("Could not delete the message", error);
        }
    }

    private String name(UserId userId) {
        return userId == null ? "No recipient"
                : names.getOrDefault(userId, "User " + userId.hex().substring(0, 8));
    }

    private MessageBox messageBox() {
        return folder == Folder.INBOX ? MessageBox.INBOX : MessageBox.OUTGOING;
    }

    /** The first line of the text, or the first attachment if there is no text. */
    private static String snippet(String textPreview, List<Attachment> attachments) {
        String first = attachments.isEmpty() ? "" : "[" + switch (attachments.get(0)) {
            case FileAttachment file -> file.safeName();
            case InviteAttachment _ -> "Invitation";
        } + (attachments.size() > 1 ? ", \u2026" : "") + "]";
        return (textPreview.strip().lines().findFirst().orElse("") + " " + first).strip();
    }

    private static String shorten(String text, int length) {
        return text.length() <= length ? text : text.substring(0, length - 1) + "\u2026";
    }

    /** The time for today, the date otherwise. */
    private static String shortTime(long millis) {
        var time = Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault());
        return time.toLocalDate().equals(LocalDate.now()) ? TIME.format(time) : time.toLocalDate().toString();
    }

    private static String dateTime(long millis) {
        return DATE_TIME.format(Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()));
    }

    /**
     * Reads from the USER sync unit of the current user while holding the device
     * lock.
     */
    private <T> T read(Function<UserSyncUnit, T> reader) {
        UserId user = actions.currentUser();
        return actions.device.read(() -> reader.apply(actions.device.userSyncUnit(user)));
    }

    private <T> T modify(Function<UserSyncUnit, T> modification) {
        UserId user = actions.currentUser();
        return actions.device.modify(() -> modification.apply(actions.device.userSyncUnit(user)));
    }
}
