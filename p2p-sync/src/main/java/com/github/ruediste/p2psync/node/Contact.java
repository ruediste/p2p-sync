package com.github.ruediste.p2psync.node;

import java.util.Objects;

import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.proto.Sync.ContactProto;
import com.github.ruediste.p2psync.proto.Sync.ContactProtoUpdate;
import com.github.ruediste.p2psync.proto.Sync.UserIdProto;
import com.google.protobuf.ByteString;

/**
 * A contact of a user's contact list, as materialized in the current state of
 * the user's sync unit. See {@code doc/contacts.md}.
 */
public record Contact(FullGuid id, ContactProto data) {

    public Contact {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(data, "data");
    }

    /** The linked user, or {@code null} if the contact is not linked. */
    public UserId userId() {
        return userId(data);
    }

    /** The derived display name, see {@code doc/contacts.md}. */
    public String displayName() {
        String name = (data.getFirstName() + " " + data.getLastName()).strip();
        if (!name.isEmpty())
            return name;
        if (!data.getEmail().isEmpty())
            return data.getEmail();
        if (!data.getPhone().isEmpty())
            return data.getPhone();
        UserId userId = userId();
        if (userId != null)
            return "User " + userId.hex().substring(0, 8);
        return "Contact " + id.nodeId().hex().substring(0, 8) + "-" + id.counter();
    }

    /**
     * The user id of a contact; {@code null} if the contact is not linked.
     *
     * @throws IllegalArgumentException if the stored user id is malformed
     */
    static UserId userId(ContactProto contact) {
        return contact.hasUserId() ? userId(contact.getUserId()) : null;
    }

    /** {@code null} for an empty user id. */
    static UserId userId(UserIdProto proto) {
        return proto.getData().isEmpty() ? null : UserId.fromBytes(proto.getData().toByteArray());
    }

    static UserIdProto toProto(UserId userId) {
        return UserIdProto.newBuilder().setData(ByteString.copyFrom(userId.bytes())).build();
    }

    /** Whether at least one field of the contact is set. */
    static boolean isNonEmpty(ContactProto contact) {
        return userId(contact) != null || !contact.getFirstName().isEmpty() || !contact.getLastName().isEmpty()
                || !contact.getEmail().isEmpty() || !contact.getPhone().isEmpty() || !contact.getNotes().isEmpty();
    }

    /** Trims the text fields and removes an empty user id. */
    static ContactProto normalize(ContactProto contact) {
        var builder = contact.toBuilder()
                .setFirstName(contact.getFirstName().strip())
                .setLastName(contact.getLastName().strip())
                .setEmail(contact.getEmail().strip())
                .setPhone(contact.getPhone().strip())
                .setNotes(contact.getNotes().strip());
        if (contact.hasUserId() && contact.getUserId().getData().isEmpty())
            builder.clearUserId();
        return builder.build();
    }

    /** Trims the present text fields and turns an empty user id into an absent one. */
    static ContactProtoUpdate normalize(ContactProtoUpdate update) {
        var builder = update.toBuilder();
        if (update.hasFirstName())
            builder.setFirstName(update.getFirstName().strip());
        if (update.hasLastName())
            builder.setLastName(update.getLastName().strip());
        if (update.hasEmail())
            builder.setEmail(update.getEmail().strip());
        if (update.hasPhone())
            builder.setPhone(update.getPhone().strip());
        if (update.hasNotes())
            builder.setNotes(update.getNotes().strip());
        if (!update.getHasUserId() || update.getUserId().getData().isEmpty())
            builder.clearUserId();
        return builder.build();
    }

    /** Applies the present fields of the update to the contact. */
    static ContactProto apply(ContactProto contact, ContactProtoUpdate update) {
        var builder = contact.toBuilder();
        if (update.getHasUserId()) {
            if (update.hasUserId() && !update.getUserId().getData().isEmpty())
                builder.setUserId(update.getUserId());
            else
                builder.clearUserId();
        }
        if (update.hasFirstName())
            builder.setFirstName(update.getFirstName());
        if (update.hasLastName())
            builder.setLastName(update.getLastName());
        if (update.hasEmail())
            builder.setEmail(update.getEmail());
        if (update.hasPhone())
            builder.setPhone(update.getPhone());
        if (update.hasNotes())
            builder.setNotes(update.getNotes());
        return builder.build();
    }
}
