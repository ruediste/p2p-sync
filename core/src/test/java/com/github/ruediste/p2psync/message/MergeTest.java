package com.github.ruediste.p2psync.message;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.github.ruediste.p2psync.sync.SyncService;
import com.github.ruediste.p2psync.contact.BlockedStore;
import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.device.DeviceState;
import com.github.ruediste.p2psync.device.TestDevices;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ParticipantId;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.identity.TimestampP2P;
import com.github.ruediste.p2psync.libp2p.crypto.KeyType;
import com.github.ruediste.p2psync.libp2p.crypto.PrivKey;
import com.github.ruediste.p2psync.profile.ProfileSyncUnit;
import com.github.ruediste.p2psync.proto.Contact.ContactCreateOperationProto;
import com.github.ruediste.p2psync.proto.Contact.ContactProto;
import com.github.ruediste.p2psync.proto.Profile.ProfileSyncUnitOperationProto;
import com.github.ruediste.p2psync.storage.BlobPartMap;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.StorageCheck;
import com.github.ruediste.p2psync.sync.OperationList;
import com.github.ruediste.p2psync.sync.TestSyncUnits;
import com.google.protobuf.InvalidProtocolBufferException;

/**
 * Tests merging the operations of several devices hosting the same profile. There is
 * no network: the operations are transferred directly between the sync units.
 * The state of the devices is compared using a textual description of all
 * contacts, drafts and messages.
 */
public class MergeTest {
    @TempDir
    Path tempDir;

    private final PrivKey bobKey = PrivKey.generate(KeyType.ED25519);
    private final ProfileId bob = ProfileId.fromPublicKey(bobKey.publicKey());
    private final List<Replica> replicas = new ArrayList<>();
    private ProfileId alice;
    private byte[] aliceAccessKey;
    /** Messages of bob, which can be received by several devices. */
    private final List<SignedMessage> bobsMessages = new ArrayList<>();

    /** A device hosting alice. */
    private final class Replica {
        final String path;
        Device device = new Device();
        /** The merge in progress, if any. */
        ProfileSyncUnit.OperationMerger merger;
        /** What the snapshot contained this device has joined with, see {@link #retrieveIfAvailable}. */
        Map<ParticipantId, Long> snapshotClocks = Map.of();

        Replica(String name) {
            this(name, false);
        }

        /**
         * @param joining whether the device only applies operations of others. It keeps
         *                all snapshots.
         */
        Replica(String name, boolean joining) {
            path = tempDir.resolve(name + ".db").toString();
            device.start(path);
            if (alice == null) {
                alice = device.createProfile("Alice");
                aliceAccessKey = device.exportAccessKey(alice);
                for (int i = 0; i < 10; i++)
                    bobsMessages.add(SignedMessage.create(bobKey, i, alice, i, "message " + i, new byte[i * 1000]));
            } else if (joining)
                device.importAccessKey(aliceAccessKey);
            else
                TestDevices.importAndJoin(device, aliceAccessKey, replicas.get(0).device);
            replicas.add(this);
        }

        ProfileSyncUnit unit() {
            return device.findAnyProfileSyncUnit(alice);
        }

        MessageStore messages() {
            return unit().messages;
        }

        void restart() {
            device.close();
            merger = null;
            device = new Device();
            device.start(path);
        }

        /** Retrieves missing operations without merging them. */
        int retrieve(Replica source, int limit) {
            return device.modify(() -> source.device.read(() -> TestSyncUnits.transfer(source.unit(), unit(), limit)));
        }

        /**
         * Retrieves missing operations like {@link SyncService}, which does not use a device
         * missing some of them. Verifies that this is only the case if they were contained in
         * the snapshot this device has joined with, and that another device has them.
         */
        void retrieveIfAvailable(Replica source, int limit) {
            var clocks = unit().receivedClocks();
            if (source.unit().isTruncatedAfter(clocks)) {
                assertTrue(source.snapshotClocks.entrySet().stream()
                        .anyMatch(entry -> entry.getValue() > clocks.getOrDefault(entry.getKey(), 0L)),
                        "an operation was removed too early");
                assertTrue(replicas.stream()
                        .anyMatch(other -> other != this && !other.unit().isTruncatedAfter(clocks)));
            } else
                retrieve(source, limit);
        }

        void truncate(int maxOperations) {
            device.modify(() -> unit().truncate(maxOperations));
        }

        boolean merge() {
            merger = null;
            return device.modify(() -> TestSyncUnits.merge(unit()));
        }

        /**
         * Continues the current merge or starts one. Returns whether there are more
         * operations to merge.
         */
        boolean mergeNext(int maxOperations) {
            if (merger == null)
                merger = unit().startMerge();
            boolean more = device.modify(() -> merger.next(maxOperations));
            if (!more)
                merger = null;
            return more;
        }

        void sync(Replica source) {
            retrieve(source, Integer.MAX_VALUE);
            merge();
        }

        FullGuid createContact(String firstName) {
            return device.modify(() -> unit().contacts
                    .create(ContactProto.newBuilder().setFirstName(firstName).build()));
        }

        void updateContact(FullGuid id, ContactProto values) {
            device.modify(() -> unit().contacts.update(id, values));
        }

        ContactProto contact(FullGuid id) {
            return device.read(() -> unit().contacts.get(id).data());
        }

        String state() {
            return device.read(this::describe);
        }

        /** Also describes the active devices and their acknowledgments. */
        String stateWithDevices() {
            return device.read(() -> describe() + "\n" + TestSyncUnits.describeDevices(unit()));
        }

