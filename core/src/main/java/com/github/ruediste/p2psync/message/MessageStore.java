package com.github.ruediste.p2psync.message;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.function.Function;
import java.util.function.UnaryOperator;

import com.github.ruediste.p2psync.contact.BlockedStore.Blocked;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.identity.ShortGuid;
import com.github.ruediste.p2psync.identity.TimestampP2P;
import com.github.ruediste.p2psync.message.ConversationMessage.State;
import com.github.ruediste.p2psync.message.Message.Attachment;
import com.github.ruediste.p2psync.message.Message.FileAttachment;
import com.github.ruediste.p2psync.message.MessageTimeKeys.ConversationMessageKey;
import com.github.ruediste.p2psync.message.MessageTimeKeys.ConversationTimeKey;
import com.github.ruediste.p2psync.message.MessageTimeKeys.InboxKey;
import com.github.ruediste.p2psync.message.MessageTimeKeys.OutgoingKey;
import com.github.ruediste.p2psync.profile.ProfileSyncUnit;
import com.github.ruediste.p2psync.proto.Message.DeliveryRejectionProto;
import com.github.ruediste.p2psync.proto.Message.InboxIndexEntryProto;
import com.github.ruediste.p2psync.proto.Message.InboxStateProto;
import com.github.ruediste.p2psync.proto.Message.MessageBoxProto;
import com.github.ruediste.p2psync.proto.Message.MessageDeleteOperationProto;
import com.github.ruediste.p2psync.proto.Message.MessageDeliveredOperationProto;
import com.github.ruediste.p2psync.proto.Message.MessageDiscardOperationProto;
import com.github.ruediste.p2psync.proto.Message.MessageMarkReadOperationProto;
import com.github.ruediste.p2psync.proto.Message.MessageProto;
import com.github.ruediste.p2psync.proto.Message.MessageReceiveOperationProto;
import com.github.ruediste.p2psync.proto.Message.MessageRejectedOperationProto;
import com.github.ruediste.p2psync.proto.Message.MessageSendOperationProto;
import com.github.ruediste.p2psync.proto.Message.OutgoingIndexEntryProto;
import com.github.ruediste.p2psync.proto.Message.OutgoingStateProto;
import com.github.ruediste.p2psync.proto.Profile.ProfileSyncUnitOperationProto;
import com.github.ruediste.p2psync.storage.BTree;
import com.github.ruediste.p2psync.storage.BTreeConfig;
import com.github.ruediste.p2psync.storage.BlobPartMap;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.DataStorage.Area;
import com.github.ruediste.p2psync.storage.SlotBlock;
import com.github.ruediste.p2psync.storage.SlotBlock.IntSlot;
import com.github.ruediste.p2psync.storage.SlotBlock.RefSlot;
import com.github.ruediste.p2psync.storage.TypedBlobPartMap;
import com.github.ruediste.p2psync.sync.DataPart;
import com.github.ruediste.p2psync.sync.OperationList;
import com.github.ruediste.p2psync.sync.ShortParticipantIdMap;
import com.github.ruediste.p2psync.sync.StateCheck;
import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;

/**
 * The outbox, the sent messages and the inbox of a {@link ProfileSyncUnit}, see
 * {@code doc/messages.md}. Contains the stores for the drafts and the partial
 * messages, which messages are created from.
 */
public final class MessageStore {
    /** Configuration of the outbox and sent trees. */
    static final BlobPartMap.Config<OutgoingKey> OUTGOING_CONFIG = new BlobPartMap.Config<>(Area.META,
            OutgoingKey.KEY_TYPE);

    static final BTreeConfig<ShortGuid, OutgoingIndexEntryProto> OUTGOING_INDEX_CONFIG = BTreeConfig.create(
            Area.META,
            ShortGuid.KEY_TYPE,
            OutgoingIndexEntryProto.parser());

    static final BlobPartMap.Config<InboxKey> INBOX_CONFIG = new BlobPartMap.Config<>(Area.META, InboxKey.KEY_TYPE);

    static final BTreeConfig<MessageKey, InboxIndexEntryProto> INBOX_INDEX_CONFIG = BTreeConfig.create(
            Area.META,
            MessageKey.KEY_TYPE,
            InboxIndexEntryProto.parser());

    /**
     * The slots of a block referencing the messages and drafts of the current
     * state.
     */
    public static final class Slots {
        private final RefSlot outbox;
        private final RefSlot sent;
        private final RefSlot outgoingIndex;
        private final RefSlot inbox;
        private final RefSlot inboxIndex;
        private final IntSlot unreadCount;
        private final ConversationStore.Slots conversations;
        private final DraftStore.Slots drafts;

        public Slots(SlotBlock<?> block) {
            outbox = block.refSlot(OUTGOING_CONFIG);
            sent = block.refSlot(OUTGOING_CONFIG);
            outgoingIndex = block.refSlot(OUTGOING_INDEX_CONFIG);
            inbox = block.refSlot(INBOX_CONFIG);
            inboxIndex = block.refSlot(INBOX_INDEX_CONFIG);
            unreadCount = block.intSlot();
            conversations = new ConversationStore.Slots(block);
            drafts = new DraftStore.Slots(block);
        }
    }

