package com.github.ruediste.p2psync.message;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.NoSuchElementException;

import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ShortGuid;
import com.github.ruediste.p2psync.identity.TimestampP2P;
import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.message.Draft.DraftAttachment;
import com.github.ruediste.p2psync.message.Message.Attachment;
import com.github.ruediste.p2psync.message.Message.FileAttachment;
import com.github.ruediste.p2psync.message.Message.SampleInvite;
import com.github.ruediste.p2psync.message.MessageTimeKeys.OutgoingKey;
import com.github.ruediste.p2psync.proto.Sync.DraftAddAttachmentOperationProto;
import com.github.ruediste.p2psync.proto.Sync.DraftAttachmentProto;
import com.github.ruediste.p2psync.proto.Sync.DraftCreateOperationProto;
import com.github.ruediste.p2psync.proto.Sync.DraftProto;
import com.github.ruediste.p2psync.proto.Sync.DraftRemoveAttachmentOperationProto;
import com.github.ruediste.p2psync.proto.Sync.DraftUpdateOperationProto;
import com.github.ruediste.p2psync.proto.Sync.GuidProto;
import com.github.ruediste.p2psync.proto.Sync.MessageAttachmentProto;
import com.github.ruediste.p2psync.proto.Sync.UserSyncUnitOperationProto;
import com.github.ruediste.p2psync.storage.BTree;
import com.github.ruediste.p2psync.storage.BTreeConfig;
import com.github.ruediste.p2psync.storage.BlobPartMap;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.DataStorage.Area;
import com.github.ruediste.p2psync.storage.SlotBlock;
import com.github.ruediste.p2psync.storage.SlotBlock.RefSlot;
import com.github.ruediste.p2psync.storage.TypedBlobPartMap;
import com.github.ruediste.p2psync.sync.ShortAuthorIdMap;
import com.github.ruediste.p2psync.sync.StateCheck;
import com.github.ruediste.p2psync.user.UserSyncUnit;
import com.google.protobuf.ByteString;
import com.google.protobuf.Empty;

/**
 * The drafts in the current state of a {@link UserSyncUnit}, see
 * {@code doc/messages.md}. Part of the {@link MessageStore}, which removes the
 * drafts sent.
 */
final class DraftStore {
    /**
     * The part of a draft containing the text, of an attachment containing the
     * file, and of the operations.
     */
    private static final int CONTENT_PART = 1;

    static final BlobPartMap.Config<ShortGuid> BLOBS_CONFIG = new BlobPartMap.Config<>(Area.META, ShortGuid.KEY_TYPE);
    static final BTreeConfig<OutgoingKey, Empty> TIMES_CONFIG = BTreeConfig.create(Area.META, OutgoingKey.KEY_TYPE,
            Empty.parser());

    /** The slots of a block referencing the drafts. */
    static final class Slots {
        private final RefSlot drafts;
        private final RefSlot times;
        private final RefSlot attachments;

        Slots(SlotBlock<?> block) {
            drafts = block.refSlot(BLOBS_CONFIG);
            times = block.refSlot(TIMES_CONFIG);
            attachments = block.refSlot(BLOBS_CONFIG);
        }
    }

    /** Part 0 is the {@link DraftProto}, part 1 the text. */
    final TypedBlobPartMap<ShortGuid, DraftProto> drafts;
    /** The drafts by the time of the last change. */
    final BTree<OutgoingKey, Empty> times;
    /**
     * Part 0 is the {@link DraftAttachmentProto}, part 1 the content of a file.
     * Also contains the files removed from their draft, as an operation of another
     * node sending the draft with the file might arrive later.
     */
    final TypedBlobPartMap<ShortGuid, DraftAttachmentProto> attachments;

    private final UserSyncUnit unit;
    private final PartialMessageStore partialMessages;
    private final BlobPartMap<TimestampP2P> operationParts;
    private final ShortAuthorIdMap shortAuthorIds;

    DraftStore(DataStorage storage, UserSyncUnit unit, PartialMessageStore partialMessages) {
        drafts = new TypedBlobPartMap<>(storage, BLOBS_CONFIG, DraftProto.parser());
        times = new BTree<>(storage, TIMES_CONFIG, 0);
        attachments = new TypedBlobPartMap<>(storage, BLOBS_CONFIG, DraftAttachmentProto.parser());
        this.unit = unit;
        this.partialMessages = partialMessages;
        operationParts = unit.operations.log;
        shortAuthorIds = unit.shortAuthorIds;
    }

    void load(Slots slots) {
        drafts.setRootOffset(slots.drafts.blockOffset);
        times.rootOffset = slots.times.blockOffset;
        attachments.setRootOffset(slots.attachments.blockOffset);
    }

