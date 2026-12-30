package com.github.ruediste.p2psync.contact;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ShortGuid;
import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.proto.Contact.ContactCreateOperationProto;
import com.github.ruediste.p2psync.proto.Contact.ContactDeleteOperationProto;
import com.github.ruediste.p2psync.proto.Contact.ContactProto;
import com.github.ruediste.p2psync.proto.Contact.ContactUpdateOperationProto;
import com.github.ruediste.p2psync.proto.Contact.ContactUpdateProto;
import com.github.ruediste.p2psync.proto.User.UserSyncUnitOperationProto;
import com.github.ruediste.p2psync.storage.BTree;
import com.github.ruediste.p2psync.storage.BTreeConfig;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.DataStorage.Area;
import com.github.ruediste.p2psync.storage.SlotBlock;
import com.github.ruediste.p2psync.storage.SlotBlock.RefSlot;
import com.github.ruediste.p2psync.sync.ShortParticipantIdMap;
import com.github.ruediste.p2psync.sync.StateCheck;
import com.github.ruediste.p2psync.user.UserSyncUnit;
import com.google.protobuf.UnknownFieldSet;

/**
 * The contacts in the current state of a {@link UserSyncUnit}, see
 * {@code doc/contacts.md}.
 */
public final class ContactStore {
    public static final BTreeConfig<ShortGuid, ContactProto> CONFIG = BTreeConfig.create(
            Area.META,
            ShortGuid.KEY_TYPE,
            ContactProto.parser());

    /** The slots of a block referencing the contacts. */
    public static final class Slots {
        private final RefSlot contacts;

        public Slots(SlotBlock<?> block) {
            contacts = block.refSlot(CONFIG);
        }
    }

    private final UserSyncUnit unit;
    private final UserId owner;
    private final ShortParticipantIdMap shortParticipantIds;
    private final BTree<ShortGuid, ContactProto> contacts;

    public ContactStore(DataStorage storage, UserSyncUnit unit) {
        this.unit = unit;
        owner = unit.owner;
        shortParticipantIds = unit.shortParticipantIds;
        contacts = new BTree<>(storage, CONFIG, 0);
    }

    public void load(Slots slots) {
        contacts.rootOffset = slots.contacts.blockOffset;
    }

    public void save(Slots slots) {
        slots.contacts.blockOffset = contacts.rootOffset;
    }

    /** See {@link UserSyncUnit#addChecks}. */
    public void addChecks(List<StateCheck<?>> checks) {
        checks.add(new StateCheck<>(contacts, id -> {
            shortParticipantIds.toFull(id); // has to exist
            ContactProto contact = contacts.get(id);
            Contact.checkFieldSizes(contact);
            return Contact.isNonEmpty(contact) && sanitize(contact).equals(contact);
        }));
    }

    /** The contacts of the current state, ordered by display name. */
    public List<Contact> list() {
        var result = new ArrayList<Contact>();
        for (var entry : contacts)
            result.add(new Contact(shortParticipantIds.toFull(entry.key), entry.value));
        result.sort(Comparator.comparing(Contact::displayName, String.CASE_INSENSITIVE_ORDER));
        return result;
    }

    /** The contact with the given id, or {@code null} if there is none. */
    public Contact get(FullGuid id) {
        ShortGuid shortId = shortParticipantIds.findShort(id);
        ContactProto contact = shortId == null ? null : contacts.get(shortId);
        return contact == null ? null : new Contact(id, contact);
    }

    /**
     * Creates a contact by authoring a {@code CONTACT_CREATE} operation. The text
     * fields are trimmed.
     *
     * @return the id of the new contact
     * @throws IllegalArgumentException if the contact is empty, has a field which
     *                                  is too long, references the owner, or links
     *                                  a user already linked by another contact
     */
    public FullGuid create(ContactProto contact) {
        contact = Contact.normalize(contact);
        validateLocal(contact, null);
        FullGuid id = unit.nextGuid();
        unit.record(UserSyncUnitOperationProto.newBuilder()
                .setCreate(ContactCreateOperationProto.newBuilder().setId(id.toProto()).setContact(contact))
                .build());
        return id;
    }

    /**
     * Changes a contact to the given values by authoring a
     * {@code CONTACT_UPDATE} operation containing only the fields which changed.
     * The text fields are trimmed. Does nothing if no field changed.
     *
     * @throws IllegalArgumentException if the contact does not exist or the
     *                                  result is not valid, see
     *                                  {@link #create(ContactProto)}
     */
    public void update(FullGuid id, ContactProto values) {
        ShortGuid shortId = shortParticipantIds.findShort(id);
        ContactProto existing = shortId == null ? null : contacts.get(shortId);
        if (existing == null)
            throw new IllegalArgumentException("Unknown contact " + id);
        values = Contact.normalize(values);
        validateLocal(values, shortId);
        ContactUpdateProto update = diff(existing, values);
        if (update.equals(ContactUpdateProto.getDefaultInstance()))
            return;
        unit.record(UserSyncUnitOperationProto.newBuilder()
                .setUpdate(ContactUpdateOperationProto.newBuilder().setId(id.toProto()).setUpdate(update))
                .build());
    }

    /**
     * Like {@link #update(FullGuid, ContactProto)}, but only changes the fields in
     * which the values differ from those shown when the user started editing. The
     * others could have been changed by another device in the meantime.
     */
    public void update(FullGuid id, ContactProto shown, ContactProto values) {
        Contact existing = get(id);
        if (existing == null)
            throw new IllegalArgumentException("The contact does not exist anymore");
        ContactUpdateProto changes = diff(Contact.normalize(shown), Contact.normalize(values));
        update(id, Contact.apply(existing.data(), changes));
    }

