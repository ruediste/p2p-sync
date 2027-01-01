package com.github.ruediste.p2psync.message;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.function.Consumer;

import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.identity.ShortGuid;
import com.github.ruediste.p2psync.identity.TimestampP2P;
import com.github.ruediste.p2psync.message.Draft.DraftAttachment;
import com.github.ruediste.p2psync.message.Message.Attachment;
import com.github.ruediste.p2psync.message.Message.InviteAttachment;
import com.github.ruediste.p2psync.message.MessageTimeKeys.DraftKey;
import com.github.ruediste.p2psync.profile.ProfileSyncUnit;
import com.github.ruediste.p2psync.proto.Common.GuidProto;
import com.github.ruediste.p2psync.proto.Common.P2PTimestampProto;
import com.github.ruediste.p2psync.proto.Draft.DraftAddAttachmentOperationProto;
import com.github.ruediste.p2psync.proto.Draft.DraftAttachmentProto;
import com.github.ruediste.p2psync.proto.Draft.DraftCreateOperationProto;
import com.github.ruediste.p2psync.proto.Draft.DraftProto;
import com.github.ruediste.p2psync.proto.Draft.DraftRemoveAttachmentOperationProto;
import com.github.ruediste.p2psync.proto.Draft.DraftUpdateOperationProto;
import com.github.ruediste.p2psync.proto.Message.MessageAttachmentProto;
import com.github.ruediste.p2psync.proto.Message.MessageProto;
import com.github.ruediste.p2psync.proto.Profile.ProfileSyncUnitOperationProto;
import com.github.ruediste.p2psync.storage.BTree;
import com.github.ruediste.p2psync.storage.BTreeConfig;
import com.github.ruediste.p2psync.storage.BTreeConfig.KeyType;
import com.github.ruediste.p2psync.storage.BlobPartMap;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.DataStorage.Area;
import com.github.ruediste.p2psync.storage.SlotBlock;
import com.github.ruediste.p2psync.storage.SlotBlock.RefSlot;
import com.github.ruediste.p2psync.storage.TypedBlobPartMap;
import com.github.ruediste.p2psync.sync.DataPart;
import com.github.ruediste.p2psync.sync.ShortParticipantIdMap;
import com.github.ruediste.p2psync.sync.StateCheck;
import com.google.protobuf.ByteString;
import com.google.protobuf.Empty;

/**
 * The drafts in the current state of a {@link ProfileSyncUnit}, see
 * {@code doc/messages.md}. Part of the {@link MessageStore}, which removes the
 * drafts sent.
 */
public final class DraftStore {
    /**
     * The part containing the text, of a draft and of the operations.
     */
    private static final int CONTENT_PART = 1;
    /** Limits the effort to process an attachment. The application creates at most one. */
    private static final int MAX_ATTACHMENT_PARTS = 1000;

    static final BlobPartMap.Config<ShortGuid> BLOBS_CONFIG = new BlobPartMap.Config<>(Area.META, ShortGuid.KEY_TYPE);
    static final BTreeConfig<DraftKey, Empty> BY_RECIPIENT_CONFIG = BTreeConfig.create(Area.META, DraftKey.KEY_TYPE,
            Empty.parser());

    /**
     * @param operation the timestamp of the operation which has removed the entry
     * @param id        of the draft or attachment
     */
    record RemovalKey(ShortGuid operation, ShortGuid id) {
        static final KeyType<RemovalKey> KEY_TYPE = new KeyType<>() {
            @Override
            public ByteBuffer serialize(RemovalKey value) {
                var buffer = ByteBuffer.allocate(keySize());
                value.operation.writeTo(buffer);
                value.id.writeTo(buffer);
                return buffer.flip();
            }

            @Override
            public RemovalKey deserialize(ByteBuffer buffer) {
                return new RemovalKey(ShortGuid.from(buffer), ShortGuid.from(buffer));
            }

            @Override
            public int keySize() {
                return 2 * ShortGuid.LENGTH;
            }
        };
    }

