package com.github.ruediste.p2psync.message;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.NodeId;
import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.libp2p.crypto.KeyType;
import com.github.ruediste.p2psync.libp2p.crypto.PrivKey;
import com.github.ruediste.p2psync.message.Message.Attachment;
import com.github.ruediste.p2psync.message.Message.FileAttachment;
import com.github.ruediste.p2psync.proto.Sync.MessageProto;

/**
 * A complete message of a user who is not hosted by the tested node.
 *
 * @param parts the text and the files, without the message object
 */
public record SignedMessage(MessageProto object, List<byte[]> parts) {

    public static SignedMessage create(PrivKey sender, long counter, UserId recipient, long sentAt, String text,
            byte[]... files) {
        var nodeId = NodeId.fromPublicKey(PrivKey.generate(KeyType.ED25519).publicKey());
        var attachments = new ArrayList<Attachment>();
        var parts = new ArrayList<byte[]>();
        parts.add(text.getBytes(StandardCharsets.UTF_8));
        for (byte[] file : files) {
            parts.add(file);
            attachments.add(new FileAttachment("file", "", file.length, parts.size()));
        }
        var object = new Message(
                new MessageKey(UserId.fromPublicKey(sender.publicKey()), new FullGuid(nodeId, counter)), recipient,
                sentAt, "", attachments).toProto();
        return new SignedMessage(MessageSignatures.sign(object, contentHash(object, parts), sender), parts);
    }

    private static byte[] contentHash(MessageProto object, List<byte[]> parts) {
        var hasher = MessageSignatures.startContentHash(object);
        parts.forEach(hasher::addPart);
        return hasher.finish();
    }

    /** The same content with the message object of another message, and thus an invalid signature. */
    public SignedMessage withObject(MessageProto other) {
        return new SignedMessage(other, parts);
    }

    public void verify() {
        MessageSignatures.verify(object, contentHash(object, parts));
    }

    public Message message() {
        return Message.fromProto(object, "");
    }

    public MessageKey key() {
        return message().key();
    }

    /** The data of a part, including the message object. */
    public byte[] part(int part) {
        return part == 0 ? object.toByteArray() : parts.get(part - 1);
    }
}