    private final ProfileSyncUnit unit;
    private final ProfileId owner;
    final ShortParticipantIdMap shortParticipantIds;
    private final OperationList operations;
    /**
     * The messages to be delivered, by send time. Never contains messages to the
     * owner.
     */
    final TypedBlobPartMap<OutgoingKey, MessageProto> outbox;
    /** The messages which have been delivered or finally rejected, by send time. */
    final TypedBlobPartMap<OutgoingKey, MessageProto> sent;
    /** Locates the messages in {@link #outbox} and {@link #sent} by id. */
    final BTree<ShortGuid, OutgoingIndexEntryProto> outgoingIndex;
    /** The messages received by the owner, by receive time. */
    final TypedBlobPartMap<InboxKey, MessageProto> inbox;
    /**
     * Locates the messages in {@link #inbox} by id. Also contains the deleted
     * ones, to detect repeated deliveries. Only modified by
     * {@link #putInboxIndex}.
     */
    final BTree<MessageKey, InboxIndexEntryProto> inboxIndex;
    /** The number of unread messages in {@link #inboxIndex}. */
    private int unreadCount;
    /** Not part of the current state, so it is loaded and saved separately. */
    public final PartialMessageStore partialMessages;
    public final DraftStore drafts;
    private final ConversationStore conversations;

    public MessageStore(DataStorage storage, ProfileSyncUnit unit) {
        this.unit = unit;
        owner = unit.owner;
        shortParticipantIds = unit.shortParticipantIds;
        operations = unit.operations;
        outbox = new TypedBlobPartMap<>(storage, OUTGOING_CONFIG, MessageProto.parser());
        sent = new TypedBlobPartMap<>(storage, OUTGOING_CONFIG, MessageProto.parser());
        outgoingIndex = new BTree<>(storage, OUTGOING_INDEX_CONFIG, 0);
        inbox = new TypedBlobPartMap<>(storage, INBOX_CONFIG, MessageProto.parser());
        inboxIndex = new BTree<>(storage, INBOX_INDEX_CONFIG, 0);
        partialMessages = new PartialMessageStore(storage, unit);
        drafts = new DraftStore(storage, unit, partialMessages, this::draftChanged);
        conversations = new ConversationStore(storage, drafts);
    }

    private void draftChanged(ProfileId recipient) {
        conversations.refresh(recipient);
    }

    /** Loads the messages and drafts of the current state. */
    public void load(Slots state) {
        outbox.setRootOffset(state.outbox.blockOffset);
        sent.setRootOffset(state.sent.blockOffset);
        outgoingIndex.rootOffset = state.outgoingIndex.blockOffset;
        inbox.setRootOffset(state.inbox.blockOffset);
        inboxIndex.rootOffset = state.inboxIndex.blockOffset;
        unreadCount = state.unreadCount.value;
        drafts.load(state.drafts);
        conversations.load(state.conversations);
    }

    public void save(Slots state) {
        state.outbox.blockOffset = outbox.rootOffset();
        state.sent.blockOffset = sent.rootOffset();
        state.outgoingIndex.blockOffset = outgoingIndex.rootOffset;
        state.inbox.blockOffset = inbox.rootOffset();
        state.inboxIndex.blockOffset = inboxIndex.rootOffset;
        state.unreadCount.value = unreadCount;
        drafts.save(state.drafts);
        conversations.save(state.conversations);
    }

    /** See {@link ProfileSyncUnit#addChecks}. */
    public void addChecks(List<StateCheck<?>> checks) {
        checks.add(new StateCheck<>(outbox, key -> isValidOutgoing(outbox, key, false)));
        checks.add(new StateCheck<>(sent, key -> isValidOutgoing(sent, key, true)));
        checks.add(new StateCheck<>(outgoingIndex, id -> {
            shortParticipantIds.toFull(id); // has to exist
            OutgoingIndexEntryProto entry = outgoingIndex.get(id);
            return outgoingMap(entry).containsObject(new OutgoingKey(entry.getSentAtMillis(), id));
        }));
        checks.add(new StateCheck<>(inbox, key -> {
            if (!inbox.containsObject(key))
                return false;
            Message message = Message.fromProto(inbox.readObject(key), "");
            InboxIndexEntryProto entry = inboxIndex.get(key.message());
            return message.key().equals(key.message())
                    && message.recipient().equals(owner) && !message.toOneself()
                    && conversations.contains(incoming(key)) && DataPart.areStored(message.dataParts(), inbox, key)
                    && isInInbox(entry) && entry.getReceivedAtMillis() == key.receivedAtMillis();
        }));
        checks.add(new StateCheck<>(inboxIndex, key -> {
            InboxIndexEntryProto entry = inboxIndex.get(key);
            return switch (entry.getState()) {
                case UNREAD, READ -> inbox.containsObject(new InboxKey(entry.getReceivedAtMillis(), key));
                case DELETED, DISCARDED, REJECTED -> true;
                default -> false;
            };
        }));
        drafts.addChecks(checks);
        conversations.addChecks(checks, this::isValidConversationMessage);
    }

    private boolean isValidConversationMessage(ConversationMessageKey key) {
        if (!key.outgoing()) {
            InboxIndexEntryProto entry = inboxIndex.get(new MessageKey(key.person(), key.messageId()));
            return isInInbox(entry) && entry.getReceivedAtMillis() == key.timeMillis();
        }
        ShortGuid id = shortParticipantIds.findShort(key.messageId());
        OutgoingIndexEntryProto entry = id == null ? null : outgoingIndex.get(id);
        return entry != null && entry.getSentAtMillis() == key.timeMillis()
                && outgoing(new MessageKey(owner, key.messageId())).recipient().equals(key.person());
    }

