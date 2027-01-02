package com.github.ruediste.p2psync.message;

import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.Rectangle;
import java.awt.event.ComponentAdapter;
import java.awt.event.ComponentEvent;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;

import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JButton;
import javax.swing.JComboBox;
import javax.swing.JFileChooser;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTextArea;
import javax.swing.Scrollable;
import javax.swing.SwingUtilities;
import javax.swing.border.EmptyBorder;

import com.github.ruediste.p2psync.contact.BlockActions;
import com.github.ruediste.p2psync.contact.BlockedStore.Blocked;
import com.github.ruediste.p2psync.contact.ContactCode;
import com.github.ruediste.p2psync.folder.SharedFolderStore;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.message.ConversationMessage.State;
import com.github.ruediste.p2psync.message.Message.Attachment;
import com.github.ruediste.p2psync.message.Message.FileAttachment;
import com.github.ruediste.p2psync.message.Message.InviteAttachment;
import com.github.ruediste.p2psync.message.Message.UnreadableAttachment;
import com.github.ruediste.p2psync.profile.PersonNames;
import com.github.ruediste.p2psync.profile.PersonNames.Kind;
import com.github.ruediste.p2psync.profile.PersonNames.PersonName;
import com.github.ruediste.p2psync.profile.ProfileActions;
import com.github.ruediste.p2psync.profile.ProfileSyncUnit;
import com.github.ruediste.p2psync.sharing.ReplaceCopyDialog;
import com.github.ruediste.p2psync.sharing.SharedUnitInfo;
import com.github.ruediste.p2psync.sharing.SharedUnitInvitation;
import com.github.ruediste.p2psync.sharing.SharedUnitType;
import com.github.ruediste.p2psync.ui.Background;
import com.github.ruediste.p2psync.ui.Theme;

/**
 * The messages exchanged with a person, the latest at the bottom, and the form for
 * writing another one. Only one page of messages is loaded.
 */
final class ConversationPanel extends JPanel {
    private static final long serialVersionUID = 1L;
    private static final int PAGE_SIZE = 30;
    /** More is only shown on request. */
    private static final int PREVIEW_BYTES = 4000;
    private static final int MAX_SHOWN_TEXT_BYTES = 1024 * 1024;

    /**
     * What is shown, to find out whether anything has changed.
     *
     * @param messages the latest first
     * @param blocked  {@code null} if the person is not blocked
     */
    private record Content(List<ConversationMessage> messages, boolean hasOlder, PersonName name,
            Blocked blocked, Set<SharedUnitInvitation> accepted) {
    }

    private final ProfileActions actions;
    private final BlockActions blockActions;
    final DraftForm form;

    private final JLabel heading = Theme.subheading("");
    private final JLabel notInContacts = Theme.muted("Not in your contacts");
    private final JLabel blocked = Theme.muted("");
    private final JButton changeBlocking = Theme.ghostButton("Change\u2026");
    private final JButton addToContacts = Theme.secondaryButton("Add to contacts");
    private final JButton block = Theme.ghostButton("");
    private final JPanel messages = new MessagesColumn();
    private final JScrollPane scroll = Theme.scroll(messages);

    private ProfileId profile;
    private ProfileId person;
    private Content content;
    /** Whether the latest message is visible, and stays so if another one is added. */
    private boolean atEnd = true;
    /** The value of the scroll bar at the end, to notice a change of the size. */
    private int shownEnd;
    /** The messages before which the pages up to the shown one start. */
    private final Deque<ConversationMessage> pageStarts = new ArrayDeque<>();
    /** The messages whose text is shown completely. */
    private final Set<MessageKey> expanded = new HashSet<>();
    /** The user has selected "Not now" for these. */
    private final Set<MessageKey> postponed = new HashSet<>();