        /**
         * Describes the state. The order of the lines does not depend on the device-local
         * short ids.
         */
        private String describe() {
            var lines = new ArrayList<String>();
            var ids = unit().shortParticipantIds;
            unit().contacts.list().forEach(contact -> lines.add("contact " + contact));
            unit().blocked.list().forEach(person -> lines.add(person.toString()));
            MessageStore store = messages();
            for (var key : store.outbox)
                lines.add(
                        "outbox " + key.sentAtMillis() + " " + ids.toFull(key.messageId()) + parts(store.outbox, key));
            for (var key : store.sent)
                lines.add("sent " + key.sentAtMillis() + " " + ids.toFull(key.messageId()) + parts(store.sent, key));
            for (var key : store.inbox)
                lines.add("inbox " + key + parts(store.inbox, key));
            for (var key : store.drafts.drafts)
                lines.add("draft " + ids.toFull(key) + parts(store.drafts.drafts, key));
            for (var key : store.drafts.attachments)
                lines.add("attachment " + ids.toFull(key) + parts(store.drafts.attachments, key));
            store.drafts.removals.forEach((key, value) -> lines
                    .add("removal " + ids.toFull(key.operation()) + " " + ids.toFull(key.id())));
            store.drafts.deleted.forEach((key, value) -> lines.add("deleted " + ids.toFull(key) + " " + value));
            store.drafts.byRecipient.forEach((key, value) -> lines
                    .add("time " + key.recipient() + " " + key.changedAtMillis() + " " + key.id()));
            TestMessages.checkConversations(store);
            store.conversations(null, 1000).forEach(conversation -> lines.add("conversation "
                    + conversation.person() + " " + conversation.latestMillis() + " " + conversation.unreadCount() + " "
                    + (conversation.latest() == null ? "" : conversation.latest().key()) + " "
                    + (conversation.draft() == null ? "" : conversation.draft().id()) + " "
                    + store.sentName(conversation.person())));
            store.outgoingIndex.forEach((key, value) -> lines.add("outgoing " + ids.toFull(key) + " " + value));
            store.inboxIndex.forEach((key, value) -> lines.add("received " + key + " " + value));
            lines.add("unread " + store.unreadCount());
            lines.sort(null);
            return String.join("\n", lines);
        }

        private static <K> String parts(BlobPartMap<K> map, K key) {
            var result = new StringBuilder();
            for (int part : map.parts(key))
                result.append(" ").append(part).append(":").append(map.length(key, part)).append(":")
                        .append(Arrays.hashCode(map.read(key, part, 0, Integer.MAX_VALUE)));
            return result.toString();
        }
    }

    @AfterEach
    void closeDevices() {
        replicas.forEach(replica -> replica.device.close());
    }

    private void checkStorage() {
        for (Replica replica : replicas) {
            replica.device.close();
            var storage = new DataStorage();
            new DeviceState(storage); // registers the root handles required by the check
            var report = StorageCheck.check(storage, replica.path);
            assertTrue(report.isOk(), () -> "Storage errors: " + report.errors);
        }
    }

    private void receive(Replica replica, SignedMessage message, long time) {
        replica.device.modify(() -> {
            MessageStore store = replica.messages();
            if (store.knownResult(message.key()) != null)
                return;
            for (int part = 0; part <= message.parts().size(); part++)
                store.partialMessages.write(message.key(), part, 0, message.part(part), 0);
            store.receive(message.key(), MessageStore.receiveOperation(message.object(), time));
        });
    }

    // ------------------------------------------------------------------
    // Random changes
    // ------------------------------------------------------------------

    private static <T> T pick(Random random, List<T> list) {
        return list.get(random.nextInt(list.size()));
    }

    /**
     * Performs a random change as a profile would do. Can have no effect, for example
     * if there are no drafts.
     */
    private void change(Replica replica, Random random) throws Exception {
        Device device = replica.device;
        MessageStore store = replica.messages();
        var contacts = device.read(() -> replica.unit().contacts.list());
        var drafts = device.read(() -> TestMessages.drafts(store));
        String text = "text " + "x".repeat(random.nextInt(4) == 0 ? 5000 : 10) + random.nextInt(1000);
        switch (random.nextInt(15)) {
            case 0 -> {
                int value = random.nextInt();
                if (value % 2 == 0)
                    replica.createContact("name " + value);
                else
                    device.modify(() -> {
                        var blocked = replica.unit().blocked;
                        boolean informSender = value % 4 > 0;
                        switch (Math.floorMod(value, 3)) {
                            case 0 -> blocked.block(bob, "Bob", informSender);
                            case 1 -> blocked.setInformSender(bob, informSender);
                            default -> blocked.unblock(bob);
                        }
                    });
            }
            case 1, 2 -> {
                if (!contacts.isEmpty()) {
                    var contact = pick(random, contacts);
                    var values = contact.data().toBuilder();
                    switch (random.nextInt(3)) {
                        case 0 -> values.setFirstName("first " + random.nextInt());
                        case 1 -> values.setNotes("notes " + random.nextInt());
                        default -> {
                            if (contacts.stream().noneMatch(other -> bob.equals(other.profileId())))
                                values.setProfileId(bob.toProto());
                        }
                    }
                    replica.updateContact(contact.id(), values.build());
                }
            }
            case 3 -> {
                if (contacts.size() > 5)
                    device.modify(() -> replica.unit().contacts.delete(pick(random, contacts).id()));
            }
            case 4 -> device.drafts.create(alice, random.nextBoolean() ? bob : alice, text);
            case 5, 6 -> {
                if (!drafts.isEmpty())
                    device.drafts.update(alice, pick(random, drafts).id(), text);
            }
            case 7, 8 -> {
                if (!drafts.isEmpty()) {
                    byte[] content = new byte[random.nextInt(10) == 0 ? 600_000 : random.nextInt(10_000)];
                    random.nextBytes(content);
                    Path file = Files.write(tempDir.resolve("file" + random.nextInt(3)), content);
                    device.drafts.addFile(alice, pick(random, drafts).id(), file);
                }
            }
            case 9 -> {
                var withAttachments = drafts.stream().filter(draft -> !draft.attachments().isEmpty()).toList();
                if (!withAttachments.isEmpty()) {
                    var draft = pick(random, withAttachments);
                    device.modify(
                            () -> store.drafts.removeAttachment(draft.id(), pick(random, draft.attachments()).id()));
                }
            }
            case 10 -> {
                if (!drafts.isEmpty())
                    device.modify(() -> store.drafts.delete(pick(random, drafts).id()));
            }
            case 11 -> {
                if (!drafts.isEmpty())
                    TestMessages.send(device, alice, pick(random, drafts).id());
            }
            case 13 -> device.modify(() -> {
                if (replica.unit().needsAcknowledgment())
                    replica.unit().acknowledge(random.nextInt(1000));
            });
            case 12 -> receive(replica, pick(random, bobsMessages), random.nextInt(1000));
            default -> {
                var inbox = device.read(() -> store.inbox(null, 1000));
                var outbox = device.read(() -> TestMessages.outbox(store, null, 1000));
                if (!inbox.isEmpty()) {
                    var key = pick(random, inbox).message().key();
                    if (random.nextBoolean())
                        device.modify(() -> store.markRead(key));
                    else
                        device.modify(() -> store.deleteInboxMessage(key));
                }
                if (!outbox.isEmpty()) {
                    var key = pick(random, outbox).key();
                    if (random.nextInt(3) > 0) {
                        int time = random.nextInt(1000);
                        device.modify(() -> {
                            if (time % 3 == 0)
                                store.markRejected(MessageRejection.create(key, bobKey));
                            else
                                store.markDelivered(MessageReceipt.create(key, time, bobKey));
                        });
                    }
                    else
                        device.modify(() -> store.deleteOutgoingMessage(key.messageId()));
                }
            }
        }
    }

