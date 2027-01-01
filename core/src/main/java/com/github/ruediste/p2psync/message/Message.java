package com.github.ruediste.p2psync.message;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Stream;

import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.profile.ProfileNames;
import com.github.ruediste.p2psync.proto.Message.FileAttachmentProto;
import com.github.ruediste.p2psync.proto.Message.MessageAttachmentKindProto;
import com.github.ruediste.p2psync.proto.Message.MessageAttachmentProto;
import com.github.ruediste.p2psync.proto.Message.MessageProto;
import com.github.ruediste.p2psync.proto.Message.SharedUnitInvitationProto;
import com.github.ruediste.p2psync.sharing.SharedUnitInvitation;
import com.github.ruediste.p2psync.storage.BlobPartMap;
import com.github.ruediste.p2psync.sync.DataPart;
import com.google.protobuf.InvalidProtocolBufferException;

/**
 * A direct message without its content, see {@code doc/messages.md}. The text
 * and the attached files can be large. They are read using
 * {@link MessageStore#readContent}.
 *
 * @param senderName   the name the sender has chosen, can be empty. Must not be
 *                     trusted, see {@link ProfileNames#clean}
 * @param sentAtMillis wall clock of the sender, informational only
 * @param text         describes the text in UTF-8
 * @param textPreview  the beginning of the text
 */