    static final BTreeConfig<ShortGuid, P2PTimestampProto> DELETED_CONFIG = BTreeConfig.create(Area.META,
            ShortGuid.KEY_TYPE, P2PTimestampProto.parser());
    static final BTreeConfig<RemovalKey, Empty> REMOVALS_CONFIG = BTreeConfig.create(Area.META, RemovalKey.KEY_TYPE,
            Empty.parser());

    /** The slots of a block referencing the drafts. */
    static final class Slots {
        private final RefSlot drafts;
        private final RefSlot byRecipient;
        private final RefSlot attachments;
        private final RefSlot deleted;
        private final RefSlot removals;

        Slots(SlotBlock<?> block) {
            drafts = block.refSlot(BLOBS_CONFIG);
            byRecipient = block.refSlot(BY_RECIPIENT_CONFIG);
            attachments = block.refSlot(BLOBS_CONFIG);
            deleted = block.refSlot(DELETED_CONFIG);
            removals = block.refSlot(REMOVALS_CONFIG);
        }
    }

    /** Part 0 is the {@link DraftProto}, part 1 the text. */
    final TypedBlobPartMap<ShortGuid, DraftProto> drafts;
    /** The drafts by recipient and the time of the last change. */
    final BTree<DraftKey, Empty> byRecipient;
    /**
     * Part 0 is the {@link DraftAttachmentProto}, followed by the data parts of the
     * attachment, such as the content of a file.
     * Also contains the files removed from their draft, as an operation of another
     * device sending the draft with the file might arrive later.
     */
    final TypedBlobPartMap<ShortGuid, DraftAttachmentProto> attachments;
    /**
     * The drafts deleted, and the operation which deleted them. A file added to one
     * of them concurrently has to be kept too.
     */
    final BTree<ShortGuid, P2PTimestampProto> deleted;
    /**
     * The entries of {@link #deleted} and the files removed from their draft. Not
     * needed anymore once all devices have acknowledged the operation, see
     * {@link #removeAcknowledged()}.
     */
    final BTree<RemovalKey, Empty> removals;

    private final ProfileSyncUnit unit;
    private final PartialMessageStore partialMessages;
    private final Consumer<ProfileId> changed;
    private final BlobPartMap<TimestampP2P> operationParts;
    private final ShortParticipantIdMap shortParticipantIds;

    /** @param changed called with the recipient after a draft was changed */
    DraftStore(DataStorage storage, ProfileSyncUnit unit, PartialMessageStore partialMessages,
            Consumer<ProfileId> changed) {
        this.changed = changed;
        drafts = new TypedBlobPartMap<>(storage, BLOBS_CONFIG, DraftProto.parser());
        byRecipient = new BTree<>(storage, BY_RECIPIENT_CONFIG, 0);
        attachments = new TypedBlobPartMap<>(storage, BLOBS_CONFIG, DraftAttachmentProto.parser());
        deleted = new BTree<>(storage, DELETED_CONFIG, 0);
        removals = new BTree<>(storage, REMOVALS_CONFIG, 0);
        this.unit = unit;
        this.partialMessages = partialMessages;
        operationParts = unit.operations.log;
        shortParticipantIds = unit.shortParticipantIds;
    }

    void load(Slots slots) {
        drafts.setRootOffset(slots.drafts.blockOffset);
        byRecipient.rootOffset = slots.byRecipient.blockOffset;
        attachments.setRootOffset(slots.attachments.blockOffset);
        deleted.rootOffset = slots.deleted.blockOffset;
        removals.rootOffset = slots.removals.blockOffset;
    }

    void save(Slots slots) {
        slots.drafts.blockOffset = drafts.rootOffset();
        slots.byRecipient.blockOffset = byRecipient.rootOffset;
        slots.attachments.blockOffset = attachments.rootOffset();
        slots.deleted.blockOffset = deleted.rootOffset;
        slots.removals.blockOffset = removals.rootOffset;
    }

