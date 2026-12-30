package com.github.ruediste.p2psync.message;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.folder.FolderInvite;
import com.github.ruediste.p2psync.folder.FolderRole;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.message.Message.InviteAttachment;
import com.github.ruediste.p2psync.user.UserSyncUnit;

/**
 * Sends messages in tests the same way as the UI does: by creating and sending
 * a draft.
 */
public final class TestMessages {
    private TestMessages() {
    }

    /** An invitation to a folder which does not exist. */
    public static InviteAttachment invite(String label) {
        var user = UserId.fromBytes(new byte[UserId.LENGTH]);
        return new InviteAttachment(
                new FolderInvite(UserSyncUnit.syncUnitId(user), label, FolderRole.WRITER, Set.of(user)));
    }

    public static Message send(Device device, UserId sender, UserId recipient, String text) {
        return send(device, sender, recipient, text, List.of());
    }

    public static Message send(Device device, UserId sender, UserId recipient, String text, List<Path> files,
            InviteAttachment... invites) {
        FullGuid draftId = device.drafts.create(sender, recipient, text);
        for (Path file : files)
            device.drafts.addFile(sender, draftId, file);
        for (InviteAttachment invite : invites)
            device.modify(() -> device.userSyncUnit(sender).messages.drafts.addAttachment(draftId, invite));
        return send(device, sender, draftId);
    }

    /** Sends a draft which is expected to be valid. */
    public static Message send(Device device, UserId sender, FullGuid draftId) {
        return assertInstanceOf(SendResult.Sent.class, device.messages.sendDraft(sender, draftId)).message();
    }
}
