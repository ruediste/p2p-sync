package com.github.ruediste.p2psync.device;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.Assumptions;

import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.sync.TestSyncUnits;

/** Gives tests in other packages access to internals of a device. */
public final class TestDevices {
    private TestDevices() {
    }

    /**
     * Lets modifications fail while the condition is true, before anything is
     * written to the storage.
     */
    public static void failCommits(Device device, BooleanSupplier condition) {
        device.storage.beforeCommit.addListener(ignored -> {
            if (condition.getAsBoolean())
                throw new IllegalStateException("Simulated failure");
        });
    }

    /** Registers the root handles required by the check of a closed device. */
    public static void registerRoots(DataStorage storage) {
        new DeviceState(storage);
    }

    /**
     * Imports a user hosted by another device, and joins its USER sync unit at once,
     * without using the network.
     */
    public static void importAndJoin(Device device, byte[] keyPair, Device source) {
        UserId user = device.importUserKeyPair(keyPair);
        var unit = device.findAnyUserSyncUnit(user);
        source.modify(() -> source.userSyncUnit(user).addParticipant(unit.participantId, device.name(), user));
        device.modify(() -> {
            source.read(() -> TestSyncUnits.transfer(source.userSyncUnit(user), unit, Integer.MAX_VALUE));
            TestSyncUnits.merge(unit);
            unit.completeJoining();
        });
    }

    /** Skips the current test if mDNS cannot be used. */
    public static void assumeMulticastAvailable() {
        try (MulticastSocket socket = new MulticastSocket()) {
            InetAddress group = InetAddress.getByName("224.0.0.251");
            socket.joinGroup(new InetSocketAddress(group, 0), null);
            socket.leaveGroup(new InetSocketAddress(group, 0), null);
        } catch (Exception e) {
            Assumptions.assumeTrue(false, "mDNS multicast not available in this environment: " + e);
        }
    }
}
