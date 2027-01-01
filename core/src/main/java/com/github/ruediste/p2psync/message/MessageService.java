package com.github.ruediste.p2psync.message;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.message.Draft.DraftAttachment;
import com.github.ruediste.p2psync.message.SendResult.Reason;
import com.github.ruediste.p2psync.message.SendResult.Rejected;
import com.github.ruediste.p2psync.profile.ProfileNames;
import com.github.ruediste.p2psync.proto.Message.MessageAttachmentProto;
import com.github.ruediste.p2psync.proto.Message.MessageProto;
import com.github.ruediste.p2psync.util.Event;
import com.google.protobuf.ByteString;

/**
 * Sends the messages of the profiles of a device and saves their content to files,
 * see {@code doc/messages.md}. Drafts are written using {@link DraftService}.
 * None of the methods may be called while holding the device lock.
 *
 * <p>
 * Used by:
 * <ul>
 * <li>{@link MessagesPage}, when the user sends a draft or saves an
 * attachment</li>
 * <li>{@link MessageDeliveryAppCtrl}, which listens to {@link #messageSent} to
 * deliver the message to other devices. The controller is not known here.</li>
 * </ul>
 * Uses:
 * <ul>
 * <li>{@link MessageStore} of the sender to read the draft and to put the
 * message into the outbox, and that of any profile to read the content to be
 * saved</li>
 * <li>{@link PartialMessageService} for the copy of the text which is
 * signed</li>
 * <li>{@link MessageSignatures} to sign the message</li>
 * <li>{@link MessageReceptionService} to hand over the message if the recipient
 * is a profile of this device</li>
 * <li>{@link Device} for the device lock and the key of the sender</li>
 * </ul>
 */
public final class MessageService {
    private final Device device;
    private final PartialMessageService partialMessages;
    private final MessageReceptionService reception;
    /**
     * Triggered after a draft was sent, on the sending thread. The listeners must
     * not block.
     */
    final Event<Message> messageSent = new Event<>();
    /**
     * Triggered when this device learns that the recipient has blocked the sender, so the
     * message is not going to be delivered. Only once for each message, and on a single
     * device of the sender. Called on the delivering thread, the listeners must not block.
     */
    public final Event<Message> messageRejected;

    public MessageService(Device device, PartialMessageService partialMessages, MessageReceptionService reception) {
        this.device = device;
        this.partialMessages = partialMessages;
        this.reception = reception;
        messageRejected = reception.messageRejected;
    }

    /**
     * Sends a draft, which is removed. The message gets the id of the draft. If the
     * recipient is hosted on this device as well, the message is delivered
     * immediately. Otherwise, or if that fails, it is delivered in the background
     * while the network is running.
     *
     * @throws IllegalStateException if the sender has been removed
     */
    public SendResult sendDraft(ProfileId sender, FullGuid draftId) {
        MessageKey partial = partialMessages.nextKey(sender);
        SendResult result;
        try {
            result = signAndSend(sender, draftId, partial);
            if (result instanceof Rejected)
                partialMessages.discard(sender, partial);
        } catch (RuntimeException e) {
            partialMessages.discard(sender, partial, e);
            throw e;
        }
        if (result instanceof SendResult.Sent sent) {
            reception.receiveLocally(sent.message());
            messageSent.trigger(sent.message());
        }
        return result;
    }

    /**
     * Sends a copy of a message which was not delivered, as a new message. The existing one
     * remains. It does not matter whether there is a draft for the person.
     *
     * @throws NoSuchElementException if the message does not exist anymore
     */
    public SendResult sendAgain(MessageKey key) {
        ProfileId sender = key.sender();
        FullGuid draftId = device.modify(() -> device.profileSyncUnit(sender).messages.copyToDraft(key));
        SendResult result = sendDraft(sender, draftId);
        if (result instanceof Rejected)
            device.modify(() -> device.profileSyncUnit(sender).messages.drafts.delete(draftId));
        return result;
    }