    private boolean isValidOutgoing(TypedBlobPartMap<OutgoingKey, MessageProto> messages, OutgoingKey key,
            boolean delivered) {
        if (!messages.containsObject(key))
            return false;
        MessageProto object = messages.readObject(key);
        Message message = Message.fromProto(object, "");
        if (object.hasReceipt() && !MessageReceipt.parse(object.getReceipt()).confirms(message)
                || object.hasRejection() && !MessageRejection.parse(object.getRejection()).concerns(message))
            return false;
        OutgoingIndexEntryProto entry = outgoingIndex.get(key.messageId());
        return message.key().equals(new MessageKey(owner, shortParticipantIds.toFull(key.messageId())))
                && message.sentAtMillis() == key.sentAtMillis()
                && conversations.contains(outgoing(message))
                && DataPart.areStored(message.dataParts(), messages, key)
                && (delivered || !message.toOneself())
                && entry != null && outgoingMap(entry) == messages
                && (entry.getState() == OutgoingStateProto.NOT_DELIVERED) == object.hasRejection()
                && entry.getSentAtMillis() == key.sentAtMillis();
    }

    /** Counts the unread messages again, after receiving a snapshot. */
    public void restoreUnreadCount() {
        var unread = new HashMap<ProfileId, Integer>();
        inboxIndex.forEach((key, entry) -> {
            if (entry.getState() == InboxStateProto.UNREAD)
                unread.merge(key.sender(), 1, Integer::sum);
        });
        unreadCount = unread.values().stream().mapToInt(Integer::intValue).sum();
        conversations.restoreUnreadCounts(unread);
    }

    private static ConversationMessageKey incoming(InboxKey key) {
        return new ConversationMessageKey(key.message().sender(), key.receivedAtMillis(), false,
                key.message().messageId());
    }

    private static ConversationMessageKey outgoing(Message message) {
        return new ConversationMessageKey(message.recipient(), message.sentAtMillis(), true,
                message.key().messageId());
    }

    /**
     * The serialized operation sending a message.
     *
     * @param attachmentIds the attachments of the draft containing the files of the
     *                      message, in order
     */
    public static ByteString sendOperation(MessageProto signedObject, List<FullGuid> attachmentIds) {
        return ProfileSyncUnitOperationProto.newBuilder()
                .setMessageSend(MessageSendOperationProto.newBuilder().setMessage(signedObject)
                        .addAllAttachmentIds(attachmentIds.stream().map(FullGuid::toProto).toList()))
                .build().toByteString();
    }

    /** The serialized operation receiving a message. */
    public static ByteString receiveOperation(MessageProto signedObject, long receivedAtMillis) {
        return ProfileSyncUnitOperationProto.newBuilder()
                .setMessageReceive(MessageReceiveOperationProto.newBuilder()
                        .setMessage(signedObject)
                        .setReceivedAtMillis(receivedAtMillis))
                .build().toByteString();
    }

    /**
     * Sends a draft by authoring a {@code MESSAGE_SEND} operation, which removes
     * the draft and puts the message into the outbox until
     * {@link #markDelivered(MessageReceipt)} is called. A message to the owner is
     * put into the sent messages at once instead.
     *
     * @param id        of the draft and the message
     * @param text      the partial message containing the text
     * @param operation see {@link #sendOperation}
     * @return whether the message was sent. If not, nothing is changed.
     */
    SendResult send(FullGuid id, MessageKey text, ByteString operation) {
        ShortGuid existing = shortParticipantIds.findShort(id);
        if (existing != null && outgoingIndex.contains(existing))
            return new SendResult.Rejected(SendResult.Reason.SENT_ALREADY);
        MessageSendOperationProto send = parse(operation).getMessageSend();
        Message message = Message.parse(send.getMessage()).orElse(null);
        if (message == null || !message.key().equals(new MessageKey(owner, id))
                || !DataPart.areStored(List.of(message.text()), partialMessages.messages, text))
            return new SendResult.Rejected(SendResult.Reason.INVALID);
        if (drafts.findFiles(send.getMessage(), send.getAttachmentIdsList()) == null)
            return new SendResult.Rejected(SendResult.Reason.ATTACHMENT_MISSING);

        partialMessages.record(operation, text);
        if (!outgoingIndex.contains(shortParticipantIds.toShort(id)))
            throw new IllegalStateException("The message was not sent");
        partialMessages.remove(text);
        return new SendResult.Sent(message);
    }

    /**
     * Creates a draft with the content of a message sent before. The content is shared, not
     * copied.
     *
     * @return the id of the draft
     * @throws NoSuchElementException if the message does not exist anymore
     */
    FullGuid copyToDraft(MessageKey key) {
        Message message = outgoing(key);
        FullGuid draftId = drafts.nextId();
        recordDraft(key, Message.TEXT_PART, 1, DraftOperations.create(draftId, message.recipient(), message.text()));
        int part = Message.TEXT_PART + 1;
        for (Attachment attachment : message.attachments()) {
            ByteString operation = DraftOperations.addAttachment(draftId, drafts.nextId(), attachment);
            int parts = attachment.parts().size();
            if (parts > 0)
                recordDraft(key, part, parts, operation);
            else
                drafts.record(operation, null);
            part += parts;
        }
        return draftId;
    }