    /**
     * Three devices perform random changes. In between, they retrieve a random number
     * of operations from each other, merge all or some of them or continue without
     * merging, and restart. In the end, all operations are exchanged in a different
     * order for each device.
     *
     * <p>
     * Verifies that all devices have the same state. A further device applies all
     * operations one by one in their final order, thus without reverting. Its state
     * after each operation has to match the snapshots of the other devices: they must
     * not be affected by later changes. The other devices have removed their first
     * snapshots, whereas this one keeps everything. Finally, a device joins using the
     * base snapshot of each of them, which might not contain all operations yet,
     * and
     * retrieves the remaining ones. It has to arrive at the same state.
     */
    @Tag("integration")
    @ParameterizedTest
    @ValueSource(longs = { 1, 2, 3 })
    void randomConcurrentChangesConverge(long seed) throws Exception {
        var random = new Random(seed);
        for (String name : List.of("a", "b", "c"))
            new Replica(name);
        for (int i = 0; i < 600; i++) {
            Replica replica = pick(random, replicas);
            switch (random.nextInt(20)) {
                case 0, 1 -> replica.retrieve(pick(random, replicas), 1 + random.nextInt(60));
                case 2 -> {
                    if (random.nextBoolean())
                        replica.merge();
                    else
                        replica.mergeNext(1 + random.nextInt(100));
                }
                case 3 -> {
                    if (random.nextInt(5) == 0)
                        replica.restart();
                }
                default -> change(replica, random);
            }
        }
        for (Replica target : replicas) {
            for (int i = 0; i < replicas.size(); i++)
                target.sync(replicas.get((replicas.indexOf(target) + i) % replicas.size()));
        }

        Replica first = replicas.get(0);
        String expected = first.stateWithDevices();
        assertTrue(expected.contains("acknowledged"));
        for (Replica replica : replicas)
            assertEquals(expected, replica.stateWithDevices());

        var sequential = new Replica("sequential", true);
        Map<TimestampP2P, String> states = new HashMap<>();
        states.put(ProfileSyncUnit.INITIAL_SNAPSHOT, sequential.stateWithDevices());
        for (var timestamp : TestSyncUnits.operations(first.unit())) {
            assertEquals(1, sequential.retrieve(first, 1));
            assertTrue(sequential.merge());
            states.put(timestamp, sequential.stateWithDevices());
        }
        assertEquals(expected, sequential.stateWithDevices());
        for (Replica replica : replicas) {
            var snapshots = TestSyncUnits.snapshots(replica.unit());
            assertEquals(replica == sequential, snapshots.contains(ProfileSyncUnit.INITIAL_SNAPSHOT));
            assertEquals(snapshots.get(0), replica.unit().baseSnapshot());
            for (var snapshot : snapshots)
                assertEquals(states.get(snapshot),
                        TestSyncUnits.readSnapshot(replica.unit(), snapshot, replica::stateWithDevices));
        }
        for (Replica source : List.copyOf(replicas.subList(0, 3))) {
            var joined = new Replica("joined" + replicas.size(), true);
            assertTrue(joined.device.modify(() -> TestSyncUnits.transferSnapshot(source.unit(), joined.unit())));
            assertEquals(states.get(source.unit().baseSnapshot()), joined.stateWithDevices());
            joined.restart();
            assertEquals(states.get(source.unit().baseSnapshot()), joined.stateWithDevices());
            joined.sync(source);
            assertEquals(expected, joined.stateWithDevices());
            assertEquals(source.unit().receivedClocks(), joined.unit().receivedClocks());
        }
        checkStorage();
    }

    /**
     * The same as {@link #randomConcurrentChangesConverge}, but the devices also
     * remove operations at random points, in steps of random size. Two further
     * devices
     * join in the meantime, each using a single device. Verifies that a
     * device never misses an operation which another one has removed, that all have
     * the
     * same state in the end, and that a device can join using each of them. All devices
     * acknowledge everything twice, as it would depend on chance otherwise whether anything
     * can be removed. The ids are random too, so a seed does not reproduce a run.
     */
    @Tag("integration")
    @ParameterizedTest
    @ValueSource(longs = { 1, 2, 3 })
    void truncationDoesNotAffectState(long seed) throws Exception {
        var random = new Random(seed);
        for (String name : List.of("a", "b", "c"))
            new Replica(name);
        int removed = 0;
        for (int i = 0; i < 600; i++) {
            if (i == 150 || i == 350) {
                exchangeAll();
                for (Replica replica : replicas) {
                    if (replica.unit().needsAcknowledgment())
                        acknowledge(replica);
                }
                exchangeAll();
                // the others do this later
                Replica first = pick(random, replicas);
                int before = TestSyncUnits.operations(first.unit()).size();
                first.truncate(Integer.MAX_VALUE);
                removed += before - TestSyncUnits.operations(first.unit()).size();
            }
            if (i == 200 || i == 400) {
                Replica source = pick(random, replicas);
                var joining = new Replica("joining" + i, true);
                source.device.modify(() -> source.unit().addParticipant(joining.unit().participantId, "joining",
                        alice, 1));
                assertTrue(joining.device.modify(() -> TestSyncUnits.transferSnapshot(source.unit(), joining.unit())));
                assertFalse(source.unit().isTruncatedAfter(joining.unit().receivedClocks()));
                joining.snapshotClocks = joining.unit().receivedClocks();
                joining.sync(source);
                joining.device.modify(() -> joining.unit().completeJoining());
            }
            Replica replica = pick(random, replicas);
            switch (random.nextInt(20)) {
                case 0, 1 -> {
                    replica.retrieveIfAvailable(pick(random, replicas), 1 + random.nextInt(60));
                }
                case 2 -> replica.mergeNext(1 + random.nextInt(100));
                case 3 -> replica.merge();
                case 4 -> {
                    int before = TestSyncUnits.operations(replica.unit()).size();
                    replica.truncate(1 + random.nextInt(50));
                    removed += before - TestSyncUnits.operations(replica.unit()).size();
                }
                case 5 -> {
                    if (random.nextInt(5) == 0)
                        replica.restart();
                }
                default -> change(replica, random);
            }
        }
        assertEquals(5, replicas.size());
        assertTrue(removed > 20, removed + " operations removed");
        exchangeAll();
        String expected = replicas.get(0).stateWithDevices();
        for (Replica source : List.copyOf(replicas)) {
            assertEquals(expected, source.stateWithDevices());
            source.truncate(Integer.MAX_VALUE);
            assertEquals(expected, source.stateWithDevices());
            var joined = new Replica("joined" + replicas.size(), true);
            assertTrue(joined.device.modify(() -> TestSyncUnits.transferSnapshot(source.unit(), joined.unit())));
            assertFalse(source.unit().isTruncatedAfter(joined.unit().receivedClocks()));
            joined.sync(source);
            assertEquals(expected, joined.stateWithDevices());
        }
        checkStorage();
    }