    ConversationPanel(ProfileActions actions) {
        super(new BorderLayout(0, 10));
        this.actions = actions;
        blockActions = new BlockActions(actions);
        form = new DraftForm(actions);
        setOpaque(false);

        heading.setName("conversationHeading");
        heading.putClientProperty("html.disable", true);
        notInContacts.setName("notInContacts");
        notInContacts.setToolTipText("The name was chosen by the sender. Everybody can choose any name.");
        addToContacts.setName("addToContacts");
        addToContacts.addActionListener(event -> addToContacts());
        blocked.setName("personBlocked");
        blocked.setForeground(Theme.DANGER);
        block.setName("blockPerson");
        block.addActionListener(event -> {
            if (content.blocked != null)
                blockActions.unblock(profile, person, content.name.name());
            else
                blockActions.block(profile, person, content.name.name());
        });
        JPanel top = new JPanel(new BorderLayout(8, 0));
        top.setOpaque(false);
        JPanel names = Theme.column();
        names.add(heading);
        names.add(notInContacts);
        top.add(names, BorderLayout.CENTER);
        JPanel buttons = ProfileActions.row(addToContacts, block);
        top.add(buttons, BorderLayout.EAST);
        changeBlocking.setName("changeBlocking");
        changeBlocking.addActionListener(
                event -> blockActions.change(profile, person, content.name.name()));
        top.add(ProfileActions.row(blocked, changeBlocking), BorderLayout.SOUTH);
        add(top, BorderLayout.NORTH);

        messages.setName("messages");
        scroll.setPreferredSize(new Dimension(300, 140));
        scroll.getVerticalScrollBar().setUnitIncrement(16);
        scroll.getViewport().addComponentListener(new ComponentAdapter() {
            @Override
            public void componentResized(ComponentEvent event) {
                messages.revalidate(); // the texts wrap differently
            }
        });
        scroll.getVerticalScrollBar().addAdjustmentListener(event -> scrolled());
        add(scroll, BorderLayout.CENTER);
        add(form, BorderLayout.SOUTH);
    }

    ProfileId person() {
        return person;
    }

    /** Shows the latest messages exchanged with a person. */
    void show(ProfileId profile, ProfileId person) {
        prepare(profile, person);
        form.show(profile, person);
        refresh();
    }

    /** @return whether something could not be saved before and is shown again */
    boolean showUnsaved(ProfileId profile) {
        ProfileId unsaved = form.showUnsaved(profile);
        if (unsaved == null)
            return false;
        prepare(profile, unsaved);
        return true;
    }

    private void prepare(ProfileId profile, ProfileId person) {
        this.profile = profile;
        this.person = person;
        content = null;
        pageStarts.clear();
        expanded.clear();
        postponed.clear();
    }

    /** @return false if the draft could not be saved. The conversation stays open. */
    boolean leave() {
        if (!form.leave())
            return false;
        person = null;
        return true;
    }

    void leaveProfile() {
        form.leaveProfile();
        person = null;
    }

    /** Has to be called when the data of the device or the delivery might have changed. */
    void refresh() {
        if (person == null)
            return;
        form.refresh();
        Content current = load();
        while (current.messages.isEmpty() && !pageStarts.isEmpty()) {
            // all messages of the page have been deleted
            pageStarts.pop();
            current = load();
        }
        if (!current.equals(content)) {
            if (content == null)
                atEnd = true;
            content = current;
            rebuild();
        }
        markRead();
    }

    private Content load() {
        // one more, to find out whether there is another page
        var page = read(unit -> unit.messages.messages(person, pageStarts.peek(), PAGE_SIZE + 1));
        var shown = page.subList(0, Math.min(page.size(), PAGE_SIZE));
        var accepted = new HashSet<SharedUnitInvitation>();
        for (ConversationMessage message : shown) {
            for (Attachment attachment : message.message().attachments()) {
                if (!message.isOutgoing() && attachment instanceof InviteAttachment(var invite)
                        && actions.device.sharedUnits(invite.type()).isAccepted(profile, invite))
                    accepted.add(invite);
            }
        }
        return new Content(shown, page.size() > PAGE_SIZE, read(unit -> new PersonNames(unit).get(person)),
                read(unit -> unit.blocked.get(person)), accepted);
    }