    private void recordDraft(MessageKey source, int firstPart, int parts, ByteString operation) {
        MessageKey partial = partialMessages.nextKey();
        for (int i = 0; i < parts; i++)
            copyContent(MessageBox.OUTGOING, source, firstPart + i, partialMessages.messages, partial, i + 1);
        drafts.record(operation, partial);
    }

    private static ProfileSyncUnitOperationProto parse(ByteString operation) {
        try {
            return ProfileSyncUnitOperationProto.parseFrom(operation);
        } catch (InvalidProtocolBufferException e) {
            throw new IllegalArgumentException("Malformed operation", e);
        }
    }

    // The number of messages is not limited, so they can only be read page by page

    /**
     * The conversations, the one with the latest message or draft first.
     *
     * @param before only return conversations before this one, {@code null} to start
     *               with the latest
     * @param limit  the maximum number of conversations returned
     */
    public List<Conversation> conversations(Conversation before, int limit) {
        return page(before == null ? null : new ConversationTimeKey(before.latestMillis(), before.person()), limit,
                conversations::next, key -> {
                    var latest = messages(key.person(), null, 1);
                    return new Conversation(key.person(), key.latestMillis(), conversations.unreadCount(key.person()),
                            latest.isEmpty() ? null : latest.get(0), drafts.latest(key.person()));
                });
    }

    /**
     * The messages exchanged with a person, latest first.
     *
     * @param before only return messages before this one, {@code null} to start with
     *               the latest
     * @param limit  the maximum number of messages returned
     */
    public List<ConversationMessage> messages(ProfileId person, ConversationMessage before, int limit) {
        var start = before == null ? null : new ConversationMessageKey(person, before.timeMillis(),
                before.isOutgoing(), before.key().messageId());
        return conversations.messages(person, start, limit).stream().map(key -> {
            if (!key.outgoing()) {
                InboxMessage message = inboxMessage(new MessageKey(person, key.messageId()));
                return new ConversationMessage(message.message(), key.timeMillis(),
                        message.read() ? State.READ : State.UNREAD);
            }
            var messageKey = new MessageKey(owner, key.messageId());
            return new ConversationMessage(outgoing(messageKey), key.timeMillis(), outgoingState(messageKey));
        }).toList();
    }

    /**
     * The name a person has sent with the last message, empty if there is none. Must not
     * be trusted, see {@link com.github.ruediste.p2psync.profile.PersonNames}.
     */
    public String sentName(ProfileId person) {
        return conversations.sentName(person);
    }

    /**
     * The messages which have to be delivered, oldest first. Never contains messages to
     * the owner.
     *
     * @param after only return messages after this one, {@code null} to start with
     *              the oldest
     */
    public List<Message> oldestOutbox(MessageCursor after, int limit) {
        return page(OutgoingKey.of(after, shortParticipantIds), limit, outbox::higherKey, key -> load(outbox, key));
    }

    /**
     * The messages received by the owner, the one received last first.
     *
     * @param before only return messages before this one, {@code null} to start with
     *               the latest
     */
    public List<InboxMessage> inbox(MessageCursor before, int limit) {
        return page(before == null ? null : new InboxKey(before.timeMillis(), before.key()), limit, inbox::lowerKey,
                key -> new InboxMessage(load(inbox, key), key.receivedAtMillis(),
                        inboxIndex.get(key.message()).getState() == InboxStateProto.READ));
    }

    /**
     * A message of the inbox, {@code null} if it does not exist or has been
     * deleted.
     */
    public InboxMessage inboxMessage(MessageKey key) {
        InboxIndexEntryProto entry = inboxIndex.get(key);
        if (!isInInbox(entry))
            return null;
        return new InboxMessage(load(inbox, new InboxKey(entry.getReceivedAtMillis(), key)),
                entry.getReceivedAtMillis(),
                entry.getState() == InboxStateProto.READ);
    }

    /**
     * A message of the outbox or of the sent messages.
     *
     * @throws NoSuchElementException if it does not exist or has been deleted
     */
    public Message outgoing(MessageKey key) {
        return access(MessageBox.OUTGOING, key, new ContentAccess<>() {
            @Override
            public <K> Message apply(BlobPartMap<K> messages, K messageKey) {
                return load((TypedBlobPartMap<K, MessageProto>) messages, messageKey);
            }
        });
    }

    static <K, T> List<T> page(K start, int limit, UnaryOperator<K> next, Function<K, T> loader) {
        var result = new ArrayList<T>();
        for (K key = start; result.size() < limit && (key = next.apply(key)) != null;)
            result.add(loader.apply(key));
        return result;
    }

    /** Whether a message sent by the owner still has to be delivered. */
    public boolean isPending(MessageKey key) {
        return outgoingState(key) == State.WAITING;
    }

    /** The state of a message sent by the owner, {@code null} if it does not exist anymore. */
    public State outgoingState(MessageKey key) {
        OutgoingIndexEntryProto entry = outgoingEntry(key);
        return entry == null ? null : switch (entry.getState()) {
            case WAITING -> State.WAITING;
            case NOT_DELIVERED -> State.NOT_DELIVERED;
            default -> State.DELIVERED;
        };
    }