    /**
     * @param partial used for the copy of the text. Removed if the draft is sent.
     */
    private SendResult signAndSend(ProfileId sender, FullGuid draftId, MessageKey partial) {
        // the draft can be changed while it is being sent, so use a copy of the text
        var attachments = new ArrayList<MessageAttachmentProto>();
        Draft draft = device.modifySilently(() -> {
            MessageStore store = device.profileSyncUnit(sender).messages;
            Draft existing = store.drafts.get(draftId);
            if (existing != null) {
                store.drafts.copyText(draftId, partial);
                attachments.addAll(store.drafts.attachmentObjects(draftId));
            }
            return existing;
        });
        if (draft == null)
            return new Rejected(Reason.DRAFT_MISSING);
        if (draft.attachments().size() > Message.MAX_ATTACHMENTS)
            return new Rejected(Reason.TOO_MANY_ATTACHMENTS);
        MessageProto object = new Message(new MessageKey(sender, draftId), senderName(sender), draft.recipient(),
                System.currentTimeMillis(), draft.text(), "",
                draft.attachments().stream().map(DraftAttachment::content).toList()).toProto().toBuilder()
                .clearAttachments().addAllAttachments(attachments).build();
        if (Message.isTooLarge(object))
            return new Rejected(Reason.ATTACHMENTS_TOO_LARGE);
        if (draft.attachments().isEmpty() && isTextBlank(sender, partial, draft.text().length()))
            return new Rejected(Reason.EMPTY);

        // the hashes of the text and the files are known from the draft
        var accessKey = device.hostedAccessKeys(List.of(sender)).stream().findFirst()
                .orElseThrow(() -> new IllegalStateException("The sender has been removed"));
        ByteString operation = MessageStore.sendOperation(MessageSignatures.sign(object, accessKey),
                draft.attachments().stream().filter(attachment -> !attachment.content().parts().isEmpty())
                        .map(DraftAttachment::id).toList());
        return device.modify(() -> device.profileSyncUnit(sender).messages.send(draftId, partial, operation));
    }

    /** The name of the profile, which the recipient sees. */
    private String senderName(ProfileId sender) {
        return device.localProfiles().stream().filter(profile -> profile.id().equals(sender)).findFirst()
                .map(profile -> ProfileNames.clean(profile.config().getProfileName())).orElse("");
    }

    private boolean isTextBlank(ProfileId sender, MessageKey partial, long length) {
        for (long pos = 0; pos < length; pos += PartialMessageService.CHUNK_SIZE) {
            long offset = pos;
            byte[] text = read(sender, store -> store.partialMessages.read(partial, Message.TEXT_PART, offset,
                    PartialMessageService.CHUNK_SIZE));
            if (!new String(text, StandardCharsets.UTF_8).isBlank())
                return false;
        }
        return true;
    }

    /**
     * Saves the text or a file of a message, replacing an existing file. The file
     * only appears once it is complete.
     *
     * @param part see {@link MessageStore#readContent}
     * @throws NoSuchElementException if the message does not exist anymore
     */
    public void saveContent(ProfileId profile, MessageBox box, MessageKey key, int part, Path target)
            throws IOException {
        Path temporary = Files.createTempFile(target.toAbsolutePath().getParent(), ".p2p-sync-", ".tmp");
        try {
            // unlike createTempFile, this uses the default permissions
            Files.delete(temporary);
            try (var out = Files.newOutputStream(temporary, StandardOpenOption.CREATE_NEW)) {
                writeContent(profile, box, key, part, out);
            }
            Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    /**
     * Writes the content of a part of a message to a stream, which is not closed.
     *
     * @throws java.util.NoSuchElementException if the message does not exist
     */
    public void writeContent(ProfileId profile, MessageBox box, MessageKey key, int part, OutputStream out)
            throws IOException {
        long length = device.read(() -> device.profileSyncUnit(profile).messages.contentLength(box, key, part));
        for (long pos = 0; pos < length; pos += PartialMessageService.CHUNK_SIZE) {
            long offset = pos;
            out.write(device.read(() -> device.profileSyncUnit(profile).messages.readContent(box, key, part, offset,
                    PartialMessageService.CHUNK_SIZE)));
        }
    }

    private <T> T read(ProfileId owner, Function<MessageStore, T> reader) {
        return device.read(() -> reader.apply(device.profileSyncUnit(owner).messages));
    }
}