    private void markRead() {
        // the application can be running in the background
        if (!isShowing())
            return;
        var unread = content.messages.stream().filter(message -> message.state() == State.UNREAD).toList();
        if (unread.isEmpty())
            return;
        try {
            // the resulting change event refreshes the page
            modify(unit -> unread.forEach(message -> unit.messages.markRead(message.key())));
        } catch (RuntimeException error) {
            actions.reportError("Could not mark the messages as read", error);
        }
    }

    private void addToContacts() {
        try {
            var contact = actions.device.modify(() -> {
                ProfileSyncUnit unit = actions.device.profileSyncUnit(profile);
                return unit.contacts.add(new ContactCode(person, unit.messages.sentName(person)));
            });
            actions.status("Added contact " + contact.displayName() + ". You can change the name in the contacts.");
        } catch (RuntimeException error) {
            actions.reportError("Could not add the contact", error);
        }
    }

    // ------------------------------------------------------------------
    // Messages
    // ------------------------------------------------------------------

    private void rebuild() {
        heading.setText(content.name.name());
        boolean unknown = content.name.kind() == Kind.NOT_IN_CONTACTS;
        notInContacts.setVisible(unknown);
        addToContacts.setVisible(unknown);
        blocked.setVisible(content.blocked != null);
        changeBlocking.setVisible(content.blocked != null);
        if (content.blocked != null)
            blocked.setText("<html>Blocked. New messages do not arrive.<br>"
                    + BlockActions.describe(content.blocked.informSender()) + ".</html>");
        block.setVisible(content.name.kind() != Kind.MYSELF);
        block.setText(content.blocked != null ? "Unblock" : "Block\u2026");
        messages.removeAll();
        if (content.hasOlder)
            messages.add(pageButton("olderMessages", "Show older messages",
                    () -> pageStarts.push(content.messages.get(content.messages.size() - 1))));
        for (int i = content.messages.size() - 1; i >= 0; i--)
            messages.add(bubble(content.messages.get(i)));
        if (content.messages.isEmpty()) {
            JLabel empty = Theme.muted("No messages yet.");
            empty.setName("conversationEmpty");
            messages.add(empty);
        }
        if (!pageStarts.isEmpty())
            messages.add(pageButton("newerMessages", "Show newer messages", pageStarts::pop));
        revalidate();
        repaint();
    }

    private JButton pageButton(String name, String text, Runnable change) {
        JButton button = Theme.ghostButton(text);
        button.setName(name);
        button.addActionListener(event -> {
            change.run();
            content = null;
            refresh();
        });
        return button;
    }

    /**
     * Keeps the latest message visible if the messages or the size of the view change,
     * unless the user has scrolled up.
     */
    private void scrolled() {
        var bar = scroll.getVerticalScrollBar();
        int end = bar.getMaximum() - bar.getVisibleAmount();
        if (end == shownEnd)
            atEnd = bar.getValue() >= end - 20;
        else {
            shownEnd = end;
            if (atEnd)
                SwingUtilities.invokeLater(() -> bar.setValue(bar.getMaximum()));
        }
    }

