package com.github.ruediste.p2psync.contact;

import java.util.Arrays;
import java.util.Base64;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;

import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.profile.DeviceProfileConfigs;
import com.github.ruediste.p2psync.profile.ProfileNames;
import com.github.ruediste.p2psync.proto.Contact.ContactCodeProto;
import com.github.ruediste.p2psync.proto.Contact.ContactProto;
import com.github.ruediste.p2psync.proto.Device.DeviceProfileConfigurationProto;
import com.github.ruediste.p2psync.sync.DataPart;
import com.google.protobuf.InvalidProtocolBufferException;

/**
 * What a person gives to others, so they can add the person as a contact: as a QR
 * code, or as a text sent by other means. It is not secret, in contrast to the
 * access key. See {@code doc/contacts.md}.
 *
 * @param name chosen by the person. Can be empty.
 */
public record ContactCode(ProfileId profileId, String name) {
    /** Distinguishes it from other codes. */
    private static final String PREFIX = "p2psync-contact:";
    private static final Pattern PATTERN = Pattern.compile(Pattern.quote(PREFIX) + "([A-Za-z0-9_-]+)");
    private static final int CHECKSUM_BYTES = 4;

    public ContactCode {
        Objects.requireNonNull(profileId, "profileId");
        name = ProfileNames.clean(name);
    }

    /** The code of a profile of this device. */
    public static ContactCode of(DeviceProfileConfigurationProto config) {
        return new ContactCode(DeviceProfileConfigs.profileId(config), config.getProfileName());
    }

    /** The content of the QR code, and the text which can be sent. */
    public String text() {
        byte[] data = ContactCodeProto.newBuilder().setProfileId(profileId.toProto()).setName(name).build()
                .toByteArray();
        byte[] result = Arrays.copyOf(data, data.length + CHECKSUM_BYTES);
        System.arraycopy(checksum(data), 0, result, data.length, CHECKSUM_BYTES);
        return PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(result);
    }

    /** Recognizes codes which have not been copied completely. */
    private static byte[] checksum(byte[] data) {
        return DataPart.sha256(data).substring(0, CHECKSUM_BYTES).toByteArray();
    }

    /**
     * Finds the code in a scanned QR code or in a text, for example in a whole message
     * copied from another app. Empty if there is none, or if it is damaged.
     */
    public static Optional<ContactCode> find(String text) {
        var matcher = PATTERN.matcher(text);
        if (!matcher.find())
            return Optional.empty();
        try {
            byte[] decoded = Base64.getUrlDecoder().decode(matcher.group(1));
            if (decoded.length < CHECKSUM_BYTES)
                return Optional.empty();
            byte[] data = Arrays.copyOf(decoded, decoded.length - CHECKSUM_BYTES);
            if (!Arrays.equals(checksum(data), Arrays.copyOfRange(decoded, data.length, decoded.length)))
                return Optional.empty();
            var proto = ContactCodeProto.parseFrom(data);
            return Optional.of(new ContactCode(ProfileId.fromProto(proto.getProfileId()), proto.getName()));
        } catch (IllegalArgumentException | InvalidProtocolBufferException e) {
            return Optional.empty();
        }
    }

    /** The contact to be created. */
    ContactProto toContact() {
        return ContactProto.newBuilder().setFirstName(name).setProfileId(profileId.toProto()).build();
    }
}