    /** See {@link ProfileSyncUnit#addChecks}. */
    void addChecks(List<StateCheck<?>> checks) {
        checks.add(new StateCheck<>(drafts, this::isValidDraft));
        checks.add(new StateCheck<>(byRecipient, key -> {
            ShortGuid id = shortParticipantIds.findShort(key.id());
            DraftProto draft = id == null ? null : drafts.readObject(id);
            return draft != null && key(id, draft).equals(key);
        }));
        checks.add(new StateCheck<>(attachments, this::isValidAttachment));
        checks.add(new StateCheck<>(deleted,
                id -> !drafts.containsObject(id) && isRemovalListed(deleted.get(id), id)));
        checks.add(new StateCheck<>(removals, key -> {
            var timestamp = timestamp(key.operation()).toProto();
            DraftAttachmentProto attachment = attachment(key.id());
            return timestamp.equals(deleted.get(key.id()))
                    || attachment != null && attachment.hasRemovedBy() && timestamp.equals(attachment.getRemovedBy());
        }));
    }

    private boolean isRemovalListed(P2PTimestampProto operation, ShortGuid id) {
        ShortGuid shortOperation = shortParticipantIds.findShort(guid(TimestampP2P.fromProto(operation)));
        return shortOperation != null && removals.contains(new RemovalKey(shortOperation, id));
    }

    private boolean isValidDraft(ShortGuid id) {
        FullGuid fullId = shortParticipantIds.toFull(id);
        DraftProto draft = drafts.readObject(id);
        if (!drafts.parts(id).equals(List.of(0, CONTENT_PART))
                || drafts.length(id, CONTENT_PART) != DataPart.fromProto(draft.getText()).length()
                || !byRecipient.contains(key(id, draft)))
            return false;
        for (GuidProto attachmentId : draft.getAttachmentIdsList()) {
            DraftAttachmentProto attachment =
                    attachment(shortParticipantIds.findShort(FullGuid.fromProto(attachmentId)));
            if (attachment == null || attachment.hasRemovedBy()
                    || !attachment.getDraftId().equals(fullId.toProto()))
                return false;
        }
        return new HashSet<>(draft.getAttachmentIdsList()).size() == draft.getAttachmentIdsCount();
    }

    private boolean isValidAttachment(ShortGuid id) {
        GuidProto fullId = shortParticipantIds.toFull(id).toProto();
        DraftAttachmentProto attachment = attachment(id);
        if (attachment == null)
            return false;
        if (!DataPart.areStored(dataParts(attachment.getAttachment()), attachments, id))
            return false;
        ShortGuid draftId = shortParticipantIds.findShort(FullGuid.fromProto(attachment.getDraftId()));
        if (attachment.hasRemovedBy())
            return hasParts(attachment) && isRemovalListed(attachment.getRemovedBy(), id);
        DraftProto draft = draftId == null ? null : drafts.readObject(draftId);
        return draft != null && draft.getAttachmentIdsList().contains(fullId);
    }

    // ------------------------------------------------------------------
    // Reading
    // ------------------------------------------------------------------

    /** The draft with the given id, or {@code null} if there is none. */
    public Draft get(FullGuid id) {
        ShortGuid shortId = shortParticipantIds.findShort(id);
        return shortId == null ? null : get(shortId);
    }

    /** @throws NoSuchElementException if the draft does not exist */
    Draft require(FullGuid id) {
        Draft draft = get(id);
        if (draft == null)
            throw new NoSuchElementException("The draft does not exist anymore");
        return draft;
    }

    /**
     * Checks that an attachment can be added to a draft. Several devices can exceed
     * the limit together, the draft cannot be sent in this case.
     *
     * @throws NoSuchElementException   if the draft does not exist
     * @throws IllegalArgumentException if the draft has too many attachments
     */
    void checkCanAttach(FullGuid id) {
        if (require(id).attachments().size() >= Message.MAX_ATTACHMENTS)
            throw new IllegalArgumentException(
                    "A message can have at most " + Message.MAX_ATTACHMENTS + " attachments");
    }