    private JPanel bubble(ConversationMessage message) {
        Theme.RoundedPanel bubble = Theme.card(message.isOutgoing() ? Theme.GREEN_SOFT : Color.WHITE);
        bubble.setName("message");
        bubble.setBorder(new EmptyBorder(8, 12, 6, 12));
        addText(bubble, message);
        for (Attachment attachment : message.message().attachments()) {
            switch (attachment) {
                case FileAttachment file -> {
                    bubble.add(MessageTexts.attachmentRow(MessageTexts.describe(file)));
                    bubble.add(ProfileActions.row(
                            saveButton("saveAttachment", message, file.part(), file.safeName()),
                            saveToFolderButton(message, file)));
                }
                case InviteAttachment(SharedUnitInvitation invite) -> addInvite(bubble, message, invite);
                case UnreadableAttachment unreadable ->
                    bubble.add(MessageTexts.attachmentRow(MessageTexts.describe(unreadable)));
            }
        }
        JLabel status = Theme.muted(status(message));
        status.setName("messageStatus");
        JButton delete = Theme.ghostButton("Delete\u2026");
        delete.setName("deleteMessage");
        delete.addActionListener(event -> delete(message));
        if (message.state() == State.WAITING) {
            bubble.add(status);
            bubble.add(ProfileActions.row(detailsButton(message), delete));
        } else if (message.state() == State.NOT_DELIVERED) {
            var notDelivered = new JTextArea(status(message));
            notDelivered.setName("messageStatus");
            wrap(notDelivered);
            notDelivered.setFont(status.getFont());
            notDelivered.setForeground(Theme.DANGER);
            notDelivered.setBorder(new EmptyBorder(0, 0, 4, 0));
            JButton again = Theme.ghostButton("Send again");
            again.setName("sendAgain");
            again.addActionListener(event -> sendAgain(message));
            bubble.add(notDelivered);
            bubble.add(ProfileActions.row(again, delete));
        } else
            bubble.add(ProfileActions.row(status, delete));

        JPanel indented = new JPanel(new BorderLayout());
        indented.setOpaque(false);
        indented.setBorder(message.isOutgoing() ? new EmptyBorder(0, 60, 8, 0) : new EmptyBorder(0, 0, 8, 60));
        indented.setAlignmentX(LEFT_ALIGNMENT);
        indented.add(bubble);
        return indented;
    }

    private String status(ConversationMessage message) {
        String time = MessageTexts.shortTime(message.timeMillis());
        return switch (message.state()) {
            case UNREAD, READ -> time;
            case WAITING -> time + "  waiting for " + content.name.name() + "'s device";
            case NOT_DELIVERED -> time + "  " + MessageTexts.notDelivered(content.name.name());
            case DELIVERED -> content.name.kind() == Kind.MYSELF ? time : time + "  delivered";
        };
    }

    private JButton detailsButton(ConversationMessage message) {
        JButton details = Theme.ghostButton("Details\u2026");
        details.setName("messageDetails");
        details.addActionListener(event -> {
            var delivery = actions.device.messageDelivery();
            var status = delivery == null ? null : delivery.status(message.message());
            String text = "Written " + MessageTexts.dateTime(message.timeMillis()) + ", not delivered yet.\n"
                    + "Devices exchange messages when they are in the same network at the same time.";
            if (status != null)
                text += "\n\nLast attempt: " + status.lastError() + "\nNext attempt at "
                        + MessageTexts.shortTime(status.nextAttempt().toEpochMilli())
                        + ", or when another device is found.";
            JOptionPane.showMessageDialog(actions.frame(), text, "Message", JOptionPane.INFORMATION_MESSAGE);
        });
        return details;
    }

    private void sendAgain(ConversationMessage message) {
        try {
            // the content is shared with the existing message, so this does not take long
            switch (actions.device.messages.sendAgain(message.key())) {
                case SendResult.Sent(Message sent) -> actions.status(MessageTexts.sentStatus(
                        read(unit -> unit.messages.outgoingState(sent.key())), content.name.name()));
                case SendResult.Rejected(SendResult.Reason reason) ->
                    actions.reportRejection("Could not send the message", reason.text);
            }
        } catch (RuntimeException error) {
            actions.reportError("Could not send the message", error);
        }
    }

    private static void wrap(JTextArea area) {
        area.setEditable(false);
        area.setOpaque(false);
        area.setLineWrap(true);
        area.setWrapStyleWord(true);
    }

    private void addText(JPanel bubble, ConversationMessage message) {
        long length = message.message().text().length();
        boolean all = expanded.contains(message.key());
        int shown = all ? MAX_SHOWN_TEXT_BYTES : PREVIEW_BYTES;
        String text;
        try {
            text = new String(read(unit -> unit.messages.readContent(message.box(), message.key(), Message.TEXT_PART,
                    0, shown)), StandardCharsets.UTF_8);
        } catch (RuntimeException error) {
            text = "Could not read the text: " + error.getMessage();
        }
        if (!text.isEmpty()) {
            var area = new JTextArea(length > shown ? text + "\u2026" : text);
            area.setName("messageText");
            wrap(area);
            area.setFont(Theme.BODY);
            area.setForeground(Theme.INK);
            area.setBorder(new EmptyBorder(0, 0, 4, 0));
            bubble.add(area);
        }
        if (length <= shown)
            return;
        if (all)
            bubble.add(MessageTexts.attachmentRow("Text shortened (" + Theme.size(length) + ")",
                    saveButton("saveText", message, Message.TEXT_PART, "message.txt")));
        else {
            JButton more = Theme.ghostButton("Show the whole text");
            more.setName("showWholeText");
            more.addActionListener(event -> {
                expanded.add(message.key());
                rebuild();
            });
            bubble.add(more);
        }
    }