    /** {@code null} if the message was not sent by the owner, or does not exist anymore. */
    private OutgoingIndexEntryProto outgoingEntry(MessageKey key) {
        ShortGuid id = key.sender().equals(owner) ? shortParticipantIds.findShort(key.messageId()) : null;
        return id == null ? null : outgoingIndex.get(id);
    }

    /** Where a message sent by the owner is stored. */
    private TypedBlobPartMap<OutgoingKey, MessageProto> outgoingMap(OutgoingIndexEntryProto entry) {
        return entry.getState() == OutgoingStateProto.WAITING ? outbox : sent;
    }

    /** Messages which have been deleted or discarded also have an entry. */
    private static boolean isInInbox(InboxIndexEntryProto entry) {
        return entry != null
                && (entry.getState() == InboxStateProto.UNREAD || entry.getState() == InboxStateProto.READ);
    }

    /** Whether a message exists and has not been deleted. */
    public boolean contains(MessageBox box, MessageKey key) {
        try {
            contentLength(box, key, Message.TEXT_PART);
            return true;
        } catch (NoSuchElementException e) {
            return false;
        }
    }

    static <K> Message load(TypedBlobPartMap<K, MessageProto> messages, K key) {
        return load(messages, key, messages.readObject(key));
    }

    static <K> Message load(BlobPartMap<K> messages, K key, MessageProto object) {
        return Message.fromProto(object, Message.readPreview(messages, key, Message.TEXT_PART));
    }

    /**
     * Reads from the text or a file of a message.
     *
     * @param part {@link Message#TEXT_PART} or {@link FileAttachment#part()}
     * @return shorter than requested if the part ends before
     * @throws NoSuchElementException if there is no such message or part, for
     *                                example because it was deleted
     */
    public byte[] readContent(MessageBox box, MessageKey key, int part, long offset, int length) {
        return access(box, key, new ContentAccess<>() {
            @Override
            public <K> byte[] apply(BlobPartMap<K> messages, K messageKey) {
                return messages.read(messageKey, part, offset, length);
            }
        });
    }

    /**
     * Copies the text or a file of a message to a blob in the same storage. See
     * {@link #readContent}.
     */
    public <T> void copyContent(MessageBox box, MessageKey key, int part, BlobPartMap<T> target, T targetKey,
            int targetPart) {
        access(box, key, new ContentAccess<Void>() {
            @Override
            public <K> Void apply(BlobPartMap<K> messages, K messageKey) {
                target.copyFrom(messages, messageKey, part, targetKey, targetPart);
                return null;
            }
        });
    }

    /** The length of the text in bytes, or of a file. See {@link #readContent}. */
    public long contentLength(MessageBox box, MessageKey key, int part) {
        return access(box, key, new ContentAccess<>() {
            @Override
            public <K> Long apply(BlobPartMap<K> messages, K messageKey) {
                return messages.length(messageKey, part);
            }
        });
    }

    private interface ContentAccess<R> {
        <K> R apply(BlobPartMap<K> messages, K messageKey);
    }

    private <R> R access(MessageBox box, MessageKey key, ContentAccess<R> access) {
        if (box == MessageBox.INBOX) {
            InboxIndexEntryProto entry = inboxIndex.get(key);
            if (isInInbox(entry))
                return access.apply(inbox, new InboxKey(entry.getReceivedAtMillis(), key));
        } else {
            OutgoingIndexEntryProto entry = outgoingEntry(key);
            if (entry != null)
                return access.apply(outgoingMap(entry),
                        new OutgoingKey(entry.getSentAtMillis(), shortParticipantIds.findShort(key.messageId())));
        }
        throw new NoSuchElementException("The message does not exist anymore");
    }

    /** The number of messages in the inbox which have not been read. */
    public int unreadCount() {
        return unreadCount;
    }

    /**
     * The answer to a message which has been received before, even if it was deleted or
     * discarded since. It is the same one each time. {@code null} if the message has not
     * been received.
     */
    ReceiveResult knownResult(MessageKey key) {
        InboxIndexEntryProto entry = key.sender().equals(owner) ? null : inboxIndex.get(key);
        if (entry == null)
            return null;
        return entry.getState() == InboxStateProto.REJECTED
                ? new ReceiveResult.FinallyRejected(MessageRejection.create(key, unit.accessKey))
                : new ReceiveResult.Received(MessageReceipt.create(key, entry.getReceivedAtMillis(), unit.accessKey));
    }

    /**
     * Records that a message of a blocked person is never going to be accepted, by authoring
     * a {@code MESSAGE_DISCARD} operation, and removes what has been received.
     *
     * @param informSender see {@link com.github.ruediste.p2psync.contact.BlockedStore.Blocked}
     */
    ReceiveResult discard(MessageKey key, long receivedAtMillis, boolean informSender) {
        if (knownResult(key) == null)
            unit.record(ProfileSyncUnitOperationProto.newBuilder()
                    .setMessageDiscard(MessageDiscardOperationProto.newBuilder()
                            .setSender(key.sender().toProto())
                            .setMessageId(key.messageId().toProto())
                            .setReceivedAtMillis(receivedAtMillis)
                            .setInformed(informSender))
                    .build());
        partialMessages.remove(key);
        return knownResult(key);
    }