    // ------------------------------------------------------------------
    // Conflicts
    // ------------------------------------------------------------------

    /**
     * Two devices change different fields and the same field of a contact, and link
     * two contacts to the same profile. Verifies that the changes of different fields
     * survive, and that the same one of the conflicting changes wins on both devices.
     */
    @Test
    void concurrentContactChangesAreMerged() {
        var a = new Replica("a");
        var b = new Replica("b");
        var first = a.createContact("First");
        var second = a.createContact("Second");
        b.sync(a);

        a.updateContact(first,
                a.contact(first).toBuilder().setEmail("a").setNotes("a").setProfileId(bob.toProto()).build());
        b.updateContact(first, b.contact(first).toBuilder().setPhone("b").setNotes("b").build());
        b.updateContact(second, b.contact(second).toBuilder().setProfileId(bob.toProto()).build());
        a.sync(b);
        b.sync(a);

        assertEquals(a.state(), b.state());
        // the first change of both devices has the same clock value, so the participant id
        // decides
        String notes = a.unit().participantId.compareTo(b.unit().participantId) > 0 ? "a" : "b";
        assertEquals(
                ContactProto.newBuilder().setFirstName("First").setEmail("a").setPhone("b").setNotes(notes).build(),
                a.contact(first));
        assertEquals(ContactProto.newBuilder().setFirstName("Second").setProfileId(bob.toProto()).build(),
                a.contact(second));
    }

    /**
     * A draft with a file is sent on one device, while the other one removes the
     * file, or deletes the draft, or sends it too. The other device performs more
     * changes before, so its operation is later, or the other way round. Verifies
     * that the message is sent exactly once with the file, and that the draft is
     * gone.
     */
    @Test
    void draftSentConcurrentlyKeepsItsFile() throws Exception {
        var a = new Replica("a");
        var b = new Replica("b");
        for (boolean sentLater : new boolean[] { false, true }) {
            for (String change : List.of("remove", "delete", "send")) {
                FullGuid draft = a.device.drafts.create(alice, bob, "text");
                FullGuid file = a.device.drafts.addFile(alice, draft,
                        Files.write(tempDir.resolve("file"), new byte[5000]));
                b.sync(a);
                (sentLater ? a : b).createContact("advances the clock");

                Message message = TestMessages.send(a.device, alice, draft);
                switch (change) {
                    case "remove" -> b.device.modify(() -> b.messages().drafts.removeAttachment(draft, file));
                    case "delete" -> b.device.modify(() -> b.messages().drafts.delete(draft));
                    default -> TestMessages.send(b.device, alice, draft);
                }
                a.sync(b);
                b.sync(a);

                assertEquals(a.state(), b.state());
                assertEquals(List.of(), b.device.read(() -> TestMessages.drafts(b.messages())));
                var outbox = b.device.read(() -> TestMessages.outbox(b.messages(), null, 10));
                assertEquals(List.of(draft), outbox.stream().map(m -> m.key().messageId()).toList());
                assertEquals(message.attachments(), outbox.get(0).attachments());
                assertEquals(5000,
                        b.device.read(() -> b.messages().contentLength(MessageBox.OUTGOING, message.key(), 2)));
                b.device.modify(() -> b.messages().deleteOutgoingMessage(draft));
                a.sync(b);
            }
        }
    }

    private int storedAttachments(Replica replica) {
        return replica.device.read(() -> {
            int[] count = { 0 };
            replica.messages().drafts.attachments.forEach(key -> count[0]++);
            return count[0];
        });
    }

    /** Afterwards, all devices have merged all operations. */
    private void exchangeAll() {
        // in the second round, no device rejects another one anymore
        for (int round = 0; round < 2; round++) {
            for (Replica target : replicas) {
                for (Replica source : replicas)
                    target.retrieveIfAvailable(source, Integer.MAX_VALUE);
                target.merge();
            }
        }
    }

    private void acknowledge(Replica replica) {
        replica.device.modify(() -> replica.unit().acknowledge(0));
    }