    void save(Slots slots) {
        slots.drafts.blockOffset = drafts.rootOffset();
        slots.times.blockOffset = times.rootOffset;
        slots.attachments.blockOffset = attachments.rootOffset();
    }

    /** See {@link UserSyncUnit#addChecks}. */
    void addChecks(List<StateCheck<?>> checks) {
        checks.add(new StateCheck<>(drafts, this::isValidDraft));
        checks.add(new StateCheck<>(times, key -> {
            DraftProto draft = drafts.readObject(key.messageId());
            return draft != null && draft.getChangedAtMillis() == key.sentAtMillis();
        }));
        checks.add(new StateCheck<>(attachments, this::isValidAttachment));
    }

    private boolean isValidDraft(ShortGuid id) {
        FullGuid fullId = shortAuthorIds.toFull(id);
        DraftProto draft = drafts.readObject(id);
        if (!drafts.parts(id).equals(List.of(0, CONTENT_PART))
                || !times.contains(new OutgoingKey(draft.getChangedAtMillis(), id)))
            return false;
        if (draft.hasRecipient())
            UserId.fromProto(draft.getRecipient()); // checks the format
        for (GuidProto attachmentId : draft.getAttachmentIdsList()) {
            DraftAttachmentProto attachment = attachment(shortAuthorIds.findShort(FullGuid.fromProto(attachmentId)));
            if (attachment == null || attachment.getRemoved()
                    || !attachment.getDraftId().equals(fullId.toProto()))
                return false;
        }
        return new HashSet<>(draft.getAttachmentIdsList()).size() == draft.getAttachmentIdsCount();
    }

    private boolean isValidAttachment(ShortGuid id) {
        GuidProto fullId = shortAuthorIds.toFull(id).toProto();
        DraftAttachmentProto attachment = attachment(id);
        if (attachment == null)
            return false;
        boolean isFile = Attachment.fromProto(attachment.getAttachment(), CONTENT_PART) instanceof FileAttachment;
        if (!attachments.parts(id).equals(isFile ? List.of(0, CONTENT_PART) : List.of(0))
                || isFile && attachments.length(id, CONTENT_PART) != attachment.getAttachment().getFile().getSize())
            return false;
        ShortGuid draftId = shortAuthorIds.findShort(FullGuid.fromProto(attachment.getDraftId()));
        if (attachment.getRemoved())
            return isFile;
        DraftProto draft = draftId == null ? null : drafts.readObject(draftId);
        return draft != null && draft.getAttachmentIdsList().contains(fullId);
    }

    // ------------------------------------------------------------------
    // Reading
    // ------------------------------------------------------------------