public record Message(MessageKey key, String senderName, ProfileId recipient, long sentAtMillis, DataPart text,
        String textPreview, List<Attachment> attachments) {
    /** The part containing the text in UTF-8. */
    public static final int TEXT_PART = 1;
    /** Maximum size of the message object. */
    public static final int MAX_OBJECT_BYTES = 1024 * 1024;
    /** Limits the effort to show a message, as the sender is not trusted. */
    public static final int MAX_ATTACHMENTS = 1000;
    private static final int TEXT_PREVIEW_BYTES = 256;

    /**
     * Something attached to a message. The devices of the sender and the recipient can have
     * different versions. Receiving, storing and sending a message must therefore not depend
     * on the content of an attachment, but only on {@link #parts()}.
     */
    public sealed interface Attachment {
        /** The version of each kind this device supports. */
        int FILE_VERSION = 1;
        int INVITATION_VERSION = 1;

        /**
         * An attachment which cannot be read is not an error, see
         * {@link UnreadableAttachment}.
         *
         * @param part the number of its first data part, if it has any
         * @throws IllegalArgumentException if the description of a data part is malformed
         */
        static Attachment fromProto(MessageAttachmentProto proto, int part) {
            var parts = proto.getPartsList().stream().map(DataPart::fromProto).toList();
            boolean supported = switch (proto.getKind()) {
                case FILE_ATTACHMENT -> proto.getVersion() <= FILE_VERSION;
                case INVITATION_ATTACHMENT -> proto.getVersion() <= INVITATION_VERSION;
                default -> false;
            };
            if (supported) {
                try {
                    if (proto.getKind() == MessageAttachmentKindProto.FILE_ATTACHMENT && parts.size() == 1) {
                        var file = FileAttachmentProto.parseFrom(proto.getContent());
                        return new FileAttachment(file.getName(), file.getMediaType(), parts.get(0), part);
                    }
                    if (proto.getKind() == MessageAttachmentKindProto.INVITATION_ATTACHMENT && parts.isEmpty())
                        return new InviteAttachment(SharedUnitInvitation
                                .fromProto(SharedUnitInvitationProto.parseFrom(proto.getContent())));
                } catch (InvalidProtocolBufferException | IllegalArgumentException e) {
                    // shown as damaged
                }
            }
            return new UnreadableAttachment(proto, parts, part, !supported);
        }

        /** Describes the data parts of the attachment. */
        List<DataPart> parts();

        MessageAttachmentProto toProto();
    }

    /**
     * @param name    chosen by the sender, must not be trusted: see
     *                {@link #safeName()}
     * @param content describes the content
     * @param part    the part of the message containing the content
     */
    public record FileAttachment(String name, String mediaType, DataPart content, int part) implements Attachment {
        public FileAttachment {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(mediaType, "mediaType");
            Objects.requireNonNull(content, "content");
        }

        @Override
        public List<DataPart> parts() {
            return List.of(content);
        }

        @Override
        public MessageAttachmentProto toProto() {
            return MessageAttachmentProto.newBuilder().setKind(MessageAttachmentKindProto.FILE_ATTACHMENT)
                    .setVersion(FILE_VERSION).setContent(FileAttachmentProto.newBuilder().setName(name)
                            .setMediaType(mediaType).build().toByteString())
                    .addParts(content.toProto()).build();
        }

        /** The number of bytes. */
        public long size() {
            return content.length();
        }

        /** The name without path and special characters, to suggest a file name. */
        public String safeName() {
            String result = name.substring(Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\')) + 1)
                    .replaceAll("[\\p{Cntrl}\\p{Cf}:*?\"<>|]", "_").strip();
            // also avoids "." and "..", and hidden files
            result = result.replaceFirst("^\\.+", "");
            return result.isEmpty() ? "attachment" : result.substring(0, Math.min(result.length(), 200));
        }
    }

    /** An invitation to a shared folder. */
    public record InviteAttachment(SharedUnitInvitation invite) implements Attachment {
        @Override
        public List<DataPart> parts() {
            return List.of();
        }

        @Override
        public MessageAttachmentProto toProto() {
            return MessageAttachmentProto.newBuilder().setKind(MessageAttachmentKindProto.INVITATION_ATTACHMENT)
                    .setVersion(INVITATION_VERSION).setContent(invite.toProto().toByteString()).build();
        }
    }

    /**
     * An attachment this device cannot show.
     *
     * @param proto    is kept unchanged, so the attachment can be read after an update of
     *                 the application
     * @param part     the number of the first data part
     * @param outdated whether an update is required. Otherwise, the attachment is damaged
     */
    public record UnreadableAttachment(MessageAttachmentProto proto, List<DataPart> parts, int part, boolean outdated)
            implements Attachment {
        @Override
        public MessageAttachmentProto toProto() {
            return proto;
        }
    }

    public Message {
        Objects.requireNonNull(key, "key");
        ProfileNames.checkSize(senderName);
        Objects.requireNonNull(recipient, "recipient");
        Objects.requireNonNull(text, "text");
        Objects.requireNonNull(textPreview, "textPreview");
        attachments = List.copyOf(attachments);
        int part = TEXT_PART + 1;
        for (Attachment attachment : attachments) {
            if (attachment instanceof FileAttachment file && file.part() != part
                    || attachment instanceof UnreadableAttachment unreadable && unreadable.part() != part)
                throw new IllegalArgumentException("The parts have to be numbered consecutively");
            part += attachment.parts().size();
        }
        if (part - 1 > BlobPartMap.MAX_PART_NUMBER)
            throw new IllegalArgumentException("The message has too many parts");
        if (attachments.size() > MAX_ATTACHMENTS)
            throw new IllegalArgumentException("A message can have at most " + MAX_ATTACHMENTS + " attachments");
    }

    public ProfileId sender() {
        return key.sender();
    }

    /** Whether the sender and the recipient are the same profile. */
    public boolean toOneself() {
        return sender().equals(recipient);
    }

    public List<FileAttachment> files() {
        return attachments.stream().filter(FileAttachment.class::isInstance).map(FileAttachment.class::cast).toList();
    }

    /**
     * The number of the last part: the text is always present, followed by the
     * parts of the attachments.
     */
    public int lastPart() {
        return TEXT_PART + attachments.stream().mapToInt(attachment -> attachment.parts().size()).sum();
    }

    /** The parts of the message except the object: the text and those of the attachments. */
    public List<DataPart> dataParts() {
        return Stream.concat(Stream.of(text), attachments.stream().flatMap(attachment -> attachment.parts().stream()))
                .toList();
    }

    /**
     * Parses a message object without verifying the signature.
     *
     * @throws IllegalArgumentException if the object is malformed
     */
    public static Message fromProto(MessageProto object, String textPreview) {
        var attachments = new ArrayList<Attachment>();
        int part = TEXT_PART + 1;
        for (MessageAttachmentProto attachment : object.getAttachmentsList()) {
            attachments.add(Attachment.fromProto(attachment, part));
            part += attachment.getPartsCount();
        }
        return new Message(new MessageKey(ProfileId.fromProto(object.getSender()), FullGuid.fromProto(object.getId())),
                object.getSenderName(), ProfileId.fromProto(object.getRecipient()), object.getSentAtMillis(),
                DataPart.fromProto(object.getText()), textPreview, attachments);
    }

    /**
     * Parses a message object received from another device, empty if it is malformed.
     */
    static Optional<Message> parse(MessageProto object) {
        try {
            return Optional.of(fromProto(object, ""));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    /**
     * Creates the object of a new message, without signature. Must not be used to
     * restore the object of an existing message, as the signature covers the
     * original one. See {@link #isTooLarge(MessageProto)}.
     */
    public MessageProto toProto() {
        var object = MessageProto.newBuilder()
                .setId(key.messageId().toProto())
                .setSender(sender().toProto())
                .setSenderName(senderName)
                .setRecipient(recipient.toProto())
                .setSentAtMillis(sentAtMillis)
                .setText(text.toProto());
        for (Attachment attachment : attachments)
            object.addAttachments(attachment.toProto());
        return object.build();
    }

    /**
     * Whether a new message object would exceed {@link #MAX_OBJECT_BYTES} once it
     * is signed.
     */
    static boolean isTooLarge(MessageProto object) {
        // leaves room for the fields which are not signed
        return object.getSerializedSize() > MAX_OBJECT_BYTES - 1024;
    }

    /** The beginning of the text in the given part. */
    static <K> String readPreview(BlobPartMap<K> map, K key, int part) {
        byte[] text = map.read(key, part, 0, TEXT_PREVIEW_BYTES);
        String preview = new String(text, StandardCharsets.UTF_8);
        // the last character might be truncated
        return text.length == TEXT_PREVIEW_BYTES ? preview.replaceFirst("\uFFFD+$", "") : preview;
    }
}