    /**
     * One of three devices removes a file from a draft or deletes the draft, and
     * another one acknowledges this. The third one does not know it yet, adds
     * another file and sends the draft or not. Verifies that the content remains
     * available for the message, and that it is removed from all devices once the
     * third one has acknowledged the removal too.
     */
    @Test
    void removedFilesAreKeptUntilAcknowledged() throws Exception {
        var a = new Replica("a");
        var b = new Replica("b");
        var c = new Replica("c");
        a.sync(b);
        a.sync(c);
        Path path = Files.write(tempDir.resolve("file"), new byte[5000]);
        for (boolean send : new boolean[] { false, true }) {
            for (boolean delete : new boolean[] { false, true }) {
                FullGuid draft = a.device.drafts.create(alice, bob, "text");
                FullGuid file = a.device.drafts.addFile(alice, draft, path);
                b.sync(a);
                c.sync(a);
                a.device.modify(() -> {
                    if (delete)
                        a.messages().drafts.delete(draft);
                    else
                        a.messages().drafts.removeAttachment(draft, file);
                });
                b.sync(a);
                acknowledge(b);
                a.sync(b);
                assertEquals(1, storedAttachments(a));

                c.device.drafts.addFile(alice, draft, path);
                if (send)
                    TestMessages.send(c.device, alice, draft);
                b.sync(c);
                a.sync(b);
                assertEquals(send ? 0 : 2, storedAttachments(a));
                assertEquals(send ? 1 : 0, a.device.read(() -> TestMessages.outbox(a.messages(), null, 10)).size());

                c.sync(b);
                acknowledge(c);
                a.sync(c);
                b.sync(c);
                // the file added to the existing draft remains
                assertEquals(send || delete ? 0 : 1, storedAttachments(a));
                assertFalse(a.device.read(() -> a.messages().drafts.removals.iterator().hasNext()));
                assertFalse(a.device.read(() -> a.messages().drafts.deleted.iterator().hasNext()));
                assertEquals(a.state(), b.state());
                assertEquals(a.state(), c.state());

                a.device.modify(() -> {
                    a.messages().drafts.delete(draft);
                    a.messages().deleteOutgoingMessage(draft);
                });
                b.sync(a);
                c.sync(a);
                acknowledge(b);
                acknowledge(c);
                a.sync(b);
                a.sync(c);
                b.sync(c);
                c.sync(b);
                assertEquals(0, storedAttachments(a));
            }
        }
        checkStorage();
    }

    /**
     * The same message is received by two devices, and read or deleted by one of
     * them. Verifies that it is in the inbox once with the time of the earlier
     * operation, and that the change is applied on both.
     */
    @Test
    void messageReceivedTwiceIsKeptOnce() {
        var a = new Replica("a");
        var b = new Replica("b");
        b.createContact("advances the clock");
        receive(a, bobsMessages.get(1), 100);
        receive(b, bobsMessages.get(1), 50);
        var key = bobsMessages.get(1).key();
        a.sync(b);
        b.sync(a);
        assertEquals(List.of(100L),
                b.device.read(() -> b.messages().inbox(null, 10).stream().map(InboxMessage::receivedAtMillis)
                        .toList()));
        assertEquals(1, b.messages().unreadCount());

        b.device.modify(() -> b.messages().markRead(key));
        a.device.modify(() -> a.messages().deleteInboxMessage(key));
        a.sync(b);
        b.sync(a);
        assertEquals(a.state(), b.state());
        assertEquals(0, a.messages().unreadCount());
        assertFalse(b.messages().contains(MessageBox.INBOX, key));
    }

    /**
     * Blocks and unblocks a person on two devices, and receives a message on the one which
     * does not know about it yet. Verifies that the later change wins, that the message
     * remains, as the sender got the receipt already, and that no device accepts further
     * ones, neither after unblocking.
     */
    @Test
    void blockedPeopleAreMerged() {
        var a = new Replica("a");
        var b = new Replica("b");
        a.device.modify(() -> a.unit().blocked.block(bob, "Bob", false));
        receive(b, bobsMessages.get(1), 100);
        a.sync(b);
        b.sync(a);
        assertEquals(a.state(), b.state());
        receive(a, bobsMessages.get(2), 200);
        receive(b, bobsMessages.get(2), 200);
        assertEquals(1, a.messages().unreadCount());
        assertEquals(1, b.messages().unreadCount());

        b.device.modify(() -> b.unit().blocked.unblock(bob));
        a.sync(b);
        assertFalse(a.unit().blocked.contains(bob));
        receive(a, bobsMessages.get(2), 300);
        assertEquals(1, a.messages().unreadCount());
        receive(a, bobsMessages.get(3), 300);
        assertEquals(2, a.messages().unreadCount());

        a.device.modify(() -> a.unit().blocked.block(bob, "x".repeat(2000), true));
        a.restart();
        assertEquals(List.of(new BlockedStore.Blocked(bob, "x".repeat(1000), true)), a.unit().blocked.list());
        assertThrows(IllegalArgumentException.class,
                () -> a.device.modify(() -> a.unit().blocked.block(alice, "Alice", false)));
        checkStorage();
    }

    /**
     * Two devices which are not connected choose differently whether to inform a blocked
     * person, then one of them changes the choice while the other one unblocks the person.
     * Verifies that the later choice wins on both, and that changing it does not block the
     * person again.
     */
    @Test
    void concurrentBlockingChoicesAreMerged() {
        var a = new Replica("a");
        var b = new Replica("b");
        b.createContact("advances the clock");
        b.device.modify(() -> b.unit().blocked.block(bob, "Bob", true));
        a.device.modify(() -> a.unit().blocked.block(bob, "Bob", false));
        a.sync(b);
        b.sync(a);
        for (Replica replica : List.of(a, b))
            assertTrue(replica.unit().blocked.get(bob).informSender());

        a.device.modify(() -> a.unit().blocked.unblock(bob));
        b.createContact("advances the clock");
        b.device.modify(() -> b.unit().blocked.setInformSender(bob, false));
        a.sync(b);
        b.sync(a);
        for (Replica replica : List.of(a, b))
            assertFalse(replica.unit().blocked.contains(bob));
    }

    /**
     * A message of a blocked person is discarded by one device, and accepted by another one
     * which does not know about the blocking. Verifies that it is in the inbox of both,
     * whichever operation comes first, and for both choices.
     */
    @Test
    void messageAcceptedByOneDeviceRemains() {
        var a = new Replica("a");
        var b = new Replica("b");
        int index = 0;
        for (boolean informSender : List.of(false, true)) {
            for (Replica later : List.of(a, b)) {
                SignedMessage message = bobsMessages.get(index++);
                a.device.modify(() -> a.unit().blocked.block(bob, "Bob", informSender));
                later.createContact("advances the clock");
                later.createContact("advances the clock");
                receive(a, message, 100 + index);
                receive(b, message, 100 + index);
                assertFalse(a.messages().contains(MessageBox.INBOX, message.key()));
                a.sync(b);
                b.sync(a);
                assertEquals(a.state(), b.state());
                assertTrue(a.messages().contains(MessageBox.INBOX, message.key()));
                assertEquals(index, a.messages().unreadCount());
                a.device.modify(() -> a.unit().blocked.unblock(bob));
                b.sync(a);
            }
        }
        checkStorage();
    }