    /** The draft with the given id, or {@code null} if there is none. */
    Draft get(FullGuid id) {
        ShortGuid shortId = shortAuthorIds.findShort(id);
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
     * Checks that an attachment can be added to a draft. Several nodes can exceed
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

    private Draft get(ShortGuid id) {
        DraftProto proto = drafts.readObject(id);
        if (proto == null)
            return null;
        var contents = new ArrayList<DraftAttachment>();
        int part = Message.TEXT_PART;
        for (GuidProto attachmentId : proto.getAttachmentIdsList()) {
            FullGuid fullId = FullGuid.fromProto(attachmentId);
            MessageAttachmentProto attachment = attachment(shortAuthorIds.findShort(fullId)).getAttachment();
            if (attachment.hasFile())
                part++;
            contents.add(new DraftAttachment(fullId, Attachment.fromProto(attachment, part)));
        }
        return new Draft(shortAuthorIds.toFull(id),
                proto.hasRecipient() ? UserId.fromProto(proto.getRecipient()) : null, proto.getChangedAtMillis(),
                Message.readPreview(drafts, id, CONTENT_PART), contents);
    }

    /**
     * The drafts, the one changed last first.
     *
     * @param before only return drafts before this one, {@code null} to start with
     *               the latest
     * @param limit  the maximum number of drafts returned
     */
    List<Draft> list(MessageCursor before, int limit) {
        var result = new ArrayList<Draft>();
        var entry = before == null ? times.lastEntry() : times.lowerEntry(OutgoingKey.of(before, shortAuthorIds));
        while (entry != null && result.size() < limit) {
            result.add(get(entry.key.messageId()));
            entry = times.lowerEntry(entry.key);
        }
        return result;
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
     */
    byte[] readFile(FullGuid attachmentId, long offset, int length) {
        return attachments.read(existing(attachmentId), CONTENT_PART, offset, length);
    }

    private ShortGuid existing(FullGuid id) {
        ShortGuid result = shortAuthorIds.findShort(id);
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
     * @param content     the partial message containing the text or file, which is
     *                    removed, or {@code null} if there is none
     * @param contentHash the hash of the operation, {@code null} to calculate it
     */
    void record(ByteString operation, MessageKey content, byte[] contentHash) {
        partialMessages.record(operation, content, contentHash);
        if (content != null)
            partialMessages.remove(content);
    }

    /** Adds an attachment which is not a file to a draft. Returns its id. */
    FullGuid addAttachment(FullGuid draftId, SampleInvite attachment) {
        checkCanAttach(draftId);
        FullGuid id = nextId();
        record(DraftOperations.addAttachment(draftId, id, attachment), null, null);
        return id;
    }

    /** Removes an attachment from its draft. Does nothing if it is missing. */
    void removeAttachment(FullGuid draftId, FullGuid attachmentId) {
        Draft draft = get(draftId);
        if (draft != null && draft.attachments().stream().anyMatch(a -> a.id().equals(attachmentId)))
            record(DraftOperations.removeAttachment(attachmentId), null, null);
    }

    /** Deletes a draft. Does nothing if it is missing. */
    void delete(FullGuid id) {
        if (get(id) != null)
            record(DraftOperations.delete(id), null, null);
    }

    // ------------------------------------------------------------------
    // Applying operations
    // ------------------------------------------------------------------

    /**
     * See {@link UserSyncUnit#apply}.
     *
     * @return false if the operation is not a draft operation
     * @throws IllegalArgumentException if the operation is malformed. Nothing is
     *                                  changed in this case.
     */
    boolean apply(TimestampP2P timestamp, UserSyncUnitOperationProto operation) {
        switch (operation.getOperationCase()) {
            case DRAFTCREATE -> applyCreate(timestamp, operation.getDraftCreate());
            case DRAFTUPDATE -> applyUpdate(timestamp, operation.getDraftUpdate());
            case DRAFTADDATTACHMENT -> applyAddAttachment(timestamp, operation.getDraftAddAttachment());
            case DRAFTREMOVEATTACHMENT -> applyRemoveAttachment(operation.getDraftRemoveAttachment());
            case DRAFTDELETE -> applyDelete(FullGuid.fromProto(operation.getDraftDelete().getId()));
            default -> {
                return false;
            }
        }
        return true;
    }

    private void applyCreate(TimestampP2P timestamp, DraftCreateOperationProto create) {
        checkContent(timestamp, true);
        ShortGuid id = shortAuthorIds.toShort(FullGuid.fromProto(create.getId()));
        if (drafts.containsObject(id))
            return;
        var draft = DraftProto.newBuilder().setChangedAtMillis(create.getChangedAtMillis());
        if (create.hasRecipient())
            draft.setRecipient(UserId.fromProto(create.getRecipient()).toProto());
        drafts.copyFrom(operationParts, timestamp, CONTENT_PART, id, CONTENT_PART);
        put(id, null, draft.build());
    }

    private void applyUpdate(TimestampP2P timestamp, DraftUpdateOperationProto update) {
        boolean textChanged = operationParts.contains(timestamp, CONTENT_PART);
        checkContent(timestamp, textChanged);
        UserId recipient = update.hasRecipient() ? UserId.fromProto(update.getRecipient()) : null;
        ShortGuid id = shortAuthorIds.findShort(FullGuid.fromProto(update.getId()));
        DraftProto existing = id == null ? null : drafts.readObject(id);
        if (existing == null)
            return; // sent or deleted
        var draft = existing.toBuilder().setChangedAtMillis(update.getChangedAtMillis());
        if (update.getRecipientChanged()) {
            draft.clearRecipient();
            if (recipient != null)
                draft.setRecipient(recipient.toProto());
        }
        if (textChanged)
            drafts.copyFrom(operationParts, timestamp, CONTENT_PART, id, CONTENT_PART);
        put(id, existing, draft.build());
    }

    private void applyAddAttachment(TimestampP2P timestamp, DraftAddAttachmentOperationProto add) {
        Attachment attachment = Attachment.fromProto(add.getAttachment(), CONTENT_PART);
        boolean isFile = attachment instanceof FileAttachment;
        checkContent(timestamp, isFile);
        if (attachment instanceof FileAttachment file
                && operationParts.length(timestamp, CONTENT_PART) != file.size())
            throw new IllegalArgumentException("The file size does not match the attachment");
        FullGuid fullId = FullGuid.fromProto(add.getId());
        ShortGuid draftId = shortAuthorIds.toShort(FullGuid.fromProto(add.getDraftId()));
        ShortGuid id = shortAuthorIds.toShort(fullId);
        if (attachments.containsObject(id))
            return;
        DraftProto draft = drafts.readObject(draftId);
        if (draft == null && !isFile)
            return;
        attachments.writeObject(id, DraftAttachmentProto.newBuilder().setDraftId(add.getDraftId())
                .setAttachment(add.getAttachment())
                // The draft was deleted concurrently, but the author might have sent it with
                // this file
                .setRemoved(draft == null).build());
        if (isFile)
            attachments.copyFrom(operationParts, timestamp, CONTENT_PART, id, CONTENT_PART);
        if (draft != null)
            put(draftId, draft, draft.toBuilder().addAttachmentIds(fullId.toProto())
                    .setChangedAtMillis(add.getChangedAtMillis()).build());
    }

    private void applyRemoveAttachment(DraftRemoveAttachmentOperationProto remove) {
        FullGuid fullId = FullGuid.fromProto(remove.getId());
        ShortGuid id = shortAuthorIds.findShort(fullId);
        DraftAttachmentProto attachment = attachment(id);
        if (attachment == null || attachment.getRemoved())
            return;
        // an attachment which is not removed belongs to an existing draft
        ShortGuid draftId = shortAuthorIds.findShort(FullGuid.fromProto(attachment.getDraftId()));
        DraftProto draft = drafts.readObject(draftId);
        var ids = new ArrayList<>(draft.getAttachmentIdsList());
        ids.remove(fullId.toProto());
        put(draftId, draft, draft.toBuilder().clearAttachmentIds().addAllAttachmentIds(ids)
                .setChangedAtMillis(remove.getChangedAtMillis()).build());
        hide(id, attachment);
    }

    private void applyDelete(FullGuid draftId) {
        ShortGuid id = shortAuthorIds.findShort(draftId);
        DraftProto draft = id == null ? null : drafts.readObject(id);
        if (draft == null)
            return;
        for (GuidProto attachmentId : draft.getAttachmentIdsList()) {
            ShortGuid shortId = shortAuthorIds.findShort(FullGuid.fromProto(attachmentId));
            hide(shortId, attachment(shortId));
        }
        remove(id, draft);
    }

    /**
     * Removes an attachment from the view, but keeps the content of a file. See
     * {@link #attachments}.
     */
    private void hide(ShortGuid id, DraftAttachmentProto attachment) {
        if (attachment.getAttachment().hasFile())
            attachments.writeObject(id, attachment.toBuilder().setRemoved(true).build());
        else
            attachments.remove(id);
    }

    /**
     * Finds the files of a message being sent. They can have been removed from the
     * draft concurrently.
     *
     * @return {@code null} if a file is missing or does not match the message
     */
    List<ShortGuid> findFiles(Message message, List<GuidProto> attachmentIds) {
        List<FileAttachment> files = message.files();
        if (files.size() != attachmentIds.size())
            return null;
        var result = new ArrayList<ShortGuid>();
        for (int i = 0; i < files.size(); i++) {
            FileAttachment file = files.get(i);
            ShortGuid id = shortAuthorIds.findShort(FullGuid.fromProto(attachmentIds.get(i)));
            DraftAttachmentProto attachment = attachment(id);
            if (attachment == null || !attachment.getDraftId().equals(message.key().messageId().toProto())
                    || !attachment.getAttachment().hasFile()
                    || !Attachment.fromProto(attachment.getAttachment(), file.part()).equals(file))
                return null;
            result.add(id);
        }
        return result;
    }

    <K> void copyFile(ShortGuid attachmentId, BlobPartMap<K> target, K key, int part) {
        target.copyFrom(attachments, attachmentId, CONTENT_PART, key, part);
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
                attachments.remove(shortAuthorIds.findShort(FullGuid.fromProto(attachmentId)));
            remove(draftId, draft);
        }
        files.forEach(attachments::remove);
    }

    private void checkContent(TimestampP2P timestamp, boolean expected) {
        var dataParts = operationParts.parts(timestamp).stream().filter(part -> part != 0).toList();
        if (!dataParts.equals(expected ? List.of(CONTENT_PART) : List.of()))
            throw new IllegalArgumentException("Unexpected data parts " + dataParts);
    }

    private void put(ShortGuid id, DraftProto existing, DraftProto draft) {
        if (existing != null)
            times.remove(new OutgoingKey(existing.getChangedAtMillis(), id));
        drafts.writeObject(id, draft);
        times.put(new OutgoingKey(draft.getChangedAtMillis(), id), Empty.getDefaultInstance());
    }

    private void remove(ShortGuid id, DraftProto draft) {
        times.remove(new OutgoingKey(draft.getChangedAtMillis(), id));
        drafts.remove(id);
    }
}