    /**
     * Receives a message for the owner by authoring a {@code MESSAGE_RECEIVE}
     * operation. The text and the files are taken over from the partial message,
     * whose signature and data have to be verified before. Does nothing if the
     * message has
     * been received before.
     *
     * @param operation see {@link #receiveOperation(MessageProto, long)}
     * @return the receipt, or a rejection if the message is not addressed to the
     *         owner, sent by the owner, or does not match its parts. Nothing is
     *         changed in the latter case. If the sender is blocked, the message is
     *         {@linkplain #discard discarded}.
     */
    ReceiveResult receive(MessageKey key, ByteString operation) {
        if (knownResult(key) == null) {
            MessageReceiveOperationProto receive = parse(operation).getMessageReceive();
            Message message = Message.parse(receive.getMessage()).orElse(null);
            if (message == null || !message.key().equals(key) || !message.recipient().equals(owner)
                    || message.toOneself() || !DataPart.areStored(message.dataParts(), partialMessages.messages, key))
                return new ReceiveResult.Rejected(DeliveryRejectionProto.INVALID);
            // only checked here and not when applying the operation: a message accepted by a
            // device which did not know of the blocking remains, as the sender has the receipt
            Blocked blocked = unit.blocked.get(key.sender());
            if (blocked != null)
                return discard(key, receive.getReceivedAtMillis(), blocked.informSender());
            partialMessages.record(operation, key);
        }
        ReceiveResult result = knownResult(key);
        if (result == null)
            throw new IllegalStateException("The message was not received");
        partialMessages.remove(key);
        return result;
    }

    /**
     * Records that a message was delivered by authoring a
     * {@code MESSAGE_DELIVERED} operation. Does nothing if the message was deleted,
     * or delivered by another device.
     *
     * @param receipt a receipt verified by
     *                {@link MessageReceipt#verify(SignedMessageReceiptProto)}
     * @throws IllegalArgumentException if the receipt is not from the recipient
     */
    public void markDelivered(MessageReceipt receipt) {
        OutgoingIndexEntryProto entry = outgoingEntry(receipt.key());
        if (entry == null || entry.getState() == OutgoingStateProto.DELIVERED)
            return;
        if (!receipt.confirms(outgoing(receipt.key())))
            throw new IllegalArgumentException("The receipt is not from the recipient of the message");
        unit.record(ProfileSyncUnitOperationProto.newBuilder()
                .setMessageDelivered(MessageDeliveredOperationProto.newBuilder().setReceipt(receipt.signed()))
                .build());
    }

    /**
     * Records that the recipient has rejected a message, by authoring a
     * {@code MESSAGE_REJECTED} operation. It is not delivered anymore. Does nothing if the
     * message is not pending.
     *
     * @param rejection verified by {@link MessageRejection#verify}
     * @return whether the message was pending
     * @throws IllegalArgumentException if the rejection is not from the recipient
     */
    boolean markRejected(MessageRejection rejection) {
        OutgoingKey key = rejection.key().sender().equals(owner) ? outboxKey(rejection.key().messageId()) : null;
        if (key == null)
            return false;
        if (!rejection.concerns(load(outbox, key)))
            throw new IllegalArgumentException("The rejection is not from the recipient of the message");
        unit.record(ProfileSyncUnitOperationProto.newBuilder()
                .setMessageRejected(MessageRejectedOperationProto.newBuilder().setRejection(rejection.signed()))
                .build());
        return true;
    }

    /**
     * Marks a message of the inbox as read. Does nothing if it is missing or read
     * already.
     */
    public void markRead(MessageKey key) {
        InboxIndexEntryProto entry = inboxIndex.get(key);
        // while the device is excluded, the messages can still be read
        if (entry == null || entry.getState() != InboxStateProto.UNREAD || unit.isExcluded())
            return;
        unit.record(ProfileSyncUnitOperationProto.newBuilder()
                .setMessageMarkRead(MessageMarkReadOperationProto.newBuilder()
                        .setSender(key.sender().toProto())
                        .setMessageId(key.messageId().toProto()))
                .build());
    }

    /**
     * Deletes a message from the inbox. Does nothing if it is missing.
     */
    public void deleteInboxMessage(MessageKey key) {
        InboxIndexEntryProto entry = inboxIndex.get(key);
        if (isInInbox(entry))
            deleteMessage(MessageBoxProto.INBOX, key);
    }

    /**
     * Deletes a message from the outbox, which cancels its delivery, or from the
     * sent messages. Does nothing if it is missing.
     */
    public void deleteOutgoingMessage(FullGuid messageId) {
        ShortGuid id = shortParticipantIds.findShort(messageId);
        if (id != null && outgoingIndex.contains(id))
            deleteMessage(MessageBoxProto.OUTGOING, new MessageKey(owner, messageId));
    }

    private void deleteMessage(MessageBoxProto box, MessageKey key) {
        unit.record(ProfileSyncUnitOperationProto.newBuilder()
                .setMessageDelete(MessageDeleteOperationProto.newBuilder()
                        .setBox(box)
                        .setSender(key.sender().toProto())
                        .setMessageId(key.messageId().toProto()))
                .build());
    }