    /**
     * A message sent on one device of the sender is rejected while another one delivers it.
     * Verifies that both show it as not delivered and do not send it again after the
     * rejection. If another device of the recipient has accepted it, both show it as
     * delivered, whichever answer comes first.
     */
    @Test
    void rejectionAppearsOnAllDevicesOfTheSender() {
        var a = new Replica("a");
        var b = new Replica("b");
        Message message = TestMessages.send(a.device, alice, bob, "text");
        b.sync(a);
        assertTrue(a.device.modify(() -> a.messages().markRejected(MessageRejection.create(message.key(), bobKey))));
        b.sync(a);
        for (Replica replica : List.of(a, b)) {
            assertEquals(ConversationMessage.State.NOT_DELIVERED, replica.messages().outgoingState(message.key()));
            assertEquals(List.of(), TestMessages.outbox(replica.messages(), null, 10));
            assertFalse(replica.device
                    .modify(() -> replica.messages().markRejected(MessageRejection.create(message.key(), bobKey))));
        }
        for (Replica later : List.of(a, b)) {
            Message other = TestMessages.send(a.device, alice, bob, "other");
            b.sync(a);
            later.createContact("advances the clock");
            a.device.modify(() -> a.messages().markRejected(MessageRejection.create(other.key(), bobKey)));
            b.device.modify(() -> b.messages().markDelivered(MessageReceipt.create(other.key(), 5, bobKey)));
            a.sync(b);
            b.sync(a);
            assertEquals(a.state(), b.state());
            assertEquals(ConversationMessage.State.DELIVERED, a.messages().outgoingState(other.key()));
        }
        checkStorage();
    }

    // ------------------------------------------------------------------
    // Receiving
    // ------------------------------------------------------------------

    /**
     * Restarts a device after receiving a part of an operation, after completing it,
     * and after merging it. Verifies that the state only changes by merging, that
     * an incomplete operation is not merged, and that a local operation recorded in
     * between is later than the received one.
     */
    @Test
    void receivedOperationsSurviveRestart() {
        var a = new Replica("a");
        var b = new Replica("b");
        int known = TestSyncUnits.operations(a.unit()).size();
        a.device.drafts.create(alice, bob, "x".repeat(10_000));
        a.createContact("Contact");
        b.createContact("Local");
        String before = b.state();
        var operations = TestSyncUnits.operations(a.unit());
        var timestamps = operations.subList(known, operations.size());

        b.device.modify(() -> TestSyncUnits.transfer(a.unit(), b.unit(), timestamps.get(0)));
        b.restart();
        assertFalse(b.merge());
        assertEquals(before, b.state());
        b.device.modify(() -> TestSyncUnits.completeReceive(b.unit(), timestamps.get(0)));
        b.retrieve(a, Integer.MAX_VALUE);
        b.restart();
        assertEquals(before, b.state());

        b.createContact("Later");
        var latest = TestSyncUnits.operations(b.unit()).getLast();
        assertEquals(b.unit().participantId, latest.participantId());
        assertTrue(latest.counter() > timestamps.getLast().counter());

        assertTrue(b.merge());
        assertFalse(b.merge());
        String merged = b.state();
        assertNotEquals(before, merged);
        b.restart();
        assertEquals(merged, b.state());
        a.sync(b);
        assertEquals(merged, a.state());
        checkStorage();
    }

    /**
     * Records and receives operations exceeding the maximum size. Verifies that
     * both are rejected before anything is changed, as the devices are not halted,
     * and that a slightly smaller operation is accepted by both.
     */
    @Test
    void tooLargeOperationsAreRejected() {
        var a = new Replica("a");
        var b = new Replica("b");
        // malformed operations have no effect, but are part of the log
        var tooLarge = operation(OperationList.MAX_OBJECT_BYTES);
        assertThrows(IllegalArgumentException.class, () -> a.device.modify(() -> a.unit().record(tooLarge)));
        assertThrows(IllegalArgumentException.class, () -> b.device.modify(() -> b.unit()
                .receive(new TimestampP2P(100, a.unit().participantId), 0, 0, tooLarge.toByteArray())));
        assertEquals(3, TestSyncUnits.operations(a.unit()).size()); // adding the devices, and the units of a

        a.device.modify(() -> a.unit().record(operation(OperationList.MAX_OBJECT_BYTES - 2000)));
        assertEquals(1, b.retrieve(a, Integer.MAX_VALUE));
        assertTrue(b.merge());
    }

    private static ProfileSyncUnitOperationProto operation(int size) {
        return ProfileSyncUnitOperationProto.newBuilder().setCreate(ContactCreateOperationProto.newBuilder()
                .setContact(ContactProto.newBuilder().setNotes("x".repeat(size)))).build();
    }

    /**
     * Receives operations which are not acceptable: one which exists already, clock
     * values outside of the valid range, one moved to another author, and one with
     * modified data. Verifies that they are rejected and not merged, and that the
     * valid operation can be received afterwards.
     */
    @Test
    void invalidOperationsAreNotMerged() {
        var a = new Replica("a");
        var b = new Replica("b");
        long received = b.unit().receivedClock(a.unit().participantId);
        a.createContact("Contact");
        String before = b.state();
        var timestamp = TestSyncUnits.operations(a.unit()).getLast();
        byte[] data = a.unit().operations.log.read(timestamp, 0, 0, Integer.MAX_VALUE);

        for (long clock : new long[] { -1, 0, Long.MAX_VALUE })
            assertThrows(IllegalArgumentException.class, () -> b.device.modify(
                    () -> b.unit().receive(new TimestampP2P(clock, timestamp.participantId()), 0, 0, data)));
        assertThrows(IllegalArgumentException.class,
                () -> a.device.modify(() -> a.unit().receive(timestamp, 0, 0, data)));

        var moved = new TimestampP2P(timestamp.counter(), ParticipantId.generate());
        byte[] garbage = "garbage".getBytes(StandardCharsets.UTF_8);
        b.device.modify(() -> {
            b.unit().receive(moved, 0, 0, data);
            assertFalse(TestSyncUnits.completeReceive(b.unit(), moved));
            b.unit().receive(timestamp, 0, 0, garbage);
            assertFalse(TestSyncUnits.completeReceive(b.unit(), timestamp));
        });
        assertEquals(received, b.unit().receivedClock(timestamp.participantId()));
        assertFalse(b.merge());
        assertEquals(before, b.state());

        b.sync(a);
        assertEquals(a.state(), b.state());
        assertEquals(timestamp.counter(), b.unit().receivedClock(timestamp.participantId()));
        checkStorage();
    }

