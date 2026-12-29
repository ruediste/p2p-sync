package com.github.ruediste.p2psync.message;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.function.Function;

import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.message.Draft.DraftAttachment;
import com.github.ruediste.p2psync.message.Message.FileAttachment;
import com.github.ruediste.p2psync.message.SendResult.Reason;
import com.github.ruediste.p2psync.message.SendResult.Rejected;
import com.github.ruediste.p2psync.node.Node;
import com.github.ruediste.p2psync.proto.Message.MessageProto;
import com.github.ruediste.p2psync.util.Event;
import com.google.protobuf.ByteString;

/**
 * Sends the messages of the users of a node and saves their content to files,
 * see {@code doc/messages.md}. Drafts are written using {@link DraftService}.
 * None of the methods may be called while holding the node lock.
 *
 * <p>
 * Used by:
 * <ul>
 * <li>{@link MessagesPage}, when the user sends a draft or saves an
 * attachment</li>
 * <li>{@link MessageDeliveryAppCtrl}, which listens to {@link #messageSent} to
 * deliver the message to other nodes. The controller is not known here.</li>
 * </ul>
 * Uses:
 * <ul>
 * <li>{@link MessageStore} of the sender to read the draft and to put the
 * message into the outbox, and that of any user to read the content to be
 * saved</li>
 * <li>{@link PartialMessageService} for the copy of the text which is
 * signed</li>
 * <li>{@link MessageSignatures} to sign the message</li>
 * <li>{@link MessageReceptionService} to hand over the message if the recipient
 * is a user of this node</li>
 * <li>{@link Node} for the node lock and the key of the sender</li>
 * </ul>
 */
public final class MessageService {
    private final Node node;
    private final PartialMessageService partialMessages;
    private final MessageReceptionService reception;
    /**
     * Triggered after a draft was sent, on the sending thread. The listeners must
     * not block.
     */
    final Event<Message> messageSent = new Event<>();

    public MessageService(Node node, PartialMessageService partialMessages, MessageReceptionService reception) {
        this.node = node;
        this.partialMessages = partialMessages;
        this.reception = reception;
    }

    /**
     * Sends a draft, which is removed. The message gets the id of the draft. If the
     * recipient is hosted on this node as well, the message is delivered
     * immediately. Otherwise, or if that fails, it is delivered in the background
     * while the network is running.
     *
     * @throws IllegalStateException if the sender has been removed
     */
    public SendResult sendDraft(UserId sender, FullGuid draftId) {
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
        if (result instanceof SendResult.Sent(Message message)) {
            reception.receiveLocally(message);
            messageSent.trigger(message);
        }
        return result;
    }

    /**
     * @param partial used for the copy of the text. Removed if the draft is sent.
     */
    private SendResult signAndSend(UserId sender, FullGuid draftId, MessageKey partial) {
        // the draft can be changed while it is being sent, so use a copy of the text
        Draft draft = node.modifySilently(() -> {
            MessageStore store = node.userSyncUnit(sender).messages;
            Draft existing = store.drafts.get(draftId);
            if (existing != null)
                store.drafts.copyText(draftId, partial);
            return existing;
        });
        if (draft == null)
            return new Rejected(Reason.DRAFT_MISSING);
        if (draft.recipient() == null)
            return new Rejected(Reason.NO_RECIPIENT);
        if (draft.attachments().size() > Message.MAX_ATTACHMENTS)
            return new Rejected(Reason.TOO_MANY_ATTACHMENTS);
        MessageProto object = new Message(new MessageKey(sender, draftId), draft.recipient(),
                System.currentTimeMillis(), "",
                draft.attachments().stream().map(DraftAttachment::content).toList()).toProto();
        if (Message.isTooLarge(object))
            return new Rejected(Reason.ATTACHMENTS_TOO_LARGE);

        var hasher = MessageSignatures.startContentHash(object);
        boolean[] blank = { true };
        long textLength = read(sender, store -> store.partialMessages.length(partial, Message.TEXT_PART));
        hasher.addPart(textLength, offset -> {
            byte[] text = read(sender, store -> store.partialMessages.read(partial, Message.TEXT_PART, offset,
                    PartialMessageService.CHUNK_SIZE));
            blank[0] &= new String(text, StandardCharsets.UTF_8).isBlank();
            return text;
        });
        if (blank[0] && draft.attachments().isEmpty())
            return new Rejected(Reason.EMPTY);
        var fileIds = new ArrayList<FullGuid>();
        for (DraftAttachment attachment : draft.attachments()) {
            if (attachment.content() instanceof FileAttachment file) {
                fileIds.add(attachment.id());
                try {
                    hasher.addPart(file.size(), offset -> read(sender, store -> store.drafts
                            .readFile(attachment.id(), offset, PartialMessageService.CHUNK_SIZE)));
                } catch (NoSuchElementException e) {
                    return new Rejected(Reason.ATTACHMENT_MISSING);
                }
            }
        }

        var userKey = node.hostedUserKeys(List.of(sender)).stream().findFirst()
                .orElseThrow(() -> new IllegalStateException("The sender has been removed"));
        ByteString operation = MessageStore.sendOperation(MessageSignatures.sign(object, hasher.finish(), userKey),
                fileIds);
        byte[] operationHash = partialMessages.operationHash(operation, sender, partial, Message.TEXT_PART);
        return node.modify(
                () -> node.userSyncUnit(sender).messages.send(draftId, partial, operation, operationHash));
    }

    /**
     * Saves the text or a file of a message, replacing an existing file. The file
     * only appears once it is complete.
     *
     * @param part see {@link MessageStore#readContent}
     * @throws NoSuchElementException if the message does not exist anymore
     */
    public void saveContent(UserId user, MessageBox box, MessageKey key, int part, Path target)
            throws IOException {
        long length = node.read(() -> node.userSyncUnit(user).messages.contentLength(box, key, part));
        Path temporary = Files.createTempFile(target.toAbsolutePath().getParent(), ".p2p-sync-", ".tmp");
        try {
            // unlike createTempFile, this uses the default permissions
            Files.delete(temporary);
            try (var out = Files.newOutputStream(temporary, StandardOpenOption.CREATE_NEW)) {
                for (long pos = 0; pos < length; pos += PartialMessageService.CHUNK_SIZE) {
                    long offset = pos;
                    out.write(node.read(() -> node.userSyncUnit(user).messages.readContent(box, key, part, offset,
                            PartialMessageService.CHUNK_SIZE)));
                }
            }
            Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private <T> T read(UserId owner, Function<MessageStore, T> reader) {
        return node.read(() -> reader.apply(node.userSyncUnit(owner).messages));
    }
}
