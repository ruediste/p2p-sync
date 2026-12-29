package com.github.ruediste.p2psync.message;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import java.nio.file.Path;
import java.util.List;

import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.message.Message.SampleInvite;
import com.github.ruediste.p2psync.node.Node;

/**
 * Sends messages in tests the same way as the UI does: by creating and sending
 * a draft.
 */
public final class TestMessages {
    private TestMessages() {
    }

    public static Message send(Node node, UserId sender, UserId recipient, String text) {
        return send(node, sender, recipient, text, List.of());
    }

    public static Message send(Node node, UserId sender, UserId recipient, String text, List<Path> files,
            SampleInvite... invites) {
        FullGuid draftId = node.drafts.create(sender, recipient, text);
        for (Path file : files)
            node.drafts.addFile(sender, draftId, file);
        for (SampleInvite invite : invites)
            node.modify(() -> node.userSyncUnit(sender).messages.drafts.addAttachment(draftId, invite));
        return send(node, sender, draftId);
    }

    /** Sends a draft which is expected to be valid. */
    public static Message send(Node node, UserId sender, FullGuid draftId) {
        return assertInstanceOf(SendResult.Sent.class, node.messages.sendDraft(sender, draftId)).message();
    }
}
