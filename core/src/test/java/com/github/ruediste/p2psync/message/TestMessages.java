package com.github.ruediste.p2psync.message;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.folder.FolderInvite;
import com.github.ruediste.p2psync.folder.FolderRole;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.message.Message.InviteAttachment;
import com.github.ruediste.p2psync.profile.ProfileSyncUnit;

/**
 * Sends messages in tests the same way as the UI does: by creating and sending
 * a draft.
 */
public final class TestMessages {
    private TestMessages() {
    }

    /** An invitation to a folder which does not exist. */
    public static InviteAttachment invite(String label) {
        var profile = ProfileId.fromBytes(new byte[ProfileId.LENGTH]);
        return new InviteAttachment(
                new FolderInvite(ProfileSyncUnit.syncUnitId(profile), label, FolderRole.WRITER, Set.of(profile)));
    }

    public static Message send(Device device, ProfileId sender, ProfileId recipient, String text) {
        return send(device, sender, recipient, text, List.of());
    }

    public static Message send(Device device, ProfileId sender, ProfileId recipient, String text, List<Path> files,
            InviteAttachment... invites) {
        FullGuid draftId = device.drafts.create(sender, recipient, text);
        for (Path file : files)
            device.drafts.addFile(sender, draftId, file);
        for (InviteAttachment invite : invites)
            device.modify(() -> device.profileSyncUnit(sender).messages.drafts.addAttachment(draftId, invite));
        return send(device, sender, draftId);
    }

    /** Sends a draft which is expected to be valid. */
    public static Message send(Device device, ProfileId sender, FullGuid draftId) {
        return assertInstanceOf(SendResult.Sent.class, device.messages.sendDraft(sender, draftId)).message();
    }
}