    /**
     * Uses a message in the outbox as partial message of the recipient, which is
     * another profile of this device. The content is shared, not copied.
     *
     * @return false if the message is not in the outbox, for example because it was
     *         deleted
     */
    boolean copyFromOutbox(MessageKey key, PartialMessageStore target) {
        OutgoingKey outgoing = outboxKey(key.messageId());
        if (outgoing == null)
            return false;
        target.copyFrom(outbox, outgoing, key);
        return true;
    }

    /** The key of a message in the outbox, {@code null} if it is not there. */
    private OutgoingKey outboxKey(FullGuid messageId) {
        ShortGuid id = shortParticipantIds.findShort(messageId);
        OutgoingIndexEntryProto entry = id == null ? null : outgoingIndex.get(id);
        return entry == null || entry.getState() != OutgoingStateProto.WAITING ? null
                : new OutgoingKey(entry.getSentAtMillis(), id);
    }

    // ------------------------------------------------------------------
    // Operations
    // ------------------------------------------------------------------

    /** See {@link ProfileSyncUnit#dataParts}. */
    public static List<DataPart> dataParts(ProfileSyncUnitOperationProto operation) {
        return switch (operation.getOperationCase()) {
            // the files are those of the draft
            case MESSAGESEND -> List.of(DataPart.fromProto(operation.getMessageSend().getMessage().getText()));
            case MESSAGERECEIVE -> Message.fromProto(operation.getMessageReceive().getMessage(), "").dataParts();
            default -> DraftStore.dataParts(operation);
        };
    }

    /**
     * See {@link ProfileSyncUnit#apply}.
     *
     * @return false if the operation is not a message or draft operation
     * @throws IllegalArgumentException if the operation is malformed
     */
    public boolean apply(TimestampP2P timestamp, ProfileSyncUnitOperationProto operation) {
        switch (operation.getOperationCase()) {
            case MESSAGESEND -> applyMessageSend(timestamp, operation.getMessageSend());
            case MESSAGEDELIVERED -> applyMessageDelivered(operation.getMessageDelivered());
            case MESSAGEREJECTED -> applyMessageRejected(operation.getMessageRejected());
            case MESSAGERECEIVE -> applyMessageReceive(timestamp, operation.getMessageReceive());
            case MESSAGEDISCARD -> applyMessageDiscard(operation.getMessageDiscard());
            case MESSAGEMARKREAD -> applyMessageMarkRead(operation.getMessageMarkRead());
            case MESSAGEDELETE -> applyMessageDelete(operation.getMessageDelete());
            case DRAFTADDATTACHMENT -> {
                // a draft can only be sent once, so the attachment is not needed anymore
                if (!outgoingIndex.contains(shortParticipantIds
                        .toShort(FullGuid.fromProto(operation.getDraftAddAttachment().getDraftId()))))
                    drafts.apply(timestamp, operation);
            }
            default -> {
                return drafts.apply(timestamp, operation);
            }
        }
        return true;
    }

    /** See {@link ProfileSyncUnit#participantsChanged}. */
    public void participantsChanged() {
        drafts.removeAcknowledged();
    }

    // The signature of a message is not verified when applying an operation. The
    // device which authored the operation has done so before, and the operation is
    // signed itself.

    private void applyMessageSend(TimestampP2P timestamp, MessageSendOperationProto send) {
        Message message = Message.fromProto(send.getMessage(), "");
        if (!message.sender().equals(owner))
            return;
        ShortGuid id = shortParticipantIds.toShort(message.key().messageId());
        if (outgoingIndex.contains(id))
            return;
        List<ShortGuid> files = drafts.findFiles(send.getMessage(), send.getAttachmentIdsList());
        if (files == null)
            return;
        var key = new OutgoingKey(message.sentAtMillis(), id);
        outgoingIndex.put(id, OutgoingIndexEntryProto.newBuilder()
                .setSentAtMillis(message.sentAtMillis())
                .setState(message.toOneself() ? OutgoingStateProto.DELIVERED : OutgoingStateProto.WAITING)
                .build());
        // the content is shared, not copied
        TypedBlobPartMap<OutgoingKey, MessageProto> target = message.toOneself() ? sent : outbox;
        target.writeObject(key, send.getMessage().toBuilder().clearReceipt().clearRejection().clearReceivedAtMillis().build());
        target.copyFrom(operations.log, timestamp, Message.TEXT_PART, key, Message.TEXT_PART);
        int part = Message.TEXT_PART + 1;
        for (ShortGuid file : files)
            part += drafts.copyParts(file, target, key, part);
        conversations.sent(outgoing(message));
        drafts.removeSent(id, files);
    }

    private void applyMessageDelivered(MessageDeliveredOperationProto delivered) {
        MessageReceipt receipt = MessageReceipt.verify(delivered.getReceipt());
        ShortGuid id = shortParticipantIds.findShort(receipt.key().messageId());
        OutgoingIndexEntryProto entry = id == null ? null : outgoingIndex.get(id);
        if (entry == null || entry.getState() == OutgoingStateProto.DELIVERED)
            return;
        var key = new OutgoingKey(entry.getSentAtMillis(), id);
        if (!receipt.confirms(load(outgoingMap(entry), key)))
            return;
        // One device of the recipient can accept a message which another one has rejected. It
        // has arrived in this case, whichever answer was applied first
        finish(key, entry, OutgoingStateProto.DELIVERED,
                object -> object.clearRejection().setReceipt(delivered.getReceipt()));
    }

