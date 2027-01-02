package com.github.ruediste.p2psync.sharing;

import java.util.List;

import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.profile.ProfileSyncUnit;
import com.github.ruediste.p2psync.proto.Profile.ProfileSyncUnitOperationProto;
import com.github.ruediste.p2psync.proto.Sharing.SharedUnitInvitationAnswerOperationProto;
import com.github.ruediste.p2psync.proto.Sharing.SharedUnitInvitationAnswerProto;
import com.github.ruediste.p2psync.storage.BTree;
import com.github.ruediste.p2psync.storage.BTreeConfig;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.DataStorage.Area;
import com.github.ruediste.p2psync.storage.SlotBlock;
import com.github.ruediste.p2psync.storage.SlotBlock.RefSlot;
import com.github.ruediste.p2psync.sync.StateCheck;

/**
 * Which invitations to albums the owner of a {@link ProfileSyncUnit} has answered, in its current
 * state. The invitations themselves are attached to the messages. Answering one also concerns the
 * earlier ones to the same album, but not those received later.
 */
public final class AnsweredInvitationStore {
    private static final BTreeConfig<FullGuid, SharedUnitInvitationAnswerProto> CONFIG = BTreeConfig.create(Area.META,
            FullGuid.KEY_TYPE, SharedUnitInvitationAnswerProto.parser());

    /** The slots of a block referencing the answers. */
    public static final class Slots {
        private final RefSlot answers;

        public Slots(SlotBlock<?> block) {
            answers = block.refSlot(CONFIG);
        }
    }

    private final ProfileSyncUnit unit;
    private final BTree<FullGuid, SharedUnitInvitationAnswerProto> answers;

    public AnsweredInvitationStore(DataStorage storage, ProfileSyncUnit unit) {
        this.unit = unit;
        answers = new BTree<>(storage, CONFIG, 0);
    }

    public void load(Slots slots) {
        answers.rootOffset = slots.answers.blockOffset;
    }

    public void save(Slots slots) {
        slots.answers.blockOffset = answers.rootOffset;
    }

    /** See {@link ProfileSyncUnit#addChecks}. */
    public void addChecks(List<StateCheck<?>> checks) {
        checks.add(new StateCheck<>(answers, album -> answers.get(album) != null));
    }

    /** @param receivedAtMillis when the message with the invitation was received */
    public boolean isAnswered(FullGuid album, long receivedAtMillis) {
        var answer = answers.get(album);
        return answer != null && receivedAtMillis <= answer.getReceivedAtMillis();
    }

    /** See {@link #isAnswered}. */
    public void answer(FullGuid album, long receivedAtMillis) {
        if (!isAnswered(album, receivedAtMillis))
            unit.record(ProfileSyncUnitOperationProto.newBuilder().setAlbumInvitationAnswer(
                    SharedUnitInvitationAnswerOperationProto.newBuilder().setFolderId(album.toProto())
                            .setReceivedAtMillis(receivedAtMillis)).build());
    }

    /**
     * See {@link ProfileSyncUnit#apply}.
     *
     * @return false if it is another operation
     * @throws IllegalArgumentException if the operation is malformed
     */
    public boolean apply(ProfileSyncUnitOperationProto operation) {
        if (!operation.hasAlbumInvitationAnswer())
            return false;
        var answer = operation.getAlbumInvitationAnswer();
        var album = FullGuid.fromProto(answer.getFolderId());
        // another device can have answered a later one
        if (!isAnswered(album, answer.getReceivedAtMillis()))
            answers.put(album, SharedUnitInvitationAnswerProto.newBuilder()
                    .setReceivedAtMillis(answer.getReceivedAtMillis()).build());
        return true;
    }
}
