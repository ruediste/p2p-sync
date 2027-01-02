package com.github.ruediste.p2psync.reception;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.device.NetworkConfig;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.photo.PhotoSyncUnit;
import com.github.ruediste.p2psync.profile.ProfileSyncUnit;
import com.github.ruediste.p2psync.proto.Reception.ReceptionRowProto;
import com.github.ruediste.p2psync.proto.Reception.ReceptionTableProto;
import com.github.ruediste.p2psync.reception.ReceptionOverview.AuthorReception;
import com.github.ruediste.p2psync.reception.ReceptionWarning.MissingChanges;
import com.github.ruediste.p2psync.reception.ReceptionWarning.OutdatedDevice;
import com.github.ruediste.p2psync.sync.SyncUnitType;
import com.github.ruediste.p2psync.sync.TestSyncUnits;
import com.google.protobuf.ByteString;

/**
 * Combining the units and warning about missing changes. The devices know each other and have
 * joined all units. Further times are entered into the tables of a directly.
 */
class ReceptionOverviewServiceTest {
    private static final long DAY = Duration.ofDays(1).toMillis();

    @TempDir
    Path tempDir;
    private final List<Device> devices = new ArrayList<>();
    private Device a;
    private Device b;
    private Device c;
    private ProfileId alice;
    private FullGuid profileUnit;
    private FullGuid library;
    /** After everything which is in the tables initially. */
    private long start;

    @BeforeEach
    void setUp() throws Exception {
        a = start("a");
        b = start("b");
        c = start("c");
        alice = b.createProfile("Alice");
        profileUnit = ProfileSyncUnit.syncUnitId(alice);
        library = PhotoSyncUnit.libraryId(alice);
        a.importAccessKey(b.exportAccessKey(alice));
        c.importAccessKey(b.exportAccessKey(alice));
        for (int i = 0; i < 3; i++) {
            sync(a, b);
            sync(c, b);
            sync(b, a);
            sync(b, c);
        }
        sync(a, b);
        start = System.currentTimeMillis() + 1;
    }

    @AfterEach
    void tearDown() {
        devices.forEach(Device::close);
    }

    private Device start(String name) {
        var device = new Device();
        devices.add(device);
        device.start(tempDir.resolve(name + ".db").toString(), name);
        device.startNetwork(NetworkConfig.loopback().withSyncInterval(null));
        return device;
    }

    private static void sync(Device target, Device source) {
        target.network().peerFound(source.network().self());
        var connection = target.network().connect(source.network().self().getPeerId());
        assertTrue(TestSyncUnits.retrieveAll(target, connection));
        target.network().exchangeReception(connection);
    }

    /** Lets a know that the receiver has the changes of the author. */
    private void enter(FullGuid unit, Device receiver, Device author, long until) {
        var table = ReceptionTableProto.newBuilder().setUnitId(unit.toProto());
        for (var device : List.of(receiver, author))
            table.addParticipantIds(
                    ByteString.copyFrom(device.read(() -> device.findAnyUnit(unit).participantId).bytes()));
        table.addRows(ReceptionRowProto.newBuilder().setParticipant(0).addAllReceivedUntilMillis(List.of(0L, until)));
        a.read(() -> {
            a.profileSyncUnit(alice).reception.merge(List.of(table.build()));
            return null;
        });
    }

    /** In all units. */
    private void enter(Device receiver, Device author, long until) {
        enter(profileUnit, receiver, author, until);
        enter(library, receiver, author, until);
    }

    private ReceptionOverview overview(long now) {
        return a.reception.overview(alice, now);
    }

    private AuthorReception reception(Device receiver, Device author, long now) {
        return overview(now).device(receiver.profileSyncUnit(alice).participantId).authors().stream()
                .filter(other -> other.name().equals(author.name())).findFirst().orElseThrow();
    }

    /**
     * Enters different times for the units. Verifies that the combined time is the one of the
     * unit which is furthest behind, that a device is as current as its latest combined time, and
     * that a time in the future is shown as now.
     */
    @Test
    void unitsAreCombined() {
        enter(profileUnit, c, b, start + 5 * DAY);
        enter(library, c, b, start + 3 * DAY);
        long now = start + 10 * DAY;
        var reception = reception(c, b, now);
        assertEquals(List.of(SyncUnitType.PROFILE, SyncUnitType.PHOTO_LIBRARY),
                reception.units().stream().map(ReceptionOverview.UnitReception::type).toList());
        assertEquals(Instant.ofEpochMilli(start + 3 * DAY), reception.until());
        var idC = c.profileSyncUnit(alice).participantId;
        assertTrue(reception(c, a, now).until().isBefore(reception.until()));
        assertEquals(reception.until(), overview(now).device(idC).lastUpdated());
        assertEquals(List.of("a", "b", "c"),
                overview(now).devices().stream().map(ReceptionOverview.DeviceReception::name).sorted().toList());
        assertTrue(overview(now).devices().get(0).local());

        assertEquals(Instant.ofEpochMilli(start + DAY), reception(c, b, start + DAY).until());
    }