    /**
     * The attachments of an existing draft as they have been stored, possibly by another
     * version of the application. A message has to contain them unchanged.
     */
    List<MessageAttachmentProto> attachmentObjects(FullGuid id) {
        return drafts.readObject(existing(id)).getAttachmentIdsList().stream()
                .map(attachment -> attachment(shortParticipantIds.findShort(FullGuid.fromProto(attachment)))
                        .getAttachment())
                .toList();
    }

    private Draft get(ShortGuid id) {
        DraftProto proto = drafts.readObject(id);
        if (proto == null)
            return null;
        var contents = new ArrayList<DraftAttachment>();
        int part = Message.TEXT_PART + 1;
        for (GuidProto attachmentId : proto.getAttachmentIdsList()) {
            FullGuid fullId = FullGuid.fromProto(attachmentId);
            MessageAttachmentProto attachment = attachment(shortParticipantIds.findShort(fullId)).getAttachment();
            contents.add(new DraftAttachment(fullId, Attachment.fromProto(attachment, part)));
            part += attachment.getPartsCount();
        }
        return new Draft(shortParticipantIds.toFull(id),
                ProfileId.fromProto(proto.getRecipient()), proto.getChangedAtMillis(),
                DataPart.fromProto(proto.getText()), Message.readPreview(drafts, id, CONTENT_PART), contents);
    }

    /**
     * The draft for a person, {@code null} if there is none. If there are several,
     * because devices have written one concurrently, it is the one changed last. The
     * next one appears after it was sent or deleted.
     */
    public Draft latest(ProfileId recipient) {
        DraftKey key = latestKey(recipient);
        return key == null ? null : get(key.id());
    }

    /** When a draft for a person was changed last, {@code null} if there is none. */
    Long latestChange(ProfileId recipient) {
        DraftKey key = latestKey(recipient);
        return key == null ? null : key.changedAtMillis();
    }

    private DraftKey latestKey(ProfileId recipient) {
        var entry = byRecipient.lowerEntry(new DraftKey(recipient, Long.MAX_VALUE, MessageTimeKeys.lastId()));
        return entry == null || !entry.key.recipient().equals(recipient) ? null : entry.key;
    }

    private DraftKey key(ShortGuid id, DraftProto draft) {
        return new DraftKey(ProfileId.fromProto(draft.getRecipient()), draft.getChangedAtMillis(),
                shortParticipantIds.toFull(id));
    }

    long textLength(FullGuid draftId) {
        return drafts.length(existing(draftId), CONTENT_PART);
    }

    byte[] readText(FullGuid draftId, long offset, int length) {
        return drafts.read(existing(draftId), CONTENT_PART, offset, length);
    }

    /** Uses the text as text of a partial message. */
    void copyText(FullGuid draftId, MessageKey partialMessage) {
        partialMessages.copyFrom(drafts, existing(draftId), CONTENT_PART, partialMessage, Message.TEXT_PART);
    }

    /**
     * Reads from an attached file, even if it was removed from the draft in the
     * meantime.
     *
     * @throws NoSuchElementException if all devices know that it was removed
     */
    byte[] readFile(FullGuid attachmentId, long offset, int length) {
        ShortGuid id = existing(attachmentId);
        if (!attachments.containsObject(id))
            throw new NoSuchElementException("The attachment does not exist anymore");
        return attachments.read(id, CONTENT_PART, offset, length);
    }

    private ShortGuid existing(FullGuid id) {
        ShortGuid result = shortParticipantIds.findShort(id);
        if (result == null)
            throw new NoSuchElementException("The draft does not exist anymore");
        return result;
    }

    private DraftAttachmentProto attachment(ShortGuid id) {
        return id == null ? null : attachments.readObject(id);
    }

    // ------------------------------------------------------------------
    // Changes
    // ------------------------------------------------------------------

    /** Allocates the id of a new draft or attachment. */
    FullGuid nextId() {
        return unit.nextGuid();
    }

    /**
     * Creates or changes a draft by authoring an operation created by
     * {@link DraftOperations}.
     *
     * @param content the partial message containing the text or file, which is
     *                removed, or {@code null} if there is none
     */
    void record(ByteString operation, MessageKey content) {
        partialMessages.record(operation, content);
        if (content != null)
            partialMessages.remove(content);
    }

