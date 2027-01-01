package com.github.ruediste.p2psync.message;

import java.awt.BorderLayout;
import java.io.File;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.concurrent.Callable;
import java.util.function.Consumer;

import javax.swing.Box;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JFileChooser;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JTextArea;
import javax.swing.SwingUtilities;
import javax.swing.Timer;

import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.message.Draft.DraftAttachment;
import com.github.ruediste.p2psync.message.Message.FileAttachment;
import com.github.ruediste.p2psync.message.Message.InviteAttachment;
import com.github.ruediste.p2psync.message.Message.UnreadableAttachment;
import com.github.ruediste.p2psync.profile.PersonNames;
import com.github.ruediste.p2psync.profile.ProfileActions;
import com.github.ruediste.p2psync.profile.ProfileSyncUnit;
import com.github.ruediste.p2psync.ui.Background;
import com.github.ruediste.p2psync.ui.Theme;

/**
 * The field for writing a message in a conversation. It edits the draft for the
 * person, which is saved when leaving the conversation, and regularly while there
 * are changes.
 *
 * <p>
 * Another device can change the draft. The user is told in this case, and text which
 * has not been saved yet is never replaced:
 * <ul>
 * <li>If the text was changed, the new one is shown, unless there is unsaved text.
 * This replaces the other text when it is saved.</li>
 * <li>If the draft was sent or deleted, the field is cleared, unless there is unsaved
 * text. This is kept as a new draft, without the attachments.</li>
 * <li>A draft is not sent if such a change has not been shown yet, so the user can
 * have a look at it first.</li>
 * </ul>
 */
final class DraftForm extends JPanel {
    private static final long serialVersionUID = 1L;
    /** System property to save drafts more often in tests. */
    static final String SAVE_INTERVAL_PROPERTY = "p2psync.draftSaveIntervalMillis";
    private static final int SAVE_INTERVAL_MILLIS = 30_000;

    /**
     * What could not be saved when another profile was selected.
     *
     * @param savedText see {@link DraftForm#savedText}, also for the following
     */
    private record Unsaved(ProfileId person, FullGuid draftId, String text, String savedText, long savedChangedAt) {
    }

    private final ProfileActions actions;
    /** Tells what another device has done with the draft. */
    private final JLabel notice = Theme.muted("");
    private final JTextArea text = Theme.textArea(3, 10);
    private final JPanel attachments = Theme.column();
    private final JButton attach = Theme.secondaryButton("Attach files\u2026");
    private final JButton send = Theme.primaryButton("Send");
    private final JButton delete = Theme.ghostButton("Delete draft\u2026");

    private ProfileId profile;
    /** The recipient, {@code null} if no conversation is shown. */
    private ProfileId person;
    /** {@code null} if the draft has not been stored yet. */
    private FullGuid draftId;
    /**
     * The state of the draft when it was last read or saved, to find out what changed
     * since.
     */
    private String savedText = "";
    private long savedChangedAt;
    /** Shown again when the profile is selected again. */
    private final Map<ProfileId, Unsaved> unsaved = new HashMap<>();
    /** Set while files are copied or the draft is sent. */
    private boolean busy;
    private final Timer saveTimer = new Timer(Integer.getInteger(SAVE_INTERVAL_PROPERTY, SAVE_INTERVAL_MILLIS),
            event -> save());

