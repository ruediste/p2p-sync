package com.github.ruediste.p2psync.message;

import java.awt.BorderLayout;
import java.awt.Dimension;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.FormatStyle;
import java.util.List;

import javax.swing.Box;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JPanel;

import com.github.ruediste.p2psync.message.ConversationMessage.State;
import com.github.ruediste.p2psync.message.Message.Attachment;
import com.github.ruediste.p2psync.message.Message.FileAttachment;
import com.github.ruediste.p2psync.message.Message.InviteAttachment;
import com.github.ruediste.p2psync.message.Message.UnreadableAttachment;
import com.github.ruediste.p2psync.profile.ProfileActions;
import com.github.ruediste.p2psync.sharing.SharedUnitInvitation;
import com.github.ruediste.p2psync.ui.Theme;

/** How messages, drafts and their attachments are described. */
final class MessageTexts {
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT);
    private static final DateTimeFormatter DATE_TIME = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM,
            FormatStyle.SHORT);

    private MessageTexts() {
    }

    /** The first line of the text, and the first attachment. */
    static String snippet(String textPreview, List<Attachment> attachments) {
        String first = attachments.isEmpty() ? "" : "[" + switch (attachments.get(0)) {
            case FileAttachment file -> file.safeName();
            case InviteAttachment _ -> "Invitation";
            case UnreadableAttachment _ -> "Attachment";
        } + (attachments.size() > 1 ? ", \u2026" : "") + "]";
        return (textPreview.strip().lines().findFirst().orElse("") + " " + first).strip();
    }

    static String shorten(String text, int length) {
        return text.length() <= length ? text : text.substring(0, length - 1) + "\u2026";
    }

    /** The time for today, the date otherwise. */
    static String shortTime(long millis) {
        var time = Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault());
        return time.toLocalDate().equals(LocalDate.now()) ? TIME.format(time) : time.toLocalDate().toString();
    }

    static String dateTime(long millis) {
        return DATE_TIME.format(Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()));
    }

    /** Why an attachment cannot be shown. */
    static String describe(UnreadableAttachment attachment) {
        return attachment.outdated() ? "Update the app to open this attachment" : "This attachment is damaged";
    }

    static String describe(FileAttachment file) {
        return file.safeName() + " (" + Theme.size(file.size()) + ")";
    }

    /** @param person the name of the recipient */
    static String describeSent(SharedUnitInvitation invite, String person) {
        return "Invitation to the " + noun(invite) + " " + invite.safeLabel() + ". " + person + " "
                + invite.role().description(invite.type()) + ".";
    }

    /** @param person the name of the sender */
    static String describeReceived(SharedUnitInvitation invite, String person) {
        return person + " invites you to the " + noun(invite) + " " + invite.safeLabel() + ". You "
                + invite.role().description(invite.type()) + ".";
    }

    /** Such as "folder". */
    static String noun(SharedUnitInvitation invite) {
        return switch (invite.type()) {
            case FOLDER -> "folder";
            case ALBUM -> "album";
        };
    }

    /** A line with the description and the buttons of an attachment. */
    static JComponent attachmentRow(String description, JButton... buttons) {
        JLabel label = new JLabel();
        // the text can come from another profile
        label.putClientProperty("html.disable", true);
        label.setText(description);
        label.setToolTipText(null);
        label.setFont(Theme.BODY);
        label.setForeground(Theme.INK);
        label.setName("attachment");
        // the label is shortened if there is not enough space
        JPanel row = new JPanel(new BorderLayout(8, 0));
        row.setOpaque(false);
        row.add(label, BorderLayout.CENTER);
        row.add(ProfileActions.row(buttons), BorderLayout.EAST);
        row.setMaximumSize(new Dimension(Integer.MAX_VALUE, row.getPreferredSize().height));
        row.setAlignmentX(0);
        JPanel result = Theme.column();
        result.setAlignmentX(0);
        result.add(row);
        result.add(Box.createVerticalStrut(4));
        return result;
    }

    /** The person has blocked the owner, and wants them to know. */
    static String notDelivered(String name) {
        return "Not delivered. " + name + " has blocked you.";
    }

    /** Shown after sending a message. */
    static String sentStatus(State state, String name) {
        return switch (state) {
            case WAITING -> "The message is sent when a device of " + name + " is found";
            case NOT_DELIVERED -> notDelivered(name);
            case null, default -> "The message has been delivered";
        };
    }
}