    /**
     * Lets another device join which has not synchronized with the others, and creates a folder
     * which has only been received by one device. Verifies that a unit without a time does not
     * hide the times of the others but is listed, and that there is no time and no warning for a
     * device nothing is known of.
     */
    @Test
    void unknownTimesAreSeparate() {
        var folder = b.folders.create(alice, "Recipes");
        for (int i = 0; i < 4; i++) {
            sync(c, b);
            sync(b, c);
        }
        // the units of c and b are known, but not what c has received
        var connection = a.network().connect(b.network().self().getPeerId());
        assertTrue(TestSyncUnits.retrieveAll(a, connection));
        var reception = reception(c, b, start + DAY);
        assertEquals(List.of(folder), reception.notReceived().stream().map(ReceptionOverview.UnitReception::id).toList());
        assertEquals("Recipes", reception.notReceived().get(0).label());
        assertTrue(reception.until() != null);

        var d = start("d");
        d.importAccessKey(b.exportAccessKey(alice));
        sync(d, b);
        sync(b, d);
        assertTrue(TestSyncUnits.retrieveAll(a, connection));
        var id = d.profileSyncUnit(alice).participantId;
        long later = start + 30 * DAY;
        for (var current : List.of(a, b, c))
            for (var author : devices)
                if (current != author)
                    enter(current, author, later);
        assertNull(overview(later).device(id).lastUpdated());
        assertEquals(List.of(), overview(later).warnings());
    }

    /**
     * Asks when the devices of a unit were last updated. Verifies that it is the combined time for
     * the PROFILE unit, the time of the unit itself for others, and that nothing is known about
     * the unit of a profile this device does not have.
     */
    @Test
    void lastUpdatedOfAUnit() {
        enter(profileUnit, c, b, start + 5 * DAY);
        enter(library, c, b, start + 3 * DAY);
        long now = start + 10 * DAY;
        var idC = c.profileSyncUnit(alice).participantId;
        assertEquals(Optional.of(Instant.ofEpochMilli(start + 3 * DAY)),
                a.reception.lastUpdated(profileUnit, now).get(idC));
        enter(library, c, a, start + 4 * DAY);
        var inLibrary = a.reception.lastUpdated(library, now);
        assertEquals(3, inLibrary.size());
        assertEquals(Optional.of(Instant.ofEpochMilli(start + 4 * DAY)),
                inLibrary.get(c.read(() -> c.findAnyUnit(library).participantId)));

        var bob = b.createProfile("Bob");
        assertEquals(Set.of(b.profileSyncUnit(bob).participantId),
                b.reception.lastUpdated(ProfileSyncUnit.syncUnitId(bob), now).keySet());
        assertEquals(Map.of(), a.reception.lastUpdated(ProfileSyncUnit.syncUnitId(bob), now));
    }

    /**
     * Lets time pass while only some devices are synchronized. Verifies that a device which is
     * missing the changes of all others causes a single warning, that otherwise the pair is
     * named, that this also applies to the local device, and that there is no warning before the
     * configured time has passed.
     */
    @Test
    void missingChangesCauseWarnings() {
        assertEquals(List.of(), overview(start + 6 * DAY).warnings());

        long now = start + 8 * DAY;
        enter(a, b, now);
        enter(b, a, now);
        var outdated = overview(now).warnings();
        assertEquals(List.of(OutdatedDevice.class), outdated.stream().map(Object::getClass).toList());
        assertEquals("c", outdated.get(0).device());
        assertEquals(overview(now).device(c.profileSyncUnit(alice).participantId).lastUpdated(),
                outdated.get(0).since());

        // c has the changes of a, but not those of b
        enter(c, a, now);
        enter(a, c, now);
        enter(b, c, now);
        var since = reception(c, b, now).until();
        assertEquals(List.of(new MissingChanges("c", false, "b", since)), overview(now).warnings());

        enter(c, b, now);
        assertEquals(List.of(), overview(now).warnings());

        // a week later, this device has only received the changes of c
        long later = now + 8 * DAY;
        enter(a, c, later);
        for (var receiver : List.of(b, c))
            for (var author : List.of(a, b, c))
                if (receiver != author)
                    enter(receiver, author, later);
        assertEquals(List.of(new MissingChanges("a", true, "b", Instant.ofEpochMilli(now))),
                overview(later).warnings());
    }

    /**
     * Changes the setting. Verifies that it determines when there is a warning, that the warning
     * can be switched off, that it also applies to another device, and that invalid values are
     * rejected.
     */
    @Test
    void warningIsConfigurable() {
        long now = start + 2 * DAY;
        assertEquals(7, overview(now).warningDays());
        a.reception.setWarningDays(alice, 1);
        assertTrue(!overview(now).warnings().isEmpty());
        sync(b, a);
        assertEquals(1, b.reception.overview(alice, now).warningDays());
        assertTrue(!b.reception.overview(alice, now).warnings().isEmpty());

        a.reception.setWarningDays(alice, 0);
        assertEquals(List.of(), overview(start + 1000 * DAY).warnings());
        assertThrows(IllegalArgumentException.class, () -> a.reception.setWarningDays(alice, -1));
        assertEquals(0, overview(now).warningDays());
    }
}
