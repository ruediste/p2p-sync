package com.github.ruediste.p2psync.message;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ParticipantId;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.libp2p.crypto.PrivKey;
import com.github.ruediste.p2psync.message.Message.Attachment;
import com.github.ruediste.p2psync.message.Message.FileAttachment;
import com.github.ruediste.p2psync.proto.Message.MessageProto;
import com.github.ruediste.p2psync.sync.DataPart;

/**
 * A complete message of a profile which is not hosted by the tested device.
 *
 * @param parts the text and the files, without the message object
 */
public record SignedMessage(MessageProto object, List<byte[]> parts) {

    public static SignedMessage create(PrivKey sender, long counter, ProfileId recipient, long sentAt, String text,
            byte[]... files) {
        var participantId = ParticipantId.generate();
        var attachments = new ArrayList<Attachment>();
        var parts = new ArrayList<byte[]>();
        parts.add(text.getBytes(StandardCharsets.UTF_8));
        for (byte[] file : files) {
            parts.add(file);
            attachments.add(new FileAttachment("file", "", DataPart.of(file), parts.size()));
        }
        var object = new Message(
                new MessageKey(ProfileId.fromPublicKey(sender.publicKey()), new FullGuid(participantId, counter)),
                recipient,
                sentAt, DataPart.of(parts.get(0)), "", attachments).toProto();
        return new SignedMessage(MessageSignatures.sign(object, sender), parts);
    }

    /**
     * The same content with the message object of another message, and thus an
     * invalid signature.
     */
    public SignedMessage withObject(MessageProto other) {
        return new SignedMessage(other, parts);
    }

    /** @throws IllegalArgumentException if the signature or a part is not valid */
    public void verify() {
        MessageSignatures.verify(object);
        if (!message().dataParts().equals(parts.stream().map(DataPart::of).toList()))
            throw new IllegalArgumentException("The parts do not match the message object");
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