    /**
     * Creates contacts on one device in a single modification, which creates several
     * snapshots. Then merges a contact created early on another device, which reverts
     * to the initial snapshot, and one created later, which reverts to another one.
     * Verifies that each snapshot contains exactly the contacts created up to its
     * timestamp, thus is not modified by the following operations, and that the
     * storage is consistent.
     */
    @Test
    void snapshotsAreNotModified() {
        var a = new Replica("a");
        var b = new Replica("b");
        String notes = "n".repeat(1000); // so the snapshots consist of several blocks
        b.createContact("early");
        a.device.modify(() -> {
            for (int i = 0; i < 250; i++)
                a.unit().contacts.create(ContactProto.newBuilder().setFirstName("" + i).setNotes(notes).build());
        });
        checkSnapshots(a, 250);
        assertTrue(TestSyncUnits.snapshots(a.unit()).size() > 2);
        a.sync(b);
        checkSnapshots(a, 251);
        assertTrue(TestSyncUnits.snapshots(a.unit()).size() > 2);

        b.retrieve(a, 152);
        b.createContact("late");
        a.sync(b);
        checkSnapshots(a, 252);
        b.sync(a);
        assertEquals(a.state(), b.state());
        checkSnapshots(b, 252);
        checkStorage();
    }

    /**
     * Merges an operation from far back in several steps. In between, further
     * contacts are created locally, an even earlier operation is received, and the
     * device is restarted. Verifies that only the local changes are visible until the
     * last step, that all contacts are present afterwards, and that the snapshots
     * and the storage are consistent.
     */
    @Test
    void operationsAreReplayedInSteps() {
        var a = new Replica("a");
        var b = new Replica("b");
        var c = new Replica("c");
        c.createContact("c1");
        b.device.modify(() -> {
            for (int i = 0; i < 150; i++)
                b.unit().contacts.create(ContactProto.newBuilder().setFirstName("b" + i).build());
        });
        a.device.modify(() -> {
            for (int i = 0; i < 450; i++)
                a.unit().contacts.create(ContactProto.newBuilder().setFirstName("a" + i).build());
        });
        a.retrieve(b, Integer.MAX_VALUE);
        assertTrue(a.mergeNext(200));
        assertEquals(450, a.unit().contacts.list().size());
        a.createContact("during replay");
        assertTrue(a.mergeNext(1));
        a.restart();
        assertEquals(451, a.unit().contacts.list().size());
        assertTrue(a.mergeNext(200));
        a.retrieve(c, Integer.MAX_VALUE);
        assertTrue(a.mergeNext(1));
        // creates a snapshot of the state before the merge, which must not be kept
        a.device.modify(() -> {
            for (int i = 0; i < 120; i++)
                a.unit().contacts.create(ContactProto.newBuilder().setFirstName("d" + i).build());
        });
        int steps = 1;
        while (a.mergeNext(200)) {
            assertEquals(571, a.unit().contacts.list().size());
            steps++;
        }
        assertTrue(steps >= 3, "Only " + steps + " steps");
        assertFalse(a.merge());
        checkSnapshots(a, 722);

        // later than everything in the current state, thus applied directly
        for (var replica : List.of(b, c)) {
            while (replica.unit().contacts.list().size() < 722) {
                replica.retrieve(a, 300);
                while (replica.mergeNext(70)) {
                    // continue
                }
            }
            assertEquals(a.state(), replica.state());
            checkSnapshots(replica, 722);
        }
        checkStorage();
    }

    /**
     * Starts another merge while operations are being replayed. Verifies that the
     * first one cannot be continued without blocking the device, that the second one
     * includes all operations, and that it cannot be continued after it has been
     * completed.
     */
    @Test
    void newMergeReplacesPreviousOne() {
        var a = new Replica("a");
        var b = new Replica("b");
        b.createContact("early");
        a.device.modify(() -> {
            for (int i = 0; i < 250; i++)
                a.unit().contacts.create(ContactProto.newBuilder().setFirstName("" + i).build());
        });
        a.retrieve(b, Integer.MAX_VALUE);
        var first = a.unit().startMerge();
        assertTrue(a.device.modify(() -> first.next(100)));
        var second = a.unit().startMerge();
        assertThrows(IllegalStateException.class, () -> a.device.modify(() -> first.next(100)));
        assertFalse(a.device.modify(() -> second.next(1000)));
        assertThrows(IllegalStateException.class, () -> a.device.modify(() -> second.next(100)));
        checkSnapshots(a, 251);
        checkStorage();
    }

    /** Requires that contacts are only created, not changed. */
    private static void checkSnapshots(Replica replica, int contacts) {
        ProfileSyncUnit unit = replica.unit();
        assertEquals(contacts, unit.contacts.list().size());
        var operations = TestSyncUnits.operations(unit);
        var snapshots = TestSyncUnits.snapshots(unit);
        assertFalse(snapshots.isEmpty());
        for (var snapshot : snapshots)
            assertEquals((int) operations.stream().filter(timestamp -> timestamp.compareTo(snapshot) <= 0)
                    .filter(timestamp -> createsContact(unit, timestamp)).count(),
                    TestSyncUnits.readSnapshot(unit, snapshot, () -> unit.contacts.list().size()));
    }

    // ------------------------------------------------------------------
    // Base snapshot
    // ------------------------------------------------------------------