    /** Adds an attachment which is not a file to a draft. Returns its id. */
    FullGuid addAttachment(FullGuid draftId, InviteAttachment attachment) {
        checkCanAttach(draftId);
        FullGuid id = nextId();
        record(DraftOperations.addAttachment(draftId, id, attachment), null);
        return id;
    }

    /** Removes an attachment from its draft. Does nothing if it is missing. */
    public void removeAttachment(FullGuid draftId, FullGuid attachmentId) {
        Draft draft = get(draftId);
        if (draft != null && draft.attachments().stream().anyMatch(a -> a.id().equals(attachmentId)))
            record(DraftOperations.removeAttachment(attachmentId), null);
    }

    /** Deletes a draft. Does nothing if it is missing. */
    public void delete(FullGuid id) {
        if (get(id) != null)
            record(DraftOperations.delete(id), null);
    }

    // ------------------------------------------------------------------
    // Applying operations
    // ------------------------------------------------------------------

    /** See {@link ProfileSyncUnit#dataParts}. */
    static List<DataPart> dataParts(ProfileSyncUnitOperationProto operation) {
        return switch (operation.getOperationCase()) {
            case DRAFTCREATE -> List.of(DataPart.fromProto(operation.getDraftCreate().getText()));
            case DRAFTUPDATE -> List.of(DataPart.fromProto(operation.getDraftUpdate().getText()));
            case DRAFTADDATTACHMENT -> dataParts(operation.getDraftAddAttachment().getAttachment());
            default -> List.of();
        };
    }

    private static List<DataPart> dataParts(MessageAttachmentProto attachment) {
        if (attachment.getPartsCount() > MAX_ATTACHMENT_PARTS)
            throw new IllegalArgumentException("The attachment has too many parts");
        return attachment.getPartsList().stream().map(DataPart::fromProto).toList();
    }

    /** Whether data belongs to the attachment, such as the content of a file. */
    private static boolean hasParts(DraftAttachmentProto attachment) {
        return attachment.getAttachment().getPartsCount() > 0;
    }

    /**
     * See {@link ProfileSyncUnit#apply}.
     *
     * @return false if the operation is not a draft operation
     * @throws IllegalArgumentException if the operation is malformed. Nothing is
     *                                  changed in this case.
     */
    boolean apply(TimestampP2P timestamp, ProfileSyncUnitOperationProto operation) {
        switch (operation.getOperationCase()) {
            case DRAFTCREATE -> applyCreate(timestamp, operation.getDraftCreate());
            case DRAFTUPDATE -> applyUpdate(timestamp, operation.getDraftUpdate());
            case DRAFTADDATTACHMENT -> applyAddAttachment(timestamp, operation.getDraftAddAttachment());
            case DRAFTREMOVEATTACHMENT -> applyRemoveAttachment(timestamp, operation.getDraftRemoveAttachment());
            case DRAFTDELETE -> applyDelete(timestamp, FullGuid.fromProto(operation.getDraftDelete().getId()));
            default -> {
                return false;
            }
        }
        return true;
    }

    private void applyCreate(TimestampP2P timestamp, DraftCreateOperationProto create) {
        ShortGuid id = shortParticipantIds.toShort(FullGuid.fromProto(create.getId()));
        if (drafts.containsObject(id))
            return;
        var draft = DraftProto.newBuilder().setChangedAtMillis(create.getChangedAtMillis())
                .setText(create.getText()).setRecipient(ProfileId.fromProto(create.getRecipient()).toProto());
        drafts.copyFrom(operationParts, timestamp, CONTENT_PART, id, CONTENT_PART);
        put(id, null, draft.build());
    }

    private void applyUpdate(TimestampP2P timestamp, DraftUpdateOperationProto update) {
        ShortGuid id = shortParticipantIds.findShort(FullGuid.fromProto(update.getId()));
        DraftProto existing = id == null ? null : drafts.readObject(id);
        if (existing == null)
            return; // sent or deleted
        drafts.copyFrom(operationParts, timestamp, CONTENT_PART, id, CONTENT_PART);
        put(id, existing, existing.toBuilder().setChangedAtMillis(update.getChangedAtMillis())
                .setText(update.getText()).build());
    }

