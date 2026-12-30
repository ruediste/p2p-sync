package com.github.ruediste.p2psync.contact;

import java.nio.charset.StandardCharsets;
import java.util.Objects;

import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.proto.Common.ProfileIdProto;
import com.github.ruediste.p2psync.proto.Contact.ContactProto;
import com.github.ruediste.p2psync.proto.Contact.ContactUpdateProto;

/**
 * A contact of a profile's contact list, as materialized in the current state of
 * the profile's sync unit. See {@code doc/contacts.md}.
 */
public record Contact(FullGuid id, ContactProto data) {

    /**
     * The maximum size of the first name, the last name, the email address and the
     * phone number, each in UTF-8.
     *
     * <p>
     * A contact is a single entry of a tree, and two of them have to fit into a
     * block. The size is limited per field instead of per contact, so concurrent
     * updates of different fields always result in a valid contact.
     */
    public static final int MAX_FIELD_BYTES = 500;
    /** The maximum size of the notes in UTF-8, see {@link #MAX_FIELD_BYTES}. */
    public static final int MAX_NOTES_BYTES = 5000;

    public Contact {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(data, "data");
    }

    /** The linked profile, or {@code null} if the contact is not linked. */
    public ProfileId profileId() {
        return profileId(data);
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
        ProfileId profileId = profileId();
        if (profileId != null)
            return "Profile " + profileId.hex().substring(0, 8);
        return "Contact " + id.participantId().hex().substring(0, 8) + "-" + id.counter();
    }

    /**
     * The profile id of a contact; {@code null} if the contact is not linked.
     *
     * @throws IllegalArgumentException if the stored profile id is malformed
     */
    static ProfileId profileId(ContactProto contact) {
        return contact.hasProfileId() ? profileId(contact.getProfileId()) : null;
    }

    /** {@code null} for an empty profile id. */
    static ProfileId profileId(ProfileIdProto proto) {
        return proto.getData().isEmpty() ? null : ProfileId.fromBytes(proto.getData().toByteArray());
    }

    /** Whether at least one field of the contact is set. */
    static boolean isNonEmpty(ContactProto contact) {
        return profileId(contact) != null || !contact.getFirstName().isEmpty() || !contact.getLastName().isEmpty()
                || !contact.getEmail().isEmpty() || !contact.getPhone().isEmpty() || !contact.getNotes().isEmpty();
    }

    /** @throws IllegalArgumentException if a text field is too long */
    static void checkFieldSizes(ContactProto contact) {
        checkSize("first name", contact.getFirstName(), MAX_FIELD_BYTES);
        checkSize("last name", contact.getLastName(), MAX_FIELD_BYTES);
        checkSize("email address", contact.getEmail(), MAX_FIELD_BYTES);
        checkSize("phone number", contact.getPhone(), MAX_FIELD_BYTES);
        checkSize("text of the notes", contact.getNotes(), MAX_NOTES_BYTES);
    }

    private static void checkSize(String field, String value, int maxBytes) {
        int size = value.getBytes(StandardCharsets.UTF_8).length;
        if (size > maxBytes)
            throw new IllegalArgumentException(
                    "The " + field + " is too long: " + size + " bytes, at most " + maxBytes + " are possible");
    }

    /** Trims the text fields and removes an empty profile id. */
    static ContactProto normalize(ContactProto contact) {
        var builder = contact.toBuilder()
                .setFirstName(contact.getFirstName().strip())
                .setLastName(contact.getLastName().strip())
                .setEmail(contact.getEmail().strip())
                .setPhone(contact.getPhone().strip())
                .setNotes(contact.getNotes().strip());
        if (contact.hasProfileId() && contact.getProfileId().getData().isEmpty())
            builder.clearProfileId();
        return builder.build();
    }

    /**
     * Trims the present text fields and turns an empty profile id into an absent one.
     */
    static ContactUpdateProto normalize(ContactUpdateProto update) {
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
        if (!update.getHasProfileId() || update.getProfileId().getData().isEmpty())
            builder.clearProfileId();
        return builder.build();
    }

    /** Applies the present fields of the update to the contact. */
    static ContactProto apply(ContactProto contact, ContactUpdateProto update) {
        var builder = contact.toBuilder();
        if (update.getHasProfileId()) {
            if (update.hasProfileId() && !update.getProfileId().getData().isEmpty())
                builder.setProfileId(update.getProfileId());
            else
                builder.clearProfileId();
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
