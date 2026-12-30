package com.github.ruediste.p2psync.profile;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Function;

import com.github.ruediste.p2psync.contact.Contact;
import com.github.ruediste.p2psync.identity.ProfileId;

/**
 * How other people are shown to the owner of a profile. Can only be used while
 * holding the lock of the device.
 */
public final class PersonNames {
    public enum Kind {
        /** The owner of the profile. */
        MYSELF,
        /** The owner has entered or accepted the name. */
        CONTACT,
        /**
         * The name was chosen by the person, who can pretend to be somebody else. It must be
         * shown that the person is not in the contacts.
         */
        NOT_IN_CONTACTS
    }

    public record PersonName(String name, Kind kind) {
        /** For places with little space. */
        public String text() {
            return kind == Kind.NOT_IN_CONTACTS ? name + " (not in contacts)" : name;
        }
    }

    private final ProfileId owner;
    private final Function<ProfileId, String> sentNames;
    private final Map<ProfileId, String> contacts = new HashMap<>();

    public PersonNames(ProfileSyncUnit unit) {
        owner = unit.owner;
        sentNames = unit.messages::sentName;
        for (Contact contact : unit.contacts.list()) {
            if (contact.profileId() != null)
                contacts.put(contact.profileId(), contact.displayName());
        }
    }

    public PersonName get(ProfileId person) {
        if (person.equals(owner))
            return new PersonName("Myself", Kind.MYSELF);
        String contact = contacts.get(person);
        if (contact != null)
            return new PersonName(contact, Kind.CONTACT);
        String sent = sentNames.apply(person);
        return new PersonName(sent.isEmpty() ? "Profile " + person.hex().substring(0, 8) : sent,
                Kind.NOT_IN_CONTACTS);
    }
}