    /**
     * A device creates contacts which are received and acknowledged by another one.
     * Verifies that the base snapshot of each device contains all operations, without
     * any earlier snapshots, as soon as the device knows that the other one has them,
     * but not before. Then a third device joins through the second one. Verifies that
     * the first device still accepts its operations, although the third device has not
     * acknowledged anything.
     */
    @Test
    void baseSnapshotFollowsAcknowledgments() {
        var a = new Replica("a");
        var b = new Replica("b");
        for (int i = 0; i < 5; i++)
            a.createContact("" + i);
        var latest = TestSyncUnits.operations(a.unit()).getLast();
        var initial = a.unit().baseSnapshot();
        assertTrue(initial.compareTo(latest) < 0);
        b.sync(a);
        assertEquals(List.of(latest), TestSyncUnits.snapshots(b.unit()));
        a.sync(b);
        assertEquals(initial, a.unit().baseSnapshot());

        b.device.modify(() -> b.unit().acknowledge(1));
        var acknowledgment = TestSyncUnits.operations(b.unit()).getLast();
        a.sync(b);
        assertEquals(List.of(acknowledgment), TestSyncUnits.snapshots(a.unit()));
        checkSnapshots(a, 5);
        a.restart();
        checkSnapshots(a, 5);

        var c = new Replica("c", true);
        b.device.modify(() -> b.unit().addParticipant(c.unit().participantId, "c", alice, 1));
        c.sync(b);
        c.device.modify(() -> c.unit().completeJoining());
        for (int i = 0; i < 120; i++)
            a.createContact("concurrent");
        c.createContact("c");
        a.sync(b);
        a.sync(c);
        assertEquals(acknowledgment, a.unit().baseSnapshot());
        checkSnapshots(a, 126);
        b.sync(a);
        c.sync(a);
        assertEquals(a.stateWithDevices(), b.stateWithDevices());
        assertEquals(a.stateWithDevices(), c.stateWithDevices());
        checkStorage();
    }

    /**
     * A single device records many operations. Verifies that the base snapshot
     * advances with each snapshot, as no other device can author earlier operations.
     */
    @Test
    void singleDeviceKeepsOnlyLatestSnapshot() {
        var a = new Replica("a");
        a.device.modify(() -> {
            for (int i = 0; i < 250; i++)
                a.unit().contacts.create(ContactProto.newBuilder().setFirstName("" + i).build());
        });
        var operations = TestSyncUnits.operations(a.unit());
        assertEquals(List.of(operations.get(199)), TestSyncUnits.snapshots(a.unit()));
        checkSnapshots(a, 250);
        checkStorage();
    }

    /**
     * Receives operations of an unknown author which are not after the base
     * snapshot, or partially before the base snapshot has advanced. Verifies that
     * they are rejected or removed, and that the device is not halted and continues
     * to merge.
     */
    @Test
    void operationsBeforeBaseSnapshotAreRejected() {
        var a = new Replica("a");
        var b = new Replica("b");
        var early = new TimestampP2P(b.unit().baseSnapshot().counter() + 1, ParticipantId.generate());
        b.device.modify(() -> b.unit().receive(early, 0, 0, new byte[10]));
        assertEquals(1, b.unit().incompleteOperations().size());
        for (int i = 0; i < 5; i++)
            a.createContact("" + i);
        b.sync(a);
        assertTrue(b.unit().baseSnapshot().compareTo(early) > 0);
        assertEquals(Map.of(), b.unit().incompleteOperations());
        assertFalse(b.unit().canReceive(early));
        assertThrows(IllegalArgumentException.class,
                () -> b.device.modify(() -> b.unit().receive(early, 0, 0, new byte[10])));

        a.createContact("later");
        b.sync(a);
        assertEquals(a.state(), b.state());
        checkStorage();
    }

    private static boolean createsContact(ProfileSyncUnit unit, TimestampP2P timestamp) {
        try {
            return ProfileSyncUnitOperationProto.parseFrom(unit.operations.get(timestamp).getData()).hasCreate();
        } catch (InvalidProtocolBufferException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Records many operations in a single modification. Verifies that the number of
     * snapshots remains small, that the base snapshot is kept, and that their
     * distance is at most about half of their age, so reverting does not replay
     * much more than necessary.
     */
    @Test
    void olderSnapshotsAreRemoved() {
        var a = new Replica("a");
        new Replica("b"); // has not acknowledged anything, so the base snapshot is kept
        long base = a.unit().baseSnapshot().counter();
        var id = a.createContact("Contact");
        a.device.modify(() -> {
            for (int i = 0; i < 1000; i++)
                a.unit().contacts.update(id, ContactProto.newBuilder().setFirstName("" + i).build());
        });
        var clocks = TestSyncUnits.snapshots(a.unit()).stream().map(TimestampP2P::counter).toList();
        assertEquals(base, clocks.get(0));
        assertTrue(clocks.size() > 5 && clocks.size() < 13, clocks::toString);
        for (int i = 1; i < clocks.size(); i++)
            assertTrue(clocks.get(i) - clocks.get(i - 1) <= 101 + (clocks.getLast() - clocks.get(i)) / 2,
                    clocks::toString);
        checkStorage();
    }

    // ------------------------------------------------------------------
    // Joining
    // ------------------------------------------------------------------

    /**
     * Transfers a snapshot to a joining device. Verifies that all values of the state
     * which are not contained in a tree are restored. Each of them has to be set on
     * the supplying device, so this fails if a value is added which is neither
     * covered
     * by this test nor restored.
     */
    @Test
    void plainValuesAreRestoredFromSnapshot() {
        var a = new Replica("a");
        receive(a, bobsMessages.get(1), 100); // unread
        var values = TestSyncUnits.plainStateValues(a.unit());
        assertFalse(values.isEmpty());
        assertTrue(values.stream().allMatch(value -> value.matches(".*[^0].*")), "Not set: " + values);

        var b = new Replica("b", true);
        a.device.modify(() -> a.unit().addParticipant(b.unit().participantId, "b", alice, 1));
        assertTrue(b.device.modify(() -> TestSyncUnits.transferSnapshot(a.unit(), b.unit())));
        assertEquals(values, TestSyncUnits.plainStateValues(b.unit()));
    }

    /**
     * Compares the number of trees of the state with the number of checks made
     * after
     * receiving a snapshot. Fails if a tree is added without a check.
     */
    @Test
    void eachTreeOfSnapshotIsChecked() {
        var counts = TestSyncUnits.treeAndCheckCount(new Replica("a").unit());
        assertEquals(counts.get(0), counts.get(1));
    }
}