    /**
     * Deletes a contact by authoring a {@code CONTACT_DELETE} operation.
     *
     * @throws IllegalArgumentException if the contact does not exist
     */
    public void delete(FullGuid id) {
        if (get(id) == null)
            throw new IllegalArgumentException("Unknown contact " + id);
        unit.record(UserSyncUnitOperationProto.newBuilder()
                .setDelete(ContactDeleteOperationProto.newBuilder().setId(id.toProto()))
                .build());
    }

    private void validateLocal(ContactProto contact, ShortGuid self) {
        if (!Contact.isNonEmpty(contact))
            throw new IllegalArgumentException("A contact must have at least one non-empty field");
        Contact.checkFieldSizes(contact);
        UserId userId = Contact.userId(contact);
        if (userId == null)
            return;
        if (userId.equals(owner))
            throw new IllegalArgumentException("A contact must not reference the owner of the contact list");
        for (var entry : contacts) {
            if (!entry.key.equals(self) && userId.equals(Contact.userId(entry.value)))
                throw new IllegalArgumentException("User " + userId + " is already linked to contact "
                        + new Contact(shortParticipantIds.toFull(entry.key), entry.value).displayName());
        }
    }

    /**
     * The update changing {@code from} into {@code to}, containing only the changed
     * fields.
     */
    static ContactUpdateProto diff(ContactProto from, ContactProto to) {
        var update = ContactUpdateProto.newBuilder();
        if (!Objects.equals(Contact.userId(from), Contact.userId(to))) {
            update.setHasUserId(true);
            if (to.hasUserId())
                update.setUserId(to.getUserId());
        }
        if (!from.getFirstName().equals(to.getFirstName()))
            update.setFirstName(to.getFirstName());
        if (!from.getLastName().equals(to.getLastName()))
            update.setLastName(to.getLastName());
        if (!from.getEmail().equals(to.getEmail()))
            update.setEmail(to.getEmail());
        if (!from.getPhone().equals(to.getPhone()))
            update.setPhone(to.getPhone());
        if (!from.getNotes().equals(to.getNotes()))
            update.setNotes(to.getNotes());
        return update.build();
    }

    // ------------------------------------------------------------------
    // Operations
    // ------------------------------------------------------------------

    /**
     * See {@link UserSyncUnit#apply}.
     *
     * @return false if the operation is not a contact operation
     * @throws IllegalArgumentException if the operation is malformed
     */
    public boolean apply(UserSyncUnitOperationProto operation) {
        switch (operation.getOperationCase()) {
            case CREATE -> applyCreate(operation.getCreate());
            case UPDATE -> applyUpdate(operation.getUpdate());
            case DELETE -> applyDelete(operation.getDelete());
            default -> {
                return false;
            }
        }
        return true;
    }

    private void applyCreate(ContactCreateOperationProto create) {
        FullGuid id = FullGuid.fromProto(create.getId());
        Contact.checkFieldSizes(create.getContact());
        ContactProto contact = sanitize(create.getContact());
        ShortGuid shortId = shortParticipantIds.toShort(id);
        if (contacts.contains(shortId) || !Contact.isNonEmpty(contact))
            return;
        store(shortId, contact);
    }

    private void applyUpdate(ContactUpdateOperationProto update) {
        FullGuid id = FullGuid.fromProto(update.getId());
        if (update.getUpdate().hasUserId())
            Contact.userId(update.getUpdate().getUserId()); // validates the length
        // only depends on the operation, not on the existing contact
        Contact.checkFieldSizes(Contact.apply(ContactProto.getDefaultInstance(), update.getUpdate()));
        ShortGuid shortId = shortParticipantIds.findShort(id);
        ContactProto existing = shortId == null ? null : contacts.get(shortId);
        if (existing == null)
            return; // updates to deleted (or unknown) contacts are ignored
        ContactProto updated = sanitize(Contact.apply(existing, update.getUpdate()));
        if (Contact.isNonEmpty(updated))
            store(shortId, updated);
        else
            contacts.remove(shortId);
    }

    private void applyDelete(ContactDeleteOperationProto delete) {
        ShortGuid shortId = shortParticipantIds.findShort(FullGuid.fromProto(delete.getId()));
        if (shortId != null)
            contacts.remove(shortId);
    }

    /**
     * Stores a contact. If it is linked to a user, other contacts linked to the
     * same user are unlinked (and removed if that leaves them empty), so the later
     * operation keeps the link.
     */
    private void store(ShortGuid shortId, ContactProto contact) {
        UserId userId = Contact.userId(contact);
        if (userId != null) {
            var others = new ArrayList<BTree.Entry<ShortGuid, ContactProto>>();
            for (var entry : contacts) {
                if (!entry.key.equals(shortId) && userId.equals(Contact.userId(entry.value)))
                    others.add(entry);
            }
            for (var other : others) {
                ContactProto unlinked = other.value.toBuilder().clearUserId().build();
                if (Contact.isNonEmpty(unlinked))
                    contacts.put(other.key, unlinked);
                else
                    contacts.remove(other.key);
            }
        }
        contacts.put(shortId, contact);
    }

    /**
     * Validates the user id of a contact and drops it if it references the owner.
     * Also drops unknown fields, as their size is not limited.
     */
    private ContactProto sanitize(ContactProto contact) {
        UserId userId = Contact.userId(contact);
        var result = contact.toBuilder().clearUserId().setUnknownFields(UnknownFieldSet.getDefaultInstance());
        if (userId != null && !userId.equals(owner))
            result.setUserId(userId.toProto());
        return result.build();
    }
}
