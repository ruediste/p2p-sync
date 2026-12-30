package com.github.ruediste.p2psync.message;

import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.message.Message.Attachment;
import com.github.ruediste.p2psync.proto.Draft.DraftAddAttachmentOperationProto;
import com.github.ruediste.p2psync.proto.Draft.DraftCreateOperationProto;
import com.github.ruediste.p2psync.proto.Draft.DraftDeleteOperationProto;
import com.github.ruediste.p2psync.proto.Draft.DraftRemoveAttachmentOperationProto;
import com.github.ruediste.p2psync.proto.Draft.DraftUpdateOperationProto;
import com.github.ruediste.p2psync.proto.Profile.ProfileSyncUnitOperationProto;
import com.github.ruediste.p2psync.sync.DataPart;
import com.google.protobuf.ByteString;

/**
 * Creates the serialized operations changing drafts, using the current time.
 */
final class DraftOperations {
    private DraftOperations() {
    }

    /** The text is the data part. @param recipient can be {@code null} */
    static ByteString create(FullGuid id, ProfileId recipient, DataPart text) {
        var create = DraftCreateOperationProto.newBuilder().setId(id.toProto()).setText(text.toProto())
                .setChangedAtMillis(System.currentTimeMillis());
        if (recipient != null)
            create.setRecipient(recipient.toProto());
        return ProfileSyncUnitOperationProto.newBuilder().setDraftCreate(create).build().toByteString();
    }

    /**
     * If the text changed, it is the data part.
     *
     * @param text      the new text, {@code null} if it did not change
     * @param recipient the new recipient, {@code null} to clear it. Ignored if it
     *                  did not change.
     */
    static ByteString update(FullGuid id, boolean recipientChanged, ProfileId recipient, DataPart text) {
        var update = DraftUpdateOperationProto.newBuilder().setId(id.toProto())
                .setRecipientChanged(recipientChanged).setChangedAtMillis(System.currentTimeMillis());
        if (recipientChanged && recipient != null)
            update.setRecipient(recipient.toProto());
        if (text != null)
            update.setText(text.toProto());
        return ProfileSyncUnitOperationProto.newBuilder().setDraftUpdate(update).build().toByteString();
    }

    /** The content of a file is the data part. */
    static ByteString addAttachment(FullGuid draftId, FullGuid id, Attachment attachment) {
        return ProfileSyncUnitOperationProto.newBuilder().setDraftAddAttachment(DraftAddAttachmentOperationProto
                .newBuilder().setDraftId(draftId.toProto()).setId(id.toProto()).setAttachment(attachment.toProto())
                .setChangedAtMillis(System.currentTimeMillis())).build().toByteString();
    }

    static ByteString removeAttachment(FullGuid id) {
        return ProfileSyncUnitOperationProto.newBuilder().setDraftRemoveAttachment(DraftRemoveAttachmentOperationProto
                .newBuilder().setId(id.toProto()).setChangedAtMillis(System.currentTimeMillis())).build()
                .toByteString();
    }

    static ByteString delete(FullGuid id) {
        return ProfileSyncUnitOperationProto.newBuilder()
                .setDraftDelete(DraftDeleteOperationProto.newBuilder().setId(id.toProto())).build().toByteString();
    }
}