    private void addInvite(JPanel bubble, ConversationMessage message, SharedUnitInvitation invite) {
        JTextArea text = new JTextArea(message.isOutgoing()
                ? MessageTexts.describeSent(invite, content.name.name())
                : MessageTexts.describeReceived(invite, content.name.name()));
        text.setName("invitation");
        text.setEditable(false);
        text.setOpaque(false);
        text.setLineWrap(true);
        text.setWrapStyleWord(true);
        text.setFont(Theme.BODY.deriveFont(Font.BOLD));
        text.setForeground(Theme.INK);
        text.setBorder(new EmptyBorder(2, 0, 4, 0));
        bubble.add(text);
        if (message.isOutgoing())
            return;
        boolean accepted = content.accepted.contains(invite);
        JButton join = Theme.primaryButton(accepted ? "Joined" : "Join " + MessageTexts.noun(invite));
        join.setName("joinFolder");
        join.setEnabled(!accepted);
        join.addActionListener(event -> join(invite));
        JButton notNow = Theme.secondaryButton("Not now");
        notNow.setName("notNow");
        notNow.setVisible(!accepted && !postponed.contains(message.key()));
        notNow.addActionListener(event -> {
            postponed.add(message.key());
            notNow.setVisible(false);
            if (invite.type() == SharedUnitType.ALBUM)
                actions.device.albums.postponeInvitation(profile, invite.folder());
            actions.status("You can join the " + MessageTexts.noun(invite) + " later in this conversation.");
        });
        bubble.add(ProfileActions.row(join, notNow));
        bubble.add(Box.createVerticalStrut(4));
    }

    private void join(SharedUnitInvitation invite) {
        var service = actions.device.sharedUnits(invite.type());
        try {
            if (service.needsReplacementConfirmation(invite.folder())) {
                if (!ReplaceCopyDialog.confirm(actions.frame(), invite.type(), invite.safeLabel()))
                    return;
                service.replaceCopy(invite.folder());
            }
            service.accept(profile, invite);
            refresh();
            actions.status("Joining the " + MessageTexts.noun(invite) + " " + invite.safeLabel());
        } catch (RuntimeException error) {
            actions.reportError("Could not join the " + MessageTexts.noun(invite), error);
        }
    }

    private void delete(ConversationMessage message) {
        String question = message.state() == State.WAITING
                ? "Delete this message? It has not been delivered yet and will not be sent."
                : message.state() == State.NOT_DELIVERED ? "Delete this message? It has not been delivered."
                : content.name.kind() == Kind.MYSELF ? "Delete this message?"
                        : "Delete this message from your devices? " + content.name.name() + " keeps it.";
        if (JOptionPane.showConfirmDialog(actions.frame(), question, "Delete message", JOptionPane.OK_CANCEL_OPTION,
                JOptionPane.WARNING_MESSAGE) != JOptionPane.OK_OPTION)
            return;
        try {
            modify(unit -> {
                if (message.isOutgoing())
                    unit.messages.deleteOutgoingMessage(message.key().messageId());
                else
                    unit.messages.deleteInboxMessage(message.key());
            });
            refresh();
            actions.status("Deleted the message");
        } catch (RuntimeException error) {
            actions.reportError("Could not delete the message", error);
        }
    }

    // ------------------------------------------------------------------
    // Saving attachments
    // ------------------------------------------------------------------