    private void applyAddAttachment(TimestampP2P timestamp, DraftAddAttachmentOperationProto add) {
        int parts = dataParts(add.getAttachment()).size();
        FullGuid fullId = FullGuid.fromProto(add.getId());
        ShortGuid draftId = shortParticipantIds.toShort(FullGuid.fromProto(add.getDraftId()));
        ShortGuid id = shortParticipantIds.toShort(fullId);
        if (attachments.containsObject(id))
            return;
        DraftProto draft = drafts.readObject(draftId);
        // If the draft was deleted concurrently, the author might have sent it with
        // this
        // file. Not possible anymore if all devices know that it was deleted
        P2PTimestampProto deletedBy = draft == null && parts > 0 ? deleted.get(draftId) : null;
        if (draft == null && deletedBy == null)
            return;
        var added = DraftAttachmentProto.newBuilder().setDraftId(add.getDraftId())
                .setAttachment(add.getAttachment()).build();
        if (deletedBy == null)
            attachments.writeObject(id, added);
        else
            hide(id, added, TimestampP2P.fromProto(deletedBy));
        for (int part = 1; part <= parts; part++)
            attachments.copyFrom(operationParts, timestamp, part, id, part);
        if (draft != null)
            put(draftId, draft, draft.toBuilder().addAttachmentIds(fullId.toProto())
                    .setChangedAtMillis(add.getChangedAtMillis()).build());
    }

    private void applyRemoveAttachment(TimestampP2P timestamp, DraftRemoveAttachmentOperationProto remove) {
        FullGuid fullId = FullGuid.fromProto(remove.getId());
        ShortGuid id = shortParticipantIds.findShort(fullId);
        DraftAttachmentProto attachment = attachment(id);
        if (attachment == null || attachment.hasRemovedBy())
            return;
        // an attachment which is not removed belongs to an existing draft
        ShortGuid draftId = shortParticipantIds.findShort(FullGuid.fromProto(attachment.getDraftId()));
        DraftProto draft = drafts.readObject(draftId);
        var ids = new ArrayList<>(draft.getAttachmentIdsList());
        ids.remove(fullId.toProto());
        put(draftId, draft, draft.toBuilder().clearAttachmentIds().addAllAttachmentIds(ids)
                .setChangedAtMillis(remove.getChangedAtMillis()).build());
        hide(id, attachment, timestamp);
        removeAcknowledged();
    }

    private void applyDelete(TimestampP2P timestamp, FullGuid draftId) {
        ShortGuid id = shortParticipantIds.findShort(draftId);
        DraftProto draft = id == null ? null : drafts.readObject(id);
        if (draft == null)
            return;
        for (GuidProto attachmentId : draft.getAttachmentIdsList()) {
            ShortGuid shortId = shortParticipantIds.findShort(FullGuid.fromProto(attachmentId));
            hide(shortId, attachment(shortId), timestamp);
        }
        remove(id, draft);
        deleted.put(id, timestamp.toProto());
        removals.put(new RemovalKey(shortParticipantIds.toShort(guid(timestamp)), id), Empty.getDefaultInstance());
        removeAcknowledged();
    }

    /**
     * Removes an attachment from the view, but keeps the content of a file. See
     * {@link #attachments}.
     */
    private void hide(ShortGuid id, DraftAttachmentProto attachment, TimestampP2P removedBy) {
        if (hasParts(attachment)) {
            attachments.writeObject(id, attachment.toBuilder().setRemovedBy(removedBy.toProto()).build());
            removals.put(new RemovalKey(shortParticipantIds.toShort(guid(removedBy)), id), Empty.getDefaultInstance());
        } else
            attachments.remove(id);
    }