    private void applyMessageRejected(MessageRejectedOperationProto rejected) {
        MessageRejection rejection = MessageRejection.verify(rejected.getRejection());
        OutgoingKey key = outboxKey(rejection.key().messageId());
        if (key == null || !rejection.concerns(load(outbox, key)))
            return;
        finish(key, outgoingIndex.get(key.messageId()), OutgoingStateProto.NOT_DELIVERED,
                object -> object.setRejection(rejected.getRejection()));
    }

    /** Moves a message to the sent messages, if it is not there already. */
    private void finish(OutgoingKey key, OutgoingIndexEntryProto entry, OutgoingStateProto state,
            UnaryOperator<MessageProto.Builder> change) {
        if (outgoingMap(entry) == outbox) {
            sent.copyFrom(outbox, key, key);
            outbox.remove(key);
        }
        sent.writeObject(key, change.apply(sent.readObject(key).toBuilder()).build());
        outgoingIndex.put(key.messageId(), entry.toBuilder().setState(state).build());
    }

    private void applyMessageReceive(TimestampP2P timestamp, MessageReceiveOperationProto receive) {
        Message message = Message.fromProto(receive.getMessage(), "");
        if (!message.recipient().equals(owner) || message.toOneself())
            return;
        InboxIndexEntryProto existing = inboxIndex.get(message.key());
        // the sender has the receipt, so it has arrived even if another device has discarded it
        if (existing != null && existing.getState() != InboxStateProto.DISCARDED
                && existing.getState() != InboxStateProto.REJECTED)
            return;
        long receivedAtMillis = receive.getReceivedAtMillis();
        putInboxIndex(message.key(), existing, InboxIndexEntryProto.newBuilder()
                .setReceivedAtMillis(receivedAtMillis)
                .setState(InboxStateProto.UNREAD)
                .build());
        var key = new InboxKey(receivedAtMillis, message.key());
        inbox.writeObject(key, receive.getMessage().toBuilder().clearReceipt().clearRejection()
                .setReceivedAtMillis(receivedAtMillis)
                .build());
        // the content is shared, not copied
        for (int part = 1; part <= message.lastPart(); part++)
            inbox.copyFrom(operations.log, timestamp, part, key, part);
        conversations.received(incoming(key), message.senderName());
    }

    private void applyMessageDiscard(MessageDiscardOperationProto discard) {
        var key = new MessageKey(ProfileId.fromProto(discard.getSender()), FullGuid.fromProto(discard.getMessageId()));
        if (!key.sender().equals(owner) && !inboxIndex.contains(key))
            putInboxIndex(key, null, InboxIndexEntryProto.newBuilder()
                    .setReceivedAtMillis(discard.getReceivedAtMillis())
                    .setState(discard.getInformed() ? InboxStateProto.REJECTED : InboxStateProto.DISCARDED)
                    .build());
    }

    /**
     * Adds or replaces an entry of the {@link #inboxIndex} and updates the number
     * of unread messages.
     *
     * @param existing the current entry, {@code null} if there is none
     */
    private void putInboxIndex(MessageKey key, InboxIndexEntryProto existing, InboxIndexEntryProto entry) {
        inboxIndex.put(key, entry);
        if (existing != null && existing.getState() == InboxStateProto.UNREAD)
            unreadCount--;
        if (entry.getState() == InboxStateProto.UNREAD)
            unreadCount++;
    }

    private void applyMessageMarkRead(MessageMarkReadOperationProto markRead) {
        var key = new MessageKey(ProfileId.fromProto(markRead.getSender()),
                FullGuid.fromProto(markRead.getMessageId()));
        InboxIndexEntryProto entry = inboxIndex.get(key);
        if (entry != null && entry.getState() == InboxStateProto.UNREAD) {
            putInboxIndex(key, entry, entry.toBuilder().setState(InboxStateProto.READ).build());
            conversations.markedRead(key.sender());
        }
    }

    private void applyMessageDelete(MessageDeleteOperationProto delete) {
        FullGuid messageId = FullGuid.fromProto(delete.getMessageId());
        switch (delete.getBox()) {
            case INBOX -> {
                var key = new MessageKey(ProfileId.fromProto(delete.getSender()), messageId);
                InboxIndexEntryProto entry = inboxIndex.get(key);
                if (isInInbox(entry)) {
                    var inboxKey = new InboxKey(entry.getReceivedAtMillis(), key);
                    inbox.remove(inboxKey);
                    putInboxIndex(key, entry, entry.toBuilder().setState(InboxStateProto.DELETED).build());
                    conversations.deleted(incoming(inboxKey), entry.getState() == InboxStateProto.UNREAD);
                }
            }
            case OUTGOING -> {
                ShortGuid id = shortParticipantIds.findShort(messageId);
                OutgoingIndexEntryProto entry = id == null ? null : outgoingIndex.get(id);
                if (entry != null) {
                    var key = new OutgoingKey(entry.getSentAtMillis(), id);
                    Message message = outgoing(new MessageKey(owner, messageId));
                    outgoingMap(entry).remove(key);
                    outgoingIndex.remove(id);
                    conversations.deleted(outgoing(message), false);
                }
            }
            default -> {
                // unknown box: ignore
            }
        }
    }
}