    DraftForm(ProfileActions actions) {
        super(new BorderLayout(0, 6));
        this.actions = actions;
        setOpaque(false);
        notice.setName("draftNotice");
        notice.setForeground(Theme.DANGER);
        notice.setVisible(false);
        text.setName("composeText");
        text.getAccessibleContext().setAccessibleName("Message");
        attachments.setName("composeAttachments");
        attach.setName("attachFiles");
        attach.addActionListener(event -> attachFiles());
        send.setName("sendMessage");
        send.addActionListener(event -> send());
        delete.setName("deleteDraft");
        delete.addActionListener(event -> deleteDraft());
        add(notice, BorderLayout.NORTH);
        add(Theme.scroll(text), BorderLayout.CENTER);
        JPanel bottom = Theme.column();
        attachments.setAlignmentX(LEFT_ALIGNMENT);
        bottom.add(attachments);
        bottom.add(ProfileActions.row(send, attach, delete));
        bottom.getComponent(1).setName("composeButtons");
        ((JComponent) bottom.getComponent(1)).setAlignmentX(LEFT_ALIGNMENT);
        add(bottom, BorderLayout.SOUTH);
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

    // ------------------------------------------------------------------
    // Showing and leaving
    // ------------------------------------------------------------------

    /** Shows the draft for a person. {@link #leave()} must have been called before. */
    void show(ProfileId profile, ProfileId person) {
        this.profile = profile;
        this.person = person;
        showStored(latest());
        refreshAttachments();
        SwingUtilities.invokeLater(text::requestFocusInWindow);
    }

    private void showStored(Draft draft) {
        draftId = draft == null ? null : draft.id();
        savedText = draft == null ? "" : actions.device.drafts.text(profile, draftId);
        savedChangedAt = draft == null ? 0 : draft.changedAtMillis();
        text.setText(savedText);
    }

    /**
     * Shows what could not be saved when leaving the profile, if there is any.
     *
     * @return the person of the conversation, {@code null} if everything was saved
     */
    ProfileId showUnsaved(ProfileId profile) {
        Unsaved form = unsaved.remove(profile);
        if (form == null)
            return null;
        this.profile = profile;
        person = form.person;
        draftId = form.draftId;
        text.setText(form.text);
        savedText = form.savedText;
        savedChangedAt = form.savedChangedAt;
        refreshAttachments();
        return person;
    }

    /**
     * Saves the draft and clears the form. A draft without text and attachments is
     * deleted.
     *
     * @return false if the draft could not be saved. The form is still shown in this
     *         case, so the user does not lose the content.
     */
    boolean leave() {
        if (person == null)
            return true;
        // the profile might have been removed
        if (!actions.device.read(() -> actions.device.findProfileSyncUnit(profile) != null)) {
            clear();
            return true;
        }
        if (!save())
            return false;
        if (draftId != null && !busy && text.getText().isBlank()) {
            FullGuid id = draftId;
            try {
                modify(unit -> {
                    Draft draft = unit.messages.drafts.get(id);
                    if (draft != null && draft.attachments().isEmpty())
                        unit.messages.drafts.delete(id);
                });
            } catch (RuntimeException error) {
                actions.reportError("Could not delete the empty draft", error);
            }
        }
        clear();
        return true;
    }

    /** Leaves the profile. What could not be saved is shown when returning to it. */
    void leaveProfile() {
        if (leave())
            return;
        unsaved.put(profile, new Unsaved(person, draftId, text.getText(), savedText, savedChangedAt));
        clear();
    }

    private void clear() {
        person = null;
        clearDraft();
    }

    private void clearDraft() {
        draftId = null;
        savedText = "";
        savedChangedAt = 0;
        text.setText("");
        notice.setVisible(false);
    }

    private void showNotice(String message) {
        notice.setText("<html><div>" + Theme.escape(message) + "</div></html>");
        notice.setVisible(true);
        actions.status(message);
    }

    // ------------------------------------------------------------------
    // Saving
    // ------------------------------------------------------------------

    /**
     * Stores the changes, creating the draft if necessary.
     *
     * @return whether the draft is up to date
     */
    boolean save() {
        if (person == null || busy)
            return true;
        String current = text.getText();
        if (current.equals(savedText) || draftId == null && current.isBlank())
            return true;
        return store(current);
    }

    private boolean store(String current) {
        try {
            if (draftId == null)
                draftId = actions.device.drafts.create(profile, person, current);
            else
                actions.device.drafts.update(profile, draftId, current);
            savedText = current;
            // the resulting change event refreshes the page
            return true;
        } catch (NoSuchElementException e) {
            keepAsNewDraft();
            return store(current);
        } catch (RuntimeException error) {
            actions.reportError("Could not save the draft", error);
            return false;
        }
    }

    /**
     * Turns the content into a new draft after another device has sent or deleted the
     * draft.
     */
    private void keepAsNewDraft() {
        showNotice("This draft was " + removedReason() + " on another device. What you have written since is kept "
                + "as a new draft, without the attachments.");
        draftId = null;
        savedText = "";
        savedChangedAt = 0;
        refreshAttachments();
    }

    private String removedReason() {
        var key = new MessageKey(profile, draftId);
        return actions.device.read(() -> actions.device.profileSyncUnit(profile).messages
                .contains(MessageBox.OUTGOING, key)) ? "sent" : "deleted";
    }

    /**
     * Updates the form after the draft might have been changed, possibly by another
     * device.
     *
     * @return false if the user should have a look at it before the draft is sent
     */
    boolean refresh() {
        if (person == null || busy)
            return true;
        if (draftId == null) {
            if (!text.getText().isBlank())
                return true;
            Draft added = latest();
            if (added != null) {
                showStored(added);
                refreshAttachments();
            }
            return added == null;
        }
        Draft draft = stored();
        if (draft == null) {
            String current = text.getText();
            if (current.equals(savedText) || current.isBlank()) {
                String reason = removedReason();
                clearDraft();
                refreshAttachments();
                actions.status("The draft was " + reason + " on another device");
            } else
                keepAsNewDraft();
            return false;
        }
        refreshAttachments();
        if (draft.changedAtMillis() == savedChangedAt)
            return true;
        boolean unchanged = true;
        savedChangedAt = draft.changedAtMillis();
        String stored = actions.device.drafts.text(profile, draftId);
        if (!stored.equals(savedText) && !stored.equals(text.getText())) {
            unchanged = false;
            if (text.getText().equals(savedText)) {
                text.setText(stored);
                showNotice("The text was changed on another device.");
            } else
                // the entered text wins, as it is saved later
                showNotice("The text was also changed on another device. Yours replaces it when the draft is saved.");
        }
        savedText = stored;
        return unchanged;
    }

    private Draft latest() {
        return actions.device.read(() -> actions.device.profileSyncUnit(profile).messages.drafts.latest(person));
    }

    private Draft stored() {
        return draftId == null ? null
                : actions.device.read(() -> actions.device.profileSyncUnit(profile).messages.drafts.get(draftId));
    }

    private void modify(Consumer<ProfileSyncUnit> modification) {
        actions.device.modify(() -> modification.accept(actions.device.profileSyncUnit(profile)));
    }

    // ------------------------------------------------------------------
    // Attachments
    // ------------------------------------------------------------------

    private void refreshAttachments() {
        Draft draft = person == null ? null : stored();
        attachments.removeAll();
        if (draft != null) {
            for (DraftAttachment attachment : draft.attachments())
                attachments.add(MessageTexts.attachmentRow(switch (attachment.content()) {
                    case FileAttachment file -> MessageTexts.describe(file);
                    case InviteAttachment(var invite) -> "Invitation to the folder " + invite.safeLabel();
                    case UnreadableAttachment unreadable -> MessageTexts.describe(unreadable);
                }, removeButton(draft.id(), attachment.id())));
        }
        delete.setVisible(draft != null);
        revalidate();
        repaint();
    }

    private JButton removeButton(FullGuid draft, FullGuid attachment) {
        JButton button = Theme.ghostButton("Remove");
        button.setName("removeAttachment");
        button.setEnabled(!busy);
        button.addActionListener(event -> {
            try {
                // the resulting change event refreshes the page
                modify(unit -> unit.messages.drafts.removeAttachment(draft, attachment));
            } catch (RuntimeException error) {
                actions.reportError("Could not remove the attachment", error);
            }
        });
        return button;
    }

    private void attachFiles() {
        JFileChooser chooser = new JFileChooser();
        chooser.setDialogTitle("Attach files");
        chooser.setMultiSelectionEnabled(true);
        ProfileId recipient = person;
        if (chooser.showOpenDialog(actions.frame()) != JFileChooser.APPROVE_OPTION)
            return;
        List<Path> files = Arrays.stream(chooser.getSelectedFiles()).map(File::toPath).toList();
        // the conversation might have been left while the dialog was open
        if (recipient == null || !recipient.equals(person) || busy || !save()
                || draftId == null && !store(text.getText()))
            return;
        ProfileId owner = profile;
        FullGuid id = draftId;
        actions.status("Copying the attached files\u2026");
        // copying large files takes a while
        runBusy("Copying\u2026", () -> {
            for (Path file : files)
                actions.device.drafts.addFile(owner, id, file);
            return null;
        }, ignored -> actions.status("Attached " + files.size() + (files.size() == 1 ? " file" : " files")),
                error -> actions.reportError("Could not attach the files", error));
    }

    // ------------------------------------------------------------------
    // Sending and deleting
    // ------------------------------------------------------------------

    /** Runs a task using the draft, and prevents changes in the meantime. */
    private <T> void runBusy(String label, Callable<T> task, Consumer<T> onSuccess, Consumer<Exception> onError) {
        setBusy(true, label);
        Background.run(task, result -> {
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
        for (JComponent component : List.of(send, delete, text, attach))
            component.setEnabled(!busy);
        refreshAttachments();
    }

    private void send() {
        // another device could have changed or sent the draft right before
        if (person == null || busy || !refresh())
            return;
        String current = text.getText().strip();
        if (draftId == null && current.isEmpty()) {
            actions.reportRejection("Could not send the message", SendResult.Reason.EMPTY.text);
            return;
        }
        if (!store(current))
            return;
        text.setText(current);
        ProfileId owner = profile;
        FullGuid id = draftId;
        // reading large files takes a while
        runBusy("Sending\u2026", () -> actions.device.messages.sendDraft(owner, id), result -> sent(owner, result),
                error -> actions.reportError("Could not send the message", error));
    }

    private void sent(ProfileId owner, SendResult result) {
        switch (result) {
            case SendResult.Sent(Message message) -> {
                actions.status(actions.device.read(() -> {
                    var unit = actions.device.profileSyncUnit(owner);
                    return MessageTexts.sentStatus(unit.messages.outgoingState(message.key()),
                            new PersonNames(unit).get(message.recipient()).name());
                }));
                // the user might be looking at something else in the meantime
                if (owner.equals(profile) && message.key().messageId().equals(draftId)) {
                    clearDraft();
                    refreshAttachments();
                }
            }
            case SendResult.Rejected(SendResult.Reason reason) ->
                actions.reportRejection("Could not send the message", reason.text);
        }
    }

    private void deleteDraft() {
        if (person == null || busy || JOptionPane.showConfirmDialog(actions.frame(), "Delete this draft?",
                "Delete draft", JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE) != JOptionPane.OK_OPTION)
            return;
        FullGuid id = draftId;
        clearDraft();
        if (id == null)
            return;
        try {
            modify(unit -> unit.messages.drafts.delete(id));
            refreshAttachments();
            actions.status("Deleted the draft");
        } catch (RuntimeException error) {
            actions.reportError("Could not delete the draft", error);
        }
    }
}
