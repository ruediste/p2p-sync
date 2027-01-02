package com.github.ruediste.p2psync.contact;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.profile.ProfileSyncUnit;

/**
 * The people offered when choosing one: the contacts with a contact code. Those with recent
 * conversations are first, followed by all others by name. People who are not in the contacts are
 * never offered, as they could pretend to be somebody else. Can only be used while holding the lock
 * of the device.
 *
 * @see PersonSearch
 */
public final class PersonChoice {
    /** Few enough to see who follows without scrolling. */
    static final int MAX_RECENT = 5;
    /** The conversations searched for contacts. */
    private static final int MAX_CONVERSATIONS = 20;

    /** @param name as it is displayed */
    public record Person(ProfileId profileId, String name) {
        public Person {
            Objects.requireNonNull(profileId, "profileId");
            Objects.requireNonNull(name, "name");
        }
    }

    private PersonChoice() {
    }

    /**
     * Who a message can be written to. The owner always follows the recent people, to be found
     * easily.
     *
     * @param myself how the owner is displayed
     */
    public static List<Person> recipients(ProfileSyncUnit unit, String myself) {
        return list(unit, Set.of(), new Person(unit.owner, myself));
    }

    /** Who can be invited to a folder or an album with the given members. */
    public static List<Person> invitees(ProfileSyncUnit unit, Set<ProfileId> members) {
        return list(unit, members, null);
    }

    private static List<Person> list(ProfileSyncUnit unit, Set<ProfileId> excluded, Person myself) {
        var others = new ArrayList<Person>();
        for (Contact contact : unit.contacts.list()) {
            ProfileId profile = contact.profileId();
            if (profile != null && !profile.equals(unit.owner) && !excluded.contains(profile))
                others.add(new Person(profile, contact.displayName()));
        }
        Map<ProfileId, Person> byProfile = new HashMap<>();
        others.forEach(person -> byProfile.put(person.profileId, person));
        var result = new ArrayList<Person>();
        unit.messages.conversations(null, MAX_CONVERSATIONS).stream()
                .map(conversation -> byProfile.get(conversation.person())).filter(Objects::nonNull)
                .limit(MAX_RECENT).forEach(result::add);
        others.removeAll(Set.copyOf(result));
        if (myself != null)
            result.add(myself);
        result.addAll(others);
        return result;
    }
}