    private JButton saveButton(String name, ConversationMessage message, int part, String fileName) {
        JButton button = Theme.ghostButton("Save\u2026");
        button.setName(name);
        button.addActionListener(event -> saveContent(message, part, fileName));
        return button;
    }

    private JButton saveToFolderButton(ConversationMessage message, FileAttachment file) {
        JButton button = Theme.ghostButton("Save to folder\u2026");
        button.setName("saveToFolder");
        button.addActionListener(event -> saveToFolder(message, file));
        return button;
    }

    /** Saves an attachment in the root directory of a shared folder. */
    private void saveToFolder(ConversationMessage message, FileAttachment file) {
        ProfileId owner = profile;
        var folders = actions.device.folders.list(owner).stream().filter(SharedUnitInfo::writable).toList();
        if (folders.isEmpty()) {
            actions.reportRejection("Could not save the attachment",
                    "There is no folder on this computer which you can change");
            return;
        }
        var choice = new JComboBox<>(folders.stream().map(SharedUnitInfo::label).toArray(String[]::new));
        choice.setName("targetFolder");
        if (JOptionPane.showConfirmDialog(actions.frame(), choice, "Save to folder", JOptionPane.OK_CANCEL_OPTION,
                JOptionPane.PLAIN_MESSAGE) != JOptionPane.OK_OPTION)
            return;
        var folder = folders.get(choice.getSelectedIndex());
        try {
            actions.device.folders.saveAttachment(owner, message.box(), message.key(), file, folder.id(),
                    SharedFolderStore.ROOT);
            actions.status("Saved to the folder " + folder.label());
        } catch (RuntimeException error) {
            actions.reportError("Could not save the attachment", error);
        }
    }

    private void saveContent(ConversationMessage message, int part, String fileName) {
        ProfileId owner = profile;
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
        Background.run(() -> {
            actions.device.messages.saveContent(owner, message.box(), message.key(), part, path);
            return path;
        }, saved -> actions.status("Saved " + saved),
                error -> actions.reportError("Could not save " + path, error));
    }

    private <T> T read(Function<ProfileSyncUnit, T> reader) {
        return actions.device.read(() -> reader.apply(actions.device.profileSyncUnit(profile)));
    }

    private void modify(Consumer<ProfileSyncUnit> modification) {
        actions.device.modify(() -> modification.accept(actions.device.profileSyncUnit(profile)));
    }

    /**
     * Has the width of the viewport, and calculates the height of the texts for this
     * width.
     */
    private static final class MessagesColumn extends JPanel implements Scrollable {
        private static final long serialVersionUID = 1L;

        MessagesColumn() {
            setLayout(new BoxLayout(this, BoxLayout.Y_AXIS));
            setBackground(Theme.PAPER);
            setBorder(new EmptyBorder(8, 8, 8, 8));
        }

        @Override
        public Dimension getPreferredSize() {
            if (getParent() != null && getParent().getWidth() > 0) {
                for (Component child : getComponents())
                    wrapTexts(child, getParent().getWidth() - 16);
            }
            return super.getPreferredSize();
        }

        /** The preferred height of a text area is only correct once its width is known. */
        private static void wrapTexts(Component component, int width) {
            if (component instanceof JTextArea area) {
                if (area.getWidth() != width)
                    area.setSize(width, Short.MAX_VALUE);
            } else if (component instanceof JPanel panel) {
                var insets = panel.getInsets();
                for (Component child : panel.getComponents())
                    wrapTexts(child, width - insets.left - insets.right);
            }
        }

        @Override
        public Dimension getPreferredScrollableViewportSize() {
            return getPreferredSize();
        }

        @Override
        public int getScrollableUnitIncrement(Rectangle visibleRect, int orientation, int direction) {
            return 16;
        }

        @Override
        public int getScrollableBlockIncrement(Rectangle visibleRect, int orientation, int direction) {
            return visibleRect.height;
        }

        @Override
        public boolean getScrollableTracksViewportWidth() {
            return true;
        }

        @Override
        public boolean getScrollableTracksViewportHeight() {
            return false;
        }
    }
}