    /**
     * Removes the files which have been removed from their draft, once no operation
     * sending the draft with them can arrive anymore. Has to be called whenever
     * further operations have been acknowledged.
     */
    void removeAcknowledged() {
        RemovalKey key = removals.higherKey(null);
        while (key != null) {
            // the operations of the same author are next to each other
            int author = key.operation().shortParticipantId();
            long acknowledged = unit.acknowledgedByAll(timestamp(key.operation()).participantId());
            while (key != null && key.operation().shortParticipantId() == author
                    && key.operation().counter() <= acknowledged) {
                removals.remove(key);
                // an id is only used by one of them
                if (!deleted.remove(key.id()))
                    attachments.remove(key.id());
                key = removals.higherKey(key);
            }
            if (key != null && key.operation().shortParticipantId() == author)
                key = removals.higherKey(new RemovalKey(new ShortGuid(author, Long.MAX_VALUE), key.id()));
        }
    }

    private static FullGuid guid(TimestampP2P timestamp) {
        return new FullGuid(timestamp.participantId(), timestamp.counter());
    }

    private TimestampP2P timestamp(ShortGuid operation) {
        FullGuid guid = shortParticipantIds.toFull(operation);
        return new TimestampP2P(guid.counter(), guid.participantId());
    }

    /**
     * Finds the attachments of a message being sent which have data, such as files. They
     * can have been removed from the draft concurrently. Does not read the attachments, as
     * the result has to be the same on all devices, even if some do not support them.
     *
     * @return {@code null} if an attachment is missing or does not match the message
     */
    List<ShortGuid> findFiles(MessageProto message, List<GuidProto> attachmentIds) {
        var files = message.getAttachmentsList().stream().filter(attachment -> attachment.getPartsCount() > 0)
                .toList();
        if (files.size() != attachmentIds.size())
            return null;
        var result = new ArrayList<ShortGuid>();
        for (int i = 0; i < files.size(); i++) {
            ShortGuid id = shortParticipantIds.findShort(FullGuid.fromProto(attachmentIds.get(i)));
            DraftAttachmentProto attachment = attachment(id);
            if (attachment == null || !attachment.getDraftId().equals(message.getId())
                    || !attachment.getAttachment().equals(files.get(i)))
                return null;
            result.add(id);
        }
        return result;
    }

    /**
     * Copies the data of an attachment.
     *
     * @param firstPart the number of the first part in the target
     * @return the number of parts
     */
    <K> int copyParts(ShortGuid attachmentId, BlobPartMap<K> target, K key, int firstPart) {
        int parts = attachment(attachmentId).getAttachment().getPartsCount();
        for (int i = 0; i < parts; i++)
            target.copyFrom(attachments, attachmentId, i + 1, key, firstPart + i);
        return parts;
    }

    /**
     * Removes a draft which was sent. As a draft can only be sent once, its files
     * are not needed anymore.
     *
     * @param files see {@link #findFiles}
     */
    void removeSent(ShortGuid draftId, List<ShortGuid> files) {
        DraftProto draft = drafts.readObject(draftId);
        if (draft != null) {
            for (GuidProto attachmentId : draft.getAttachmentIdsList())
                attachments.remove(shortParticipantIds.findShort(FullGuid.fromProto(attachmentId)));
            remove(draftId, draft);
        }
        for (ShortGuid file : files) {
            DraftAttachmentProto attachment = attachment(file);
            if (attachment == null)
                continue; // belonged to the draft
            if (attachment.hasRemovedBy())
                removals.remove(new RemovalKey(shortParticipantIds.findShort(
                        guid(TimestampP2P.fromProto(attachment.getRemovedBy()))), file));
            attachments.remove(file);
        }
    }

    private void put(ShortGuid id, DraftProto existing, DraftProto draft) {
        if (existing != null)
            byRecipient.remove(key(id, existing));
        drafts.writeObject(id, draft);
        DraftKey key = key(id, draft);
        byRecipient.put(key, Empty.getDefaultInstance());
        changed.accept(key.recipient());
    }

    private void remove(ShortGuid id, DraftProto draft) {
        DraftKey key = key(id, draft);
        byRecipient.remove(key);
        drafts.remove(id);
        changed.accept(key.recipient());
    }
}
